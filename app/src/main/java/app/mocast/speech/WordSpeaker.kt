package app.mocast.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import app.mocast.BuildConfig
import java.util.Locale

/**
 * 生词朗读：用系统 TTS 读英文单词。
 *
 * 为什么不内置引擎：一个英文 TTS 模型几十 MB 起步，而绝大多数手机本来就带
 * Google TTS / 厂商 TTS。这里只做「调系统」，读不了就如实告诉用户去装语音包，
 * 不偷偷下载、不联网。
 *
 * 状态三档：
 * - [State.INIT] 引擎还在初始化，按钮先置灰
 * - [State.READY] 英文语音可用，可以读
 * - [State.MISSING] 系统没装英文语音（或干脆没有 TTS 引擎），按钮置灰并提示
 */
class WordSpeaker(
    context: Context,
    private val onStateChanged: (State) -> Unit = {}
) {

    enum class State { INIT, READY, MISSING }

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null

    @Volatile
    var state: State = State.INIT
        private set

    init {
        tts = TextToSpeech(appContext) { status -> handleInit(status) }
    }

    private fun handleInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            update(State.MISSING, "TTS 引擎初始化失败 status=$status")
            return
        }
        // 优先美音，退而求其次用任意英文变体
        val result = engine.setLanguage(Locale.US)
        val ok = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
        if (!ok) {
            update(State.MISSING, "系统没有英文语音包 result=$result")
            return
        }
        engine.setSpeechRate(0.95f)
        engine.setPitch(1.0f)
        update(State.READY, "英文语音就绪")
    }

    private fun update(next: State, reason: String) {
        state = next
        if (BuildConfig.DEBUG) Log.d("MoCastTts", "$next：$reason")
        onStateChanged(next)
    }

    /** 读一个词；返回 false 表示这次没读成（引擎没就绪 / 没语音 / 调用失败）。 */
    fun speak(word: String): Boolean {
        val engine = tts ?: return false
        val text = word.trim()
        if (text.isEmpty()) return false
        if (state != State.READY) {
            if (BuildConfig.DEBUG) Log.d("MoCastTts", "未就绪，不读：$state")
            return false
        }
        val id = "mocast-word-${System.nanoTime()}"
        val r = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (BuildConfig.DEBUG) Log.d("MoCastTts", "speak($text) -> $r")
        return r == TextToSpeech.SUCCESS
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
