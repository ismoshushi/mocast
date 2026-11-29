package app.mocast.net

import app.mocast.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本集总结（0.4.7）：复用翻译那套 Base URL / Key / 模型，走同一个 OpenAI 兼容接口。
 *
 * 字幕太长不能一把塞给模型，所以先分段提炼要点（notes），再把要点合成最终总结（final），
 * 这样长集也不会被截断，token 也省。用户填的个性化要求只作用在最后一步，优先级最高。
 */
class SummaryClient {

    /** 分段提炼：把一段字幕压成要点清单。 */
    suspend fun notes(settings: Settings, text: String, index: Int, total: Int): String = chat(
        settings = settings,
        system = "你是播客字幕整理助手。把用户给的一段播客字幕压成要点清单，" +
            "服务对象是想快速抓住重点的中文听众。规则：\n" +
            "1) 只保留观点、结论、数字、案例、人名/产品/书名、明确的反对意见；\n" +
            "2) 去掉寒暄、开场白、广告口播、感谢赞助；\n" +
            "3) 中文，每条一句话，最多 10 条，用「- 」开头；\n" +
            "4) 不要写「这段讲了」「总的来说」这类过场话，直接给内容。",
        user = "这是第 $index/$total 段字幕：\n\n$text",
        maxTokens = 700,
        temperature = 0.3
    )

    /** 合成整集总结，并把用户个性化要求带进去。 */
    suspend fun final(
        settings: Settings,
        showTitle: String,
        episodeTitle: String,
        material: String,
        userPrompt: String
    ): String {
        val extra = if (userPrompt.isBlank()) "" else
            "\n用户额外要求（最高优先级；如果和上面的格式冲突，就按用户要求改结构，但仍保持分点、短句）：$userPrompt"
        return chat(
            settings = settings,
            system = "你是播客内容整理助手，服务对象是没时间完整听、又想抓住重点的中文听众。" +
                "语言用简洁的中文口语，短句为主；不要「本文」「综上所述」「在这个信息爆炸的时代」这类套话，" +
                "也不要用「绝对值得一听」这种营销腔；不确定的地方不要编，字幕里没有的信息不要补。",
            user = "节目：$showTitle\n单集：$episodeTitle\n\n【字幕要点】\n$material\n\n" +
                "请严格按下面三段格式输出，不要加别的段落：\n" +
                "【一句话】这集到底在讲什么、值不值得听（只写一句话，平实，不吹）\n" +
                "【要点】3–6 条，每条一行、以「· 」开头，先给结论再用一两句话解释；有数字、产品、书名、人名就带上\n" +
                "【能拿走的】1–3 条，每条一行、以「· 」开头：能马上做的做法、判断标准，或值得进一步去找的东西\n" +
                "不要复述开场白和广告，不要逐句翻译字幕。$extra",
            maxTokens = 1800,
            temperature = 0.4
        ).let(::tidyBullets)
    }

    /** 模型常把项目符号写成「- -」「--」，统一收成一个「· 」，看着干净。 */
    private fun tidyBullets(text: String): String =
        text.lines().joinToString("\n") { line ->
            val marker = Regex("^\\s*[-–—·*]\\s*(?:[-–—·*]\\s*)*").find(line)
            if (marker != null && marker.value.isNotBlank() && marker.range.first == 0) {
                "· " + line.substring(marker.range.last + 1).trimStart()
            } else {
                line
            }
        }.trim()

    private suspend fun chat(
        settings: Settings,
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Double
    ): String = withContext(Dispatchers.IO) {
        if (settings.baseUrl.isBlank() || settings.model.isBlank()) {
            throw IllegalStateException("先在设置里填翻译服务的 Base URL 和模型（Key 可以空着）")
        }
        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val body = JSONObject().apply {
            put("model", settings.model)
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            if (settings.baseUrl.contains("bigmodel.cn", ignoreCase = true)) {
                put("thinking", JSONObject().put("type", "disabled"))
            }
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", system)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", user)
                })
            })
        }
        val request = Request.Builder()
            .url(url)
            .apply { if (settings.apiKey.isNotBlank()) header("Authorization", "Bearer ${settings.apiKey.trim()}") }
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        Http.client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val reason = when (resp.code) {
                    401, 403 -> "API Key 无效（HTTP ${resp.code}），去设置里检查"
                    404 -> "模型不存在（HTTP 404），检查模型名"
                    429 -> "被限流了（HTTP 429），等一会儿再试"
                    in 500..599 -> "服务商出错（HTTP ${resp.code}），稍后再试"
                    else -> "总结失败（HTTP ${resp.code}）：${raw.take(160)}"
                }
                throw IllegalStateException(reason)
            }
            val content = JSONObject(raw).optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
            if (content.isBlank()) throw IllegalStateException("模型没返回内容，稍后再试")
            content.trim()
        }
    }
}
