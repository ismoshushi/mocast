package app.mocast.ui

import app.mocast.data.AudioLang

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import android.widget.Toast

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.ContentScale
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import app.mocast.asr.AsrPhase
import app.mocast.asr.TranscriptSource
import app.mocast.data.DisplayMode
import app.mocast.data.TranslationMode
import app.mocast.net.KeywordParser
import app.mocast.download.DownloadState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    state: UiState,
    player: Player?,
    onBack: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onSpeed: (Float) -> Unit,
    onTranslate: () -> Unit,
    onMode: (DisplayMode) -> Unit,
    onToggleVideoMode: () -> Unit,
    onSelectAudioLanguage: (String) -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onStartAsr: () -> Unit,
    onCancelAsr: () -> Unit,
    /** 删掉这集的 AI 字幕、清旧译文，然后从头重识别（确认框由本页弹）。 */
    onRegenerateAsr: () -> Unit = {},
    onSleepMinutes: (Int) -> Unit,
    onSleepEndOfEpisode: () -> Unit,
    onCancelSleep: () -> Unit,
    /** 生词本：点词片收/取消（word, pos, ipa, gloss, cueIndex） */
    onToggleWord: (String, String, String, String, Int) -> Unit = { _, _, _, _, _ -> },
    onCollectAllWords: () -> Unit = {},
    /** 字幕区左上角：译文 / 生词 快速切换（改翻译口径，难度仍在设置页）。 */
    onTranslationMode: (TranslationMode) -> Unit = {},
    /** 本集总结：打开面板时把上次的总结和要求带出来；点「开始总结」才真正生成。 */
    onLoadSummary: () -> Unit = {},
    onSummarize: (String) -> Unit = {},
    onDismissWordHint: () -> Unit = {}
) {
    val episode = state.currentEpisode ?: return
    // 封面/节目名按「这集属于哪个节目」取，不用 currentShow：
    // 从别的节目页切去听本地音频时，currentShow 还停在上一张节目卡上，封面就会串。
    val playingShow = state.shows.firstOrNull { it.id == episode.showId } ?: state.currentShow
    val showTitle = playingShow?.title.orEmpty()
    val total = if (state.durationMs > 0) state.durationMs else 1L
    // 总结弹窗的「复制」：一键把整段总结塞进剪贴板，不用长按选。
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 集卡：点一次生成一次，生成期间按钮置灰防连点。
    var sharing by remember { mutableStateOf(false) }
    // 生成完先进预览，用户确认后才弹系统分享面板（直接弹面板只显示个文件名，不知道分享了啥）
    var sharePreview by remember { mutableStateOf<File?>(null) }
    var scrub by remember(state.currentEpisode?.id) { mutableStateOf<Float?>(null) }
    // 倍速 / 睡眠选项弹窗：浏览器式的“点一下才弹”，不占页面高度。
    var speedSheet by remember { mutableStateOf(false) }
    var sleepSheet by remember { mutableStateOf(false) }
    // 「重做 AI 字幕」确认框：删旧的再重跑，误点一下就是整集白跑，必须确认一次。
    var confirmRegenerateAsr by remember { mutableStateOf(false) }
    // 总结面板：输入框内容按集重置，默认带上次用过的那句要求。
    var summarySheet by remember { mutableStateOf(false) }
    var summaryInput by remember(state.currentEpisode?.id) { mutableStateOf(state.summaryPrompt) }
    // 上次总结的要求是异步读出来的，读到后回填输入框。
    LaunchedEffect(summarySheet, state.summaryPrompt) {
        if (summarySheet) summaryInput = state.summaryPrompt
    }
    val listState = rememberLazyListState()
    var autoFollow by remember(state.currentEpisode?.id) { mutableStateOf(true) }
    // 最近一次“自动滚动/切换视图”的时间戳：切视图会让行高变化、列表自己挪位置，
    // 这类滚动不能当成用户手动滑走（否则刚点完开关就冒出「回到本句」）。
    var lastAutoScrollAt by remember(state.currentEpisode?.id) { mutableStateOf(0L) }

    // 播放页保持常亮：进入时加 FLAG_KEEP_SCREEN_ON，退出时撤掉（只影响播放页，别的页面照常息屏）。
    val keepOnView = LocalView.current
    DisposableEffect(Unit) {
        val window = keepOnView.context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 集卡预览：先看图和标题，确认再分享；图只存在本机 filesDir/share，不上传
    sharePreview?.let { card ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { sharePreview = null }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "集卡预览",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(10.dp))
                    AsyncImage(
                        model = card,
                        contentDescription = "集卡预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "图只存在本机，没上传。确认是这张再分享。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { sharePreview = null }) { Text("关闭") }
                        TextButton(
                            onClick = {
                                EpisodeCardShare.share(context, card, episode.title)
                                sharePreview = null
                            }
                        ) { Text("分享") }
                    }
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(showTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !sharing,
                        onClick = {
                            if (sharing) return@IconButton
                            sharing = true
                            scope.launch {
                                val file = runCatching {
                                    EpisodeCardShare.render(
                                        context = context,
                                        episode = episode,
                                        showTitle = showTitle,
                                        fallbackArtwork = playingShow?.artwork.orEmpty()
                                    )
                                }
                                sharing = false
                                file.onSuccess { sharePreview = it }
                                    .onFailure {
                                        Toast.makeText(context, "集卡生成失败，稍后再试", Toast.LENGTH_SHORT).show()
                                    }
                            }
                        }
                    ) {
                        Icon(Icons.Default.Share, contentDescription = "分享集卡")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Cover(episode.artwork.ifBlank { playingShow?.artwork.orEmpty() }, 44.dp)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        episode.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        showTitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // 0.4.0 YouTube 视频区：只有解析出视频流且在视频模式时才显示。
            // useController = false：用 App 自己的播放条，不叠加 ExoPlayer 自带控制条。
            if (state.videoMode && state.resolvedVideoUrl.isNotBlank()) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = false
                        }
                    },
                    update = { view -> view.player = player },
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                )
                Spacer(Modifier.height(8.dp))
            }

            // ---- 播放控制区（0.4.1 重做：从四排芯片压成两排）----
            // 进度条 + 时间
            // 细进度条：用默认 M3 滑块（竖条状拖柄 + 细轨道），只把整体高度压到 26dp，不再自绘（自绘圆点会歪）。
            // 时长未知（YouTube 解析中/尚未 prepared）时不画可拖的滑块，否则 value 会被夹到末端、看起来“跑偏”。
            if (state.durationMs > 0) {
            Slider(
                value = (scrub ?: state.positionMs.toFloat()).coerceIn(0f, total.toFloat()),
                valueRange = 0f..total.toFloat(),
                onValueChange = { scrub = it },
                onValueChangeFinished = {
                    scrub?.let { onSeek(it.toLong()) }
                    scrub = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp),
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    // 位置可能比时长还大（换集/别的进度残留），显示时夹一下，别出现 42:30 / 39:17 这种。
                    formatTime(
                        (scrub?.toLong() ?: state.positionMs).let {
                            if (state.durationMs > 0) it.coerceAtMost(state.durationMs) else it
                        }
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    formatTime(state.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // ---- 播放控制区：后退/播放/前进居中，倍速+睡眠靠左，音视频+下载靠右 ----
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier.align(Alignment.CenterStart),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ToolIcon(
                        icon = Icons.Outlined.Speed,
                        label = formatSpeedLabel(state.speed),
                        description = "倍速 ${formatSpeedLabel(state.speed)}",
                        active = state.speed != 1f,
                        iconSize = 22.dp,
                        onClick = { speedSheet = true }
                    )
                    ToolIcon(
                        icon = Icons.Outlined.Bedtime,
                        label = when {
                            state.sleepEndOfEpisode -> "本集"
                            state.sleepRemainingMs != null -> formatSleepRemaining(state.sleepRemainingMs)
                            else -> "睡眠"
                        },
                        description = "睡眠定时",
                        active = state.sleepRemainingMs != null || state.sleepEndOfEpisode,
                        iconSize = 22.dp,
                        onClick = { sleepSheet = true }
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onSeekBy(-15_000) }, modifier = Modifier.size(44.dp)) {
                        Icon(
                            Icons.Default.FastRewind,
                            contentDescription = "后退 15 秒",
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    FilledIconButton(
                        onClick = onTogglePlay,
                        shape = CircleShape,
                        modifier = Modifier.size(56.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (state.isPlaying) "暂停" else "播放",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    IconButton(onClick = { onSeekBy(15_000) }, modifier = Modifier.size(44.dp)) {
                        Icon(
                            Icons.Default.FastForward,
                            contentDescription = "前进 15 秒",
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                        // 图标表示“点一下会切到哪个模式”：正在放视频就显示耳机+音频，反之显示摄像机+视频。
                        if (state.resolvedVideoUrl.isNotBlank()) {
                            ToolIcon(
                                icon = if (state.videoMode) Icons.Outlined.Headphones else Icons.Outlined.Videocam,
                                label = if (state.videoMode) "音频" else "视频",
                                description = if (state.videoMode) "切到音频" else "切到视频",
                                active = false,
                                iconSize = 22.dp,
                                onClick = onToggleVideoMode
                            )
                        }
                    // 多音轨：设置里选好的两种语言，只在这两种之间切；只有一条音轨时不显示。
                    val langA = state.settings.audioLangA
                    val langB = state.settings.audioLangB
                    val hasA = state.audioLanguages.any { it.startsWith(langA) }
                    val hasB = state.audioLanguages.any { it.startsWith(langB) }
                    if (hasA && hasB) {
                        val onB = state.currentAudioLanguage.startsWith(langB)
                        ToolIcon(
                            icon = Icons.Outlined.Translate,
                            label = if (onB) AudioLang.shortOf(langB) else AudioLang.shortOf(langA),
                            description = if (onB) "切到${AudioLang.from(langA).label}" else "切到${AudioLang.from(langB).label}",
                            active = onB,
                            iconSize = 22.dp,
                            onClick = { onSelectAudioLanguage(if (onB) langA else langB) }
                        )
                    }
                    if (episode.audioUrl.isNotBlank()) {
                        val dl = state.downloads[episode.id]
                        val dlProgress = state.downloadProgress[episode.id]
                        val downloading = dlProgress?.isActive == true
                        val done = dl?.state == DownloadState.COMPLETED
                        ToolIcon(
                            icon = if (done) Icons.Outlined.DownloadDone else Icons.Outlined.Download,
                            label = when {
                                downloading ->
                                    dlProgress?.percent?.takeIf { it >= 0 }?.let { "$it%" } ?: ""
                                done -> "已下"
                                dl?.state == DownloadState.FAILED -> "重试"
                                dl != null -> "继续"
                                else -> "下载"
                            },
                            description = when {
                                downloading -> "取消下载"
                                done -> "删除下载"
                                else -> "下载"
                            },
                            active = done || downloading,
                            iconSize = 22.dp,
                            onClick = {
                                when {
                                    downloading -> onCancelDownload()
                                    done -> onDeleteDownload()
                                    else -> onDownload()
                                }
                            }
                        )
                    }
                }
            }

            // 倍速弹窗：7 档，点一下选，选完自动关。
            if (speedSheet) {
                AlertDialog(
                    onDismissRequest = { speedSheet = false },
                    title = { Text("播放倍速") },
                    text = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f).forEach { speed ->
                                FilterChip(
                                    selected = state.speed == speed,
                                    onClick = {
                                        onSpeed(speed)
                                        speedSheet = false
                                    },
                                    label = { Text("${speed}×") }
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { speedSheet = false }) { Text("取消") }
                    }
                )
            }

            // 睡眠弹窗：四档倒计时 + 播完本集停 + 关闭。
            if (sleepSheet) {
                AlertDialog(
                    onDismissRequest = { sleepSheet = false },
                    title = { Text("睡眠定时") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(15 to "15 分钟", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟")
                                    .forEach { (minutes, label) ->
                                        FilterChip(
                                            selected = state.sleepMinutes == minutes,
                                            onClick = {
                                                onSleepMinutes(minutes)
                                                sleepSheet = false
                                            },
                                            label = { Text(label) }
                                        )
                                    }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = state.sleepEndOfEpisode,
                                    onClick = {
                                        onSleepEndOfEpisode()
                                        sleepSheet = false
                                    },
                                    label = { Text("播完本集停") }
                                )
                                if (state.sleepRemainingMs != null || state.sleepEndOfEpisode) {
                                    TextButton(onClick = {
                                        onCancelSleep()
                                        sleepSheet = false
                                    }) { Text("关闭定时") }
                                }
                            }
                            if (state.sleepRemainingMs != null) {
                                Text(
                                    "还剩 ${formatSleepRemaining(state.sleepRemainingMs)}，到点自动暂停",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { sleepSheet = false }) { Text("取消") }
                    }
                )
            }

            // 重做 AI 字幕：说清楚代价（整集要重跑一遍），再动手。
            if (confirmRegenerateAsr) {
                val hasTranslation = state.translated.any { it.isNotBlank() }
                AlertDialog(
                    onDismissRequest = { confirmRegenerateAsr = false },
                    title = { Text("重做 AI 字幕") },
                    text = {
                        Text(
                            "删掉这集已有的 AI 字幕" +
                                (if (hasTranslation) "和译文" else "") +
                                "，用当前模型从头重识别一遍。识别过的部分不会再续跑，整集耗时和第一次一样。"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmRegenerateAsr = false
                            onRegenerateAsr()
                        }) { Text("重做") }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmRegenerateAsr = false }) { Text("取消") }
                    }
                )
            }

            // 总结弹窗：可以写自己的要求（例如“只讲结论”“挑刺”），点一下后台整理。
            if (summarySheet) {
                AlertDialog(
                    onDismissRequest = { summarySheet = false },
                    title = {
                        Column {
                            Text("本集总结")
                            Text(
                                episode.title,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 430.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = summaryInput,
                                onValueChange = { summaryInput = it },
                                label = { Text("想让总结侧重什么（可不填）") },
                                placeholder = { Text("例如：只讲结论和能马上做的事；挑出站不住的观点") },
                                minLines = 2,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth()
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    "抓重点" to "",
                                    "讲人话·给动作" to "讲人话，别用术语；最后给我 3 条今天就能做的动作",
                                    "挑刺" to "带着批判看：指出论据薄弱、被夸大的地方，不要只复述",
                                    "按时间线理" to "按节目推进的时间线或话题顺序理一遍，带上关键数字"
                                ).forEach { (label, preset) ->
                                    FilterChip(
                                        selected = summaryInput == preset,
                                        onClick = { summaryInput = preset },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            when (state.summaryStatus) {
                                SummaryStatus.Running -> Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Text(
                                        state.summaryNote.ifBlank { "整理中…" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                SummaryStatus.Ready -> {
                                    HorizontalDivider()
                                    SelectionContainer {
                                        Text(state.summaryText, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text(
                                        "不满意可以改上面的要求，再点一次重新总结",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                SummaryStatus.Error -> Text(
                                    state.summaryError ?: "总结失败，稍后再试",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )

                                SummaryStatus.Idle -> Text(
                                    "长集会先分段提要点、再合成整集，模型慢的话要等几十秒。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = state.summaryStatus != SummaryStatus.Running,
                            onClick = { onSummarize(summaryInput) }
                        ) {
                            Text(if (state.summaryStatus == SummaryStatus.Ready) "重新总结" else "开始总结")
                        }
                    },
                    dismissButton = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 总结出炉后才给「复制」：一键进剪贴板，省得长按拖选。
                            if (state.summaryStatus == SummaryStatus.Ready) {
                                TextButton(onClick = {
                                    clipboard.setText(AnnotatedString(state.summaryText))
                                    Toast.makeText(context, "总结已复制", Toast.LENGTH_SHORT).show()
                                }) {
                                    Icon(
                                        Icons.Outlined.ContentCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("复制")
                                }
                            }
                            TextButton(onClick = { summarySheet = false }) { Text("关闭") }
                        }
                    }
                )
            }

            Spacer(Modifier.height(8.dp))
            HorizontalDivider()

            // 0.4.9：字幕工具条压成**一行**——两个胶囊开关（原文/译文/双语、整句⇄生词）+ 收藏 + 翻译 + 总结。
            // 「字幕」这两个字去掉：下面就是字幕，标题纯占位；腾出的宽度留给开关和固定按钮。
            val ready = state.transcriptStatus == TranscriptStatus.Ready
            val keyword = state.settings.translationMode == TranslationMode.KEYWORD
            val display = state.settings.displayMode
            val originalOnly = display == DisplayMode.ORIGINAL
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (ready) {
                    // 左边只放视图开关（窄屏可横向滑），右边「收藏 / 翻译 / 总结」固定，不会被滚出屏幕。
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        // 组内 18dp，组间也 18dp（原来 2dp，导致竖线把「双语 / Aa」挤成一对）。
                        horizontalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        // 视图档位收成一个循环按钮：原文 → 译文 → 双语 → 回到原文。
                        // 生词模式下也有双语（原句 + 词释义），所以两档各自循环、互不影响。
                        CycleSwitch(
                            label = when (display) {
                                DisplayMode.ORIGINAL -> "原文"
                                DisplayMode.TRANSLATED -> "译文"
                                else -> "双语"
                            },
                            onClick = {
                                // 切视图时字幕行高会变，列表会自己调整位置，很容易被误判成“用户滑走了”；
                                // 直接恢复跟随，省得刚点完开关就冒出「回到本句」。
                                autoFollow = true
                                lastAutoScrollAt = System.currentTimeMillis()
                                when (display) {
                                    DisplayMode.ORIGINAL -> onMode(DisplayMode.TRANSLATED)
                                    DisplayMode.TRANSLATED -> onMode(DisplayMode.BILINGUAL)
                                    else -> onMode(DisplayMode.ORIGINAL)
                                }
                            }
                        )
                        // 两组之间一条 1dp 竖线：左边是「看什么」，右边是「怎么翻」。
                        // 竖线左右各留 18dp（和组内间距一致），不然「双语」会贴着竖线，看着像被挤住。
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(16.dp)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f))
                        )
                        // 翻法也收成一个循环按钮：整句 ⇄ 生词（生词 = 只给词 + 释义）。
                        CycleSwitch(
                            label = if (keyword) "生词" else "整句",
                            onClick = {
                                autoFollow = true
                                lastAutoScrollAt = System.currentTimeMillis()
                                onTranslationMode(
                                    if (keyword) TranslationMode.FULL else TranslationMode.KEYWORD
                                )
                            }
                        )
                    }
                    // 生词模式且已有译文时，工具条上给一个「收藏生词」（把这一集的生词一次收进生词本）。
                    if (keyword && state.translated.any { it.isNotBlank() }) {
                        CompactTextButton(onClick = onCollectAllWords) {
                            Icon(
                                Icons.Outlined.BookmarkAdd,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("收藏生词")
                        }
                    }
                    CompactTextButton(onClick = onTranslate) {
                        Text(if (state.translationStatus == TranslationStatus.Loading) "停止" else "翻译")
                    }
                    CompactTextButton(
                        onClick = {
                            summaryInput = state.summaryPrompt
                            onLoadSummary()
                            summarySheet = true
                        }
                    ) { Text("总结") }
                    // AI 字幕跑完之后错句改不动（识别只会断点续跑）；给一个重做入口，
                    // 确认后删库里的旧字幕、清旧译文，再从 0 重识别。
                    if (state.transcriptSource == TranscriptSource.ASR &&
                        state.asrPhase != AsrPhase.RUNNING &&
                        state.asrPhase != AsrPhase.DOWNLOADING_MODEL
                    ) {
                        CompactTextButton(onClick = { confirmRegenerateAsr = true }) {
                            Text("重做")
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }

            // 识别挂在别的集上（典型场景：这集播完自动接了下一集，老那集还在转写）：
            // 上面一条细进度，随时能取消，不至于「点了没反应」。
            if (state.asrRunningEpisodeId.isNotBlank() &&
                state.asrRunningEpisodeId != state.currentEpisode?.id
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "正在给《${state.asrRunningTitle.ifBlank { "另一集" }}》生成 AI 字幕" +
                                " · ${(state.asrRunningProgress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onCancelAsr) {
                            Text("取消", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            // 当前这集正在识别：续跑时字幕里已经有一半内容，Empty 分支里那条进度根本看不见，
            // 用户会以为点了没反应。这里单独给一条，带百分比和已识别到的位置。
            val localAsrBusy = state.asrPhase == AsrPhase.PREPARING ||
                state.asrPhase == AsrPhase.RUNNING ||
                state.asrPhase == AsrPhase.DOWNLOADING_MODEL
            if (localAsrBusy && state.cues.isNotEmpty() &&
                state.asrRunningEpisodeId.isNotBlank() &&
                state.asrRunningEpisodeId == state.currentEpisode?.id
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            when (state.asrPhase) {
                                AsrPhase.PREPARING -> "正在准备识别…"
                                AsrPhase.DOWNLOADING_MODEL ->
                                    if (state.asrExtracting) "模型下载完了，正在解压…"
                                    else "正在下载识别模型… ${(state.asrProgress * 100).toInt()}%"
                                else -> buildString {
                                    append("正在生成 AI 字幕… ${(state.asrProgress * 100).toInt()}%")
                                    if (state.asrAnalyzedMs > 0) {
                                        append(" · 已到 ${formatTime(state.asrAnalyzedMs)}")
                                        if (state.asrTotalMs > 0) append(" / ${formatTime(state.asrTotalMs)}")
                                    }
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onCancelAsr) {
                            Text("取消", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            // 半截字幕提示：上次识别被打断（取消/被杀），后面还有没转写的部分，可以接着跑。
            if (state.transcriptStatus == TranscriptStatus.Ready &&
                state.transcriptSource == TranscriptSource.ASR &&
                !state.asrComplete && state.asrTotalMs > 0 &&
                !localAsrBusy
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.10f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "上次只识别到 ${formatTime(state.asrAnalyzedMs)}，" +
                                "后面 ${formatTime(state.asrTotalMs - state.asrAnalyzedMs)} 还没转写",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onStartAsr) {
                            Text("接着生成", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            // 翻译费用预估先不显示：单价表没覆盖到的模型给不出有意义的价格，占一行反而碍眼。

            // 生词本：收词结果提示（点一下关掉）
            state.wordCollectHint?.let { hint ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .clickable { onDismissWordHint() }
                ) {
                    Text(
                        hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            // 视图切换已经收进上面一行里的两个胶囊，这里不再单起一排 chip。

            when (state.transcriptStatus) {
                TranscriptStatus.Empty, TranscriptStatus.Error, TranscriptStatus.Idle -> {
                    // 注意：Column 里的子项不能用 fillMaxSize（会按整屏高度排，超出屏幕叠到控制条上）。
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                if (state.transcriptStatus == TranscriptStatus.Empty)
                                    "这一集没有提供官方字幕。"
                                else if (state.transcriptStatus == TranscriptStatus.Error)
                                    "字幕加载失败，点返回重进可重试。"
                                else "…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            // 0.4.0 本机 ASR 入口：无官方字幕时可现场生成，识别在前台 Service 里跑。
                            if (state.transcriptStatus == TranscriptStatus.Empty) {
                                Spacer(Modifier.height(16.dp))
                                when (state.asrPhase) {
                                    AsrPhase.PREPARING -> {
                                        Text("正在准备识别…", style = MaterialTheme.typography.bodySmall)
                                        Spacer(Modifier.height(8.dp))
                                        TextButton(onClick = onCancelAsr) { Text("取消") }
                                    }
                                    AsrPhase.RUNNING -> {
                                        Text(
                                            "正在生成 AI 字幕… ${(state.asrProgress * 100).toInt()}%",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        TextButton(onClick = onCancelAsr) { Text("取消生成") }
                                    }
                                    AsrPhase.DOWNLOADING_MODEL -> {
                                        Text(
                                            if (state.asrExtracting) "模型下载完了，正在解压…（第一次要一两分钟）"
                                            else "正在下载识别模型… ${(state.asrProgress * 100).toInt()}%",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        TextButton(onClick = onCancelAsr) { Text("取消下载") }
                                    }
                                    AsrPhase.ERROR -> {
                                        Text(
                                            "AI 字幕生成失败：${state.asrError ?: "未知错误"}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Button(onClick = onStartAsr) { Text("重新生成 AI 字幕") }
                                    }
                                    else -> {
                                        Button(onClick = onStartAsr) { Text("生成 AI 字幕") }
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            "AI 字幕·可能有错",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                TranscriptStatus.Loading -> {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("正在拉取字幕…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                TranscriptStatus.Ready -> {
                    val activeIndex = state.cues.indexOfLast { it.startMs <= state.positionMs }
                    var programmatic by remember { mutableStateOf(false) }

                    // 播放推进到新句时把当前句滚进视野；用户手动滑动后停止跟随，点「回到当前句」恢复。
                    // 程序滚动会有一小段惯性，scrollToItem 返回后 isScrollInProgress 还没落，得留个缓冲再解除，
                    // 否则一进页面就被误判成“用户滑过”，立刻冒出「回到当前句」。
                    LaunchedEffect(activeIndex, autoFollow) {
                        if (!autoFollow || activeIndex < 0 || state.cues.isEmpty()) return@LaunchedEffect
                        val target = (activeIndex - 1).coerceAtLeast(0)
                        if (target != listState.firstVisibleItemIndex) {
                            programmatic = true
                            lastAutoScrollAt = System.currentTimeMillis()
                            listState.scrollToItem(target)
                            delay(250)
                            programmatic = false
                        }
                    }
                    LaunchedEffect(listState.isScrollInProgress, lastAutoScrollAt) {
                        // 1.2 秒内的滚动都算“自动/布局引发”，不摘掉跟随；之后才算用户手动滑。
                        if (listState.isScrollInProgress &&
                            !programmatic &&
                            System.currentTimeMillis() - lastAutoScrollAt > 1200
                        ) autoFollow = false
                    }

                    Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        itemsIndexed(state.cues) { index, cue ->
                            val active = index == activeIndex
                            Surface(
                                onClick = { onSeek(cue.startMs) },
                                color = if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.background,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(modifier = Modifier.padding(8.dp)) {
                                    Text(
                                        formatTime(cue.startMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(56.dp)
                                    )
                                    val translation = state.translated.getOrNull(index).orEmpty()
                                    val mode = state.settings.displayMode
                                    Column(modifier = Modifier.weight(1f)) {
                                        val keywordMode = state.settings.translationMode == TranslationMode.KEYWORD
                                        // 生词模式下原句永远保留：生词离开句子就没法跟读了。
                                        if (mode != DisplayMode.TRANSLATED || translation.isBlank() || keywordMode) {
                                            Text(
                                                cue.text,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                                            )
                                        }
                                        if (translation.isNotBlank() &&
                                            (mode != DisplayMode.ORIGINAL || keywordMode)
                                        ) {
                                            Spacer(Modifier.height(2.dp))
                                            if (state.settings.translationMode == TranslationMode.KEYWORD) {
                                                // 关键词模式：每条生词做成可点的词片，点一下收/取消。
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    KeywordParser.parseLine(translation).forEach { w ->
                                                        val collected = state.collectedWords
                                                            .contains(w.word.lowercase())
                                                        val tint = if (collected)
                                                            MaterialTheme.colorScheme.primary
                                                        else MaterialTheme.colorScheme.secondary
                                                        Text(
                                                            text = buildString {
                                                                append(w.word)
                                                                if (w.ipa.isNotBlank()) append(' ').append(w.ipa)
                                                                append("  ").append(w.gloss)
                                                            },
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = tint,
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(6.dp))
                                                                .clickable {
                                                                    onToggleWord(w.word, w.pos, w.ipa, w.gloss, index)
                                                                }
                                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                                        )
                                                    }
                                                }
                                            } else {
                                                Text(
                                                    translation,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 手动滑过字幕就不再自动跟随；这时在字幕区底部浮出「回到当前句」，
                    // 而不是塞回工具条（大字号下它会把「总结」挤出屏幕）。
                    if (!autoFollow) {
                        Surface(
                            onClick = { autoFollow = true },
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 12.dp, bottom = 12.dp)
                        ) {
                            Text(
                                "回到本句",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
}

/** 倍速显示：整数去掉小数点（2×），其余保留两位（1.25×）。 */
private fun formatSpeedLabel(speed: Float): String =
    if (speed % 1f == 0f) "${speed.toInt()}×" else "${speed}×"

/**
 * 档位循环按钮：显示当前档（原文 / 译文 / 双语；整句 / 生词），右边一个「⇄」表示点一下切下一档。
 * 三档挤在工具条上太占宽度，收成一个按钮后整行宽松很多。
 */
@Composable
private fun CycleSwitch(label: String, onClick: () -> Unit) {
    val tint = MaterialTheme.colorScheme.primary
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 4.dp)
            .semantics { contentDescription = label }
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = tint,
            maxLines = 1
        )
        Icon(
            Icons.Outlined.SwapHoriz,
            contentDescription = null,
            tint = tint.copy(alpha = 0.75f),
            modifier = Modifier
                .padding(start = 2.dp)
                .size(14.dp)
        )
    }
}

/** 工具条上的紧凑文字按钮：比默认 TextButton 少一圈内边距，一行塞得下更多档。 */
@Composable
private fun CompactTextButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        content()
    }
}

/** 控制行里的小工具按钮：图标 + 下面一行小字（无内容时留空占位，保证高度一致）。 */
@Composable
private fun ToolIcon(
    icon: ImageVector,
    label: String,
    description: String,
    active: Boolean,
    iconSize: Dp = 20.dp,
    onClick: () -> Unit
) {
    val tint = if (active) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .width(46.dp)
            .height(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(iconSize), tint = tint)
        Text(
            text = label.ifBlank { " " },
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1
        )
    }
}

/** 下载行用的短字节数（KB/MB 一位小数），与 UpdateScreen 的 formatBytes 同款口径。 */
private fun formatBytesShort(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
}


/** 从 Compose 的 Context（常被 ContextWrapper 包着）里找到宿主 Activity。 */
private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? Activity
}