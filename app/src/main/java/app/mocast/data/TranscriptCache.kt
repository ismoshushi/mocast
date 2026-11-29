package app.mocast.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 官方字幕解析结果的本地缓存（0.4.7）。
 *
 * 以前每次进播放页都要重新拉一遍 VTT/SRT/JSON 再逐行解析，长字幕要等一两秒，
 * 进来明显卡一下。这里把解析好的 cues 落盘，同一集再进直接读本地，秒出；
 * 字幕文件地址变了（RSS 换了 transcript 链接）就作废旧缓存，重新拉。
 */
class TranscriptCache(context: Context) {

    private val dir = File(context.filesDir, "transcripts").apply { mkdirs() }

    private fun fileOf(episodeId: String): File =
        File(dir, episodeId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json")

    /** 命中返回 cues；没缓存 / 地址变了 / 文件坏了都返回 null。 */
    fun load(episodeId: String, transcriptUrl: String): List<Cue>? {
        if (episodeId.isBlank() || transcriptUrl.isBlank()) return null
        val file = fileOf(episodeId)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            if (root.optString("url") != transcriptUrl) return null
            decode(root.optJSONArray("cues"))
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun save(episodeId: String, transcriptUrl: String, cues: List<Cue>) {
        if (episodeId.isBlank() || transcriptUrl.isBlank() || cues.isEmpty()) return
        runCatching {
            val arr = JSONArray()
            cues.forEach { cue ->
                arr.put(
                    JSONObject().apply {
                        put("startMs", cue.startMs)
                        put("endMs", cue.endMs)
                        put("text", cue.text)
                    }
                )
            }
            val root = JSONObject().apply {
                put("url", transcriptUrl)
                put("savedAt", System.currentTimeMillis())
                put("cues", arr)
            }
            fileOf(episodeId).writeText(root.toString())
        }
    }

    fun remove(episodeId: String) {
        runCatching { fileOf(episodeId).delete() }
    }

    private fun decode(arr: JSONArray?): List<Cue> {
        if (arr == null) return emptyList()
        val out = ArrayList<Cue>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("text")
            if (text.isBlank()) continue
            out.add(Cue(o.optLong("startMs"), o.optLong("endMs"), text))
        }
        return out
    }
}
