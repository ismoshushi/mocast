package app.mocast.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mocast.data.Episode
import kotlinx.coroutines.launch

/**
 * 「稍后听」底部弹层（替代原来的队列弹窗）。
 *
 * 用的是 M3 的 ModalBottomSheet，和「添加」菜单、升级卡同一套弹层样式：
 * 下滑关闭、点遮罩关闭、返回键关闭都交给它。
 * 顶部两个页签可切换列表：
 * - 稍后听：待听队列（Room 持久化），可上移/下移调顺序、移出、清空、点播；
 * - 最近听过：已听或听到一半的单集，按最近一次收听时间倒序，点一行接着听。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListenLaterSheet(
    state: UiState,
    onDismiss: () -> Unit,
    onPlay: (Episode) -> Unit,
    onMoveUp: (Episode) -> Unit,
    onMoveDown: (Episode) -> Unit,
    onRemove: (Episode) -> Unit,
    onClear: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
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
            TabRow(
                selectedTabIndex = tab,
                containerColor = Color.Transparent,
                contentColor = colors.primary
            ) {
                Tab(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    text = { Text("稍后听（${state.queue.size}）") }
                )
                Tab(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    text = { Text("最近听过（${state.recentListened.size}）") }
                )
            }

            if (tab == 0) {
                if (state.queue.isEmpty()) {
                    EmptyListHint("还没有加入稍后听的单集。在节目里点单集右侧「⋮」，选「稍后听」。")
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 8.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "播完当前这集，接着按顺序播这里",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onClear) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("清空")
                        }
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        contentPadding = PaddingValues(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        itemsIndexed(state.queue, key = { _, episode -> episode.id }) { index, episode ->
                            EpisodeRow(
                                episode = episode,
                                showTitle = showTitleOf(state, episode),
                                onClick = { go { onPlay(episode) } },
                                trailing = {
                                    IconButton(
                                        onClick = { onMoveUp(episode) },
                                        enabled = index > 0
                                    ) {
                                        Icon(Icons.Default.ArrowUpward, contentDescription = "上移")
                                    }
                                    IconButton(
                                        onClick = { onMoveDown(episode) },
                                        enabled = index < state.queue.size - 1
                                    ) {
                                        Icon(Icons.Default.ArrowDownward, contentDescription = "下移")
                                    }
                                    IconButton(onClick = { onRemove(episode) }) {
                                        Icon(Icons.Default.Close, contentDescription = "移出稍后听")
                                    }
                                }
                            )
                        }
                    }
                }
            } else {
                if (state.recentListened.isEmpty()) {
                    EmptyListHint("还没有听过的单集。")
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        itemsIndexed(state.recentListened, key = { _, episode -> episode.id }) { _, episode ->
                            EpisodeRow(
                                episode = episode,
                                showTitle = showTitleOf(state, episode),
                                onClick = { go { onPlay(episode) } },
                                trailing = {
                                    Icon(
                                        Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyListHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 28.dp)
    )
}

/** 列表行：每集标题 + 所属节目与时长，点击播；trailing 由两个页签各自给操作按钮。 */
@Composable
private fun EpisodeRow(
    episode: Episode,
    showTitle: String,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                episode.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            val meta = buildString {
                if (showTitle.isNotBlank()) append(showTitle)
                val duration = formatDuration(episode.durationSec)
                if (duration.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(duration)
                }
            }
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        trailing()
    }
}

private fun showTitleOf(state: UiState, episode: Episode): String =
    state.shows.firstOrNull { it.id == episode.showId }?.title.orEmpty()