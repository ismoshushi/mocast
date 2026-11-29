package app.mocast.data

import app.mocast.data.Cue

/**
 * 把缓存译文对到当前的字幕行上。
 *
 * 之前只按「条数相等」判断，切句规则一改（比如 AI 字幕从 10~30 秒一段改成一句一条），
 * 旧缓存条数对不上就直接弃用，表现是这集明明翻过、双语却只剩英文。
 * 现在按两层对齐：
 *  1. 条数相等：v1 旧缓存（纯译文数组）直接信；v2 再核一下原文对得上。
 *  2. 条数不等但缓存带原文（v2）：按原文（去标点/小写/去空白）逐行匹配，
 *     字幕只是重新分段、文字没变时这一段照样能复用，命不中的行留空由「翻译」补。
 *
 * v1 旧缓存没有原文，条数不等时**不做**按比例硬切——实测会把中文摊到别的句子上，
 * 比没有中文更糟。这种情况交给调用方提示「点翻译按新字幕重翻」（免费接口几秒一批）。
 */
object TranslationAlign {

    fun align(cached: List<TranslationCache.Line>?, cues: List<Cue>): List<String> {
        if (cached.isNullOrEmpty() || cues.isEmpty()) return emptyList()
        val texts = cached.map { it.text }

        // 1. 条数相等
        if (cached.size == cues.size) {
            val withOriginal = cached.count { it.original.isNotBlank() }
            if (withOriginal == 0) return texts
            val hit = cues.indices.count { i -> norm(cached[i].original) == norm(cues[i].text) }
            if (hit * 10 >= cues.size * 7) return texts
        }

        // 2. 带原文的缓存：按原文逐行匹配（字幕重新分段也能复用）
        if (cached.count { it.original.isNotBlank() } * 2 >= cached.size) {
            val byOriginal = HashMap<String, String>()
            cached.forEach { line ->
                val key = norm(line.original)
                if (key.isNotEmpty() && key !in byOriginal) byOriginal[key] = line.text
            }
            val out = cues.map { byOriginal[norm(it.text)].orEmpty() }
            if (out.count { it.isNotBlank() } * 10 >= cues.size * 6) return out
        }

        return emptyList()
    }

    /** 原文归一化：只留字母和数字，英文大小写不敏感，中文原样。 */
    private fun norm(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }
}
