package app.mocast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mocast.speech.WordSpeaker

/**
 * 生词本页（0.5）。
 *
 * 两种形态共用一页：
 * - 列表：搜索 + 三个筛选 + 每个词一张卡（词/音标/词性释义/例句），右上角勾掌握、删词
 * - 复习：只抽「未掌握」的词，一张卡先看词、点开看释义，再答认识/不认识
 *
 * 数据全部来自本机 words / word_senses 两张表；导出走系统分享，给 Anki 喂 TSV。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordBookScreen(
    state: UiState,
    onBack: () -> Unit,
    onQuery: (String) -> Unit,
    onFilter: (WordFilter) -> Unit,
    onToggleMastered: (String) -> Unit,
    onDelete: (String) -> Unit,
    onStartReview: () -> Unit,
    onReveal: () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onExitReview: () -> Unit,
    onExport: () -> Unit,
    /** 一句轻提示（系统没装英文语音时告诉用户怎么办）。 */
    onHint: (String) -> Unit = {}
) {
    val book = state.wordBook
    // 系统 TTS：只活在这一页，离开就 shutdown，别让引擎在后台占着音频焦点
    val context = LocalContext.current
    var speakerState by remember { mutableStateOf(WordSpeaker.State.INIT) }
    val speaker = remember {
        WordSpeaker(context) { speakerState = it }
    }
    DisposableEffect(speaker) {
        onDispose { speaker.shutdown() }
    }
    val speakWord: (String) -> Unit = { word ->
        if (!speaker.speak(word)) {
            onHint(
                when (speakerState) {
                    WordSpeaker.State.MISSING -> "系统里没有英文语音包，去「设置 → 无障碍/语音」装一个英文 TTS 再试"
                    WordSpeaker.State.INIT -> "语音引擎还在启动，稍等一下再点"
                    WordSpeaker.State.READY -> "这次没读出来，再点一下试试"
                }
            )
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(if (book.reviewing) "复习" else "生词本") },
                navigationIcon = {
                    IconButton(onClick = { if (book.reviewing) onExitReview() else onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (!book.reviewing) {
                        TextButton(onClick = onExport, enabled = book.entries.isNotEmpty()) {
                            Text("导出")
                        }
                        TextButton(onClick = onStartReview, enabled = book.entries.isNotEmpty()) {
                            Text("复习")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        if (book.reviewing) {
            ReviewPane(
                book = book,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                onReveal = onReveal,
                onAnswer = onAnswer,
                onExit = onExitReview,
                canSpeak = speakerState == WordSpeaker.State.READY,
                onSpeak = speakWord
            )
        } else {
            ListPane(
                book = book,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                onQuery = onQuery,
                onFilter = onFilter,
                onToggleMastered = onToggleMastered,
                onDelete = onDelete,
                canSpeak = speakerState == WordSpeaker.State.READY,
                onSpeak = speakWord
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 列表
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListPane(
    book: WordBookState,
    modifier: Modifier = Modifier,
    onQuery: (String) -> Unit,
    onFilter: (WordFilter) -> Unit,
    onToggleMastered: (String) -> Unit,
    onDelete: (String) -> Unit,
    canSpeak: Boolean,
    onSpeak: (String) -> Unit
) {
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    val filtered = filterEntries(book.entries, book.query, book.filter)
    val learningCount = book.entries.count { !it.mastered }
    val masteredCount = book.entries.count { it.mastered }

    Column(modifier = modifier) {
        // 搜索框：单行，圆角，跟播放页的工具条同一套观感
        OutlinedTextField(
            value = book.query,
            onValueChange = onQuery,
            singleLine = true,
            placeholder = { Text("搜单词或释义", style = MaterialTheme.typography.bodyMedium) },
            leadingIcon = {
                Icon(
                    Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            shape = RoundedCornerShape(16.dp),
            textStyle = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = book.filter == WordFilter.ALL,
                onClick = { onFilter(WordFilter.ALL) },
                label = { Text("全部 ${book.entries.size}", style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                )
            )
            FilterChip(
                selected = book.filter == WordFilter.LEARNING,
                onClick = { onFilter(WordFilter.LEARNING) },
                label = { Text("待复习 $learningCount", style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                )
            )
            FilterChip(
                selected = book.filter == WordFilter.MASTERED,
                onClick = { onFilter(WordFilter.MASTERED) },
                label = { Text("已掌握 $masteredCount", style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                )
            )
        }

        when {
            book.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("读取中…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            book.entries.isEmpty() -> EmptyBook()

            filtered.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (book.query.isBlank()) "这一类还没有词" else "没有匹配「${book.query}」的词",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filtered, key = { it.word }) { entry ->
                    WordCard(
                        entry = entry,
                        onToggleMastered = { onToggleMastered(entry.word) },
                        onDelete = { pendingDelete = entry.word },
                        canSpeak = canSpeak,
                        onSpeak = { onSpeak(entry.word) }
                    )
                }
            }
        }
    }

    pendingDelete?.let { word ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除「$word」？") },
            text = { Text("这个词和它的全部释义、例句都会从生词本里移除，不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(word)
                    pendingDelete = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun EmptyBook() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "生词本还是空的",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "播放页把翻法切到「生词」，点有颜色的词片就能收进来；收够了回这里复习、导出 Anki。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

/**
 * 一张词卡：词 + 音标 → 词性释义 → 例句（最多三条，来自不同集）→ 收录日期。
 * 右上角两个小图标：勾 = 掌握开关，垃圾桶 = 删除（带确认）。
 */
@Composable
private fun WordCard(
    entry: WordEntry,
    onToggleMastered: () -> Unit,
    onDelete: () -> Unit,
    canSpeak: Boolean,
    onSpeak: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.word,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val ipa = entry.primary?.ipa.orEmpty()
                    if (ipa.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            ipa,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (entry.mastered) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "已掌握",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                    // 读一遍：调系统 TTS，没装英文语音时置灰并提示
                    IconButton(
                        onClick = onSpeak,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            Icons.Filled.VolumeUp,
                            contentDescription = "朗读 ${entry.word}",
                            tint = if (canSpeak) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                entry.senses.take(3).forEachIndexed { index, sense ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.12f),
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        Spacer(Modifier.height(6.dp))
                    }
                    Row(verticalAlignment = Alignment.Top) {
                        if (sense.pos.isNotBlank()) {
                            Text(
                                sense.pos,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 1.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            sense.gloss,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    if (sense.example.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "“${sense.example}”",
                            style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                val extra = entry.senses.size - 3
                if (extra > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "还有 $extra 条来自其他单集",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    buildString {
                        append(formatDate(entry.addedAt))
                        if (entry.reviewCount > 0) append(" · 复习 ${entry.reviewCount} 次")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column {
                IconButton(onClick = onToggleMastered, modifier = Modifier.size(40.dp)) {
                    Icon(
                        if (entry.mastered) Icons.Filled.CheckCircle else Icons.Outlined.CheckCircle,
                        contentDescription = if (entry.mastered) "标记为待复习" else "标记为已掌握",
                        tint = if (entry.mastered) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 复习
// ---------------------------------------------------------------------------

@Composable
private fun ReviewPane(
    book: WordBookState,
    modifier: Modifier = Modifier,
    onReveal: () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onExit: () -> Unit,
    canSpeak: Boolean,
    onSpeak: (String) -> Unit
) {
    if (book.reviewDone) {
        Column(modifier = modifier, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("这一轮复习完了", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            Text(
                "认识 ${book.reviewKnown} 个，另外 ${book.reviewQueue.size - book.reviewKnown} 个留着下次再来",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = onExit) { Text("回到列表") }
        }
        return
    }

    val entry = book.reviewQueue.getOrNull(book.reviewIndex)
    if (entry == null) {
        Column(modifier = modifier, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("没有待复习的词", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onExit) { Text("回到列表") }
        }
        return
    }

    val total = book.reviewQueue.size
    Column(modifier = modifier) {
        Spacer(Modifier.height(4.dp))
        Text(
            "${book.reviewIndex + 1} / $total",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { (book.reviewIndex.toFloat() / total).coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f)
        )

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 18.dp)
                .weight(1f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    entry.word,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val ipa = entry.primary?.ipa.orEmpty()
                if (ipa.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(ipa, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
                IconButton(
                    onClick = { onSpeak(entry.word) },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Filled.VolumeUp,
                        contentDescription = "朗读 ${entry.word}",
                        tint = if (canSpeak) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (book.revealed) {
                    entry.senses.take(2).forEachIndexed { index, sense ->
                        if (index > 0) Spacer(Modifier.height(10.dp))
                        Text(
                            buildString {
                                if (sense.pos.isNotBlank()) append(sense.pos).append(" ")
                                append(sense.gloss)
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        if (sense.example.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "“${sense.example}”",
                                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else {
                    OutlinedButton(onClick = onReveal) { Text("显示释义") }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = { onAnswer(false) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 50.dp)
            ) { Text("不认识") }
            Button(
                onClick = { onAnswer(true) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 50.dp)
            ) { Text("认识") }
        }
    }
}

// ---------------------------------------------------------------------------
// 筛选（纯函数，列表和测试都用同一套口径）
// ---------------------------------------------------------------------------

private fun filterEntries(entries: List<WordEntry>, query: String, filter: WordFilter): List<WordEntry> {
    val q = query.trim().lowercase()
    return entries.filter { e ->
        val passFilter = when (filter) {
            WordFilter.ALL -> true
            WordFilter.LEARNING -> !e.mastered
            WordFilter.MASTERED -> e.mastered
        }
        if (!passFilter) return@filter false
        if (q.isEmpty()) return@filter true
        e.word.contains(q) || e.senses.any {
            it.gloss.lowercase().contains(q) || it.example.lowercase().contains(q)
        }
    }
}
