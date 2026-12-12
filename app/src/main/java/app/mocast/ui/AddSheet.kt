package app.mocast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 首页右上角「+」弹出的底部菜单。
 *
 * 用的是 M3 的 ModalBottomSheet：下滑关闭、点遮罩关闭、返回键关闭都由它接管，
 * 和 App 里其它弹层（AlertDialog / 下拉菜单）一样是系统标准交互，不再自绘遮罩和拖动条。
 * 配色跟卡片同一套：surfaceVariant 面板 + outlineVariant 分隔线 + onSurfaceVariant 次级文字。
 *
 * 四个入口对应已有能力，不新造逻辑：
 * - 本地导入播客 → 系统文件选择器读 OPML
 * - 打开本地音频 → 系统文件选择器挑手机里的音频
 * - 添加播客     → 现有的「添加订阅」对话框
 * - 发现节目     → 现有的推荐页
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddSheet(
    onDismiss: () -> Unit,
    onImportLocal: () -> Unit,
    onOpenLocalAudio: () -> Unit,
    onAddPodcast: () -> Unit,
    onDiscover: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // 先让面板滑下去，再执行动作，避免点了之后画面硬跳。
    val go: (() -> Unit) -> Unit = { action ->
        scope.launch {
            runCatching { sheetState.hide() }
            action()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surfaceVariant,
        contentColor = colors.onSurface,
        scrimColor = Color.Black.copy(alpha = 0.5f),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) }
    ) {
        Column(Modifier.navigationBarsPadding()) {
            Text(
                "添加",
                style = MaterialTheme.typography.titleMedium,
                color = colors.onSurface,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 6.dp)
            )
            AddRow(
                icon = Icons.Outlined.FileOpen,
                title = "本地导入播客",
                subtitle = "OPML · 从文件导入订阅",
                onClick = { go(onImportLocal) }
            )
            AddRow(
                icon = Icons.Outlined.MusicNote,
                title = "打开本地音频",
                subtitle = "MP3 · M4A · AAC · OGG · WAV",
                onClick = { go(onOpenLocalAudio) }
            )
            AddRow(
                icon = Icons.Outlined.Link,
                title = "添加播客",
                subtitle = "RSS · Apple Podcasts · YouTube · 小宇宙",
                onClick = { go(onAddPodcast) }
            )
            AddRow(
                icon = Icons.Outlined.Explore,
                title = "发现节目",
                subtitle = "精选推荐，点一个订阅一个",
                onClick = { go(onDiscover) }
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun AddRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .background(colors.onSurface.copy(alpha = 0.06f), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
        HorizontalDivider(
            color = colors.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(start = 66.dp)
        )
    }
}
