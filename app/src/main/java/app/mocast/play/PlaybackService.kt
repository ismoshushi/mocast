package app.mocast.play

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.mocast.data.room.RoomStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 播放服务只管放音；0.4.7 起顺手把「听到哪」写进 Room。
 *
 * 以前进度由界面层的 500ms 轮询保存，界面进程一死（切后台被回收、直接上划清掉）
 * 就没人写了，下次进来只能从头放。播放服务活得比界面久，进度放这里最稳：
 * 播放中每 10 秒落一次，暂停/被清掉/服务销毁各补一次。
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

    /** 在主线程抓「哪一集、听到哪」；抓不到（没在播、位置为 0）返回 null。 */
    private fun snapshot(): Pair<String, Long>? {
        val p = player ?: return null
        val id = p.currentMediaItem?.mediaId ?: return null
        val pos = p.currentPosition
        if (id.isBlank() || pos <= 0) return null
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

    private companion object {
        const val PROGRESS_INTERVAL_MS = 10_000L
    }
}
