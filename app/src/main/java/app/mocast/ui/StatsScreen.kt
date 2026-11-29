package app.mocast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 收听统计页。
 *
 * 口径：只统计"播放器真的在播"的时间，1.5 倍速也按真实时间算；
 * 数据全部来自本机 Room 的 listen_daily 表，没有联网、没有上报。
 * 老数据（升级前）无法倒推，所以第一次进来可能是 0，属正常。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(
    stats: ListenStats,
    onBack: () -> Unit
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("收听统计") },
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(2.dp))

            // 累计时长：一屏里最大的数，先给结论。
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 18.dp)) {
                    Text(
                        "累计收听",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        formatListenTotal(stats.totalSeconds),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (stats.streakDays > 1) "已经连续听 ${stats.streakDays} 天" else "今天听一点，明天就续上了",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // 三格指标
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard("本周", formatListenShort(stats.daily.sumOf { it.second }), Modifier.weight(1f))
                MetricCard("已听", "${stats.playedCount} 集", Modifier.weight(1f))
                MetricCard("生词", "${stats.wordCount}", Modifier.weight(1f))
            }

            // 最近 7 天柱状图
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                    Text(
                        "最近 7 天",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(14.dp))
                    WeeklyBars(stats.daily)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        stats.daily.forEach { (date, _) ->
                            Text(
                                weekdayLabel(date),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }
            }

            // 两个补充数字
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    StatLine("未听", "${stats.unplayedCount} 集")
                    Spacer(Modifier.height(10.dp))
                    StatLine("平均每天", formatListenShort((stats.daily.sumOf { it.second } / 7)))
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(
                "只统计播放器真正在播的时间，存在本机，不上传；升级前听过的部分不会补记。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 14.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

/** 7 根柱子：高度按当周最大值归一，0 秒的画一条 2dp 的底座。 */
@Composable
private fun WeeklyBars(daily: List<Pair<String, Long>>) {
    val barColor = MaterialTheme.colorScheme.primary
    val baseColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    val max = (daily.maxOfOrNull { it.second } ?: 0L).coerceAtLeast(1L)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
    ) {
        if (daily.isEmpty()) return@Canvas
        val gap = size.width * 0.03f
        val barWidth = (size.width - gap * (daily.size - 1)) / daily.size
        daily.forEachIndexed { index, (_, seconds) ->
            val ratio = (seconds.toFloat() / max).coerceIn(0f, 1f)
            val h = (size.height - 4.dp.toPx()) * ratio
            val left = index * (barWidth + gap)
            if (h <= 0f) {
                drawRoundRect(
                    color = baseColor,
                    topLeft = Offset(left, size.height - 2.dp.toPx()),
                    size = Size(barWidth, 2.dp.toPx()),
                    cornerRadius = CornerRadius(2.dp.toPx())
                )
            } else {
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, size.height - h),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 4)
                )
            }
        }
    }
}

@Composable
private fun StatLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// ---------------------------------------------------------------------------
// 文案格式化：只在页面内用，别放进全局 Formatters（口径不同）
// ---------------------------------------------------------------------------

/** 累计时长：>= 1 小时拆成「X 小时 Y 分」，不足 1 小时只给分钟。 */
private fun formatListenTotal(seconds: Long): String {
    if (seconds <= 0) return "还没开始"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    return when {
        h > 0 && m > 0 -> "$h 小时 $m 分"
        h > 0 -> "$h 小时"
        m > 0 -> "$m 分钟"
        else -> "不到 1 分钟"
    }
}

/** 短口径：本周/日均用，超过 60 分钟折算小时。 */
private fun formatListenShort(seconds: Long): String {
    if (seconds <= 0) return "0 分"
    val m = seconds / 60
    return when {
        m >= 60 -> "${m / 60} 小时 ${m % 60} 分"
        m > 0 -> "$m 分"
        else -> "不到 1 分"
    }
}

private fun weekdayLabel(date: String): String = runCatching {
    val d = LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE)
    when (d.dayOfWeek.value) {
        1 -> "一"
        2 -> "二"
        3 -> "三"
        4 -> "四"
        5 -> "五"
        6 -> "六"
        else -> "日"
    }
}.getOrDefault("")
