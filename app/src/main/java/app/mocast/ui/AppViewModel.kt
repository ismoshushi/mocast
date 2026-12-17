package app.mocast.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.mocast.MoCastApp
import app.mocast.asr.AsrPhase
import app.mocast.asr.AsrModel
import app.mocast.asr.AsrModelManager
import app.mocast.asr.AsrService
import app.mocast.asr.AudioDecoder
import app.mocast.asr.SubtitleSplitter
import app.mocast.asr.TranscriptSource
import app.mocast.data.Cue
import app.mocast.data.DisplayMode
import app.mocast.data.Episode
import app.mocast.data.FeedRepository
import app.mocast.data.KeywordLevel
import app.mocast.data.Settings
import app.mocast.data.SettingsStore
import app.mocast.data.Show
import app.mocast.data.ThemeMode
import app.mocast.data.TranslationAlign
import app.mocast.data.TranslationCache
import app.mocast.data.TranscriptCache
import app.mocast.data.SummaryCache
import app.mocast.data.TranslationMode
import app.mocast.data.room.DownloadEntity
import app.mocast.data.room.RoomStore
import app.mocast.data.room.WordSenseEntity
import app.mocast.download.DownloadManager
import app.mocast.download.DownloadProgress
import app.mocast.download.DownloadState
import app.mocast.net.FeedResolver
import app.mocast.net.Http
import app.mocast.net.KeywordParser
import app.mocast.net.Opml
import app.mocast.net.OpmlImportSummary
import app.mocast.net.PodcastSearch
import app.mocast.net.ProxyConfig
import app.mocast.net.RssParser
import app.mocast.net.SummaryClient
import app.mocast.net.TranslationClient
import app.mocast.net.TranslationEstimate
import app.mocast.net.TranslationPricing
import app.mocast.play.PlaybackService
import app.mocast.update.UpdateInfo
import app.mocast.update.UpdateManager
import app.mocast.update.UpdateState
import app.mocast.work.RefreshScheduler
import app.mocast.youtube.YouTubeStreamResolver
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data object Translation : Screen
    data object About : Screen
    /** 0.4.1：推荐节目独立成页，从设置里点一行进去。 */
    data object Recommended : Screen
    /** 收听统计页（设置里点一行进去）。 */
    data object Stats : Screen
    /** 生词本（设置里点一行进去）：列表、筛选、复习、导出。 */
    data object WordBook : Screen
    data class ShowDetail(val showId: String) : Screen
    data class Player(val showId: String, val episodeId: String) : Screen
}

enum class TranscriptStatus { Idle, Loading, Ready, Empty, Error }

enum class TranslationStatus { Idle, NoKey, Loading, Ready, Error }

/** 本集总结的四种状态（0.4.7）。 */
enum class SummaryStatus { Idle, Running, Ready, Error }

/**
 * 收听统计（只算本机能算的，不联网、不上报）。
 *
 * - [totalSeconds] 累计收听秒数（v4 表 listen_daily 全量求和）
 * - [daily] 最近 7 天，按日期升序，缺的日期补 0，画柱状图直接用
 * - [playedCount] 标成"已听"的集数；[unplayedCount] 反过来的未听集数
 * - [wordCount] 生词本词条数（去重后的单词数）
 * - [streakDays] 连续收听天数（含今天；今天还没听则从昨天往前算）
 */
data class ListenStats(
    val totalSeconds: Long = 0L,
    val daily: List<Pair<String, Long>> = emptyList(),
    val playedCount: Int = 0,
    val unplayedCount: Int = 0,
    val wordCount: Int = 0,
    val streakDays: Int = 0,
    val loading: Boolean = false
)

/** 生词本列表的筛选项：全部 / 还没掌握的 / 已掌握。 */
enum class WordFilter(val label: String) {
    ALL("全部"),
    LEARNING("待复习"),
    MASTERED("已掌握")
}

/**
 * 生词本里的一条：一个词 + 它的全部释义。
 * 同一个词可能在好几集里被收过，每个释义都带原句和来源集，列表按词合并展示。
 */
data class WordEntry(
    val word: String,
    val level: String,
    val addedAt: Long,
    val reviewCount: Int,
    val mastered: Boolean,
    val senses: List<WordSenseEntity>
) {
    val primary: WordSenseEntity? get() = senses.firstOrNull()
}

/** 导出用的现成文件内容：UI 层只负责落盘和拉起分享。 */
data class WordBookExport(val fileName: String, val text: String)

/**
 * 生词本页状态。
 *
 * - [entries] 全量词条（筛选和搜索在 UI 侧做，数据量小，切筛选不用读库）
 * - [reviewing] 复习模式：一次只显示一张卡，先看词、点开再看释义
 * - [reviewQueue] 进复习时把「未掌握」洗一遍，保证每次顺序不一样
 */
data class WordBookState(
    val loading: Boolean = true,
    val entries: List<WordEntry> = emptyList(),
    val query: String = "",
    val filter: WordFilter = WordFilter.ALL,
    val reviewing: Boolean = false,
    val reviewQueue: List<WordEntry> = emptyList(),
    val reviewIndex: Int = 0,
    val reviewKnown: Int = 0,
    val revealed: Boolean = false,
    val reviewDone: Boolean = false
)

data class UiState(
    val shows: List<Show> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val screen: Screen = Screen.Home,
    val currentShow: Show? = null,
    val currentEpisode: Episode? = null,
    val cues: List<Cue> = emptyList(),
    val translated: List<String> = emptyList(),
    /** 本集已经收进生词本的词（小写），播放页词片据此显示"已收" */
    val collectedWords: Set<String> = emptySet(),
    /** 收藏本集生词后的结果提示（"新增 3 个，已有 5 个"），null 表示没有 */
    val wordCollectHint: String? = null,
    /** 生词本页：列表 / 复习状态 */
    val wordBook: WordBookState = WordBookState(),
    /** 导出内容备好后的待分享文件；分享完置回 null */
    val wordBookExport: WordBookExport? = null,
    val transcriptStatus: TranscriptStatus = TranscriptStatus.Idle,
    val translationStatus: TranslationStatus = TranslationStatus.Idle,
    val translationDone: Int = 0,
    val translationTotal: Int = 0,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1f,
    val settings: Settings = Settings(),
    val update: UpdateState = UpdateState.Idle,
    /** 启动时查到新版要弹的底部升级卡；null = 不弹。 */
    val updatePrompt: UpdateInfo? = null,
    /** 升级卡里「展开全部更新内容」是否展开。 */
    val updatePromptExpanded: Boolean = false,
    val busy: Boolean = false,
    val addDialog: Boolean = false,
    val confirmDeleteShowId: String? = null,
    val error: String? = null,
    // 0.4.0 YouTube：解析出的流只放内存，绝不写库
    val resolvedVideoUrl: String = "",
    val resolvedAudioUrl: String = "",
    val videoMode: Boolean = false,
    val videoIsDash: Boolean = false,
    val videoIsHls: Boolean = false,
    /** YouTube 多音轨：可用语言列表 + 当前选中语言（普通播客为空，不显示切换）。 */
    val audioLanguages: List<String> = emptyList(),
    val currentAudioLanguage: String = "",
    // 0.4.0 下载：Room 记录 + 实时进度（都按 episodeId 索引）
    val downloads: Map<String, DownloadEntity> = emptyMap(),
    val downloadProgress: Map<String, DownloadProgress> = emptyMap(),
    // 0.4.0 ASR：当前集的识别阶段与进度
    val asrPhase: AsrPhase = AsrPhase.IDLE,
    val asrProgress: Float = 0f,
    /** 模型下载完了、正在解压（解压没有百分比，界面单独给一句话）。 */
    val asrExtracting: Boolean = false,
    /**
     * 正在跑 AI 字幕的那一集（不管界面现在看的是哪集）。
     * 播完自动接下一集之后，界面已经换成新的一集了，但识别还在老那一集上跑；
     * 没有这两个字段，用户就完全看不到进度、也点不到取消。
     */
    val asrRunningEpisodeId: String = "",
    val asrRunningTitle: String = "",
    /** 那条任务的进度 0..1（界面在看别的集时，也靠它显示）。 */
    val asrRunningProgress: Float = 0f,
    val asrError: String? = null,
    val transcriptSource: TranscriptSource = TranscriptSource.NONE,
    /** AI 字幕这次识别到哪了：已识别到 ms / 音频总长 ms / 是否整集都识别完了。 */
    val asrAnalyzedMs: Long = 0L,
    val asrTotalMs: Long = 0L,
    val asrComplete: Boolean = true,
    /** 已经有 AI 字幕的集（节目页「⋮」菜单据此显示「清除 AI 字幕」）。 */
    val asrEpisodeIds: Set<String> = emptySet(),
    // 0.4.1 设置页模型管理：哪些档位已下载、各占多少空间、正在下载谁 + 进度。
    val asrReadyModels: Set<String> = emptySet(),
    val asrModelBytes: Map<String, Long> = emptyMap(),
    val asrDownloadingModel: String? = null,
    val asrModelProgress: Float = 0f,
    // 0.4.0 补项：播放队列（持久化在 Room，重启后还在）
    val queue: List<Episode> = emptyList(),
    /** 稍后听弹层「最近听过」页签的数据（打开弹层时现查）。 */
    val recentListened: List<Episode> = emptyList(),
    val queueDialog: Boolean = false,
    // 0.4.0 补项：已听状态（每档节目的未听数，首页角标用）
    val unplayedCounts: Map<String, Int> = emptyMap(),
    /** 节目详情页“只看未听”开关（只影响展示，不改 episodes 列表本身）。 */
    val showUnplayedOnly: Boolean = false,
    // 0.4.0 补项：睡眠定时（剩余毫秒，null=没开；播完本集停另用 sleepEndOfEpisode）
    val sleepRemainingMs: Long? = null,
    /** 睡眠定时选中的档位（15/30/45/60），用于高亮 chip；播完本集停/没开时为 null。 */
    val sleepMinutes: Int? = null,
    val sleepEndOfEpisode: Boolean = false,
    // 0.4.0 P0 收尾：OPML 导入结果（弹窗展示，关掉即清）；导出文本（SAF 写盘前暂存）。
    val opmlImportSummary: OpmlImportSummary? = null,
    /** OPML 批量导入进度：正在跑时 running=true，done/total 用来显示「导入 3/12」。 */
    val importRunning: Boolean = false,
    val importDone: Int = 0,
    val importTotal: Int = 0,
    val opmlExportText: String? = null,
    // 0.4.0 P0 收尾：推荐订阅正在订阅的 feedUrl（该卡片按钮置灰防重复点）。
    val subscribingFeedUrl: String? = null,
    // 推荐页搜索：关键词 / 结果 / 进行中 / 错误或空结果提示。
    val searchQuery: String = "",
    val searchResults: List<PodcastSearch.Result> = emptyList(),
    val searching: Boolean = false,
    val searchError: String? = null,
    // 0.4.0 P0 收尾：翻译连接测试（进行中 / 结果文案 / 是否成功，null=没测过）。
    val testRunning: Boolean = false,
    val testResult: String? = null,
    val testOk: Boolean? = null,
    // 0.4.0 P0 收尾：当前集整集翻译费用预估（字幕到齐后算，换模式重算）。
    val translationEstimate: TranslationEstimate? = null,
    // 0.4.7 本集总结：状态 / 正文 / 进度提示（「整理第 2/5 段」）/ 上次用的要求 / 错误文案。
    val summaryStatus: SummaryStatus = SummaryStatus.Idle,
    val summaryText: String = "",
    val summaryNote: String = "",
    val summaryPrompt: String = "",
    val summaryError: String? = null,
    /** 收听统计页的数据（进页面时拉一次，本地库读，不联网）。 */
    val stats: ListenStats = ListenStats()
)

class AppViewModel(app: Application) : AndroidViewModel(app) {

    // 0.4.0：Room 单例与 MoCastApp 共用（首次构造会跑一次性旧数据迁移）。
    private val roomStore = (app as? MoCastApp)?.roomStore ?: RoomStore(app)
    private val transcriptCache = TranscriptCache(app)
    private val summaryCache = SummaryCache(app)
    private val repo = FeedRepository(roomStore, roomStore, transcriptCache)
    private val downloadManager = (app as? MoCastApp)?.downloadManager
    private val settingsStore = SettingsStore(app)
    private val translationCache = TranslationCache(app)
    private val translator = TranslationClient()
    private val summaryClient = SummaryClient()
    private val updateManager = UpdateManager(app, viewModelScope)

    private val _ui = MutableStateFlow(UiState(settings = settingsStore.load()))
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var controller: MediaController? = null
    /** 供播放页视频区用的播放器（MediaController 本身就是 Player）。 */
    val player: Player? get() = controller
    /** YouTube 解析出的原声音轨语言（"en" 等），切视频/音频时用它锁音轨。 */
    private var youtubeAudioLanguage: String = ""
    /** 音频模式的按语言流地址（音频模式没有多轨清单，切语言=换地址续播）。 */
    private var youtubeAudioAlternatives: Map<String, String> = emptyMap()
    private var ticker: Job? = null
    private var translationJob: Job? = null
    private var summaryJob: Job? = null
    private var transcriptJob: Job? = null
    private var youtubeJob: Job? = null
    /** 每次打开单集换一个，异步结果回来先比对，防止把上一集的字幕/流写到这一集上。 */
    private var playSession: String = ""
    private var lastProgressSave = 0L
    private var lastAsrCueRefresh = 0L
    /** 上一次看到的「正在识别」的集，用来在服务停掉时收尾（DONE 帧可能被合掉）。 */
    private var lastAsrEpisodeId: String? = null
    /** 当前已翻到第几条（分段翻译的队尾），0 表示还没开翻 */
    private var segmentEnd = 0
    /** 睡眠定时：倒计时任务 + 到期时间戳（毫秒 epoch），null=没开。 */
    private var sleepJob: Job? = null
    /** 设置页手动下载 ASR 模型的 job（可取消，不阻塞识别）。 */
    private var asrModelJob: Job? = null
    private var sleepDeadlineMs: Long? = null
    /** 本集已标过已听（避免 500ms 轮询里反复写库）；换集时清掉。 */
    private var markedPlayedEpisodeId: String? = null
    /** 本集是什么时候点开的、点开后有没有真的播起来（判断「秒完」用）。 */
    private var episodeOpenedAt = 0L
    private var playedSinceOpen = false

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _ui.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) playedSinceOpen = true
            if (!isPlaying) saveProgressAsync()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncDuration()
            // 播完之后干什么（接下一集 / 睡眠停 / 标已听）已经交给 PlaybackService：
            // 界面被销毁时那些事也得继续做，所以这里不再自己接管。
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // 播放器报错以前是静默的（按钮点了没反应），这里至少给一句话。
            val local = _ui.value.currentShow?.source == FeedRepository.SOURCE_LOCAL
            _ui.update {
                it.copy(
                    error = if (local) {
                        "这个文件打不开了（授权可能已失效）。删掉这一集，从文件管理重新导入一次。"
                    } else {
                        "播放失败：${error.errorCodeName}"
                    }
                )
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncDuration()
            // 服务自己接了下一集：界面得跟上，否则播放页还停在上一起。
            val id = mediaItem?.mediaId ?: return
            if (id == _ui.value.currentEpisode?.id) return
            viewModelScope.launch {
                val episode = runCatching { repo.getEpisode(id) }.getOrNull() ?: return@launch
                adoptPlayingEpisode(episode)
            }
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            // 排查用：把可选的音频语言 + 当前选中项打到 logcat（MoCastYT）。
            val groups = tracks.groups.filter {
                it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO
            }
            val desc = groups.flatMap { g ->
                (0 until g.length).map { i ->
                    val lang = g.getTrackFormat(i).language ?: "?"
                    if (g.isTrackSelected(i)) "$lang*" else lang
                }
            }
            android.util.Log.i("MoCastYT", "audioTracks=$desc")
            // 给播放页的 en/中 切换用：可用语言（去重）+ 当前选中语言。
            val all = groups.flatMap { g ->
                (0 until g.length).mapNotNull { i -> g.getTrackFormat(i).language }
            }.distinct()
            val selected = groups.firstNotNullOfOrNull { g ->
                (0 until g.length).firstOrNull { g.isTrackSelected(it) }
                    ?.let { g.getTrackFormat(it).language }
            }
            _ui.update {
                // 音频模式只求一条流，这里拿到的语言列表往往是空的/单条；多轨才覆盖（解析器给的清单为准）
                val merged = if (all.size > 1) all else it.audioLanguages
                it.copy(audioLanguages = merged, currentAudioLanguage = selected ?: it.currentAudioLanguage)
            }
        }
    }

    init {
        val initialSettings = settingsStore.load()
        _ui.update {
            it.copy(
                shows = repo.shows(),
                speed = initialSettings.playbackSpeed,
                settings = initialSettings
            )
        }
        refreshQueue()
        refreshUnplayedCounts()
        viewModelScope.launch(Dispatchers.IO) { dropUnreadableLocal() }
        viewModelScope.launch { connectPlayer() }
        viewModelScope.launch {
            updateManager.state.collect { state ->
                _ui.update { s ->
                    // 查到新版且没被「跳过这个版本」按住：自动弹升级卡。
                    val prompt = if (state is UpdateState.Available &&
                        state.info.versionCode != settingsStore.skippedUpdateCode()
                    ) {
                        s.updatePrompt ?: state.info
                    } else {
                        s.updatePrompt
                    }
                    s.copy(update = state, updatePrompt = prompt)
                }
            }
        }
        // 每次打开 App 自检一次更新（失败静默，不打扰）。
        viewModelScope.launch {
            delay(1200)
            updateManager.check()
        }
        refreshDownloads()
        viewModelScope.launch {
            downloadManager?.progressFlow?.collect { map ->
                _ui.update { it.copy(downloadProgress = map) }
                // 有单集跑到终态（完成/失败/取消）时，从 Room 刷新一次记录表。
                if (map.values.any {
                        it.state == DownloadState.COMPLETED ||
                            it.state == DownloadState.FAILED ||
                            it.state == DownloadState.CANCELLED
                    }
                ) refreshDownloads()
            }
        }
        viewModelScope.launch {
            AsrService.state.collect { job ->
                val current = _ui.value.currentEpisode
                val sameEpisode = current != null && job != null && job.episodeId == current.id
                // 跑完了要先处理再清状态：DONE 也属于「没在跑」，但字幕得重拉一次。
                if (job != null && job.phase == AsrPhase.DONE) {
                    lastAsrEpisodeId = null
                    // 正常跑完就把「这一集转完了」记下来：集尾那几十秒静音不该算没转写，
                    // 否则横幅永远挂着「还有 00:32 没转写」，点接着生成只空跑最后一段。
                    settingsStore.markAsrFinished(job.episodeId, job.doneMs.coerceAtLeast(1L))
                    // 续跑时 cues 不是空的，以前会被 cues.isEmpty() 挡掉，跑完界面还是半截。
                    if (sameEpisode) loadTranscript(current!!)
                    _ui.update {
                        it.copy(
                            asrPhase = AsrPhase.IDLE, asrProgress = 0f, asrExtracting = false,
                            asrRunningEpisodeId = "", asrRunningTitle = "", asrRunningProgress = 0f
                        )
                    }
                    refreshAsrMarks()
                    return@collect
                }
                val done = job == null || job.phase == AsrPhase.IDLE
                // 没在跑就清干净；在跑就照实反映，不管界面现在看的是哪一集
                // （自动接下一集后，识别还挂在上一集上，界面不能因此装作什么都没发生）。
                if (done) {
                    val finishedEpisode = lastAsrEpisodeId
                    lastAsrEpisodeId = null
                    if (finishedEpisode != null && finishedEpisode == current?.id) {
                        // DONE 这一帧可能被 StateFlow 合掉（服务一停就只剩 IDLE），
                        // 所以回到「没在跑」时再按库里的实际情况补一次：跑满了就当跑完，
                        // 没跑满就留半截横幅。不靠服务那一帧也能对上。
                        settleAsrResult(finishedEpisode, current)
                    }
                    _ui.update {
                        it.copy(
                            asrPhase = AsrPhase.IDLE, asrProgress = 0f,
                            asrExtracting = false, asrRunningEpisodeId = "", asrRunningTitle = "",
                            asrRunningProgress = 0f
                        )
                    }
                    return@collect
                }
                val jobState = job!!
                lastAsrEpisodeId = jobState.episodeId
                val extracting = jobState.phase == AsrPhase.DOWNLOADING_MODEL && jobState.downloadProgress < 0f
                val progress = when (jobState.phase) {
                    AsrPhase.DOWNLOADING_MODEL -> if (extracting) 0f else jobState.downloadProgress
                    AsrPhase.RUNNING -> if (jobState.totalMs > 0) jobState.doneMs.toFloat() / jobState.totalMs else 0f
                    else -> _ui.value.asrProgress
                }
                val title = _ui.value.asrRunningTitle.takeIf { _ui.value.asrRunningEpisodeId == jobState.episodeId }
                    ?: episodeTitle(jobState.episodeId)
                _ui.update {
                    it.copy(
                        // 不是当前这一集的进度，就不要污染当前集的按钮/百分比。
                        asrPhase = if (sameEpisode) jobState.phase else AsrPhase.IDLE,
                        asrProgress = if (sameEpisode) progress else 0f,
                        asrExtracting = if (sameEpisode) extracting else false,
                        asrError = if (sameEpisode) jobState.error else null,
                        asrRunningEpisodeId = jobState.episodeId,
                        asrRunningTitle = title,
                        asrRunningProgress = progress
                    )
                }
                // 边跑边长：每 5 秒把已落盘的段拉回来，续跑时能看见字幕在往后走。
                if (jobState.phase == AsrPhase.RUNNING && sameEpisode) {
                    val now = System.currentTimeMillis()
                    if (now - lastAsrCueRefresh > 5_000) {
                        lastAsrCueRefresh = now
                        refreshAsrCues(current!!)
                    }
                }
            }
        }
        ticker = viewModelScope.launch {
            while (true) {
                delay(500)
                val c = controller ?: continue
                if (c.isPlaying) {
                    _ui.update { it.copy(positionMs = c.currentPosition, durationMs = c.duration.coerceAtLeast(0)) }
                    maybeExtendSegment()
                    maybeMarkPlayed()
                    val now = System.currentTimeMillis()
                    if (now - lastProgressSave > 10_000) {
                        lastProgressSave = now
                        saveProgressAsync()
                    }
                }
                // 睡眠定时倒计时显示（暂停时也继续走，关掉/到点才停）。
                updateSleepRemaining()
            }
        }
    }

    private suspend fun connectPlayer() {
        val app = getApplication<Application>()
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        runCatching { future.await() }.onSuccess {
            controller = it
            it.addListener(playerListener)
            // 倍速记忆（0.4.0 补项）：连接上就按保存的倍速设，不再每次回到 1 倍。
            val savedSpeed = _ui.value.settings.playbackSpeed
            runCatching { it.setPlaybackSpeed(savedSpeed) }
            _ui.update { s -> s.copy(isPlaying = it.isPlaying, speed = savedSpeed) }
        }
    }

    fun openAddDialog() = _ui.update { it.copy(addDialog = true, error = null) }

    fun dismissAddDialog() = _ui.update { it.copy(addDialog = false) }

    fun openSettings() {
        // 进设置页先把模型下载状态刷一遍（可能在别处下好/删过）。
        refreshAsrModels()
        // 生词本入口要显示词数，顺手把统计里的计数刷新一下（只读本机库）。
        refreshStats()
        _ui.update { it.copy(screen = Screen.Settings, error = null) }
    }

    fun openTranslation() = _ui.update { it.copy(screen = Screen.Translation, error = null) }

    fun openAbout() = _ui.update { it.copy(screen = Screen.About, error = null) }

    fun openRecommended() = _ui.update { it.copy(screen = Screen.Recommended, error = null) }

    /** 进统计页：立即切页面并把上一次数据标成 loading，IO 读库后覆盖。 */
    fun openStats() {
        _ui.update { it.copy(screen = Screen.Stats, error = null, stats = it.stats.copy(loading = true)) }
        refreshStats()
    }

    /** 进生词本：先切页面，列表用 loading 占位，读库回来再铺。 */
    fun openWordBook() {
        _ui.update {
            it.copy(
                screen = Screen.WordBook,
                error = null,
                wordBook = it.wordBook.copy(loading = true, reviewing = false, reviewQueue = emptyList())
            )
        }
        loadWordBook()
    }

    /** 重算统计：按天表 + 已听数 + 生词数，一次读库拼出来。 */
    fun refreshStats() {
        viewModelScope.launch {
            val computed = withContext(Dispatchers.IO) {
                runCatching {
                    val total = repo.listenTotalSeconds()
                    val rows = repo.listenDaily(7)
                    val byDate = rows.associate { it.date to it.seconds }
                    val today = java.time.LocalDate.now()
                    val daily = (6 downTo 0).map { back ->
                        val d = today.minusDays(back.toLong()).toString()
                        d to (byDate[d] ?: 0L)
                    }
                    // 连续天数：从今天往回数；今天还没听就从昨天开始数。
                    val allDates = repo.listenDaily(400).filter { it.seconds > 0 }.map { it.date }.toSet()
                    var streak = 0
                    var cursor = if (allDates.contains(today.toString())) today else today.minusDays(1)
                    while (allDates.contains(cursor.toString())) {
                        streak++
                        cursor = cursor.minusDays(1)
                    }
                    ListenStats(
                        totalSeconds = total,
                        daily = daily,
                        playedCount = repo.countPlayed(),
                        unplayedCount = repo.countUnplayed(),
                        wordCount = repo.wordCount(),
                        streakDays = streak,
                        loading = false
                    )
                }.getOrDefault(ListenStats(loading = false))
            }
            _ui.update { it.copy(stats = computed) }
        }
    }

    fun saveSettings(settings: Settings) {
        settingsStore.save(settings)
        // 代理改了立即重建 OkHttp 客户端，后续 RSS/翻译/下载都走新代理。
        Http.configure(ProxyConfig.fromSettings(settings))
        // 自动刷新开关改了立即重排/取消周期任务。
        RefreshScheduler.schedule(getApplication(), settings)
        // 只存配置，不动导航：翻译服务页里点一下服务商即时生效，不应该被踢回上一页。
        _ui.update { it.copy(settings = settings) }
    }

    fun setThemeMode(mode: ThemeMode) {
        val updated = _ui.value.settings.copy(themeMode = mode)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    fun checkUpdate() = updateManager.check()

    /** 升级卡：稍后。这次不弹了，下次开 App 再查。 */
    fun dismissUpdatePrompt() = _ui.update { it.copy(updatePrompt = null, updatePromptExpanded = false) }

    /** 升级卡：跳过这个版本。记下 versionCode，同版不再打扰。 */
    fun skipUpdateVersion() {
        _ui.value.updatePrompt?.let { settingsStore.skipUpdate(it.versionCode) }
        dismissUpdatePrompt()
    }

    fun toggleUpdatePromptExpanded() =
        _ui.update { it.copy(updatePromptExpanded = !it.updatePromptExpanded) }

    fun downloadUpdate() = updateManager.download()

    fun installUpdate() = updateManager.install()

    fun canInstallUpdate(): Boolean = updateManager.canInstall()

    fun setDisplayMode(mode: DisplayMode) {
        val updated = _ui.value.settings.copy(displayMode = mode)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    fun addSubscription(input: String) {
        if (input.isBlank()) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { repo.subscribe(input) }
                .onSuccess { show ->
                    _ui.update { it.copy(shows = repo.shows(), busy = false, addDialog = false) }
                    refreshUnplayedCounts()
                    openShow(show.id)
                }
                .onFailure { e -> _ui.update { it.copy(busy = false, error = friendly(e)) } }
        }
    }

    fun refresh(showId: String) {
        val show = _ui.value.shows.firstOrNull { it.id == showId } ?: return
        // 「本地文件」没有 feed，刷新只会拿空 feedUrl 去抓、白报一次错。
        if (show.source == FeedRepository.SOURCE_LOCAL) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { repo.refresh(show) }
                .onSuccess { updated ->
                    _ui.update {
                        it.copy(shows = repo.shows(), busy = false, episodes = repo.episodesOf(updated.id))
                    }
                    refreshUnplayedCounts()
                }
                .onFailure { e -> _ui.update { it.copy(busy = false, error = friendly(e)) } }
        }
    }

    fun requestDelete(showId: String) = _ui.update { it.copy(confirmDeleteShowId = showId) }

    fun cancelDelete() = _ui.update { it.copy(confirmDeleteShowId = null) }

    fun confirmDelete() {
        val showId = _ui.value.confirmDeleteShowId ?: return
        repo.removeShow(showId)
        _ui.update {
            it.copy(
                shows = repo.shows(),
                confirmDeleteShowId = null,
                screen = Screen.Home,
                episodes = emptyList(),
                currentShow = null
            )
        }
    }

    fun openShow(showId: String) {
        val show = _ui.value.shows.firstOrNull { it.id == showId } ?: return
        _ui.update {
            it.copy(
                screen = Screen.ShowDetail(showId),
                currentShow = show,
                episodes = repo.episodesOf(showId),
                error = null
            )
        }
        refreshAsrMarks()
    }

    /** 拉一遍「哪些集已有 AI 字幕」，节目页菜单用；库里一次查全，不做 N 次查询。 */
    private fun refreshAsrMarks() {
        viewModelScope.launch {
            val ids = withContext(Dispatchers.IO) {
                runCatching { repo.asrEpisodeIds() }.getOrDefault(emptySet())
            }
            _ui.update { it.copy(asrEpisodeIds = ids) }
        }
    }

    /**
     * 打开本机音频：系统「打开方式」、文件管理器、其他 App 分享进来的
     * content:// 或 file:// 音频都走这里。
     *
     * 先把它收进「本地文件」这个虚拟节目（和订阅同一套 Room 表），再照常进播放页，
     * 所以进度、已听、队列、本机 ASR 字幕全都能直接用。
     */
    fun openLocalAudio(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null) }
            val episodes = withContext(Dispatchers.IO) { buildLocalEpisodes(uris) }
            if (episodes.isEmpty()) {
                _ui.update { it.copy(busy = false, error = "读不出这个文件里的音频，换一个试试") }
                return@launch
            }
            runCatching { repo.importLocalAudio(episodes) }
                .onFailure {
                    _ui.update { s -> s.copy(busy = false, error = "导入本地音频失败：${it.message}") }
                    return@launch
                }
            _ui.update { s -> s.copy(shows = repo.shows(), busy = false) }
            openEpisode(episodes.first())
        }
    }

    /** 「本地文件」里删一集（0.4.9 补项）：只从列表里去掉，手机上的原文件不动。 */
    fun deleteLocalEpisode(episode: Episode) {
        viewModelScope.launch {
            val isCurrent = _ui.value.currentEpisode?.id == episode.id
            val left = runCatching { repo.removeLocalEpisode(episode.id) }.getOrNull()
            if (left == null) {
                _ui.update { it.copy(error = "删除失败，再试一次") }
                return@launch
            }
            deleteLocalCopy(episode.audioUrl)
            if (isCurrent) {
                controller?.stop()
            }
            val empty = left.isEmpty()
            _ui.update { s ->
                val backHome = empty && s.screen is Screen.ShowDetail &&
                    s.currentShow?.id == FeedRepository.LOCAL_SHOW_ID
                s.copy(
                    shows = repo.shows(),
                    episodes = if (s.currentShow?.id == FeedRepository.LOCAL_SHOW_ID) left else s.episodes,
                    currentShow = if (empty) null else s.currentShow,
                    currentEpisode = if (isCurrent) null else s.currentEpisode,
                    isPlaying = if (isCurrent) false else s.isPlaying,
                    positionMs = if (isCurrent) 0L else s.positionMs,
                    durationMs = if (isCurrent) 0L else s.durationMs,
                    screen = if (backHome) Screen.Home else s.screen
                )
            }
            refreshUnplayedCounts()
        }
    }

    /** 把一批 URI 读成 Episode：标题在文件名和内嵌标签里挑信息更全的那个。 */
    private fun buildLocalEpisodes(uris: List<Uri>): List<Episode> {
        val app = getApplication<Application>()
        val now = System.currentTimeMillis()
        return uris.mapNotNull { uri ->
            // 争取一个跨重启还有效的读权限；部分来源不支持持久化，失败就只这一次能读。
            runCatching {
                app.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val info = localFileInfo(app, uri)
            val baseName = info.name.substringBeforeLast('.', info.name).trim()
            var metaTitle = ""
            var durationSec = 0
            // 两条路读元数据：先按 uri（provider 直接给流），失败再用文件描述符。
            // 分享进来的 MediaStore uri 经常只有 fd 这条路能读出来。
            for (useFd in listOf(false, true)) {
                if (durationSec > 0 || metaTitle.isNotBlank()) break
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        if (useFd) {
                            app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                                retriever.setDataSource(pfd.fileDescriptor)
                            } ?: return@runCatching
                        } else {
                            retriever.setDataSource(app, uri)
                        }
                        metaTitle = retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                            ?.trim()
                            .takeIf { !it.isNullOrBlank() }
                            .orEmpty()
                        durationSec = (
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: 0L
                            ).div(1000L).toInt()
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }
            val id = RssParser.stableId(
                "local",
                if (info.name.isNotBlank()) "${info.name}|${info.size}" else uri.toString()
            )
            Episode(
                id = id,
                showId = FeedRepository.LOCAL_SHOW_ID,
                title = pickLocalTitle(baseName, metaTitle),
                description = "",
                // 分享/文件管理给的 content:// 授权大多是临时的，App 一重启播放器就打不开
                // （SecurityException: provider not exported）。所以导入时就把音频拷进
                // 应用私有目录，之后播的是自己这份，永不失效。
                audioUrl = copyLocalAudio(app, uri, id, baseName) ?: uri.toString(),
                pageUrl = "",
                artwork = "",
                durationSec = durationSec,
                publishedAt = now,
                transcriptUrl = "",
                transcriptType = ""
            )
        }
    }

    /** 把选中的音频复制到 filesDir/local/，返回 file:// 地址；复制失败返回 null（退回原 uri）。 */
    private fun copyLocalAudio(app: Application, uri: Uri, id: String, baseName: String): String? {
        if (uri.scheme == "file") {
            // 已经是本机路径，能用就直接用，不白占一份空间。
            val path = uri.path.orEmpty()
            if (path.isNotBlank() && java.io.File(path).canRead()) return uri.toString()
        }
        val ext = baseName.substringAfterLast('.', "").ifBlank {
            uri.lastPathSegment?.substringAfterLast('.', "")?.take(5).orEmpty()
        }.ifBlank { "audio" }
        val dir = java.io.File(app.filesDir, "local").apply { mkdirs() }
        val target = java.io.File(dir, "$id.$ext")
        if (target.exists() && target.length() > 0L) return "file://" + target.absolutePath
        return runCatching {
            app.contentResolver.openInputStream(uri)?.use { input ->
                java.io.FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
            } ?: return null
            if (target.length() > 0L) "file://" + target.absolutePath else null
        }.getOrNull()
    }

    /**
     * 启动时检查老版本遗留的 content:// 本地条目。
     *
     * 只读一次判断能不能打开，**不删**：外部存储没挂载、文件提供方一时不可用、授权刚过期，
     * 都可能让这一次读取失败，而删掉会连带清掉进度、队列、下载记录和本机字幕。
     * 真的播不了时播放器会提示，用户可以在本地列表里手动删这一集。
     */
    private suspend fun dropUnreadableLocal() {
        val app = getApplication<Application>()
        val episodes = runCatching { repo.episodesOf(FeedRepository.LOCAL_SHOW_ID) }.getOrDefault(emptyList())
        for (ep in episodes) {
            if (!ep.audioUrl.startsWith("content://")) continue
            val ok = runCatching {
                app.contentResolver.openInputStream(Uri.parse(ep.audioUrl))?.use { it.read() } != null
            }.getOrDefault(false)
            if (!ok) android.util.Log.w("MoCastLocal", "本地条目暂时打不开，保留不动：${ep.id} ${ep.title}")
        }
    }

    /** 删除本地音频自己那份副本（用户手机里的原文件不动）。 */
    private fun deleteLocalCopy(audioUrl: String) {
        if (!audioUrl.startsWith("file://")) return
        val path = audioUrl.removePrefix("file://")
        val localDir = java.io.File(getApplication<Application>().filesDir, "local").absolutePath
        if (path.startsWith(localDir)) runCatching { java.io.File(path).delete() }
    }

    /**
     * 「02 E13 先实事求是，再去谈投资.m4a」的文件名比内嵌标题「E13-南添」全得多，
     * 播客文件基本都是这种情况（标签被压成了节目名+集号），所以短的那个不采用。
     */
    private fun pickLocalTitle(baseName: String, metaTitle: String): String {
        val name = baseName.trim()
        val meta = metaTitle.trim()
        return when {
            name.isBlank() && meta.isBlank() -> "本地音频"
            name.isBlank() -> meta
            meta.isBlank() -> name
            meta.all { it.isDigit() } -> name
            meta.length < name.length -> name
            else -> meta
        }
    }

    /** 文件名 + 字节数：content:// 与 file:// 两种来源都尽量问到。 */
    private fun localFileInfo(app: Application, uri: Uri): LocalFileInfo {
        if (uri.scheme == "content") {
            runCatching {
                app.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                        val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                        if (name.isNotBlank()) return LocalFileInfo(name, size)
                    }
                }
            }
        }
        val path = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        val size = runCatching { java.io.File(uri.path.orEmpty()).length() }.getOrDefault(0L)
        return LocalFileInfo(path, size)
    }

    private data class LocalFileInfo(val name: String, val size: Long)

    fun openEpisode(episode: Episode) {
        // 换集前先把上一集听到哪存下来，否则一路「下一集」听过去，中间那些都没进度。
        saveProgressAsync()
        translationJob?.cancel()
        summaryJob?.cancel()
        // 字幕和 YouTube 解析也是异步的，必须一起取消：否则 A 集的结果晚回来会写到 B 集页面上。
        transcriptJob?.cancel()
        youtubeJob?.cancel()
        // 每次打开单集开一个新会话号，异步结果回来时先核对，不是当前会话就丢掉。
        playSession = episode.id + "#" + System.currentTimeMillis()
        segmentEnd = 0
        markedPlayedEpisodeId = null
        // 从队列里点的单集就是“正在播的”，播了就出队（队列弹窗点播、播完自动接队首都走这里）。
        if (_ui.value.queue.any { it.id == episode.id }) removeFromQueue(episode.id)
        val show = _ui.value.shows.firstOrNull { it.id == episode.showId }
        // 听完的集（已标已听，或进度停在结尾）再点开要从头播：否则 setMediaItem 一进去就贴着末尾，
        // 播放器立刻 STATE_ENDED，接着自动接下一集，看起来就是「重听同一集没反应、直接跳过」（issue #4）。
        // 判断不只看 RSS 的 durationSec（很多源没写=0，旧保护会失效）：
        // 用库里最新的「已标已听」兜底；RSS 没给时长而本地有文件时，再探一次实际播放时长兜底。
        val fresh = runCatching { repo.getEpisode(episode.id) }.getOrNull() ?: episode
        val rawSaved = runCatching { repo.progressOf(episode.id) }.getOrDefault(0L)
        val knownDurationMs = when {
            episode.durationSec > 0 -> episode.durationSec * 1000L
            // 只有真有进度要判断时才去探本地文件，避免每次点开都读一遍音频。
            rawSaved > 0L -> runCatching { asrAudioDurationMs(episode) }.getOrDefault(0L)
            else -> 0L
        }
        val resumeAtEnd = rawSaved > 0L && knownDurationMs > 0L &&
            rawSaved >= knownDurationMs * RESUME_END_PERCENT / 100L
        val startFromZero = fresh.played || resumeAtEnd
        if (startFromZero && rawSaved > 0L) {
            // 残留的末尾进度顺手清掉，免得下次又读到。
            viewModelScope.launch(Dispatchers.IO) { runCatching { roomStore.clearProgress(episode.id) } }
        }
        val saved = if (startFromZero) 0L else rawSaved
        episodeOpenedAt = System.currentTimeMillis()
        playedSinceOpen = false
        _ui.update {
            it.copy(
                screen = Screen.Player(episode.showId, episode.id),
                currentShow = show,
                currentEpisode = episode,
                cues = emptyList(),
                translated = emptyList(),
                transcriptStatus = TranscriptStatus.Idle,
                translationStatus = TranslationStatus.Idle,
                translationDone = 0,
                translationTotal = 0,
                positionMs = saved,
                durationMs = episode.durationSec * 1000L,
                resolvedVideoUrl = "",
                resolvedAudioUrl = "",
                videoMode = false,
                videoIsDash = false,
                videoIsHls = false,
                asrPhase = AsrPhase.IDLE,
                asrProgress = 0f,
                asrExtracting = false,
                asrError = null,
                transcriptSource = TranscriptSource.NONE,
                summaryStatus = SummaryStatus.Idle,
                summaryText = "",
                summaryNote = "",
                summaryError = null,
                error = null
            )
        }
        if (episode.audioUrl.isNotBlank()) {
            bindPlayer(episode, show, saved, playUrl = episode.audioUrl, mimeType = null, autoplay = true)
            loadTranscript(episode)
            return
        }
        // 音频直链为空：目前只有 YouTube 订阅的 RSS 不带 enclosure。
        // 不是 YouTube 的节目走到这里就是脏数据，直接报错，不静默。
        if (show != null && show.source != FeedResolver.SOURCE_YOUTUBE) {
            _ui.update { it.copy(error = "这一集没有直接音频") }
            return
        }
        _ui.update { it.copy(busy = true) }
        val session = playSession
        youtubeJob = viewModelScope.launch {
            runCatching { YouTubeStreamResolver.resolve(episode.pageUrl.ifBlank { episode.id }) }
                .onSuccess { streams ->
                    // 解析慢、用户已经切到别的集了：这份结果作废，不能绑到当前播放器上。
                    if (session != playSession) return@onSuccess
                    _ui.update {
                        it.copy(
                            busy = false,
                            resolvedVideoUrl = streams.videoUrl,
                            resolvedAudioUrl = streams.audioUrl,
                            videoMode = streams.isVideo,
                            videoIsDash = streams.videoIsDash,
                            videoIsHls = streams.videoIsHls,
                            audioLanguages = streams.audioAlternatives.keys.toList(),
                            currentAudioLanguage = streams.audioLanguage
                        )
                    }
                    val playUrl = if (streams.isVideo) streams.videoUrl else streams.audioUrl
                    youtubeAudioLanguage = streams.audioLanguage
                    youtubeAudioAlternatives = streams.audioAlternatives
                    applyPreferredAudioLanguage(streams.audioLanguage)
                    val mimeType = when {
                        streams.videoIsDash -> MimeTypes.APPLICATION_MPD
                        streams.videoIsHls -> MimeTypes.APPLICATION_M3U8
                        else -> null
                    }
                    bindPlayer(episode, show, saved, playUrl = playUrl, mimeType = mimeType, autoplay = true)
                    // HLS/DASH 的音轨是 prepare 之后才出现的，绑完再补一次偏好，否则会落到配音轨（中文）。
                    viewModelScope.launch {
                        kotlinx.coroutines.delay(1_200)
                        if (session == playSession) applyPreferredAudioLanguage(streams.audioLanguage)
                    }
                    loadTranscript(episode)
                }
                .onFailure { e ->
                    if (session != playSession) return@onFailure
                    _ui.update { it.copy(busy = false, error = friendly(e)) }
                }
        }
    }

    /**
     * 播放服务自己接了下一集，界面跟上：换状态、重拉字幕，但**不重绑播放器**（它已经在播了）。
     * 用户正在别的页面翻东西时不强行跳回播放页，只把"正在播哪一集"更新掉。
     */
    private fun adoptPlayingEpisode(episode: Episode) {
        translationJob?.cancel()
        summaryJob?.cancel()
        transcriptJob?.cancel()
        youtubeJob?.cancel()
        playSession = episode.id + "#" + System.currentTimeMillis()
        segmentEnd = 0
        markedPlayedEpisodeId = null
        episodeOpenedAt = System.currentTimeMillis()
        playedSinceOpen = true
        val show = _ui.value.shows.firstOrNull { it.id == episode.showId }
        val onPlayer = _ui.value.screen is Screen.Player
        _ui.update {
            it.copy(
                screen = if (onPlayer) Screen.Player(episode.showId, episode.id) else it.screen,
                currentShow = show,
                currentEpisode = episode,
                cues = emptyList(),
                translated = emptyList(),
                transcriptStatus = TranscriptStatus.Idle,
                translationStatus = TranslationStatus.Idle,
                translationDone = 0,
                translationTotal = 0,
                positionMs = 0L,
                durationMs = episode.durationSec * 1000L,
                asrPhase = AsrPhase.IDLE,
                asrProgress = 0f,
                asrExtracting = false,
                asrError = null,
                transcriptSource = TranscriptSource.NONE,
                summaryStatus = SummaryStatus.Idle,
                summaryText = "",
                summaryNote = "",
                summaryError = null,
                resolvedVideoUrl = "",
                resolvedAudioUrl = ""
            )
        }
        loadTranscript(episode)
        refreshUnplayedCounts()
    }

    // ------------------------------------------------------------------
    // 生词本（0.5 第一批：只做采集，不放页面）
    // ------------------------------------------------------------------
    /** 播放页点词片：已收则取消（只删本集释义），未收则收进来。 */
    fun toggleCollectedWord(word: String, pos: String, ipa: String, gloss: String, cueIndex: Int) {
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        val key = word.trim().lowercase()
        if (key.isBlank()) return
        val cue = state.cues.getOrNull(cueIndex)
        val level = state.settings.keywordLevel.name
        viewModelScope.launch(Dispatchers.IO) {
            if (state.collectedWords.contains(key)) {
                roomStore.uncollectWordInEpisode(key, episode.id)
                val set = roomStore.collectedWordsInEpisode(episode.id)
                _ui.update { it.copy(collectedWords = set, wordCollectHint = "已移出：$word") }
            } else {
                val added = roomStore.collectWord(
                    word = key,
                    pos = pos,
                    ipa = ipa,
                    gloss = gloss,
                    level = level,
                    example = cue?.text.orEmpty(),
                    showId = episode.showId,
                    episodeId = episode.id,
                    startMs = cue?.startMs ?: 0L
                )
                val set = roomStore.collectedWordsInEpisode(episode.id)
                _ui.update {
                    it.copy(
                        collectedWords = set,
                        wordCollectHint = if (added) "已收：$word" else "已有：$word"
                    )
                }
            }
        }
    }

    /** 一键收藏本集全部生词（走同一套去重逻辑，不自动触发）。 */
    fun collectAllWordsInEpisode() {
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        if (state.translated.isEmpty()) return
        val lines = state.translated
        val cues = state.cues
        val level = state.settings.keywordLevel.name
        viewModelScope.launch(Dispatchers.IO) {
            var added = 0
            var existing = 0
            var parsed = 0
            lines.forEachIndexed { index, line ->
                val cue = cues.getOrNull(index)
                KeywordParser.parseLine(line).forEach { w ->
                    parsed++
                    val ok = roomStore.collectWord(
                        word = w.word,
                        pos = w.pos,
                        ipa = w.ipa,
                        gloss = w.gloss,
                        level = level,
                        example = cue?.text.orEmpty(),
                        showId = episode.showId,
                        episodeId = episode.id,
                        startMs = cue?.startMs ?: 0L
                    )
                    if (ok) added++ else existing++
                }
            }
            val set = roomStore.collectedWordsInEpisode(episode.id)
            _ui.update {
                it.copy(
                    collectedWords = set,
                    wordCollectHint = when {
                        parsed == 0 -> "本集没有可收的生词"
                        else -> "新增 $added 个，已有 $existing 个"
                    }
                )
            }
        }
    }

    /** 关掉那条结果提示。 */
    fun clearWordCollectHint() {
        _ui.update { it.copy(wordCollectHint = null) }
    }

    /** 通用一句提示：走底部那条浮层，和错误提示同一套，4 秒后自己消。 */
    fun showHint(text: String) {
        _ui.update { it.copy(error = text) }
    }

    // ------------------------------------------------------------------
    // 生词本页（0.5 第二批：列表 / 搜索筛选 / 复习 / 导出 Anki）
    // ------------------------------------------------------------------

    /** 读库拼列表：words 一次、word_senses 一次，内存里按词分组。 */
    fun loadWordBook() {
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) {
                runCatching {
                    val sensesByWord = roomStore.allSenses().groupBy { it.word }
                    roomStore.listWords()
                        .map { w ->
                            WordEntry(
                                word = w.word,
                                level = w.level,
                                addedAt = w.addedAt,
                                reviewCount = w.reviewCount,
                                mastered = w.mastered,
                                senses = sensesByWord[w.word].orEmpty()
                            )
                        }
                        // 只有词条没有释义的（历史脏数据）不显示
                        .filter { it.senses.isNotEmpty() }
                }.getOrDefault(emptyList())
            }
            _ui.update {
                it.copy(
                    wordBook = it.wordBook.copy(
                        loading = false,
                        entries = entries,
                        // 复习中如果词被删了，队列跟着收一下，别在卡上显示幽灵词
                        reviewQueue = it.wordBook.reviewQueue.filter { q -> entries.any { e -> e.word == q.word } }
                    )
                )
            }
        }
    }

    fun setWordBookQuery(query: String) {
        _ui.update { it.copy(wordBook = it.wordBook.copy(query = query)) }
    }

    fun setWordBookFilter(filter: WordFilter) {
        _ui.update { it.copy(wordBook = it.wordBook.copy(filter = filter)) }
    }

    /** 列表里点一下勾：掌握 ⇄ 未掌握（只改状态，不算一次复习）。 */
    fun toggleWordMasteredFromBook(word: String) {
        val entry = _ui.value.wordBook.entries.firstOrNull { it.word == word } ?: return
        val target = !entry.mastered
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { roomStore.setWordMastered(word, target) }
            _ui.update { st ->
                st.copy(
                    wordBook = st.wordBook.copy(
                        entries = st.wordBook.entries.map {
                            if (it.word == word) it.copy(mastered = target) else it
                        }
                    )
                )
            }
        }
    }

    /** 从生词本彻底删一个词（连同它的全部释义）。 */
    fun deleteWordFromBook(word: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { roomStore.deleteWord(word) }
            _ui.update { st ->
                st.copy(
                    error = "已删除 $word",
                    wordBook = st.wordBook.copy(
                        entries = st.wordBook.entries.filterNot { it.word == word },
                        reviewQueue = st.wordBook.reviewQueue.filterNot { it.word == word }
                    )
                )
            }
        }
    }

    /** 开始复习：只抽「未掌握」的词，洗一遍顺序；没有就提示。 */
    fun startWordReview() {
        val pool = _ui.value.wordBook.entries.filter { !it.mastered }
        if (pool.isEmpty()) {
            _ui.update { it.copy(error = "没有待复习的词，先去播放页收几个") }
            return
        }
        _ui.update {
            it.copy(
                wordBook = it.wordBook.copy(
                    reviewing = true,
                    reviewQueue = pool.shuffled(),
                    reviewIndex = 0,
                    reviewKnown = 0,
                    revealed = false,
                    reviewDone = false
                )
            )
        }
    }

    /** 复习卡点「显示释义」。 */
    fun revealWordReview() {
        _ui.update { it.copy(wordBook = it.wordBook.copy(revealed = true)) }
    }

    /**
     * 复习作答：认识 → 标掌握；不认识 → 回到未掌握。
     * 两个都算复习了一次（reviewCount +1），下次抽卡仍从未掌握里取。
     */
    fun answerWordReview(known: Boolean) {
        val book = _ui.value.wordBook
        val entry = book.reviewQueue.getOrNull(book.reviewIndex) ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                roomStore.setWordMastered(entry.word, known)
                roomStore.bumpWordReview(entry.word)
            }
            _ui.update { st ->
                val b = st.wordBook
                val next = b.reviewIndex + 1
                val done = next >= b.reviewQueue.size
                st.copy(
                    wordBook = b.copy(
                        reviewIndex = next,
                        reviewKnown = b.reviewKnown + if (known) 1 else 0,
                        revealed = false,
                        reviewDone = done,
                        entries = b.entries.map { e ->
                            if (e.word == entry.word) {
                                e.copy(mastered = known, reviewCount = e.reviewCount + 1)
                            } else e
                        }
                    )
                )
            }
        }
    }

    /** 退出复习，回列表（保留词条状态，不重新读库）。 */
    fun exitWordReview() {
        _ui.update {
            it.copy(
                wordBook = it.wordBook.copy(
                    reviewing = false,
                    reviewQueue = emptyList(),
                    reviewIndex = 0,
                    reviewKnown = 0,
                    revealed = false,
                    reviewDone = false
                )
            )
        }
    }

    /**
     * 导出 Anki：Tab 分隔、UTF-8，字段是「词 / 词性+释义 / 音标 / 例句 / 标签」。
     * 头部两行是 Anki 新导入器的识别标记（分隔符与标签列），老版本 Anki 也只会当成多余行忽略。
     */
    fun prepareWordBookExport() {
        val entries = _ui.value.wordBook.entries
        if (entries.isEmpty()) {
            _ui.update { it.copy(error = "生词本是空的，没有可导出的内容") }
            return
        }
        val date = java.time.LocalDate.now().toString().replace("-", "")
        val text = buildString {
            append("#separator:tab\n")
            append("#tags column:5\n")
            entries.forEach { e ->
                if (e.senses.isEmpty()) {
                    append(tsv(e.word)).append('\t')
                        .append(tsv("")).append('\t')
                        .append(tsv("")).append('\t')
                        .append(tsv("")).append('\t')
                        .append("MoCast\n")
                } else {
                    e.senses.forEach { s ->
                        append(tsv(e.word)).append('\t')
                            .append(tsv(listOf(s.pos, s.gloss).filter { it.isNotBlank() }.joinToString(" "))).append('\t')
                            .append(tsv(s.ipa)).append('\t')
                            .append(tsv(s.example)).append('\t')
                            .append("MoCast")
                            .append(if (e.level.isBlank()) "" else " " + e.level.lowercase())
                            .append('\n')
                    }
                }
            }
        }
        _ui.update {
            it.copy(wordBookExport = WordBookExport(fileName = "mocast-words-$date.txt", text = text))
        }
    }

    fun consumeWordBookExport() {
        _ui.update { it.copy(wordBookExport = null) }
    }

    /**
     * 迷你播放条点开：只切回播放页，不重新绑定、不从头播、不清字幕。
     * （openEpisode 是“换一集”，这里是“回到正在播的那一集”。）
     */
    fun openPlayer() {
        val episode = _ui.value.currentEpisode ?: return
        _ui.update { it.copy(screen = Screen.Player(episode.showId, episode.id)) }
    }

    /** 播放页音频/视频模式切换（仅 YouTube 单集有视频流时可用）。 */
    fun toggleVideoMode() {
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        val toVideo = !state.videoMode
        val playUrl = if (toVideo) state.resolvedVideoUrl
        else state.resolvedAudioUrl.ifBlank { episode.audioUrl }
        if (playUrl.isBlank()) {
            _ui.update { it.copy(error = "没有可用的${if (toVideo) "视频" else "音频"}流") }
            return
        }
        val mimeType = if (toVideo) when {
            state.videoIsDash -> MimeTypes.APPLICATION_MPD
            state.videoIsHls -> MimeTypes.APPLICATION_M3U8
            else -> null
        } else null
        _ui.update { it.copy(videoMode = toVideo) }
        applyPreferredAudioLanguage(youtubeAudioLanguage)
        // 从当前位置续播，不从头开始。
        bindPlayer(episode, state.currentShow, state.positionMs, playUrl = playUrl, mimeType = mimeType, autoplay = true)
    }

    /** 播放页 en/中 切换：把音轨切到指定语言（YouTube 原声 / 机器配音）。 */
    fun setYoutubeAudioLanguage(language: String) {
        if (language.isBlank()) return
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        youtubeAudioLanguage = language
        // 音频模式没有多轨清单：找到该语言的地址，从当前位置换流续播。
        val altUrl = youtubeAudioAlternatives.entries
            .firstOrNull { it.key.startsWith(language.lowercase()) }?.value
        if (!state.videoMode && !altUrl.isNullOrBlank()) {
            bindPlayer(episode, state.currentShow, state.positionMs, playUrl = altUrl, mimeType = null, autoplay = true)
        } else {
            applyPreferredAudioLanguage(language)
        }
        _ui.update { it.copy(currentAudioLanguage = language) }
    }

    /**
     * 把音轨锁到原声语言：YouTube 现在给很多视频挂了机器配音轨（中文等），
     * DASH/HLS 清单默认可能直接选中配音轨。语言为空时不动用户的默认设置。
     */
    private fun applyPreferredAudioLanguage(language: String) {
        val p = player ?: return
        if (language.isBlank()) return
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguage(language)
                .build()
        }
    }

    private fun bindPlayer(
        episode: Episode,
        show: Show?,
        startMs: Long,
        playUrl: String,
        mimeType: String?,
        autoplay: Boolean
    ) {
        val c = controller ?: return
        val art = episode.artwork.ifBlank { show?.artwork.orEmpty() }
        val metadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(show?.title.orEmpty())
            .apply { if (art.startsWith("http")) setArtworkUri(Uri.parse(art)) }
            .build()
        // 音频模式优先播本地已下载文件（视频模式走解析出的在线流，不走本地）。
        val local = if (mimeType == null) downloadManager?.downloadedFile(episode.id, episode.audioUrl) else null
        val uri = local?.let { Uri.fromFile(it) } ?: Uri.parse(playUrl)
        val item = MediaItem.Builder()
            .setMediaId(episode.id)
            .setUri(uri)
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .setMediaMetadata(metadata)
            .build()
        c.setMediaItem(item, startMs.coerceAtLeast(0L))
        c.prepare()
        if (autoplay) c.play()
    }

    private fun loadTranscript(episode: Episode) {
        _ui.update { it.copy(transcriptStatus = TranscriptStatus.Loading) }
        // 生词本状态先按本集加载，词片才能正确显示"已收"。
        viewModelScope.launch(Dispatchers.IO) {
            val collected = roomStore.collectedWordsInEpisode(episode.id)
            _ui.update { it.copy(collectedWords = collected, wordCollectHint = null) }
        }
        transcriptJob?.cancel()
        val session = playSession
        transcriptJob = viewModelScope.launch {
            runCatching { repo.transcriptOf(episode) }
                .onSuccess { result ->
                    // 用户已经切走了：这份字幕属于上一集，丢掉。
                    if (session != playSession) return@onSuccess
                    val settings = _ui.value.settings
                    // AI 字幕是一段一条（10~30 秒一坨），读的时候先把被识别窗口切断的半句拼回来，
                    // 再按句子切，向官方字幕看齐；已经一句一条的原样保留（幂等）。
                    val groups = if (result.source == TranscriptSource.ASR) {
                        SubtitleSplitter.resegment(result.cues)
                    } else {
                        result.cues.mapIndexed { index, cue ->
                            SubtitleSplitter.Resegmented(index, 1, listOf(cue))
                        }
                    }
                    val cues = groups.flatMap { it.parts }
                    // AI 字幕可能是上次中断留下的半截：算一下识别到哪，播放页据此提示“没识别完”。
                    val analyzed = if (result.source == TranscriptSource.ASR) {
                        cues.maxOfOrNull { it.endMs } ?: 0L
                    } else 0L
                    val total = if (result.source == TranscriptSource.ASR) {
                        withContext(Dispatchers.IO) { asrAudioDurationMs(episode) }
                    } else 0L
                    val complete = result.source != TranscriptSource.ASR ||
                        total <= 0L ||
                        // 正常跑完由服务记过一笔：集尾那几十秒静音不该算“没转写完”。
                        settingsStore.asrFinishedAt(episode.id) > 0L ||
                        analyzed >= total - 30_000L
                    // 译文缓存：按条数 / 原文两层对齐（见 TranslationAlign），
                    // 切句规则变过也能尽量复用；v1 旧缓存对不上就不再硬摊，提示重翻。
                    val cachedLines = translationCache.loadLines(episode.id, settings.translationVariant)
                    val translated = TranslationAlign.align(cachedLines, cues)
                    val staleCache = cachedLines?.isNotEmpty() == true && translated.isEmpty() && cues.isNotEmpty()
                    val translationOk = translated.size == cues.size && translated.any { it.isNotBlank() }
                    _ui.update {
                        it.copy(
                            cues = cues,
                            transcriptSource = result.source,
                            asrAnalyzedMs = analyzed,
                            asrTotalMs = total,
                            asrComplete = complete,
                            transcriptStatus = when {
                                cues.isNotEmpty() -> TranscriptStatus.Ready
                                // 官方字幕这次没拉下来 ≠ 这一集没字幕：提示重试，别让用户白跑一次 AI 识别。
                                result.failed -> TranscriptStatus.Error
                                else -> TranscriptStatus.Empty
                            },
                            translated = if (translationOk) translated else emptyList(),
                            translationStatus = if (translationOk) TranslationStatus.Ready else TranslationStatus.Idle,
                            translationDone = if (translationOk) translated.count { line -> line.isNotBlank() } else 0,
                            translationTotal = cues.size,
                            translationEstimate = if (cues.isEmpty()) null
                            else TranslationPricing.estimate(settings, cues),
                            error = if (staleCache) "这集的译文是旧切分版本、对不上现在的字幕，点「翻译」按新字幕重翻一遍（已翻过的会按原文复用）" else it.error
                        )
                    }
                }
                .onFailure { e ->
                    if (session != playSession) return@onFailure
                    _ui.update { it.copy(transcriptStatus = TranscriptStatus.Error, error = friendly(e)) }
                }
        }
    }

    /** AI 字幕覆盖率用：优先读本地音频的真实时长，读不到退回 RSS 里写的时长。 */
    private fun asrAudioDurationMs(episode: Episode): Long {
        return runCatching {
            val file = AsrService.resolveAudioFile(getApplication(), episode.id)
                ?: return episode.durationSec * 1000L
            val probed = AudioDecoder().probeDurationMs(file)
            if (probed > 0) probed else episode.durationSec * 1000L
        }.getOrDefault(episode.durationSec * 1000L)
    }

    fun translateCurrent() {
        val episode = _ui.value.currentEpisode ?: return
        val cues = _ui.value.cues
        if (cues.isEmpty()) {
            _ui.update { it.copy(error = "这一集没有字幕，先翻译不了") }
            return
        }
        val settings = _ui.value.settings
        if (!settings.ready) {
            _ui.update { it.copy(translationStatus = TranslationStatus.NoKey, error = "先在设置里填翻译服务的 Base URL 和模型（Key 可以留空）") }
            return
        }
        // 正在翻译时再点一次 = 停（分段翻译随时可停）
        if (translationJob?.isActive == true) {
            translationJob?.cancel()
            _ui.update { it.copy(translationStatus = TranslationStatus.Ready) }
            return
        }
        val start = currentCueIndex(cues, _ui.value.positionMs).let { it - WINDOW_LEAD }.coerceAtLeast(0)
        translateSegment(episode, cues, settings, start)
    }

    // ------------------------------------------------------------------
    // 本集总结（0.4.7）：字幕 -> 要点 -> 总结；用户的要求只作用在最后一步
    // ------------------------------------------------------------------

    /** 打开总结面板时调一次：这一集上次的总结直接显示，要求也带回输入框。 */
    fun loadLastSummary() {
        val episode = _ui.value.currentEpisode ?: return
        viewModelScope.launch {
            val last = withContext(Dispatchers.IO) { summaryCache.loadLast(episode.id) } ?: return@launch
            if (_ui.value.summaryStatus != SummaryStatus.Running) {
                _ui.update {
                    it.copy(
                        summaryStatus = SummaryStatus.Ready,
                        summaryText = last.second,
                        summaryPrompt = last.first,
                        summaryNote = "",
                        summaryError = null
                    )
                }
            }
        }
    }

    /** 生成总结；prompt 是用户自己写的个性化要求，留空就是常规总结。 */
    fun summarize(prompt: String) {
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        val cues = state.cues
        if (cues.isEmpty()) {
            _ui.update {
                it.copy(
                    summaryStatus = SummaryStatus.Error,
                    summaryError = "这一集还没有字幕，等字幕出来再总结（没有官方字幕可以先生成 AI 字幕）"
                )
            }
            return
        }
        val settings = state.settings
        if (!settings.ready) {
            _ui.update {
                it.copy(
                    summaryStatus = SummaryStatus.Error,
                    summaryError = "先在设置里填翻译服务的 Base URL 和模型（Key 可以留空）"
                )
            }
            return
        }
        val showTitle = state.currentShow?.title.orEmpty().ifBlank { "播客" }
        val trimmedPrompt = prompt.trim()
        summaryJob?.cancel()
        _ui.update {
            it.copy(
                summaryStatus = SummaryStatus.Running,
                summaryText = "",
                summaryPrompt = trimmedPrompt,
                summaryNote = "准备中…",
                summaryError = null
            )
        }
        summaryJob = viewModelScope.launch {
            try {
                val cached = withContext(Dispatchers.IO) {
                    summaryCache.load(episode.id, trimmedPrompt)
                }
                if (cached != null) {
                    _ui.update {
                        it.copy(summaryStatus = SummaryStatus.Ready, summaryText = cached, summaryNote = "")
                    }
                    return@launch
                }
                // 字幕按行切段，短集一把合成，长集先分段提要点再合成，避免被模型截断。
                val full = cues.joinToString("\n") { it.text.trim() }.trim()
                val chunks = chunkTranscript(full, SUMMARY_CHUNK_CHARS)
                val material = if (chunks.size <= 1) {
                    full
                } else {
                    _ui.update { it.copy(summaryNote = "并行整理 ${chunks.size} 段要点…") }
                    // 几段同时发（最多 3 路），比一段一段排队快一倍多。
                    val notes = coroutineScope {
                        val gate = Semaphore(3)
                        chunks.mapIndexed { index, chunk ->
                            async {
                                gate.withPermit {
                                    summaryClient.notes(settings, chunk, index + 1, chunks.size)
                                }
                            }
                        }.awaitAll()
                    }
                    notes.joinToString("\n\n")
                }
                _ui.update { it.copy(summaryNote = "合成整集总结…") }
                val text = summaryClient.final(
                    settings = settings,
                    showTitle = showTitle,
                    episodeTitle = episode.title,
                    material = material,
                    userPrompt = trimmedPrompt
                )
                withContext(Dispatchers.IO) { summaryCache.save(episode.id, trimmedPrompt, text) }
                _ui.update {
                    it.copy(summaryStatus = SummaryStatus.Ready, summaryText = text, summaryNote = "")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        summaryStatus = SummaryStatus.Error,
                        summaryNote = "",
                        summaryError = friendly(e)
                    )
                }
            }
        }
    }

    /** 按行把字幕切成不超过 size 字的段，尽量不把一句话拆两半。 */
    private fun chunkTranscript(text: String, size: Int): List<String> {
        if (text.length <= size) return listOf(text)
        val chunks = ArrayList<String>()
        val sb = StringBuilder()
        text.lineSequence().forEach { line ->
            if (sb.isNotEmpty() && sb.length + line.length + 1 > size) {
                chunks.add(sb.toString())
                sb.clear()
            }
            sb.append(line).append('\n')
        }
        if (sb.isNotBlank()) chunks.add(sb.toString())
        return chunks
    }

    /**
     * 只翻「从 start 开始的一段」（SEGMENT_SIZE 条），单条请求串行发送，
     * 一批回来就立刻渲染 + 落盘，播放推进到段尾再自动补下一段。
     */
    private fun translateSegment(episode: Episode, cues: List<Cue>, settings: Settings, from: Int) {
        val end = (from + SEGMENT_SIZE).coerceAtMost(cues.size)
        if (from >= end) return
        translationJob?.cancel()
        translationJob = viewModelScope.launch {
            _ui.update {
                it.copy(
                    translationStatus = TranslationStatus.Loading,
                    translationDone = 0,
                    translationTotal = end - from,
                    error = null
                )
            }
            val result: MutableList<String> = MutableList(cues.size) { "" }
            TranslationAlign.align(translationCache.loadLines(episode.id, settings.translationVariant), cues)
                .takeIf { it.size == cues.size }
                ?.forEachIndexed { i, line -> result[i] = line }

            val pending = (from until end).filter { result[it].isBlank() }
            // 生词标注返回短，一批可以多带几句，请求数再少三成
            val batch = if (settings.translationMode == TranslationMode.KEYWORD) KEYWORD_BATCH else BATCH
            var firstError: String? = null

            for (chunk in pending.chunked(batch)) {
                try {
                    val translated = translator.translate(
                        settings,
                        chunk.map { cues[it].text },
                        chunk.first() + 1
                    )
                    // 模型偶尔把相邻两条短句合并成一条、末尾留空，整批会前移一位（中文串到别的句子上）。
                    // 译文模式下条数不对或有空位，就把这 12 条单独逐条重发一遍校准；生词模式带序号，不会错位。
                    val calibrated = if (
                        settings.translationMode != TranslationMode.KEYWORD &&
                        (translated.size != chunk.size || translated.any { it.isBlank() })
                    ) {
                        chunk.map { index ->
                            runCatching {
                                translator.translate(settings, listOf(cues[index].text), index + 1)
                                    .firstOrNull().orEmpty()
                            }.getOrDefault("")
                        }
                    } else {
                        translated
                    }
                    chunk.forEachIndexed { offset, index ->
                        val raw = calibrated.getOrElse(offset) { "" }
                        result[index] = if (settings.translationMode == TranslationMode.KEYWORD) {
                            keepWordsInCue(cues[index].text, raw)
                        } else raw
                    }
                    var segmentDone = 0
                    for (i in from until end) if (result[i].isNotBlank()) segmentDone++
                    _ui.update { it.copy(translated = result.toList(), translationDone = segmentDone) }
                    translationCache.save(
                        episode.id,
                        settings.translationVariant,
                        cues.map { it.text },
                        result.toList()
                    )
                    delay(REQUEST_GAP_MS)
                } catch (e: CancellationException) {
                    translationCache.save(
                        episode.id,
                        settings.translationVariant,
                        cues.map { it.text },
                        result.toList()
                    )
                    throw e
                } catch (e: Exception) {
                    firstError = firstError ?: friendly(e)
                }
            }

            var segmentDone = 0
            for (i in from until end) if (result[i].isNotBlank()) segmentDone++
            if (segmentDone == 0) {
                _ui.update {
                    it.copy(
                        translationStatus = TranslationStatus.Error,
                        error = firstError ?: "翻译失败，检查服务商配置"
                    )
                }
            } else {
                _ui.update {
                    it.copy(
                        translationStatus = TranslationStatus.Ready,
                        translationDone = segmentDone,
                        translated = result.toList(),
                        error = firstError?.let { e -> "这一段没翻完：$e" }
                    )
                }
            }
            segmentEnd = end
        }
    }

    /** 播放推进到段尾前 REMAIN_AHEAD 条时，自动往后续一段（可在设置里关掉） */
    private fun maybeExtendSegment() {
        val state = _ui.value
        if (!state.settings.autoExtend) return
        if (translationJob?.isActive == true) return
        val episode = state.currentEpisode ?: return
        if (state.translationStatus != TranslationStatus.Ready) return
        val cues = state.cues
        if (cues.isEmpty()) return
        val end = segmentEnd
        if (end <= 0 || end >= cues.size) return
        val index = currentCueIndex(cues, state.positionMs)
        when {
            index >= end ->
                // 跳得比已翻的更靠后，直接从当前位置重新开一段
                translateSegment(episode, cues, state.settings, (index - WINDOW_LEAD).coerceAtLeast(0))
            index >= end - REMAIN_AHEAD ->
                // 快到段尾，续下一段
                translateSegment(episode, cues, state.settings, end)
        }
    }

    private fun currentCueIndex(cues: List<Cue>, positionMs: Long): Int =
        cues.indexOfLast { it.startMs <= positionMs }.coerceAtLeast(0)

    /**
     * 只保留本句字幕里真的出现过的词。
     * 模型经常把相邻句、同根词也标进来（本句没有 happens 也标 happens），
     * 这里按词首比对一下，对不上就丢掉，避免落在一句不相关的字幕上。
     */
    private fun keepWordsInCue(cueText: String, entry: String): String {
        if (entry.isBlank()) return ""
        val cue = cueText.lowercase().replace(Regex("[^a-z' ]"), " ")
        val kept = entry.split('；', ';').map { it.trim() }.filter { item ->
            if (item.isEmpty()) return@filter false
            val head = item.substringBefore(' ').trim().lowercase()
            if (head.isEmpty()) return@filter false
            // 模型有时会把「专有名词，不标注」这类说明写进释义，直接丢掉
            if (item.contains("不标注") || item.contains("专有名词")) return@filter false
            cue.contains(head) || cue.contains(head.trimEnd('s', 'd', 'e', 'r', 'y', 'n', 'g'))
        }
        return kept.joinToString("；")
    }

    fun setTranslationMode(mode: TranslationMode) {
        val current = _ui.value.settings
        // 生词永远贴着原句看：从「译文 → 仅译文」切过来时，把仅译文纠正成双语。
        val display = if (mode == TranslationMode.KEYWORD &&
            current.displayMode == DisplayMode.TRANSLATED
        ) DisplayMode.BILINGUAL else current.displayMode
        applyTranslationSettings(current.copy(translationMode = mode, displayMode = display))
    }

    /** 播放页切「译文 / 生词」：切完这一集在新口径下还没译文，就从当前句续上，省掉再点一次「翻译」。 */
    fun setPlayerTranslationMode(mode: TranslationMode) {
        if (_ui.value.settings.translationMode == mode) return
        setTranslationMode(mode)
        val state = _ui.value
        if (state.cues.isEmpty() || !state.settings.ready) return
        if (state.translationStatus == TranslationStatus.Loading) return
        if (state.translated.any { it.isNotBlank() }) return
        translateCurrent()
    }

    fun setKeywordLevel(level: KeywordLevel) {
        val updated = _ui.value.settings.copy(keywordLevel = level)
        applyTranslationSettings(updated)
    }

    fun setAutoExtend(enabled: Boolean) {
        val updated = _ui.value.settings.copy(autoExtend = enabled)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    /** 换模式/难度后译文互不通用，重新载入对应缓存 */
    private fun applyTranslationSettings(settings: Settings) {
        settingsStore.save(settings)
        translationJob?.cancel()
        segmentEnd = 0
        val episode = _ui.value.currentEpisode
        val cues = _ui.value.cues
        val cached = if (episode != null) {
            TranslationAlign.align(translationCache.loadLines(episode.id, settings.translationVariant), cues)
                .takeIf { it.size == cues.size && it.any { line -> line.isNotBlank() } }
        } else null
        _ui.update {
            it.copy(
                settings = settings,
                translated = cached.orEmpty(),
                translationStatus = if (cached != null) TranslationStatus.Ready else TranslationStatus.Idle,
                translationDone = cached?.count { line -> line.isNotBlank() } ?: 0,
                translationTotal = cues.size,
                translationEstimate = if (cues.isEmpty()) null else TranslationPricing.estimate(settings, cues)
            )
        }
    }

    // ------------------------------------------------------------------
    // 0.4.0 P0 收尾：OPML 导入 / 导出、推荐订阅、连接测试
    // ------------------------------------------------------------------

    /** OPML 导入：解析后逐个走 repo.subscribe（和粘贴链接同一条路）。 */
    fun importOpmlUri(uri: Uri) {
        viewModelScope.launch {
            val xml = runCatching {
                getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            }.getOrDefault("")
            importOpml(xml)
        }
    }

    fun importOpml(xml: String) {
        val feeds = try {
            Opml.parse(xml)
        } catch (e: Exception) {
            _ui.update { it.copy(error = e.message ?: "OPML 解析失败") }
            return
        }
        if (_ui.value.importRunning) return
        viewModelScope.launch {
            val existing = withContext(Dispatchers.IO) { repo.shows().map { it.feedUrl.trim() }.toSet() }
            val todo = feeds.filter { it.feedUrl.trim() !in existing }
            val skipped = feeds.size - todo.size
            var added = 0
            var done = skipped
            val failures = ArrayList<String>()
            val lock = Mutex()
            _ui.update {
                it.copy(
                    importRunning = true,
                    importDone = skipped,
                    importTotal = feeds.size
                )
            }
            // 并发拉取：以前一条条排队，20 个源要等好几分钟才出内容；
            // 现在最多 4 条同时拉，每成功一条就先把列表刷新出来。
            val semaphore = Semaphore(4)
            coroutineScope {
                todo.map { feed ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val ok = runCatching { repo.subscribe(feed.feedUrl) }.isSuccess
                            lock.withLock {
                                done++
                                if (ok) added++
                                else if (failures.size < 10) failures.add("${feed.title}：订阅失败")
                                _ui.update { s ->
                                    s.copy(
                                        importDone = done,
                                        shows = if (ok) repo.shows() else s.shows
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            val failed = feeds.size - added - skipped
            _ui.update {
                it.copy(
                    shows = repo.shows(),
                    importRunning = false,
                    importDone = feeds.size,
                    opmlImportSummary = OpmlImportSummary(added, skipped, failed, failures)
                )
            }
            refreshUnplayedCounts()
        }
    }

    fun dismissOpmlSummary() = _ui.update { it.copy(opmlImportSummary = null) }

    /** 导出：先备好 OPML 文本，AppRoot 再用 SAF CreateDocument 让用户选保存位置。 */
    fun prepareOpmlExport() {
        val shows = repo.shows()
        if (shows.isEmpty()) {
            _ui.update { it.copy(error = "还没有订阅，没什么可导出的") }
            return
        }
        _ui.update {
            it.copy(opmlExportText = Opml.build(shows.map { s -> app.mocast.net.OpmlFeed(s.title, s.feedUrl) }))
        }
    }

    /** SAF 回调：把备好的 OPML 文本写进用户选的文件，写完清掉暂存。 */
    fun writeOpmlExport(uri: Uri) {
        val text = _ui.value.opmlExportText ?: return
        viewModelScope.launch {
            runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("打不开这个文件")
            }.onSuccess {
                _ui.update { it.copy(opmlExportText = null) }
            }.onFailure { e ->
                _ui.update { it.copy(opmlExportText = null, error = "导出失败：${friendly(e)}") }
            }
        }
    }

    fun consumeOpmlExport() = _ui.update { it.copy(opmlExportText = null) }

    /** 推荐订阅：点一个订阅一个，订阅完留在当前页（不像粘贴订阅那样跳进节目页）。 */
    fun subscribeRecommended(feedUrl: String) {
        val url = feedUrl.trim()
        if (url.isBlank()) return
        if (repo.shows().any { it.feedUrl.trim() == url }) return
        if (_ui.value.subscribingFeedUrl == url) return
        _ui.update { it.copy(subscribingFeedUrl = url, error = null) }
        viewModelScope.launch {
            runCatching { repo.subscribe(url) }
                .onSuccess {
                    _ui.update { it.copy(shows = repo.shows(), subscribingFeedUrl = null) }
                    refreshUnplayedCounts()
                }
                .onFailure { e ->
                    _ui.update { it.copy(subscribingFeedUrl = null, error = friendly(e)) }
                }
        }
    }

    // ---- 推荐页搜索 ----

    fun setSearchQuery(query: String) = _ui.update { it.copy(searchQuery = query, searchError = null) }

    fun clearSearch() = _ui.update {
        it.copy(searchQuery = "", searchResults = emptyList(), searching = false, searchError = null)
    }

    /** 搜播客（iTunes）。结果为空给一句提示，不算错误。 */
    fun searchPodcasts(query: String) {
        val term = query.trim()
        if (term.isBlank() || _ui.value.searching) return
        _ui.update { it.copy(searching = true, searchError = null, searchQuery = term, searchResults = emptyList()) }
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { PodcastSearch.search(term) } }
                .onSuccess { hits ->
                    _ui.update {
                        it.copy(
                            searching = false,
                            searchResults = hits,
                            searchError = if (hits.isEmpty()) "没搜到节目，换个关键词试试" else null
                        )
                    }
                }
                .onFailure { e ->
                    _ui.update { it.copy(searching = false, searchError = friendly(e)) }
                }
        }
    }

    /** 翻译连接测试：测的是调用方传进来的设置（翻译页正在编辑、还没保存的值），不保存、不写缓存。 */
    fun testConnection(settings: Settings) {
        if (_ui.value.testRunning) return
        _ui.update { it.copy(testRunning = true, testResult = null, testOk = null) }
        viewModelScope.launch {
            val result = translator.testConnection(settings)
            _ui.update { it.copy(testRunning = false, testResult = result.message, testOk = result.ok) }
        }
    }

    fun clearTestResult() = _ui.update { it.copy(testResult = null, testOk = null) }

    // 「播完接下一集」已全部由播放服务负责（界面销毁也要继续放），这里不再留一份。

    // ------------------------------------------------------------------
    // 0.4.0 下载
    // ------------------------------------------------------------------

    fun downloadEpisode(episode: Episode) {
        val manager = downloadManager
        if (manager == null) {
            _ui.update { it.copy(error = "下载服务未初始化") }
            return
        }
        if (episode.audioUrl.isBlank()) {
            _ui.update { it.copy(error = "YouTube 单集暂不支持下载（只有在线流，没有直接音频地址）") }
            return
        }
        manager.enqueue(episode)
        refreshDownloads()
    }

    fun cancelDownload(episodeId: String) {
        downloadManager?.cancel(episodeId)
        refreshDownloads()
    }

    fun deleteDownload(episodeId: String) {
        downloadManager?.delete(episodeId)
        refreshDownloads()
    }

    private fun refreshDownloads() {
        viewModelScope.launch {
            val list = runCatching { roomStore.listDownloads() }.getOrDefault(emptyList())
            _ui.update { it.copy(downloads = list.associateBy { d -> d.episodeId }) }
        }
    }

    // ------------------------------------------------------------------
    // 0.4.0 补项：播放队列（持久化在 Room）
    // ------------------------------------------------------------------

    private fun refreshQueue() {
        viewModelScope.launch {
            val list = runCatching { roomStore.listQueue() }.getOrDefault(emptyList())
            _ui.update { it.copy(queue = list) }
        }
    }

    /** 单集行“稍后听”：已在队列返回 false，由调用方（UI）显示“已在队列”。 */
    fun enqueueEpisode(episode: Episode) {
        viewModelScope.launch {
            val added = runCatching { roomStore.enqueueEpisode(episode) }.getOrDefault(false)
            if (!added) {
                _ui.update { it.copy(error = "已经在队列里了") }
                return@launch
            }
            refreshQueue()
        }
    }

    fun removeFromQueue(episodeId: String) {
        viewModelScope.launch {
            runCatching { roomStore.removeFromQueue(episodeId) }
            refreshQueue()
        }
    }

    /** 队列里上移/下移一位（到顶/到底时不动）。 */
    fun moveQueue(episodeId: String, up: Boolean) {
        val queue = _ui.value.queue
        val from = queue.indexOfFirst { it.id == episodeId }
        if (from < 0) return
        val to = if (up) from - 1 else from + 1
        if (to < 0 || to >= queue.size) return
        viewModelScope.launch {
            runCatching { roomStore.moveQueue(episodeId, to) }
            refreshQueue()
        }
    }

    fun clearQueue() {
        viewModelScope.launch {
            runCatching { roomStore.clearQueue() }
            refreshQueue()
        }
    }

    fun openQueueDialog() {
        _ui.update { it.copy(queueDialog = true) }
        // 「最近听过」每次打开弹层现查一次，听完一集回来列表就是新的。
        viewModelScope.launch {
            val recent = runCatching { roomStore.recentListened() }.getOrDefault(emptyList())
            _ui.update { it.copy(recentListened = recent) }
        }
    }

    fun dismissQueueDialog() = _ui.update { it.copy(queueDialog = false) }

    // ------------------------------------------------------------------
    // 0.4.0 补项：已听状态 + 未听角标
    // ------------------------------------------------------------------

    private fun refreshUnplayedCounts() {
        viewModelScope.launch {
            val counts = runCatching { repo.countUnplayedByShow() }.getOrDefault(emptyMap())
            _ui.update { it.copy(unplayedCounts = counts) }
        }
    }

    fun toggleUnplayedOnly() {
        _ui.update { it.copy(showUnplayedOnly = !it.showUnplayedOnly) }
    }

    /** 单集行手动标已听/未听（切换）；自动标已听走 markPlayedInternal。 */
    fun togglePlayed(episode: Episode) {
        setPlayed(episode, !episode.played)
    }

    fun setPlayed(episode: Episode, played: Boolean) {
        viewModelScope.launch {
            runCatching { repo.markPlayed(episode.id, played) }
            if (episode.id == markedPlayedEpisodeId && !played) markedPlayedEpisodeId = null
            _ui.update { state ->
                state.copy(
                    episodes = state.episodes.map {
                        if (it.id == episode.id) it.copy(played = played, playedAt = if (played) System.currentTimeMillis() else 0L) else it
                    }
                )
            }
            refreshUnplayedCounts()
        }
    }

    /** 进度 >=95% 时标已听（500ms 轮询里调）；每集只写一次库。 */
    private fun maybeMarkPlayed() {
        val state = _ui.value
        val episode = state.currentEpisode ?: return
        if (episode.played || markedPlayedEpisodeId == episode.id) return
        if (state.durationMs <= 0 || state.positionMs <= 0) return
        if (state.positionMs * 100L / state.durationMs >= PLAYED_THRESHOLD_PERCENT) {
            markedPlayedEpisodeId = episode.id
            markPlayedInternal(episode.id)
        }
    }

    /** 写库 + 同步 UiState 里的 episodes 列表（不刷新整档，不动播放状态）。 */
    private fun markPlayedInternal(episodeId: String) {
        viewModelScope.launch {
            runCatching { repo.markPlayed(episodeId, true) }
            _ui.update { state ->
                state.copy(
                    episodes = state.episodes.map {
                        if (it.id == episodeId) it.copy(played = true, playedAt = System.currentTimeMillis()) else it
                    }
                )
            }
            refreshUnplayedCounts()
        }
    }

    // ------------------------------------------------------------------
    // 0.4.0 补项：睡眠定时
    // ------------------------------------------------------------------

    /** 倒计时睡眠：15/30/45/60 分钟，到点暂停播放（不杀进程、不清进度）。 */
    fun setSleepMinutes(minutes: Int) {
        cancelSleepJob()
        val deadline = System.currentTimeMillis() + minutes * 60_000L
        sleepDeadlineMs = deadline
        _ui.update { it.copy(sleepRemainingMs = minutes * 60_000L, sleepMinutes = minutes, sleepEndOfEpisode = false) }
        // 真正的暂停交给播放服务：界面被清掉也会到点停。
        PlaybackService.setSleep(getApplication(), minutes)
        sleepJob = viewModelScope.launch {
            delay(minutes * 60_000L)
            saveCurrentProgress()
            sleepDeadlineMs = null
            _ui.update { it.copy(sleepRemainingMs = null, sleepMinutes = null, sleepEndOfEpisode = false) }
        }
    }

    /** “播完本集停”：播到集尾只暂停、不接下一集（标记在播放服务里）。 */
    fun setSleepEndOfEpisode() {
        cancelSleepJob()
        sleepDeadlineMs = null
        PlaybackService.sleepAtEndOfEpisode(getApplication())
        _ui.update { it.copy(sleepRemainingMs = null, sleepMinutes = null, sleepEndOfEpisode = true) }
    }

    fun cancelSleep() {
        cancelSleepJob()
        sleepDeadlineMs = null
        PlaybackService.cancelSleep(getApplication())
        _ui.update { it.copy(sleepRemainingMs = null, sleepMinutes = null, sleepEndOfEpisode = false) }
    }

    private fun cancelSleepJob() {
        sleepJob?.cancel()
        sleepJob = null
    }

    /** 500ms 轮询里刷新倒计时显示；到点由 sleepJob 本身处理暂停。 */
    private fun updateSleepRemaining() {
        val deadline = sleepDeadlineMs ?: return
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return
        _ui.update { it.copy(sleepRemainingMs = remaining) }
    }

    // ------------------------------------------------------------------
    // 0.4.0 本机 ASR
    // ------------------------------------------------------------------

    /**
     * 识别任务结束后的收尾：按库里实际写到哪，决定算「跑完了」还是「留了半截」。
     * 不依赖服务那一帧 DONE（StateFlow 会合掉中间值），所以取消、被杀也能对上。
     */
    private fun settleAsrResult(episodeId: String, episode: Episode) {
        viewModelScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { repo.asrCues(episodeId) }.getOrNull()
            }.orEmpty()
            val end = raw.maxOfOrNull { it.endMs } ?: 0L
            val total = _ui.value.asrTotalMs
            // 已经到片尾（留两秒容差给集尾静音）：记成跑完，别再提示「接着生成」。
            if (end > 0L && total > 0L && end >= total - 2_000L) {
                settingsStore.markAsrFinished(episodeId, end)
            }
            if (_ui.value.currentEpisode?.id == episodeId) loadTranscript(episode)
        }
    }

    /** 正在识别的这一集：把已落盘的新段拉回来拼进字幕列表（不闪「加载中」）。 */
    private fun refreshAsrCues(episode: Episode) {
        val session = playSession
        viewModelScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { repo.asrCues(episode.id) }.getOrNull()
            } ?: return@launch
            if (session != playSession) return@launch
            val cues = SubtitleSplitter.resegment(raw).flatMap { it.parts }
            // 只在变多的时候刷：原地重排会让正在滚的字幕跳。
            if (cues.size <= _ui.value.cues.size) return@launch
            val analyzed = cues.maxOfOrNull { it.endMs } ?: 0L
            _ui.update {
                it.copy(
                    cues = cues,
                    transcriptSource = TranscriptSource.ASR,
                    transcriptStatus = TranscriptStatus.Ready,
                    asrAnalyzedMs = analyzed
                )
            }
        }
    }

    /** 集 id → 标题：只用于 ASR 进度条上显示「正在给《…》生成」。 */
    private fun episodeTitle(episodeId: String): String {
        _ui.value.currentEpisode?.takeIf { it.id == episodeId }?.let { return it.title }
        _ui.value.queue.firstOrNull { it.id == episodeId }?.let { return it.title }
        for (episode in _ui.value.episodes) if (episode.id == episodeId) return episode.title
        _ui.value.shows.forEach { show ->
            runCatching { repo.episodesOf(show.id) }
                .getOrDefault(emptyList())
                .firstOrNull { it.id == episodeId }
                ?.let { return it.title }
        }
        return ""
    }

    /** 播放页“生成 AI 字幕”入口：前台 Service 里跑，可取消、可断点续跑。 */
    fun startAsr() {
        val episode = _ui.value.currentEpisode ?: return
        // 正在给别的集跑：这边点了没反应会像“点了没动静”，明说一句。
        val running = AsrService.state.value
        if (running != null && running.episodeId != episode.id &&
            (running.phase == AsrPhase.RUNNING ||
                running.phase == AsrPhase.PREPARING ||
                running.phase == AsrPhase.DOWNLOADING_MODEL)
        ) {
            android.widget.Toast.makeText(
                getApplication(), "正在给另一集生成字幕，先取消那个再试", android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        // 已经整集转完了（或者只剩不到两秒），再点就是白跑一趟、还会报「没识别出有效语音」。
        if (_ui.value.transcriptSource == TranscriptSource.ASR &&
            _ui.value.asrTotalMs > 0 &&
            _ui.value.asrAnalyzedMs >= _ui.value.asrTotalMs - 2_000L
        ) {
            settingsStore.markAsrFinished(episode.id, _ui.value.asrAnalyzedMs)
            _ui.update { it.copy(asrComplete = true) }
            android.widget.Toast.makeText(
                getApplication(), "这一集已经转完了", android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        AsrService.start(getApplication(), episode.id)
    }

    fun cancelAsr() {
        AsrService.cancel(getApplication())
    }

    /**
     * 删掉一集的 AI 字幕（节目页「⋮」菜单 / 播放页「重做」共用）。
     * 记录在 Room 里，跟音频文件无关，所以「删除下载」删不掉它，只能走这里。
     * 顺带清这集的译文缓存：字幕重识别后句子会变，旧译文留着只会按行错位。
     *
     * @param restart 删完立刻用当前模型档位从头重跑（播放页「重做」传 true）。
     */
    fun clearAsr(episodeId: String, restart: Boolean = false) {
        val current = _ui.value.currentEpisode
        // 正在跑的就是这一集：先停，不然删完服务还在往库里追加旧段。
        if (current?.id == episodeId && _ui.value.asrPhase != AsrPhase.IDLE) {
            AsrService.cancel(getApplication())
        }
        viewModelScope.launch {
            runCatching { repo.clearAsrTranscript(episodeId) }
            // 「已跑完」的标记跟着字幕一起清，重做之后要重新算。
            settingsStore.clearAsrFinished(episodeId)
            translationCache.clear(episodeId)
            _ui.update { it.copy(asrEpisodeIds = it.asrEpisodeIds - episodeId) }
            if (current?.id == episodeId) resetTranscriptToEmpty()
            if (restart) AsrService.start(getApplication(), episodeId)
        }
    }

    /** 当前集字幕区回到「没字幕」：识别从头开始，旧句子、旧译文一起清掉。 */
    private fun resetTranscriptToEmpty() {
        translationJob?.cancel()
        transcriptJob?.cancel()
        youtubeJob?.cancel()
        summaryJob?.cancel()
        playSession = (_ui.value.currentEpisode?.id ?: "") + "#" + System.currentTimeMillis()
        _ui.update {
            it.copy(
                cues = emptyList(),
                translated = emptyList(),
                transcriptStatus = TranscriptStatus.Empty,
                transcriptSource = TranscriptSource.NONE,
                asrPhase = AsrPhase.IDLE,
                asrProgress = 0f,
                asrExtracting = false,
                asrError = null,
                asrAnalyzedMs = 0L,
                asrTotalMs = 0L,
                asrComplete = true,
                translationStatus = TranslationStatus.Idle,
                translationDone = 0,
                translationTotal = 0,
                translationEstimate = null,
                summaryStatus = SummaryStatus.Idle,
                summaryText = "",
                summaryNote = "",
                summaryError = null
            )
        }
    }

    // 设置页“提前下载模型”：与播放页按需下载走同一套 AsrModelManager，
    // 下好的模型离线可用，之后生成字幕不再等下载。
    private val asrModels by lazy { AsrModelManager(getApplication()) }

    fun refreshAsrModels() {
        val ready = AsrModel.entries.filter { asrModels.isReady(it) }.map { it.key }.toSet()
        val bytes = AsrModel.entries.associate { it.key to asrModels.downloadedBytes(it) }
        _ui.update { it.copy(asrReadyModels = ready, asrModelBytes = bytes) }
    }

    fun downloadAsrModel(key: String) {
        val model = AsrModel.from(key) ?: return
        if (_ui.value.asrDownloadingModel != null) return
        _ui.update { it.copy(asrDownloadingModel = key, asrModelProgress = 0f, error = null) }
        asrModelJob = viewModelScope.launch {
            runCatching {
                asrModels.ensureModel(model, _ui.value.settings.asrWifiOnly) { p ->
                    _ui.update { it.copy(asrModelProgress = p) }
                }
            }.onSuccess {
                refreshAsrModels()
                _ui.update { it.copy(asrDownloadingModel = null, asrModelProgress = 0f) }
            }.onFailure { e ->
                refreshAsrModels()
                _ui.update {
                    it.copy(
                        asrDownloadingModel = null,
                        asrModelProgress = 0f,
                        error = friendly(e)
                    )
                }
            }
        }
    }

    fun cancelAsrModelDownload() {
        asrModelJob?.cancel()
        asrModelJob = null
        _ui.update { it.copy(asrDownloadingModel = null, asrModelProgress = 0f) }
    }

    fun deleteAsrModel(key: String) {
        val model = AsrModel.from(key) ?: return
        if (_ui.value.asrDownloadingModel == key) cancelAsrModelDownload()
        asrModels.deleteModel(model)
        refreshAsrModels()
    }

    fun setAsrModel(model: String) {
        val updated = _ui.value.settings.copy(asrModel = model)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    fun setAsrWifiOnly(enabled: Boolean) {
        val updated = _ui.value.settings.copy(asrWifiOnly = enabled)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    fun setAsrAuto(enabled: Boolean) {
        val updated = _ui.value.settings.copy(asrAuto = enabled)
        settingsStore.save(updated)
        _ui.update { it.copy(settings = updated) }
    }

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    fun seekTo(ms: Long) {
        controller?.seekTo(ms.coerceAtLeast(0))
        _ui.update { it.copy(positionMs = ms.coerceAtLeast(0)) }
    }

    fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        val target = (c.currentPosition + deltaMs).coerceAtLeast(0)
        c.seekTo(target)
        _ui.update { it.copy(positionMs = target) }
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3f)
        controller?.setPlaybackSpeed(clamped)
        // 倍速记忆（0.4.0 补项）：存进 Settings，下次打开沿用。
        val updated = _ui.value.settings.copy(playbackSpeed = clamped)
        settingsStore.save(updated)
        _ui.update { it.copy(speed = clamped, settings = updated) }
    }

    fun back() {
        when (val s = _ui.value.screen) {
            is Screen.Player -> {
                saveCurrentProgress()
                translationJob?.cancel()
                openShow(s.showId)
            }
            is Screen.ShowDetail -> _ui.update { it.copy(screen = Screen.Home, episodes = emptyList()) }
            Screen.Translation, Screen.About ->
                _ui.update { it.copy(screen = Screen.Settings) }
            // 推荐页是从设置进的，返回也回设置。
            Screen.Recommended -> _ui.update { it.copy(screen = Screen.Settings) }
            // 统计页同样从设置进，返回回设置。
            Screen.Stats -> _ui.update { it.copy(screen = Screen.Settings) }
            Screen.WordBook -> _ui.update {
                it.copy(
                    screen = Screen.Settings,
                    wordBook = it.wordBook.copy(
                        reviewing = false, reviewQueue = emptyList(), reviewIndex = 0,
                        revealed = false, reviewDone = false
                    )
                )
            }
            Screen.Settings -> _ui.update { it.copy(screen = Screen.Home) }
            Screen.Home -> Unit
        }
    }

    fun consumeError() = _ui.update { it.copy(error = null) }

    /** 抓当前位置后丢到 IO 写库：轮询/换集这种高频场合别在主线程等 Room。 */
    private fun saveProgressAsync() {
        val episode = _ui.value.currentEpisode ?: return
        val c = controller ?: return
        if (c.currentMediaItem?.mediaId != episode.id) return
        // 播完的结尾位置不落库：留着它下次点开一进来就 ENDED，被当成播完跳下一集。
        if (c.playbackState == Player.STATE_ENDED) return
        val pos = c.currentPosition
        val dur = c.duration
        if (dur > 0 && pos >= dur - END_SAVE_GUARD_MS) return
        viewModelScope.launch(Dispatchers.IO) { runCatching { repo.saveProgress(episode.id, pos) } }
    }

    private fun saveCurrentProgress() {
        val episode = _ui.value.currentEpisode ?: return
        val c = controller ?: return
        if (c.currentMediaItem?.mediaId != episode.id) return
        if (c.playbackState == Player.STATE_ENDED) return
        val pos = c.currentPosition
        val dur = c.duration
        if (dur > 0 && pos >= dur - END_SAVE_GUARD_MS) return
        repo.saveProgress(episode.id, pos)
    }

    private fun syncDuration() {
        val c = controller ?: return
        val d = c.duration
        if (d > 0) _ui.update { it.copy(durationMs = d) }
    }

    override fun onCleared() {
        saveCurrentProgress()
        ticker?.cancel()
        translationJob?.cancel()
        cancelSleepJob()
        controller?.release()
        controller = null
        super.onCleared()
    }

    private fun friendly(e: Throwable): String {
        val message = e.message.orEmpty()
        return when {
            message.startsWith("HTTP 404") -> "链接打不开（404），检查地址是否正确"
            message.startsWith("HTTP 403") -> "对方拒绝了请求（403），可能需要代理"
            message.startsWith("HTTP 401") -> "API Key 不对（401），去设置里改"
            message.startsWith("HTTP 5") -> "对方服务器出错（$message），稍后再试"
            message.contains("Unable to resolve host") || message.contains("Failed to connect") ->
                "网络连不上，检查网络或代理"
            message.isBlank() -> "操作失败，请重试"
            else -> message
        }
    }

    companion object {
        /** 一批请求多少条字幕（完整翻译） */
        private const val BATCH = 12
        /** 生词标注每批条数，返回短但要求逐条对齐，10 条更稳 */
        private const val KEYWORD_BATCH = 10
        /** 一次翻译覆盖多少条字幕（≈ 3~4 个请求），播完再续下一段 */
        private const val SEGMENT_SIZE = 45
        /** 从当前位置往前留几句上下文 */
        private const val WINDOW_LEAD = 3
        /** 离段尾还剩多少条就开始续下一段 */
        private const val REMAIN_AHEAD = 12
        /** 两批之间歇一下，避免把服务商打爆 */
        private const val REQUEST_GAP_MS = 300L
        /** 进度到这个百分比即算已听（0.4.0 补项）。 */
        private const val PLAYED_THRESHOLD_PERCENT = 95L
        /** 进度已经在这个百分比之后的集，再点开就从 0 播（已经听完，续播等于直接结束）。 */
        private const val RESUME_END_PERCENT = 98L
        /** 进度离结尾不到这个距离就不写库：避免把「快播完」的末尾位置当成续播点。 */
        private const val END_SAVE_GUARD_MS = 500L
        /** 总结分段：每段最多多少字符，太长就分段提要点再合成。 */
        private const val SUMMARY_CHUNK_CHARS = 6_000
    }
}

private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
    addListener({
        try {
            cont.resume(get())
        } catch (t: Throwable) {
            cont.resumeWithException(t)
        }
    }, MoreExecutors.directExecutor())
    cont.invokeOnCancellation { cancel(true) }
}

/** TSV 单元格兜底：把 Tab / 换行 / 连续空白压成单个空格，别把 Anki 的列切坏。 */
private fun tsv(value: String): String =
    value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').replace(Regex(" {2,}"), " ").trim()

