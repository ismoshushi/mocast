package app.mocast.net

import org.json.JSONObject
import java.net.URLEncoder

/**
 * 播客搜索，走 iTunes Search API（和 Mosi 同一套做法）：
 * 先查国内库，结果为空再查国际库；同一个 feed 只留一条。
 */
object PodcastSearch {

    data class Result(
        val title: String,
        val author: String,
        val artwork: String,
        val feedUrl: String,
        val episodes: Int
    )

    private const val LIMIT = 25

    fun search(term: String): List<Result> {
        val q = term.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val cnUrl = "https://itunes.apple.com/search?entity=podcast&limit=$LIMIT&country=cn&term=$encoded"
        val globalUrl = "https://itunes.apple.com/search?entity=podcast&limit=$LIMIT&term=$encoded"
        // 国内库失败（代理/网络拦截常常返回 HTML）不直接报错，换国际库再试一次。
        val cn = runCatching { query(cnUrl) }.getOrNull().orEmpty()
        if (cn.isNotEmpty()) return cn
        return query(globalUrl)
    }

    private fun query(url: String): List<Result> {
        val body = Http.get(url, "application/json, text/javascript, */*; q=0.01")
        // 网络被拦时 iTunes 会回一个 HTML 页面，直接丢给 JSONObject 只会抛看不懂的解析异常。
        if (body.trimStart().startsWith("<")) {
            android.util.Log.w("PodcastSearch", "HTML 响应: " + body.take(160))
            throw IllegalStateException("iTunes 返回的是网页而不是数据，检查网络或代理设置")
        }
        val json = JSONObject(body)
        val arr = json.optJSONArray("results") ?: return emptyList()
        val seen = HashSet<String>()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val feed = o.optString("feedUrl")
                if (!feed.startsWith("http")) continue
                // 同一个 feed 在结果里出现两次会让列表 key 撞车，直接去重。
                if (!seen.add(feed)) continue
                add(
                    Result(
                        title = o.optString("collectionName").ifBlank { "未命名节目" },
                        author = o.optString("artistName"),
                        artwork = o.optString("artworkUrl600")
                            .ifBlank { o.optString("artworkUrl100") }
                            .replace("100x100bb", "600x600bb"),
                        feedUrl = feed,
                        episodes = o.optInt("trackCount", 0)
                    )
                )
            }
        }
    }
}
