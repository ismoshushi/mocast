package app.mocast.play

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.mocast.asr.AsrService
import app.mocast.data.Episode
import app.mocast.data.room.RoomStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 播放服务放音，并且管「播完干什么」：自动接下一集、睡觉定时、标已听。
 *
 * 这些以前在界面层（AppViewModel），界面一销毁任务就没了——通勤路上停在半路、
 * 睡前定时到点不暂停、播完不接下一集，都是这么来的。服务活得比界面久，
 * 所以收尾逻辑放这里，界面只负责显示和发指令。
 *
 * 进度也在这里落库：播放中每 10 秒一次，暂停/被清掉/服务销毁各补一次。
 */
class PlaybackService : MediaSessionService() {

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null

    // ExoPlayer 只允许主线程访问：轮询和落库都从这里起，写数据库再切 IO。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store: RoomStore by lazy { RoomStore(applicationContext) }
    private var progressJob: Job? = null
    /** 收听统计：未落库的毫秒零头 + 上一次累加的墙钟时间（elapsedRealtime）。 */
    private var listenPendingMs = 0L
    private var listenLastAt = 0L
    /** 这一集换上来之后有没有真的播起来（判断「一点就完」用）。 */
    private var playedSinceItemSet = false
    /** 睡眠定时：倒计时任务；「播完本集停」用 sleepEndOfEpisode 标记。 */
    private var sleepJob: Job? = null
    private var sleepEndOfEpisode = false

    override fun onCreate() {
        super.onCreate()
        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                true
            )
            .build()
        exo.setHandleAudioBecomingNoisy(true)
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    playedSinceItemSet = true
                    listenLastAt = android.os.SystemClock.elapsedRealtime()
                } else {
                    // 暂停先把不足 10 秒的零头结掉，别丢最后那几秒。
                    accumulateListen()
                    flushListen()
                    listenLastAt = 0L
                    persistProgress()
                }
            }

            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                // 换到下一集：把新集从 0 起算的进度也先落一条，避免下一集没记录。
                accumulateListen()
                flushListen()
                listenLastAt = if (exo.isPlaying) android.os.SystemClock.elapsedRealtime() else 0L
                persistProgress()
                // 新换上的集还没真正播过，等 onIsPlayingChanged(true) 再置 true；
                // 不能用 exo.isPlaying 猜，上一集还可能残留着 true。
                playedSinceItemSet = false
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) handleEnded()
            }
        })
        player = exo
        mediaSession = MediaSession.Builder(this, exo).build()
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                if (exo.isPlaying) {
                    accumulateListen()
                    flushListen()
                    persistProgress()
                }
            }
        }
    }

    /** 把"上次累加到现在"的真实播放时间加进待落库的零头（只在播放中调用）。 */
    private fun accumulateListen() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (listenLastAt > 0 && now > listenLastAt) listenPendingMs += (now - listenLastAt)
        listenLastAt = if (player?.isPlaying == true) now else 0L
    }

    /** 满 1 秒的部分写进 Room（切 IO，不阻塞播放）；剩下的零头留着下次。 */
    private fun flushListen() {
        val whole = listenPendingMs / 1000
        if (whole <= 0) return
        listenPendingMs -= whole * 1000
        scope.launch(Dispatchers.IO) { runCatching { store.addListenSeconds(whole) } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /**
     * 播完这一集之后怎么办：
     * - 「播完本集停」：只暂停，清掉标记；
     * - 换上来还没真正播过就到结尾：旧进度贴着文件末尾（或文件放不出来），
     *   直接从 0 重播，不接下一集；
     * - 正常听完：清掉这一集的进度（不留结尾位置）、标已听，队列有货接队首，
     *   否则接同一节目的下一集（只接有本地文件或直链的集）。
     *
     * 全程在主线程；查库切 IO，回到主线程再动 ExoPlayer。
     */
    private fun handleEnded() {
        val exo = player ?: return
        val currentId = exo.currentMediaItem?.mediaId ?: return
        if (sleepEndOfEpisode) {
            sleepEndOfEpisode = false
            exo.pause()
            // 播到集尾停：进度也清掉，下回点开从头播，而不是从末尾续播秒结束。
            scope.launch { runCatching { store.clearProgress(currentId) } }
            return
        }
        if (!playedSinceItemSet) {
            // 还没真播过就 ENDED：起点在图尾或起点越界，重头播；置 true 防止死循环。
            exo.seekTo(0)
            exo.play()
            playedSinceItemSet = true
            return
        }
        scope.launch {
            // 播完把进度清掉：留一个「=文件末尾」的进度，下次点开同一集一 prepare 就 ENDED，
            // 会被当成正常播完又跳下一集（issue #4）。
            runCatching { store.clearProgress(currentId) }
            runCatching { store.setPlayed(currentId, true) }
            val next = withContext(Dispatchers.IO) { pickNext(currentId) }
            if (next != null) playEpisode(next) else saveNow()
        }
    }

    /** 队首优先，其次同一节目里紧挨着的下一集；都没有返回 null。 */
    private fun pickNext(currentId: String): Episode? {
        val queued = runCatching { store.listQueue() }.getOrDefault(emptyList())
            .firstOrNull { it.id != currentId }
        if (queued != null) {
            runCatching { store.removeFromQueue(queued.id) }
            return queued
        }
        val current = runCatching { store.getEpisode(currentId) }.getOrNull() ?: return null
        val episodes = runCatching { store.loadEpisodes(current.showId) }.getOrDefault(emptyList())
        val index = episodes.indexOfFirst { it.id == currentId }
        if (index < 0) return null
        return episodes.drop(index + 1).firstOrNull { playable(it) }
    }

    /** 能放才接：有本地文件（下载的或导入的副本）或至少有直链。 */
    private fun playable(episode: Episode): Boolean =
        AsrService.resolveAudioFile(this, episode.id) != null || episode.audioUrl.isNotBlank()

    /** 在服务里换集：优先本地文件，没有就直链；进度从 0 起。 */
    private fun playEpisode(episode: Episode) {
        val exo = player ?: return
        val local = AsrService.resolveAudioFile(this, episode.id)
        val uri = local?.let { Uri.fromFile(it) } ?: Uri.parse(episode.audioUrl)
        val artist = runCatching { store.listShows().firstOrNull { it.id == episode.showId }?.title }
            .getOrNull().orEmpty()
        val art = episode.artwork
        val metadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(artist)
            .apply { if (art.startsWith("http")) setArtworkUri(Uri.parse(art)) }
            .build()
        val item = MediaItem.Builder()
            .setMediaId(episode.id)
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
        exo.setMediaItem(item, 0L)
        exo.prepare()
        exo.play()
        playedSinceItemSet = false
    }

    /** 睡眠定时：到点暂停并落进度。界面销毁也照样执行。 */
    private fun startSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        if (minutes <= 0) return
        sleepEndOfEpisode = false
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            player?.pause()
            saveNow()
        }
    }

    private fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        sleepEndOfEpisode = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SET_SLEEP -> startSleepTimer(intent.getIntExtra(EXTRA_MINUTES, 0))
            ACTION_CANCEL_SLEEP -> cancelSleepTimer()
            ACTION_SLEEP_END_OF_EPISODE -> {
                sleepJob?.cancel()
                sleepJob = null
                sleepEndOfEpisode = true
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveNow()
        val exo = player ?: return
        if (!exo.playWhenReady || exo.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        saveNow()
        accumulateListen()
        val rest = listenPendingMs / 1000
        if (rest > 0) runCatching { store.addListenSeconds(rest) }
        listenPendingMs = 0
        progressJob?.cancel()
        scope.cancel()
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
        super.onDestroy()
    }

    /** 在主线程抓「哪一集、听到哪」；抓不到（没在播、位置为 0、已经播到结尾）返回 null。 */
    private fun snapshot(): Pair<String, Long>? {
        val p = player ?: return null
        val id = p.currentMediaItem?.mediaId ?: return null
        val pos = p.currentPosition
        if (id.isBlank() || pos <= 0) return null
        // 播到结尾的位置不落库：留着它下次点开一进来就 ENDED，算播完跳下一集（issue #4）。
        if (p.playbackState == Player.STATE_ENDED) return null
        val dur = p.duration
        if (dur > 0 && pos >= dur - 500L) return null
        return id to pos
    }

    /** 异步落库：主线程只抓位置，写盘切 IO，不阻塞播放。 */
    private fun persistProgress() {
        val snap = snapshot() ?: return
        scope.launch(Dispatchers.IO) { runCatching { store.saveProgress(snap.first, snap.second) } }
    }

    /** 同步落库：只在服务被销毁/被清任务时用，宁可卡这一下也别丢进度。 */
    private fun saveNow() {
        val snap = snapshot() ?: return
        runCatching { store.saveProgress(snap.first, snap.second) }
    }

    companion object {
        private const val PROGRESS_INTERVAL_MS = 10_000L
        private const val ACTION_SET_SLEEP = "app.mocast.action.SET_SLEEP"
        private const val ACTION_CANCEL_SLEEP = "app.mocast.action.CANCEL_SLEEP"
        private const val ACTION_SLEEP_END_OF_EPISODE = "app.mocast.action.SLEEP_END_OF_EPISODE"
        private const val EXTRA_MINUTES = "minutes"

        /** 界面下发睡眠定时（分钟）；0 或负数等于取消。 */
        fun setSleep(context: Context, minutes: Int) {
            runCatching {
                context.startService(
                    Intent(context, PlaybackService::class.java)
                        .setAction(ACTION_SET_SLEEP)
                        .putExtra(EXTRA_MINUTES, minutes)
                )
            }
        }

        fun cancelSleep(context: Context) {
            runCatching {
                context.startService(Intent(context, PlaybackService::class.java).setAction(ACTION_CANCEL_SLEEP))
            }
        }

        /** 「播完本集停」：服务里只打标记，播到集尾时暂停。 */
        fun sleepAtEndOfEpisode(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, PlaybackService::class.java).setAction(ACTION_SLEEP_END_OF_EPISODE)
                )
            }
        }
    }
}
