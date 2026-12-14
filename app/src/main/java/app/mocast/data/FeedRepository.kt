package app.mocast.data

import app.mocast.asr.AsrTranscriptStore
import app.mocast.asr.TranscriptSource
import app.mocast.data.room.RoomStore
import app.mocast.net.FeedResolver
import app.mocast.net.Http
import app.mocast.net.RssParser
import app.mocast.net.TranscriptParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class FeedRepository(
    private val store: RoomStore,
    private val asrStore: AsrTranscriptStore? = null,
    /** 官方字幕解析缓存（0.4.7）：命中就直接返回，不再每次重拉重解析。 */
    private val transcriptCache: TranscriptCache? = null
) {

    suspend fun subscribe(input: String): Show = withContext(Dispatchers.IO) {
        val resolved = FeedResolver.resolve(input)
        val showId = RssParser.stableId("show", resolved.feedUrl)
        val xml = Http.get(resolved.feedUrl, "application/rss+xml, application/atom+xml, application/xml, text/xml")
        val parsed = RssParser.parse(xml, showId, resolved.source)
        val show = Show(
            id = showId,
            title = parsed.title,
            author = parsed.author,
            artwork = parsed.artwork,
            description = parsed.description,
            feedUrl = resolved.feedUrl,
            source = resolved.source,
            lastUpdated = System.currentTimeMillis(),
            episodeCount = parsed.episodes.size
        )
        store.upsertShow(show)
        store.saveEpisodes(showId, parsed.episodes)
        show
    }

    suspend fun refresh(show: Show): Show = withContext(Dispatchers.IO) {
        val xml = Http.get(show.feedUrl, "application/rss+xml, application/atom+xml, application/xml, text/xml")
        val parsed = RssParser.parse(xml, show.id, show.source)
        // 源偶尔会回一页空 feed（防爬、临时故障）。这时整档清空等于把用户的历史听记录删了，
        // 直接当这次刷新失败处理，库里原样不动。
        if (parsed.episodes.isEmpty()) throw IllegalStateException("这次抓到的单集是空的，先不动本地记录")
        val storedCount = store.countEpisodes(show.id)
        val updated = show.copy(
            title = parsed.title.ifBlank { show.title },
            author = parsed.author.ifBlank { show.author },
            artwork = parsed.artwork.ifBlank { show.artwork },
            description = parsed.description.ifBlank { show.description },
            lastUpdated = System.currentTimeMillis(),
            // 只多不少：源变短时库里保留历史集，数量以库里实际为准。
            episodeCount = maxOf(parsed.episodes.size, storedCount)
        )
        store.upsertShow(updated)
        // 增量合并，不整档替换：源里没返回的历史单集（下架、翻页变短）继续留在本地。
        store.mergeEpisodes(show.id, parsed.episodes)
        updated.copy(episodeCount = store.countEpisodes(show.id))
    }

    /**
     * @param failed 官方字幕地址这次没拉下来（网络/404/解析失败）。和「这一集本来就没字幕」分开：
     *   前者应该提示重试，后者才引导去跑 AI 识别。
     */
    data class TranscriptResult(
        val cues: List<Cue>,
        val source: TranscriptSource,
        val failed: Boolean = false
    )

    suspend fun transcriptOf(episode: Episode): TranscriptResult = withContext(Dispatchers.IO) {
        // 1. 官方字幕优先；先看本地缓存，命中秒出，不再拉网络。
        var fetchFailed = false
        if (episode.transcriptUrl.isNotBlank()) {
            val cached = transcriptCache?.load(episode.id, episode.transcriptUrl)
            if (!cached.isNullOrEmpty()) {
                return@withContext TranscriptResult(cached, TranscriptSource.OFFICIAL)
            }
            val fetched = runCatching {
                TranscriptParser.parse(Http.get(episode.transcriptUrl))
            }
            val cues = fetched.getOrDefault(emptyList())
            if (cues.isNotEmpty()) {
                transcriptCache?.save(episode.id, episode.transcriptUrl, cues)
                return@withContext TranscriptResult(cues, TranscriptSource.OFFICIAL)
            }
            // 拉取成功但解析出 0 条，也归到「这次没拿到」，别直接当成没字幕。
            fetchFailed = true
            // 官方拉取失败或解析为空：不要直接报错，往下看本地 ASR 缓存。
        }
        // 2. 没有官方字幕（或官方为空）时读 Room ASR 缓存。
        val cached = runCatching { asrStore?.loadAsrTranscript(episode.id) }.getOrNull()
        if (!cached.isNullOrEmpty()) {
            return@withContext TranscriptResult(cached, TranscriptSource.ASR)
        }
        // 3. 都没有：官方那次失败就标 failed，交给界面提示重试。
        TranscriptResult(emptyList(), TranscriptSource.NONE, failed = fetchFailed)
    }

    fun episodesOf(showId: String): List<Episode> = store.loadEpisodes(showId)

    /** 删掉一集的 AI 字幕（译文缓存由界面层一并清，见 AppViewModel.clearAsr）。 */
    suspend fun clearAsrTranscript(episodeId: String) = withContext(Dispatchers.IO) {
        store.removeAsrTranscript(episodeId)
    }

    /** 已经有 AI 字幕的集 id 全集（节目页一次取回，之后增删在内存里跟）。 */
    fun asrEpisodeIds(): Set<String> = store.asrEpisodeIds()

    /** 读一集的 ASR 原始段（续跑过程中界面要跟着长）。没跑过返回 null。 */
    fun asrCues(episodeId: String): List<Cue>? =
        runCatching { asrStore?.loadAsrTranscript(episodeId) }.getOrNull()

    /** 单集按 id 取一条（播完服务自动接下一集后，界面靠它把状态对上）。 */
    fun getEpisode(episodeId: String): Episode? = store.getEpisode(episodeId)

    fun shows(): List<Show> = store.listShows()

    fun removeShow(showId: String) = store.removeShow(showId)

    fun progressOf(episodeId: String): Long = store.progressOf(episodeId)

    fun saveProgress(episodeId: String, positionMs: Long) = store.saveProgress(episodeId, positionMs)

    // 收听统计（0.4.x）：按天累加 / 按天读 / 累计，全部落 Room，不联网。
    fun addListenSeconds(delta: Long) = store.addListenSeconds(delta)
    fun listenDaily(days: Int) = store.listenDaily(days)
    fun listenTotalSeconds(): Long = store.listenTotalSeconds()

    fun countPlayed(): Int = store.countPlayed()

    fun countUnplayed(): Int = (store.countEpisodes() - store.countPlayed()).coerceAtLeast(0)

    fun wordCount(): Int = store.wordCount()

    /** 标已听/未听（0.4.0 补项）：直接写 Room，不经过 RSS。 */
    fun markPlayed(episodeId: String, played: Boolean) = store.setPlayed(episodeId, played)

    /** 每档节目的未听数（首页角标用）。 */
    fun countUnplayedByShow(): Map<String, Int> = store.countUnplayedByShow()

    /**
     * 后台刷新全部订阅（0.4.0 补项，自动刷新 Worker 用）：
     * 逐档跑，单档失败只跳过该档、不中断其余档；调用方（Worker）保证在 IO 线程。
     * 返回成功刷新的档数。
     */
    suspend fun refreshAll(): Int = withContext(Dispatchers.IO) {
        var ok = 0
        for (show in shows()) {
            // 本地音频没有 feed，跳过；否则每次自动刷新都白跑一次并记一次失败。
            if (show.source == SOURCE_LOCAL) continue
            runCatching { refresh(show) }.onSuccess { ok++ }
        }
        ok
    }

    /**
     * 本地音频：把用户选中的音频文件收进一个虚拟节目「本地文件」。
     *
     * 和订阅走同一套 Room 表，所以首页卡片、节目详情、进度、已听、队列、本机 ASR
     * 全都不用改。同一个文件重复导入按 id 去重，保留旧的已听/进度记录。
     */
    suspend fun importLocalAudio(incoming: List<Episode>): Show = withContext(Dispatchers.IO) {
        val existing = store.loadEpisodes(LOCAL_SHOW_ID)
        // 已存在的排前面，去重时保留旧的 played / 进度关联；新导入的补在后面。
        // 但标题/时长用信息更全的那份覆盖旧的（以前内嵌标签「E13-南添」被当成标题存过）。
        val byId = incoming.associateBy { it.id }
        val merged = (existing.map { old ->
            val fresh = byId[old.id] ?: return@map old
            old.copy(
                title = listOf(old.title, fresh.title).maxByOrNull { it.length } ?: old.title,
                durationSec = if (fresh.durationSec > 0) fresh.durationSec else old.durationSec
            )
        } + incoming)
            .distinctBy { it.id }
            .sortedByDescending { it.publishedAt }
        store.saveEpisodes(LOCAL_SHOW_ID, merged)
        val show = Show(
            id = LOCAL_SHOW_ID,
            title = "本地文件",
            author = "本机音频",
            artwork = "",
            description = "手机里的音频文件，只在本机播放，不经网络。",
            feedUrl = "",
            source = SOURCE_LOCAL,
            lastUpdated = System.currentTimeMillis(),
            episodeCount = merged.size
        )
        store.upsertShow(show)
        show
    }

    /**
     * 从「本地文件」里删掉一集（0.4.9 补项）。
     *
     * 只删库里的条目和它自己的进度/字幕，用户手机里的那个音频文件原封不动。
     * 删空了就把这个虚拟节目一并撤掉，首页不留一张空卡片。
     */
    suspend fun removeLocalEpisode(episodeId: String): List<Episode> = withContext(Dispatchers.IO) {
        store.removeEpisode(episodeId)
        val left = store.loadEpisodes(LOCAL_SHOW_ID)
        if (left.isEmpty()) {
            store.removeShow(LOCAL_SHOW_ID)
        } else {
            store.listShows().firstOrNull { it.id == LOCAL_SHOW_ID }?.let {
                store.upsertShow(it.copy(episodeCount = left.size))
            }
        }
        left
    }

    companion object {
        /** 本地音频用的虚拟节目 id，和任何 feed 的 MD5 都不会冲突。 */
        const val LOCAL_SHOW_ID = "local"
        const val SOURCE_LOCAL = "local"
    }
}