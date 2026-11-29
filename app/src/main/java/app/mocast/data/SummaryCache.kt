package app.mocast.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 本集总结缓存（0.4.7）：同一集 + 同一句要求，就别再花一遍 token。
 * 每集只留最后一份（要求不同就覆盖），文件很小。
 */
class SummaryCache(context: Context) {

    private val dir = File(context.filesDir, "summaries").apply { mkdirs() }

    private fun fileOf(episodeId: String): File =
        File(dir, episodeId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json")

    /** 命中返回总结正文；要求文案不同就当作没有缓存。 */
    fun load(episodeId: String, prompt: String): String? {
        if (episodeId.isBlank()) return null
        val file = fileOf(episodeId)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            if (root.optString("prompt") != prompt) return null
            root.optString("text").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun save(episodeId: String, prompt: String, text: String) {
        if (episodeId.isBlank() || text.isBlank()) return
        runCatching {
            val root = JSONObject().apply {
                put("prompt", prompt)
                put("text", text)
                put("savedAt", System.currentTimeMillis())
            }
            fileOf(episodeId).writeText(root.toString())
        }
    }

    /** 这一集上次生成的总结（不管当时的要求是什么），用于再打开面板时直接显示。 */
    fun loadLast(episodeId: String): Pair<String, String>? {
        if (episodeId.isBlank()) return null
        val file = fileOf(episodeId)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val text = root.optString("text")
            if (text.isBlank()) return null
            root.optString("prompt") to text
        }.getOrNull()
    }
}
