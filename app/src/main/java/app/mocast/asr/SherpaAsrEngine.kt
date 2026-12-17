package app.mocast.asr

import app.mocast.BuildConfig
import app.mocast.data.Cue
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Sherpa-ONNX + Whisper 的本机识别实现。
 *
 * 依赖的 Sherpa API（1.13.8 AAR 实测，javap 核实过签名；Kotlin data class 构造，无 builder）：
 * - OfflineWhisperModelConfig(encoder, decoder, language, task)
 * - OfflineModelConfig(whisper, tokens, numThreads, debug)
 * - OfflineRecognizerConfig(modelConfig, decodingMethod)
 * - OfflineRecognizer(assetManager = null, config) / createStream() / decode(stream)
 *   / getResult(stream).text / release()；OfflineStream.acceptWaveform(samples, sampleRate) / release()
 * - SileroVadModelConfig(model, threshold, minSilenceDuration, minSpeechDuration, windowSize)
 * - VadModelConfig(sileroVadModelConfig, sampleRate, numThreads, debug, provider)
 * - Vad(assetManager = null, config)；acceptWaveform(samples) / isSpeechDetected()
 *   / empty() / front() / pop() / flush() / release()
 * - SpeechSegment.start（起始采样点，Int）/ SpeechSegment.samples
 *
 * 流程：解码（10 秒一块）→ VAD 喂 512 采样窗 → 攒成 10~30 秒段 → Whisper 逐段识别
 * → 幻觉过滤 → 返回 Cue 列表。Cue 的时间戳取 VAD 段边界，不依赖 Whisper 的词级时间戳
 * （Java API 是否暴露词级 timestamps 在该版本未核实，不要假设它存在）。
 *
 * 语言锁定：[language] 传 "auto"（默认）时，只用前 30 秒内的第一段有效语音探一次语言，
 * 探完锁定整集，不再切换；显式传 "zh"/"en" 时跳过探测。探测做法：language 传空字符串
 * 让 Whisper 自动检测（sherpa-onnx C++ 层约定：空 = 自动检测），看识别文本里中文
 * 字多还是拉丁字母多定语言，定完重建带锁定语言的 recognizer 再解这一段。
 * ⚠️ 空字符串自动检测是 C++ 层行为，Java 绑定只是透传——首跑验证点：若该版本抛错，
 * 改成首段 zh/en 各解一次、取脚本更干净者（见 README.md）。
 *
 * 线程：Sherpa 的 decode 是阻塞调用，numThreads=2 时 base 模型在中端机上约 0.3~0.5 倍
 * 速（60 分钟约 20~30 分钟，仅为经验估计，真机首跑实测为准）。不要在主线程建 recognizer，
 * 模型加载本身也要 1~2 秒。
 */
class SherpaAsrEngine(
    private val modelFiles: AsrModelManager.ModelFiles,
    private val numThreads: Int = 2
) : AsrEngine {

    companion object {
        private const val SAMPLE_RATE = 16000
        /** VAD 窗口：512 采样 = 32ms，Silero VAD 官方示例值，不要改。 */
        private const val VAD_WINDOW = 512
        /** 合并段下限 10 秒：太短则 Whisper 上下文不够，错字多。 */
        private const val MIN_SEGMENT_MS = 10_000L
        /** 合并段上限 18 秒：段越短，切句后摊出来的时间越准（Whisper 单次解码不建议超过 30 秒）。 */
        private const val MAX_SEGMENT_MS = 18_000L
        /** 两段语音之间停顿超过 1.5 秒就断开，不硬拼成一段。 */
        private const val MAX_GAP_MS = 1_500L
        /** 语言探测只看前 30 秒音频，超时还没探到就默认中文。 */
        private const val LANG_PROBE_LIMIT_MS = 30_000L
        /** 收尾时喂 1 秒静音，把 VAD 里残留的尾段逼出来（Java API 没有公开 flush）。 */
        private const val TRAILING_SILENCE_MS = 1000L
    }

    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    private var released = false

    override suspend fun transcribe(
        audioFile: File,
        language: String,
        resumeFromMs: Long,
        onProgress: (doneMs: Long, totalMs: Long) -> Unit,
        onSegment: (Cue) -> Unit
    ): List<Cue> = withContext(Dispatchers.Default) {
        val totalMs = AudioDecoder().probeDurationMs(audioFile)
        onProgress(resumeFromMs, totalMs)
        val decoder = AudioDecoder()
        val filterState = HallucinationFilter.State()
        val cues = ArrayList<Cue>()
        // 续跑：把已落盘的段先读回来由调用方拼好，这里只负责“新段”；
        // endMs <= resumeFromMs 的段解出来也不识别，直接跳过。
        var lockedLanguage: String? = if (language == "auto") null else language
        var probeDone = language != "auto"

        try {
            vad = createVad()
            val pending = SegmentBuffer()
            // 每解完一段就识别并回调，Service 据此增量落盘。
            suspend fun flushPending(force: Boolean) {
                val seg = pending.takeIfReady(force) ?: return
                coroutineContext.ensureActive()
                if (seg.endMs <= resumeFromMs) return // 续跑：已识别过的段跳过
                if (!probeDone) {
                    val detected = probeLanguage(seg)
                    // 探测段里没人声/纯音乐时探不出语言：跳过这一段，继续等下一段，
                    // 不要一上来就默认锁中文把整集英文播客译成中文。
                    if (detected == null) {
                        onProgress(seg.endMs, totalMs)
                        return
                    }
                    lockedLanguage = detected
                    probeDone = true
                }
                val lang = lockedLanguage ?: "zh"
                val decoded = decodeSegment(seg, lang)
                val whole = Cue(seg.startMs, seg.endMs, decoded.text.trim())
                // 语言锁定为英文时冒出的中文是 Whisper 幻觉（漏出汉字乱码/整句翻译），直接丢；
                // 锁定中文时夹英文词是正常现象，不拦。
                val wrongScript = lang == "en" && looksChineseHallucination(decoded.text)
                if (!wrongScript && !filterState.shouldDrop(whole)) {
                    // 一段解出来的是一整段话，这里按句子切开再上屏：
                    // 一句一条，跟官方字幕一样，不要几十秒一坨。
                    val pieces = if (decoded.words.isEmpty()) {
                        SubtitleSplitter.splitText(decoded.text, seg.startMs, seg.endMs)
                    } else {
                        SubtitleSplitter.group(decoded.words, seg.startMs, seg.endMs)
                    }.ifEmpty { listOf(whole) }
                    for (piece in pieces) {
                        cues.add(piece)
                        onSegment(piece)
                    }
                }
                onProgress(seg.endMs, totalMs)
            }

            decoder.decodeStreaming(audioFile) { samples, chunkStartMs ->
                coroutineContext.ensureActive()
                feedVad(samples)
                drainVadInto(pending)
                // 攒够一段就识别掉，不要等整集解完（内存 + 续跑都受益）。
                flushPending(force = false)
                // 语言探测有 30 秒上限：超过还没探到（前 30 秒全是音乐/静音），直接锁中文。
                if (!probeDone && chunkStartMs >= LANG_PROBE_LIMIT_MS) {
                    lockedLanguage = "zh"
                    probeDone = true
                }
            }
            // 收尾：喂 1 秒静音逼出 VAD 残留，再把攒着的最后一段强制识别。
            feedVad(FloatArray((SAMPLE_RATE * TRAILING_SILENCE_MS / 1000).toInt()))
            drainVadInto(pending)
            flushPending(force = true)
            cues.sortedBy { it.startMs }
        } finally {
            release()
        }
    }

    override fun release() {
        if (released) return
        released = true
        runCatching { recognizer?.release() }
        runCatching { vad?.release() }
        recognizer = null
        vad = null
    }

    // ---- Sherpa 对象创建（builder 写法按官方 Java 示例） ----

    private fun createVad(): Vad {
        val silero = SileroVadModelConfig(
            model = modelFiles.vad.absolutePath,
            threshold = 0.5f,
            minSilenceDuration = 0.25f,
            minSpeechDuration = 0.5f,
            windowSize = VAD_WINDOW
        )
        val config = VadModelConfig(
            sileroVadModelConfig = silero,
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            debug = false,
            provider = "cpu"
        )
        return Vad(assetManager = null, config = config)
    }

    private fun createRecognizer(language: String): OfflineRecognizer {
        val whisper = OfflineWhisperModelConfig(
            encoder = modelFiles.encoder.absolutePath,
            decoder = modelFiles.decoder.absolutePath,
            language = language,
            task = "transcribe",
            // 打开词级时间戳，切句子用；模型不支持时 result.timestamps 会全 0，
            // wordsFrom 里会判为无效并退回按字数摊时间。
            enableTokenTimestamps = true
        )
        val modelConfig = OfflineModelConfig(
            whisper = whisper,
            tokens = modelFiles.tokens.absolutePath,
            numThreads = numThreads,
            debug = false
        )
        val config = OfflineRecognizerConfig(
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )
        return OfflineRecognizer(assetManager = null, config = config)
    }

    /** 取当前语言的 recognizer，没有就建一个；语言锁定后重建一次（旧的先 release）。 */
    private fun recognizerFor(language: String): OfflineRecognizer {
        val current = recognizer
        if (current != null) return current
        return createRecognizer(language).also { recognizer = it }
    }

    /** 语言切换时重建 recognizer（探测段解完后调一次，全集只重建最多两次）。 */
    private fun rebuildRecognizer(language: String) {
        runCatching { recognizer?.release() }
        recognizer = createRecognizer(language)
    }

    /** 解一段：正文 + 带时间的词（拿不到词级时间戳时 words 为空）。 */
    private data class Decoded(val text: String, val words: List<SubtitleSplitter.Word>)

    private fun decodeSegment(segment: MergedSegment, language: String): Decoded {
        val rec = recognizerFor(language)
        val stream = rec.createStream()
        val result: OfflineRecognizerResult = try {
            stream.acceptWaveform(segment.samples, SAMPLE_RATE)
            rec.decode(stream)
            rec.getResult(stream)
        } finally {
            runCatching { stream.release() }
        }
        return Decoded(result.text, wordsFrom(result, segment))
    }

    /**
     * Whisper token → 带绝对时间的词。
     *
     * sherpa 的 timestamps 是相对本段音频的秒数（本段是 VAD 段拼接后的连续音频，
     * 中间停顿已被去掉），所以这里用 [sampleToMs] 把“拼接时间”换回整集时间。
     * 时间戳无效（全 0、倒退、超出段长）就返回空列表，让上层按字数摊时间。
     */
    private fun wordsFrom(result: OfflineRecognizerResult, segment: MergedSegment): List<SubtitleSplitter.Word> {
        val tokens = result.tokens
        val stamps = result.timestamps
        val durations = result.durations
        if (tokens.isEmpty() || stamps == null || stamps.size != tokens.size) {
            if (BuildConfig.DEBUG) Log.d("MoCastAsr", "token/时间戳缺失：tokens=${tokens.size} stamps=${stamps?.size}")
            return emptyList()
        }
        val segSeconds = segment.samples.size.toFloat() / SAMPLE_RATE
        var prev = -1f
        for (s in stamps) {
            if (s.isNaN() || s < prev - 0.05f || s < -1f || s > segSeconds + 2f) {
                if (BuildConfig.DEBUG) Log.d("MoCastAsr", "timestamp 越界/倒退，退回按字数摊：$s seg=${segSeconds}s")
                return emptyList()
            }
            prev = s
        }
        if (stamps.isEmpty() || stamps.last() <= 0.05f) {
            if (BuildConfig.DEBUG) Log.d("MoCastAsr", "没有词级时间戳，退回按字数摊")
            return emptyList()
        }

        val words = ArrayList<SubtitleSplitter.Word>(tokens.size)
        var lastStart = segment.startMs
        for (i in tokens.indices) {
            val raw = tokens[i]
            if (raw.startsWith("<|")) continue
            val text = raw.replace('\u2581', ' ')
            if (text.isBlank()) continue
            val startMs = segment.toAbsolute((stamps[i] * 1000).toLong()).coerceAtLeast(lastStart)
            lastStart = startMs
            val durSec = durations?.getOrElse(i) { 0f } ?: 0f
            val endMs = if (durSec > 0.02f) {
                segment.toAbsolute(((stamps[i] + durSec) * 1000).toLong()).coerceAtLeast(startMs)
            } else {
                startMs
            }
            words.add(SubtitleSplitter.Word(text, startMs, endMs))
        }
        if (words.isEmpty()) return emptyList()

        // 词拼回来的字数和正文差太多，说明 token 不可靠，宁可退回按字数摊。
        val joined = words.joinToString("") { it.text }.replace(Regex("\\s+"), " ").trim()
        val a = SubtitleSplitter.visibleLen(joined)
        val b = SubtitleSplitter.visibleLen(result.text)
        if (b > 0 && kotlin.math.abs(a - b) > maxOf(6, b / 8)) {
            if (BuildConfig.DEBUG) Log.d("MoCastAsr", "token 文本对不上正文（$a vs $b），退回按字数摊")
            return emptyList()
        }
        return words
    }

    /**
     * 语言探测：用 language=""（自动检测）解这一段，看文本脚本定语言。
     * 返回 "zh"/"en"，探不到（空文本/纯标点）返回 null，调用方默认 "zh"。
     * 探测成功后重建锁定语言的 recognizer，探测段本身用锁定语言重解一次
     * （自动检测的结果只用来定语言，不直接当字幕用，保证全集语言一致）。
     */
    private fun probeLanguage(segment: MergedSegment): String? {
        val probeText = try {
            val probeRec = createRecognizer("")
            try {
                val stream = probeRec.createStream()
                try {
                    stream.acceptWaveform(segment.samples, SAMPLE_RATE)
                    probeRec.decode(stream)
                    probeRec.getResult(stream).text
                } finally {
                    runCatching { stream.release() }
                }
            } finally {
                runCatching { probeRec.release() }
            }
        } catch (_: Exception) {
            // 空字符串在该版本不被接受：退回默认中文，不要让整集失败。
            return "zh"
        }
        val cjk = probeText.count { it in '\u4E00'..'\u9FFF' }
        val latin = probeText.count { it in 'a'..'z' || it in 'A'..'Z' }
        val lang = when {
            probeText.isBlank() -> null
            cjk > 0 && cjk >= latin -> "zh"
            latin >= 10 -> "en"
            cjk > latin -> "zh"
            else -> null
        }
        if (lang != null) rebuildRecognizer(lang)
        return lang
    }

    /**
     * 英文锁定下混出中文：Whisper 在噪音/音乐段上的典型幻觉（整句中文或汉字乱码）。
     * 零星一个汉字且周围有正常英文的保留，成片中文或整句纯中文的判为幻觉。
     */
    private fun looksChineseHallucination(text: String): Boolean {
        if (text.isBlank()) return false
        val cjk = text.count { it in '\u4E00'..'\u9FFF' }
        if (cjk == 0) return false
        val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        return cjk >= 2 || latin == 0
    }

    // ---- VAD 喂数与取段 ----

    private fun feedVad(samples: FloatArray) {
        val v = vad ?: return
        var offset = 0
        val window = FloatArray(VAD_WINDOW)
        while (offset < samples.size) {
            val take = minOf(VAD_WINDOW, samples.size - offset)
            samples.copyInto(window, 0, offset, offset + take)
            if (take < VAD_WINDOW) window.fill(0f, take, VAD_WINDOW)
            v.acceptWaveform(window)
            offset += take
        }
    }

    private fun drainVadInto(buffer: SegmentBuffer) {
        val v = vad ?: return
        while (!v.empty()) {
            val segment: SpeechSegment = v.front()
            buffer.add(segment)
            v.pop()
        }
    }

    // ---- 段合并 ----

    /** 一段 VAD 语音 + 起止采样点。 */
    private data class MergedSegment(
        val samples: FloatArray,
        val startMs: Long,
        val endMs: Long,
        /**
         * 拼接音频里的时间 → 整集时间。拼段时中间停顿被丢掉了，
         * Whisper 的词级时间戳是按拼接后的连续音频算的，必须用它换回来。
         */
        val toAbsolute: (Long) -> Long
    )

    /**
     * 把 VAD 吐出的短段（通常 1~5 秒）拼成 10~30 秒再识别。
     * 拼段规则：下段与上段间隔 <= 1.5 秒就拼；拼到 >= 10 秒且下一段间隔大就出段；
     * 硬上限 30 秒，超了直接出段（Whisper 单次解码不建议超过 30 秒）。
     */
    private inner class SegmentBuffer {
        private val parts = ArrayList<SpeechSegment>()
        private var startSample = 0L
        private var endSample = 0L

        private var gapBreak = false

        fun add(segment: SpeechSegment) {
            val segStart = segment.start.toLong()
            val segEnd = segStart + segment.samples.size
            if (parts.isNotEmpty()) {
                val gapMs = (segStart - endSample) * 1000 / SAMPLE_RATE
                val bufferedMs = (endSample - startSample) * 1000 / SAMPLE_RATE
                // 停顿超过 1.5 秒且已攒够 10 秒：下一段进来前先把这段标为可出段。
                if (gapMs > MAX_GAP_MS && bufferedMs >= MIN_SEGMENT_MS) gapBreak = true
            } else {
                startSample = segStart
            }
            parts.add(segment)
            endSample = segEnd
        }

        /** 够一段就取走并清空；不够返回 null。force=true 时有剩就全取（收尾用）。 */
        fun takeIfReady(force: Boolean): MergedSegment? {
            if (parts.isEmpty()) return null
            val durationMs = (endSample - startSample) * 1000 / SAMPLE_RATE
            if (!force && !gapBreak && durationMs < MAX_SEGMENT_MS) return null
            // 出段条件（三者满足其一）：停顿断句（gapBreak）、攒到 30 秒硬上限、强制收尾。
            val total = parts.sumOf { it.samples.size }
            val merged = FloatArray(total)
            var offset = 0
            val absStartMs = LongArray(parts.size)
            val concatStartMs = LongArray(parts.size)
            for ((i, part) in parts.withIndex()) {
                val s = part.samples
                absStartMs[i] = part.start.toLong() * 1000 / SAMPLE_RATE
                concatStartMs[i] = offset.toLong() * 1000 / SAMPLE_RATE
                s.copyInto(merged, offset)
                offset += s.size
            }
            val start = startSample * 1000 / SAMPLE_RATE
            val end = endSample * 1000 / SAMPLE_RATE
            // 拼接时间 → 整集时间：找到该时间落在哪一段里，加上那一段的绝对起点。
            val mapTime: (Long) -> Long = { t ->
                var idx = 0
                while (idx + 1 < parts.size && concatStartMs[idx + 1] <= t) idx++
                val abs = absStartMs[idx] + (t - concatStartMs[idx])
                abs.coerceIn(start, end)
            }
            val out = MergedSegment(
                samples = merged,
                startMs = start,
                endMs = end,
                toAbsolute = mapTime
            )
            parts.clear()
            gapBreak = false
            return out
        }
    }
}
