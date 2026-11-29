package app.mocast.asr

import app.mocast.data.Cue

/**
 * 把 AI 字幕切成“一句一条”，形态向官方字幕看齐。
 *
 * 为什么要有这一步：ASR 是按 10~30 秒一段解码的，一段只出一条 Cue，所以页面上会出现
 * 一坨几十秒的英文长段落。官方字幕（YouTube、Apple Podcasts 转录）都是一句一条、
 * 最多两行，读一行听一句才对得上。
 *
 * 做法：先按标点断句（. ! ? 。！？ …，缩写、小数点不算），断出来的句子还太长就在
 * 逗号 / 空格处再切一刀，太短的碎句并给下一句；时间按字数比例摊，有词级时间戳时
 * 由 [SherpaAsrEngine] 直接给每个词的起止时间，这里只负责分组。
 *
 * 纯文本、无副作用、可重复调用：已经是一句一条的 Cue 原样返回，所以老缓存也能在
 * 读取时重新切一遍。
 */
object SubtitleSplitter {

    /** 一条字幕的软上限（字符数），超了就在逗号 / 空格处再切。 */
    const val MAX_CHARS = 110

    /** 短于这个字数的碎句，能并给下一句就并。 */
    const val MIN_CHARS = 8

    /** 合并后的最长时长，避免“Yes.”并进一句不相干的长句。 */
    const val MAX_MERGE_MS = 9_000L

    /** 半句拼回来时最多拼几条、拼完最长多少字（防止把整段话一口气拼成一条）。 */
    private const val MAX_MERGE_CUES = 3
    private const val MAX_MERGE_TEXT = 220

    /** 一个“词”单位：英文一个词、中文一个字、标点单独一个，带时间。 */
    data class Word(val text: String, val startMs: Long, val endMs: Long)

    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "eg", "ie",
        "u.s", "e.g", "i.e", "a.m", "p.m", "no", "fig", "dept", "inc", "ltd", "co",
        "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "oct", "nov", "dec"
    )

    /** 批量切：[splitCue] 的列表版。 */
    fun splitCues(cues: List<Cue>): List<Cue> = cues.flatMap { splitCue(it) }

    /** 重新切分的结果：原来第 [from] 条起共 [count] 条，被切成了 [parts]。 */
    data class Resegmented(val from: Int, val count: Int, val parts: List<Cue>)

    /**
     * AI 字幕整段重排：先把“被识别窗口切成半句”的相邻段拼回来，再按句子切开。
     *
     * 为什么要拼：ASR 是按 10~18 秒一段识别的，一句话经常横跨两段，
     * 于是页面上会出现“too big to let in.”这种只有半句的碎行，甚至把
     * “St” 和 “Joseph” 拆开。拼回来再切，才能按真正的句子断。
     */
    fun resegment(cues: List<Cue>): List<Resegmented> {
        if (cues.isEmpty()) return emptyList()
        val out = ArrayList<Resegmented>(cues.size)
        var i = 0
        while (i < cues.size) {
            var count = 1
            var joined = cues[i].text.trim()
            var endMs = cues[i].endMs
            val words = ArrayList<Word>(cues[i].text.length)
            words.addAll(proportionalWords(cues[i].text, cues[i].startMs, cues[i].endMs))
            while (i + count < cues.size && count < MAX_MERGE_CUES) {
                val next = cues[i + count]
                // 上一段已经说完一整句，就不要硬拼。
                if (endsSentence(joined)) break
                if (visibleLen(joined) + visibleLen(next.text) > MAX_MERGE_TEXT) break
                joined = joinText(joined, next.text.trim())
                endMs = maxOf(endMs, next.endMs)
                words.add(Word(" ", cues[i + count - 1].endMs, next.startMs))
                words.addAll(proportionalWords(next.text, next.startMs, next.endMs))
                count++
            }
            val start = cues[i].startMs
            val parts = group(words, start, endMs)
                .ifEmpty { listOf(Cue(start, endMs, joined)) }
            out.add(Resegmented(i, count, parts))
            i += count
        }
        return out
    }

    /**
     * 单个 Cue 按句子切开。已经是一句一条的直接原样返回，
     * 所以对 `splitCues` 的结果再调一次是幂等的。
     */
    fun splitCue(cue: Cue): List<Cue> {
        val text = cue.text.trim()
        if (text.isEmpty()) return listOf(cue)
        val tooLong = visibleLen(text) > MAX_CHARS
        val multiSentence = hasInnerTerminator(text)
        // 只有“一段里塞了好几句”或“一句太长”才切；语速慢、停顿长但就一句话的，原样留着。
        if (!tooLong && !multiSentence) return listOf(cue)
        return splitText(text, cue.startMs, cue.endMs)
    }

    /** 纯文本 + 时间范围 → 句子级 Cue 列表（没有词级时间戳时按字数摊时间）。 */
    fun splitText(text: String, startMs: Long, endMs: Long): List<Cue> {
        if (text.isBlank()) return emptyList()
        return group(proportionalWords(text, startMs, endMs), startMs, endMs)
    }

    /** 把一串带时间的词分组为句子。词来自 Whisper 的 token 时间戳或按字数摊出来的近似值。 */
    fun group(words: List<Word>, startMs: Long, endMs: Long): List<Cue> {
        if (words.isEmpty()) return emptyList()
        val raw = ArrayList<Cue>()
        val sb = StringBuilder()
        var cueStart = startMs
        var cueEnd = startMs
        for (w in words) {
            // 空格也是词的一部分（英文靠它分词），不能因为“看不见”就丢掉。
            if (w.text.isBlank()) {
                if (sb.length > 0) sb.append(' ')
                continue
            }
            if (sb.length == 0) cueStart = w.startMs
            sb.append(w.text)
            cueEnd = maxOf(cueEnd, w.endMs)
            if (endsSentence(sb)) {
                addCue(raw, sb.toString(), cueStart, cueEnd, startMs, endMs)
                sb.setLength(0)
            }
        }
        if (sb.isNotEmpty()) {
            addCue(raw, sb.toString(), cueStart, cueEnd, startMs, endMs)
        }
        if (raw.isEmpty()) return emptyList()
        return tidy(raw)
    }

    /**
     * 旧缓存里的“一段一条”译文 → 按新切分（[n] 条）摊开。
     * 优先按句号切；切不出正好 n 份就按字数比例硬切；实在没法切（字数太少）
     * 返回空串，让这几句重新翻译，不要张冠李戴。
     */
    fun splitTranslation(line: String, n: Int): List<String> {
        if (n <= 1) return listOf(line)
        val t = line.trim()
        if (t.isEmpty()) return List(n) { "" }
        val sentences = sentencePieces(t)
        if (sentences.size == n) return sentences
        val len = visibleLen(t)
        if (len < n * 3) return List(n) { "" }
        val cuts = proportionalCuts(t, n)
        return if (cuts.size == n) cuts else List(n) { "" }
    }

    // -------------- 内部实现 --------------

    private fun addCue(
        out: MutableList<Cue>,
        raw: String,
        start: Long,
        end: Long,
        boundsStart: Long,
        boundsEnd: Long
    ) {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return
        if (visibleLen(text) == 0) return
        val s = start.coerceIn(boundsStart, boundsEnd)
        val e = end.coerceIn(s, boundsEnd)
        out.add(Cue(s, e, text))
    }

    /** 先切超长，再并碎句。 */
    private fun tidy(input: List<Cue>): List<Cue> {
        val expanded = ArrayList<Cue>(input.size)
        for (cue in input) expanded.addAll(splitLong(cue))

        val out = ArrayList<Cue>(expanded.size)
        var i = 0
        while (i < expanded.size) {
            var cur = expanded[i]
            var j = i + 1
            while (j < expanded.size) {
                val next = expanded[j]
                if (visibleLen(cur.text) >= MIN_CHARS) break
                if (visibleLen(cur.text) + 1 + visibleLen(next.text) > MAX_CHARS) break
                if (next.endMs - cur.startMs > MAX_MERGE_MS) break
                cur = Cue(cur.startMs, next.endMs, joinText(cur.text, next.text))
                j++
            }
            out.add(cur)
            i = j
        }
        return out
    }

    /** 单条太长就按标点 / 空格再切，时间按字数摊。 */
    private fun splitLong(cue: Cue): List<Cue> {
        val text = cue.text.trim()
        val len = visibleLen(text)
        val span = (cue.endMs - cue.startMs).coerceAtLeast(0L)
        if (len <= MAX_CHARS) return listOf(cue)
        val chunks = chunkText(text, MAX_CHARS)
        if (chunks.size <= 1) return listOf(cue)
        val weights = chunks.map { visibleLen(it).coerceAtLeast(1) }
        val total = weights.sum().coerceAtLeast(1)
        var acc = 0
        val out = ArrayList<Cue>(chunks.size)
        for (k in chunks.indices) {
            val from = cue.startMs + span * acc / total
            acc += weights[k]
            val to = cue.startMs + span * acc / total
            out.add(Cue(from, to.coerceAtLeast(from), chunks[k]))
        }
        return out
    }

    /**
     * 按 [limit] 左右切块：优先落在逗号 / 分号 / 冒号后，其次落在空格处，
     * 再不行就硬切；不在英文单词中间下刀。
     */
    private fun chunkText(text: String, limit: Int): List<String> {
        val out = ArrayList<String>()
        var rest = text.trim()
        while (rest.length > limit) {
            val window = rest.substring(0, limit)
            var cut = -1
            for (i in window.length - 1 downTo limit / 2) {
                if (window[i] in BREAK_PUNCT) {
                    cut = i + 1
                    break
                }
            }
            if (cut <= 0) {
                val sp = window.lastIndexOf(' ')
                if (sp >= limit / 2) cut = sp + 1
            }
            if (cut <= 0) {
                // 硬切时不要切在单词中间
                val sp = window.lastIndexOf(' ')
                cut = if (sp > 0) sp + 1 else limit
            }
            val chunk = rest.substring(0, cut).trim()
            val tail = rest.substring(cut)
            if (chunk.isEmpty()) {
                rest = tail.trim()
                continue
            }
            out.add(chunk)
            rest = tail.trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    private val BREAK_PUNCT = "，,；;：:、—–"

    /** 文本切成带近似时间的词；权重用有效字符数。 */
    private fun proportionalWords(text: String, startMs: Long, endMs: Long): List<Word> {
        val units = unitize(text)
        if (units.isEmpty()) return emptyList()
        val weights = units.map { weightOf(it) }
        val total = weights.sum().coerceAtLeast(1)
        val span = (endMs - startMs).coerceAtLeast(0L)
        val out = ArrayList<Word>(units.size)
        var acc = 0
        for (i in units.indices) {
            val from = startMs + span * acc / total
            acc += weights[i]
            val to = startMs + span * acc / total
            out.add(Word(units[i], from, to.coerceAtLeast(from)))
        }
        return out
    }

    /**
     * 切成“单位”：英文一个词（含后面的空格），中文一个字，标点一个。
     * 拼起来必须与原文一致，这样才能原样还原句子。
     */
    private fun unitize(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch.isWhitespace() -> {
                    var j = i
                    while (j < text.length && text[j].isWhitespace()) j++
                    out.add(text.substring(i, j))
                    i = j
                }
                isCjk(ch) -> {
                    out.add(ch.toString())
                    i++
                }
                else -> {
                    var j = i
                    while (j < text.length && !text[j].isWhitespace() && !isCjk(text[j])) j++
                    out.add(text.substring(i, j))
                    i = j
                }
            }
        }
        return out
    }

    private fun weightOf(unit: String): Int {
        var n = 0
        for (c in unit) if (c.isLetterOrDigit()) n++
        return n
    }

    fun visibleLen(text: String): Int {
        var n = 0
        for (c in text) if (!c.isWhitespace()) n++
        return n
    }

    private fun joinText(a: String, b: String): String =
        if (isCjk(a.lastOrNull() ?: ' ') || isCjk(b.firstOrNull() ?: ' ')) a + b else "$a $b"

    /** 文本里是否有“不在结尾”的句末标点——有就说明得切。 */
    private fun hasInnerTerminator(text: String): Boolean {
        val t = text.trim()
        for (i in 0 until t.length - 1) {
            val c = t[i]
            if (c in ".!?。！？…" && !(c == '.' && t[i + 1].isDigit())) return true
        }
        return false
    }

    private fun endsSentence(text: CharSequence): Boolean {
        var end = text.length - 1
        while (end >= 0 && text[end].isWhitespace()) end--
        if (end < 0) return false
        var c = text[end]
        if (c == '"' || c == '\'' || c == '”' || c == '’' || c == '）' || c == ')') {
            end--
            if (end < 0) return false
            c = text[end]
        }
        if (c !in ".!?。！？…") return false
        if (c == '.') {
            var k = end - 1
            while (k >= 0 && (text[k].isLetter() || text[k] == '.')) k--
            val lastWord = text.substring(k + 1, end).trim().lowercase()
            if (lastWord in ABBREVIATIONS) return false
            if (lastWord.length == 1) return false
        }
        return true
    }

    /** 按句号粗切译文（保留标点）。 */
    private fun sentencePieces(text: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (i in text.indices) {
            val c = text[i]
            sb.append(c)
            if (c in "。！？!?；;") {
                val piece = sb.toString().trim()
                if (piece.isNotEmpty()) out.add(piece)
                sb.setLength(0)
            }
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    /** 按字数比例把一段译文切成 n 刀，尽量落在标点或空格上。 */
    private fun proportionalCuts(text: String, n: Int): List<String> {
        val t = text.trim()
        val len = visibleLen(t)
        if (len < n * 2) return emptyList()
        val targets = (1 until n).map { len * it / n }
        val cuts = ArrayList<Int>(n - 1)
        var visible = 0
        var ti = 0
        for (i in t.indices) {
            if (!t[i].isWhitespace()) visible++
            while (ti < targets.size && visible >= targets[ti]) {
                var cut = i + 1
                var steps = 0
                while (cut < t.length && steps < 10 && !isCutPoint(t, cut)) {
                    cut++
                    steps++
                }
                if (cut >= t.length) return emptyList()
                cuts.add(cut)
                ti++
            }
        }
        if (cuts.size != n - 1) return emptyList()
        val out = ArrayList<String>(n)
        var from = 0
        for (cut in cuts) {
            val piece = t.substring(from, cut).trim()
            if (piece.isEmpty()) return emptyList()
            out.add(piece)
            from = cut
        }
        val rest = t.substring(from).trim()
        if (rest.isEmpty()) return emptyList()
        out.add(rest)
        return out
    }

    /** 这个位置能不能下刀：前一个字是标点，或落在空格两侧。 */
    private fun isCutPoint(t: String, idx: Int): Boolean {
        if (idx <= 0 || idx >= t.length) return false
        val prev = t[idx - 1]
        val cur = t[idx]
        return prev in "，。！？；：、,.!?;: " || cur == ' '
    }

    private fun isCjk(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
    }
}
