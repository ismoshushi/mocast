package app.mocast.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.mocast.update.UpdateInfo
import app.mocast.update.UpdateState

/**
 * 打开 App 时查到新版的底部升级卡。
 *
 * 结构照涛声：标题「MoCast 0.5.0 来了」+ 一行「完整安装包 · 47.9 MB」+ 更新说明（可展开），
 * 底部「立即更新 / 稍后 / 跳过这个版本」。下载进度直接长在这张卡里，不跳页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(
    info: UpdateInfo,
    state: UpdateState,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onUpdate: () -> Unit,
    onInstall: () -> Unit,
    onLater: () -> Unit,
    onSkip: () -> Unit,
    canInstall: () -> Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // 从系统「允许安装应用」回来时重新判断一次权限
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { resumed++; onPauseOrDispose {} }
    val canInstallNow = remember(resumed, state) { canInstall() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, bottom = 20.dp)
        ) {
            Text(
                "MoCast ${info.versionName} 来了",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (info.sizeBytes > 0) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "完整安装包 · ${formatMb(info.sizeBytes)}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (info.notes.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                val lines = info.notes.lines().filter { it.isNotBlank() }
                val shown = if (expanded) lines else lines.take(COLLAPSED_LINES)
                Column(
                    Modifier
                        .heightIn(max = 240.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        shown.joinToString("\n"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (lines.size > COLLAPSED_LINES) {
                    TextButton(
                        onClick = onToggleExpand,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                    ) {
                        Text(
                            if (expanded) "收起" else "展开全部更新内容",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            val downloading = state as? UpdateState.Downloading
            if (downloading != null) {
                Spacer(Modifier.height(12.dp))
                val fraction = if (downloading.totalBytes > 0) {
                    downloading.doneBytes.toFloat() / downloading.totalBytes
                } else {
                    0f
                }
                DownloadBar(fraction)
                Spacer(Modifier.height(6.dp))
                Text(
                    "正在下载 ${formatMb(downloading.doneBytes)} / ${formatMb(downloading.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (state is UpdateState.Failed) {
                Spacer(Modifier.height(12.dp))
                Text(
                    state.message,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (state is UpdateState.Installing) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "请在系统弹窗里点「更新」或「继续安装」",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val primaryLabel = when {
                    downloading != null -> "下载中…"
                    state is UpdateState.Ready && !canInstallNow -> "去允许安装"
                    state is UpdateState.Ready -> "安装"
                    state is UpdateState.Installing -> "安装中…"
                    state is UpdateState.Failed && state.info != null -> "重试下载"
                    else -> "立即更新"
                }
                Button(
                    onClick = {
                        when {
                            downloading != null || state is UpdateState.Installing -> Unit
                            state is UpdateState.Ready && !canInstallNow -> runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                            state is UpdateState.Ready -> onInstall()
                            else -> onUpdate()
                        }
                    },
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.weight(1f)
                ) { Text(primaryLabel) }

                Spacer(Modifier.width(10.dp))
                TextButton(onClick = onLater) {
                    Text("稍后", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(
                onClick = onSkip,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
            ) {
                Text(
                    "跳过这个版本",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DownloadBar(fraction: Float) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
    }
}

private val COLLAPSED_LINES = 4

private fun formatMb(bytes: Long): String {
    if (bytes <= 0) return "0 MB"
    val mb = 1024.0 * 1024
    return "%.1f MB".format(bytes / mb)
}
