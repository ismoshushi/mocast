package app.mocast.ui

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.delay

@Composable
fun AppRoot(vm: AppViewModel) {
    val state by vm.ui.collectAsStateWithLifecycle()
    // 首页右上角「+」的底部菜单（本地导入 / 添加播客 / 发现节目）。
    var addSheet by remember { mutableStateOf(false) }

    // 0.4.0 P0 收尾：OPML 导入（系统文件选择器）与导出（SAF 保存文件）。
    // 导入的 Uri 直接交给 ViewModel 读；导出先由 ViewModel 备好文本，再弹保存框。
    val importOpmlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> if (uri != null) vm.importOpmlUri(uri) }
    // 本地音频：MP3/M4A/AAC/OGG/WAV 都按 audio/* 过滤，选完直接进「本地文件」并播放。
    val openLocalAudioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> if (uri != null) vm.openLocalAudio(listOf(uri)) }
    val exportOpmlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/xml")
    ) { uri ->
        if (uri != null) vm.writeOpmlExport(uri) else vm.consumeOpmlExport()
    }
    LaunchedEffect(state.opmlExportText) {
        if (state.opmlExportText != null) {
            exportOpmlLauncher.launch("mocast-subscriptions.opml")
        }
    }

    // 生词本导出：把 TSV 写到 files/share/，再走系统分享（Anki / 任意能收文件的 App）。
    // 同时塞一份纯文本进 extra，微信、邮件这类只认文字的接收方也能落地。
    val context = LocalContext.current
    LaunchedEffect(state.wordBookExport) {
        val export = state.wordBookExport ?: return@LaunchedEffect
        runCatching {
            val dir = File(context.filesDir, "share").apply { mkdirs() }
            val file = File(dir, export.fileName)
            file.writeText(export.text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, export.text)
                putExtra(Intent.EXTRA_SUBJECT, "MoCast 生词本 ${export.fileName}")
                clipData = ClipData.newRawUri("MoCast 生词本", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "导出到 Anki 或其他应用"))
        }
        vm.consumeWordBookExport()
    }

    MoCastTheme(state.settings.themeMode) {
        BackHandler(enabled = state.screen != Screen.Home) { vm.back() }

        Box(Modifier.fillMaxSize()) {
            // 迷你播放条：只在首页和节目详情页常驻。设置/关于等页面要整屏看内容，
            // 播放条浮在上面对它们没意义，还压字，直接不显示。
            val showMiniPlayer = state.currentEpisode != null &&
                (state.screen == Screen.Home || state.screen is Screen.ShowDetail)
            when (val screen = state.screen) {
                Screen.Home -> HomeScreen(
                    state = state,
                    onAddClick = { addSheet = true },
                    onDismissAdd = vm::dismissAddDialog,
                    onSubmit = vm::addSubscription,
                    onOpenShow = vm::openShow,
                    onSettings = vm::openSettings,
                    onOpenQueue = vm::openQueueDialog,
                    showMiniPlayer = showMiniPlayer
                )

                Screen.Settings -> SettingsScreen(
                    state = state,
                    onBack = vm::back,
                    onOpenTranslation = vm::openTranslation,
                    onOpenAbout = vm::openAbout,
                    onThemeMode = vm::setThemeMode,
                    onSaveSettings = vm::saveSettings,
                    onSpeed = vm::setSpeed,
                    onDownloadModel = vm::downloadAsrModel,
                    onDeleteModel = vm::deleteAsrModel,
                    onCancelModelDownload = vm::cancelAsrModelDownload,
                    onImportOpml = { importOpmlLauncher.launch("*/*") },
                    onExportOpml = vm::prepareOpmlExport,
                    opmlImportSummary = state.opmlImportSummary,
                    onDismissOpmlSummary = vm::dismissOpmlSummary,
                    onKeywordLevel = vm::setKeywordLevel,
                    onOpenRecommended = vm::openRecommended,
                    onOpenStats = vm::openStats,
                    onOpenWordBook = vm::openWordBook
                )

                Screen.Recommended -> RecommendedScreen(
                    state = state,
                    onBack = vm::back,
                    onSubscribe = vm::subscribeRecommended,
                    onQuery = vm::setSearchQuery,
                    onSearch = vm::searchPodcasts,
                    onClearSearch = vm::clearSearch
                )

                Screen.Stats -> StatsScreen(
                    stats = state.stats,
                    onBack = vm::back
                )

                Screen.WordBook -> WordBookScreen(
                    state = state,
                    onBack = vm::back,
                    onQuery = vm::setWordBookQuery,
                    onFilter = vm::setWordBookFilter,
                    onToggleMastered = vm::toggleWordMasteredFromBook,
                    onDelete = vm::deleteWordFromBook,
                    onStartReview = vm::startWordReview,
                    onReveal = vm::revealWordReview,
                    onAnswer = vm::answerWordReview,
                    onExitReview = vm::exitWordReview,
                    onExport = vm::prepareWordBookExport,
                    onHint = vm::showHint
                )

                Screen.Translation -> TranslationScreen(
                    settings = state.settings,
                    onBack = vm::back,
                    onSave = vm::saveSettings,
                    onTestConnection = vm::testConnection,
                    testRunning = state.testRunning,
                    testResult = state.testResult,
                    testOk = state.testOk,
                    onClearTestResult = vm::clearTestResult
                )

                Screen.About -> AboutScreen(
                    state = state,
                    onBack = vm::back,
                    onCheck = vm::checkUpdate,
                    onDownload = vm::downloadUpdate,
                    onInstall = vm::installUpdate,
                    canInstall = vm::canInstallUpdate
                )

                is Screen.ShowDetail -> ShowScreen(
                    state = state,
                    onBack = vm::back,
                    onRefresh = { vm.refresh(screen.showId) },
                    onOpenEpisode = vm::openEpisode,
                    onDelete = { vm.requestDelete(screen.showId) },
                    onConfirmDelete = vm::confirmDelete,
                    onCancelDelete = vm::cancelDelete,
                    onDownload = vm::downloadEpisode,
                    onCancelDownload = { episode -> vm.cancelDownload(episode.id) },
                    onDeleteDownload = { episode -> vm.deleteDownload(episode.id) },
                    onEnqueue = vm::enqueueEpisode,
                    onTogglePlayed = vm::togglePlayed,
                    onToggleUnplayedOnly = vm::toggleUnplayedOnly,
                    onDeleteEpisode = vm::deleteLocalEpisode,
                    onClearAsr = { episode -> vm.clearAsr(episode.id) },
                    showMiniPlayer = showMiniPlayer
                )

                is Screen.Player -> PlayerScreen(
                    state = state,
                    player = vm.player,
                    onBack = vm::back,
                    onTogglePlay = vm::togglePlay,
                    onSeek = vm::seekTo,
                    onSeekBy = vm::seekBy,
                    onSpeed = vm::setSpeed,
                    onTranslate = vm::translateCurrent,
                    onMode = vm::setDisplayMode,
                    onToggleVideoMode = vm::toggleVideoMode,
                    onSelectAudioLanguage = vm::setYoutubeAudioLanguage,
                    onDownload = { state.currentEpisode?.let { vm.downloadEpisode(it) } },
                    onCancelDownload = { state.currentEpisode?.let { vm.cancelDownload(it.id) } },
                    onDeleteDownload = { state.currentEpisode?.let { vm.deleteDownload(it.id) } },
                    onStartAsr = vm::startAsr,
                    onCancelAsr = vm::cancelAsr,
                    onRegenerateAsr = { state.currentEpisode?.let { vm.clearAsr(it.id, restart = true) } },
                    onSleepMinutes = vm::setSleepMinutes,
                    onSleepEndOfEpisode = vm::setSleepEndOfEpisode,
                    onCancelSleep = vm::cancelSleep,
                    onToggleWord = { word, pos, ipa, gloss, cueIndex ->
                        vm.toggleCollectedWord(word, pos, ipa, gloss, cueIndex)
                    },
                    onCollectAllWords = vm::collectAllWordsInEpisode,
                    onTranslationMode = vm::setPlayerTranslationMode,
                    onLoadSummary = vm::loadLastSummary,
                    onSummarize = vm::summarize,
                    onDismissWordHint = vm::clearWordCollectHint
                )
            }

            // 底部常驻区：播放条是一张浮起的圆角卡片，抬到系统导航条之上，
            // 不再贴着屏幕最下沿被手势条切掉一截。
            if (showMiniPlayer) {
                MiniPlayer(
                    state = state,
                    onOpenPlayer = vm::openPlayer,
                    onTogglePlay = vm::togglePlay,
                    onOpenQueue = vm::openQueueDialog,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp)
                )
            }

            if (state.queueDialog) {
                ListenLaterSheet(
                    state = state,
                    onDismiss = vm::dismissQueueDialog,
                    onPlay = { episode ->
                        vm.dismissQueueDialog()
                        vm.openEpisode(episode)
                    },
                    onMoveUp = { episode -> vm.moveQueue(episode.id, up = true) },
                    onMoveDown = { episode -> vm.moveQueue(episode.id, up = false) },
                    onRemove = { episode -> vm.removeFromQueue(episode.id) },
                    onClear = vm::clearQueue
                )
            }

            state.error?.let { message ->
                LaunchedEffect(message) {
                    delay(4000)
                    vm.consumeError()
                }
                Surface(
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shape = RoundedCornerShape(20.dp),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        // 播放条在时把提示往上顶：卡片 64dp + 上下边距。
                        .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = if (showMiniPlayer) 92.dp else 20.dp)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = vm::consumeError) { Text("知道了") }
                    }
                }
            }

            if (addSheet) {
                AddSheet(
                    onDismiss = { addSheet = false },
                    onImportLocal = {
                        addSheet = false
                        importOpmlLauncher.launch("*/*")
                    },
                    onOpenLocalAudio = {
                        addSheet = false
                        openLocalAudioLauncher.launch("audio/*")
                    },
                    onAddPodcast = {
                        addSheet = false
                        vm.openAddDialog()
                    },
                    onDiscover = {
                        addSheet = false
                        vm.openRecommended()
                    }
                )
            }

            // 启动自检到新版时弹的底部升级卡。
            state.updatePrompt?.let { info ->
                UpdateSheet(
                    info = info,
                    state = state.update,
                    expanded = state.updatePromptExpanded,
                    onToggleExpand = vm::toggleUpdatePromptExpanded,
                    onUpdate = vm::downloadUpdate,
                    onInstall = vm::installUpdate,
                    onLater = vm::dismissUpdatePrompt,
                    onSkip = vm::skipUpdateVersion,
                    canInstall = vm::canInstallUpdate,
                    onDismiss = vm::dismissUpdatePrompt
                )
            }
        }
    }
}
