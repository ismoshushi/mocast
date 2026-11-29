package app.mocast.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.content.FileProvider
import app.mocast.data.Episode
import app.mocast.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 集卡（一集一张分享图）。
 *
 * 版式冻结（1080×1440，3:4）：
 *   MoCast 字标 + 橙色短线 / 右上「集卡」
 *   封面 600×600 居中（无封面出橙黑渐变占位）
 *   节目名（橙，一行）/ 集名（白，加粗，最多 3 行）
 *   时长 · 日期（灰）/ 简介（灰，最多 3 行）
 *   页脚：一条细线 + 「MoCast · 播客 / 双语字幕 / 一键总结」
 *
 * 只写本机 filesDir/share，经 FileProvider 交给系统分享面板；不联网上传。
 */
object EpisodeCardShare {

    private const val W = 1080
    private const val H = 1440
    private const val PAD = 84

    private val BG = Color.parseColor("#0B0C10")
    private val INK = Color.parseColor("#F4F5F7")
    private val MUTED = Color.parseColor("#8D93A1")
    private val ACCENT = Color.parseColor("#F08A4B")

    /** 生成卡片 PNG 并放到 filesDir/share 下；纯本地。 */
    suspend fun render(
        context: Context,
        episode: Episode,
        showTitle: String,
        fallbackArtwork: String
    ): File = withContext(Dispatchers.IO) {
        val cover = loadCover(episode.artwork.ifBlank { fallbackArtwork })
        val bitmap = drawCard(episode, showTitle, cover)
        val dir = File(context.filesDir, "share").apply { mkdirs() }
        trimOld(dir)
        // 文件名用「节目 单集」而不是 mocast-78ec9e18b2-1795…：系统分享面板会把它显示给用户
        val base = safeName("$showTitle ${episode.title}").ifBlank { "mocast-${episode.id.take(10)}" }
        var file = File(dir, "$base.png")
        var n = 1
        while (file.exists()) {
            file = File(dir, "$base($n).png")
            n++
        }
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        file
    }

    /** 拉起系统分享面板（微信 / QQ / 小红书都在列表里）。 */
    fun share(context: Context, file: File, title: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, title)
            // 面板顶部的预览图靠 clipData 拿，不然只显示一个通用文件图标
            clipData = android.content.ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(send, "分享集卡").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** 文件名里不能有 / \ : * ? " < > |，太长也截断 */
    private fun safeName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(48)

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    private fun drawCard(episode: Episode, showTitle: String, cover: Bitmap?): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(BG)

        // 顶部微弱橙色光晕，避免整张纯黑发闷。
        paint.shader = LinearGradient(
            0f, 0f, 0f, H * 0.55f,
            Color.parseColor("#1A0F08"), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, W.toFloat(), H * 0.55f, paint)
        paint.shader = null

        // 顶部字标
        paint.color = INK
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.textSize = 34f
        c.drawText("MoCast", PAD.toFloat(), 108f, paint)

        paint.color = ACCENT
        val brandWidth = paint.measureText("MoCast")
        c.drawRect(PAD.toFloat(), 126f, PAD + brandWidth, 130f, paint)

        // 右上角「集卡」
        paint.color = MUTED
        paint.textSize = 24f
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        val tag = "集卡"
        c.drawText(tag, W - PAD - paint.measureText(tag), 108f, paint)

        // 封面（600 见方居中）
        val coverSize = 600f
        val cx = (W - coverSize) / 2f
        val cy = 176f
        val round = 36f
        val path = Path().apply { addRoundRect(RectF(cx, cy, cx + coverSize, cy + coverSize), round, round, Path.Direction.CW) }
        if (cover != null) {
            c.save()
            c.clipPath(path)
            c.drawBitmap(cover, null, RectF(cx, cy, cx + coverSize, cy + coverSize), paint)
            c.restore()
        } else {
            paint.shader = LinearGradient(
                cx, cy, cx + coverSize, cy + coverSize,
                Color.parseColor("#2A1B12"), ACCENT, Shader.TileMode.CLAMP
            )
            c.drawPath(path, paint)
            paint.shader = null
            paint.color = Color.parseColor("#170B04")
            paint.textSize = 120f
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            val glyph = "▶"
            c.drawText(glyph, cx + (coverSize - paint.measureText(glyph)) / 2f, cy + coverSize / 2f + 44f, paint)
        }
        // 封面描边，深色底上不至于糊成一团
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#26FFFFFF")
        c.drawPath(path, paint)
        paint.style = Paint.Style.FILL

        var y = cy + coverSize + 84f

        // 节目名
        if (showTitle.isNotBlank()) {
            paint.color = ACCENT
            paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            paint.textSize = 28f
            c.drawText(ellipsize(showTitle, paint, (W - PAD * 2).toFloat()), PAD.toFloat(), y, paint)
            y += 54f
        }

        // 集名：最多 3 行
        paint.color = INK
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 54f
        val titleLines = wrap(clean(episode.title), paint, (W - PAD * 2).toFloat(), 3)
        titleLines.forEach { line ->
            c.drawText(line, PAD.toFloat(), y, paint)
            y += 72f
        }

        // meta：时长 · 日期
        val meta = buildList {
            durationText(episode.durationSec)?.let { add(it) }
            dateText(episode.publishedAt)?.let { add(it) }
        }.joinToString(" · ")
        if (meta.isNotBlank()) {
            paint.color = MUTED
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            paint.textSize = 26f
            c.drawText(meta, PAD.toFloat(), y + 6f, paint)
            y += 44f
        }

        // 简介：最多 3 行，放不下就截
        val desc = clean(episode.description)
        if (desc.isNotBlank()) {
            paint.color = Color.parseColor("#B9BFCB")
            paint.textSize = 26f
            val lines = wrap(desc, paint, (W - PAD * 2).toFloat(), 3)
            y += 26f
            lines.forEach { line ->
                c.drawText(line, PAD.toFloat(), y, paint)
                y += 40f
            }
        }

        // 页脚
        paint.color = Color.parseColor("#1FFFFFFF")
        c.drawRect(PAD.toFloat(), (H - 132).toFloat(), (W - PAD).toFloat(), (H - 131).toFloat(), paint)
        paint.color = MUTED
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        paint.textSize = 24f
        c.drawText("MoCast · 播客 / 双语字幕 / 一键总结", PAD.toFloat(), (H - 88).toFloat(), paint)

        return bmp
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun loadCover(url: String): Bitmap? {
        if (url.isBlank()) return null
        return runCatching {
            val bytes = Http.getBytes(url)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    /** 折行：按宽度断词，最多 [maxLines] 行，超出加省略号。 */
    private fun wrap(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<String>(maxLines)
        var rest = text
        while (rest.isNotEmpty() && out.size < maxLines) {
            val count = paint.breakText(rest, true, maxWidth, null)
            if (count <= 0) break
            var cut = count
            if (count < rest.length) {
                // 英文尽量断在空格上，中文直接按字数断
                val space = rest.lastIndexOf(' ', startIndex = cut)
                if (space > rest.length / 4) cut = space
            }
            var line = rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
            if (out.size == maxLines - 1 && rest.isNotEmpty()) line = line.trimEnd() + "…"
            out.add(line)
        }
        return out
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 0 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    /** 清掉 HTML 残留、零宽字符和换行，压成一行（换行交给排版）。 */
    private fun clean(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace(Regex("https?://\\S+"), " ")
        .replace('\u200B', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun durationText(sec: Int): String? {
        if (sec <= 0) return null
        val h = sec / 3600
        val m = (sec % 3600) / 60
        return when {
            h > 0 && m > 0 -> "$h 小时 $m 分"
            h > 0 -> "$h 小时"
            else -> "$m 分钟"
        }
    }

    private fun dateText(epochMs: Long): String? {
        if (epochMs <= 0) return null
        return runCatching {
            DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(epochMs))
        }.getOrNull()
    }

    /** 只留最近 10 张，别把用户存储当相册。 */
    private fun trimOld(dir: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("mocast-") } ?: return@runCatching
            if (files.size <= 10) return@runCatching
            files.sortedByDescending { it.lastModified() }.drop(10).forEach { it.delete() }
        }
    }
}

