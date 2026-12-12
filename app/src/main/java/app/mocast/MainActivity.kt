package app.mocast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import app.mocast.ui.AppRoot
import app.mocast.ui.AppViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppRoot(viewModel)
        }
        handleExternalIntent(intent)
        askNotificationPermission()
    }

    /** singleTop：App 已经开着时再从文件管理器「打开」另一个音频，复用这个实例。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalIntent(intent)
    }

    /**
     * 系统「打开方式」/ 文件管理器点音频文件进来：直接导入「本地文件」并播放。
     * 只认 VIEW + 音频类 content://、file://，其余来源一律不管。
     */
    private fun handleExternalIntent(intent: Intent?) {
        if (intent == null) return
        val type = intent.type.orEmpty()
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme != "content" && data.scheme != "file") return
                if (!looksAudio(data, type)) return
                viewModel.openLocalAudio(listOf(data))
            }
            // 别的 App「分享/发送」过来的音频（照 Mosi 的做法，SEND 与 SEND_MULTIPLE 都收）
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = streamUris(intent)
                if (uris.isEmpty()) return
                if (type.isNotEmpty() && !type.startsWith("audio/") && type != "application/ogg" &&
                    type != "application/octet-stream"
                ) return
                viewModel.openLocalAudio(uris)
            }
        }
    }

    /** 从 SEND 里取出所有 Uri：EXTRA_STREAM（单个 / 列表）+ ClipData 都兜一遍。 */
    private fun streamUris(intent: Intent): List<Uri> {
        val out = LinkedHashSet<Uri>()
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { out += it }
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { out += it }
        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { out += it }
        }
        return out.filter { it.scheme == "content" || it.scheme == "file" }
    }

    /**
     * 判断是不是音频。文件管理器给的 mime 很不靠谱：.m4a 常被标成
     * application/octet-stream 甚至 video/mp4，所以除了 audio 开头的类型还要看后缀兜底。
     */
    private fun looksAudio(data: Uri, type: String): Boolean {
        val t = type.lowercase()
        if (t.isEmpty() || t.startsWith("audio/")) return true
        if (t == "application/octet-stream" || t == "application/mp4" || t == "application/ogg") return true
        val name = data.lastPathSegment.orEmpty().lowercase()
        return AUDIO_EXTENSIONS.any { name.endsWith(it) }
    }

    private companion object {
        val AUDIO_EXTENSIONS = listOf(
            ".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".oga", ".opus",
            ".wav", ".flac", ".wma", ".amr", ".3gp", ".mp4a"
        )
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                1001
            )
        }
    }
}
