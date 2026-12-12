package app.mocast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mocast.data.RecommendedShow
import app.mocast.data.RecommendedShows
import app.mocast.net.PodcastSearch

/**
 * 推荐节目页：顶部一条紧凑搜索条（搜 iTunes，做法同 Mosi）+ 下方手挑节目。
 *
 * 卡片统一成「44dp 方块 + 两行文字 + 右侧小按钮」的紧凑行，和首页节目卡同一套尺寸感；
 * 按钮只在能点的时候才长成按钮，已订阅就是一行浅灰字，不占视觉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecommendedScreen(
    state: UiState,
    onBack: () -> Unit,
    onSubscribe: (String) -> Unit,
    onQuery: (String) -> Unit,
    onSearch: (String) -> Unit,
    onClearSearch: () -> Unit
) {
    val subscribed = state.shows.map { it.feedUrl.trim() }.toSet()
    var input by remember { mutableStateOf(state.searchQuery) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    // 只有真的搜过（有结果、正在搜、或报错）才切成结果模式；光在输入框里打字时，
    // 下面的手挑节目照旧留着，别让页面一下变空。
    val resultMode = state.searching || state.searchResults.isNotEmpty() || state.searchError != null

    fun submit() {
        if (input.isBlank()) return
        keyboard?.hide()
        onSearch(input)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("推荐节目") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                SearchBar(
                    input = input,
                    searching = state.searching,
                    focus = focus,
                    onInput = {
                        input = it
                        onQuery(it)
                    },
                    onSubmit = { submit() },
                    onClear = {
                        input = ""
                        onClearSearch()
                    }
                )
            }

            if (state.searching) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "正在搜 iTunes…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            state.searchError?.let { message ->
                item {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp)
                    )
                }
            }

            if (state.searchResults.isNotEmpty()) {
                item { SectionLabel("搜到 ${state.searchResults.size} 个") }
                items(state.searchResults, key = { it.feedUrl }) { hit ->
                    ResultRow(
                        artwork = hit.artwork,
                        title = hit.title,
                        subtitle = buildString {
                            append(hit.author.ifBlank { "未知作者" })
                            if (hit.episodes > 0) append(" · ${hit.episodes} 集")
                        },
                        subscribed = hit.feedUrl.trim() in subscribed,
                        subscribing = state.subscribingFeedUrl == hit.feedUrl,
                        onSubscribe = { onSubscribe(hit.feedUrl) }
                    )
                }
            }

            if (!resultMode) {
                item { SectionLabel("手工挑选") }
                items(RecommendedShows.all, key = { it.feedUrl }) { show ->
                    RecommendedRow(
                        show = show,
                        subscribed = show.feedUrl.trim() in subscribed,
                        subscribing = state.subscribingFeedUrl == show.feedUrl,
                        onSubscribe = { onSubscribe(show.feedUrl) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchBar(
    input: String,
    searching: Boolean,
    focus: FocusRequester,
    onInput: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    // 整条就是一个 BasicTextField（图标、占位、清空、搜索都塞进 decorationBox）。
    // 之前用 Surface + clickable 包着输入框，点下去焦点会被外层容器抢走，键盘闪一下就没了。
    BasicTextField(
        value = input,
        onValueChange = onInput,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.surfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(22.dp))
            .focusRequester(focus),
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(Modifier.width(14.dp))
                Icon(
                    Icons.Outlined.Search,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (input.isEmpty()) {
                        Text(
                            "搜节目名，比如 忽左忽右",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    innerTextField()
                }
                if (input.isNotEmpty()) {
                    IconButton(
                        onClick = onClear,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "清空",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onSubmit,
                    enabled = input.isNotBlank() && !searching,
                    modifier = Modifier.size(38.dp)
                ) {
                    if (searching) {
                        CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowForward,
                            contentDescription = "搜索",
                            tint = if (input.isNotBlank()) colors.primary
                            else colors.onSurfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
            }
        }
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp)
    )
}

/** 搜索结果行：封面 + 节目名 + 作者/集数 + 右侧订阅。 */
@Composable
private fun ResultRow(
    artwork: String,
    title: String,
    subtitle: String,
    subscribed: Boolean,
    subscribing: Boolean,
    onSubscribe: () -> Unit
) {
    RowCard {
        Cover(artwork, 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(10.dp))
        SubscribeAction(subscribed, subscribing, onSubscribe)
    }
}

/** 手挑节目卡：名字 + 分类角标 + 完整简介 + 底部来源和订阅（只有按钮缩小）。 */
@Composable
private fun RecommendedRow(
    show: RecommendedShow,
    subscribed: Boolean,
    subscribing: Boolean,
    onSubscribe: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    show.name,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.primary.copy(alpha = 0.14f)
                ) {
                    Text(
                        show.category,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            // 简介不截断：订阅前就靠这段话判断值不值得订。
            Text(
                show.blurb,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    show.source,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                SubscribeAction(subscribed, subscribing, onSubscribe)
            }
        }
    }
}

@Composable
private fun RowCard(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

/** 订阅动作：只有按钮本身缩小（32dp 小胶囊），状态和原来一样。 */
@Composable
private fun SubscribeAction(subscribed: Boolean, subscribing: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = !subscribed && !subscribing,
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
        modifier = Modifier.height(32.dp)
    ) {
        if (subscribing) {
            CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
        } else {
            Text(
                if (subscribed) "已订阅" else "订阅",
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}
