package app.mocast.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 每集一份译文缓存，按「语言 + 翻译模式 + 难度」分开。
 * 文件名 <episodeId>_<variant>.json，variant 来自 Settings.translationVariant。
 *
 * 0.4.9 起每行同时存「原文 + 译文」（v2 格式），切句规则以后再改也能按原文重新对上；
 * 之前的纯译文数组（v1）继续读，原文留空、交给 TranslationAlign 兜底。
 */
class TranslationCache(context: Context) {

    /** 一行缓存：original 为空表示 v1 旧格式（只有译文）。 */
    data class Line(val original: String, val text: String)

    private val dir = File(context.filesDir, "translations").apply { mkdirs() }

    private fun fileOf(episodeId: String, variant: String): File {
        val safe = variant.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fa5]"), "_")
        return File(dir, "${episodeId}_$safe.json")
    }

    fun loadLines(episodeId: String, variant: String): List<Line>? {
        val file = fileOf(episodeId, variant)
        if (!file.exists()) return null
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val item = arr.opt(i)
                when (item) {
                    is JSONObject -> Line(item.optString("o", ""), item.optString("t", ""))
                    is String -> Line("", item)
                    else -> Line("", arr.optString(i, ""))
                }
            }
        }.getOrNull()
    }

    fun save(episodeId: String, variant: String, originals: List<String>, texts: List<String>) {
        runCatching {
            val arr = JSONArray()
            texts.forEachIndexed { i, text ->
                val obj = JSONObject()
                obj.put("o", originals.getOrElse(i) { "" })
                obj.put("t", text)
                arr.put(obj)
            }
            fileOf(episodeId, variant).writeText(arr.toString())
        }
    }

    /** 删掉这一集的全部译文（所有口径、所有难度）。重识别字幕时必须清，否则旧译文按行错位。 */
    fun clear(episodeId: String) {
        runCatching {
            dir.listFiles { f -> f.name.startsWith("${episodeId}_") }?.forEach { it.delete() }
        }
    }
}
