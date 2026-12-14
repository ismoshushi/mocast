package app.mocast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.mocast.data.Settings

/** 服务商预设：只填地址和模型名，Key 仍由用户自己填。 */
private data class ProviderPreset(
    val label: String,
    val baseUrl: String,
    val model: String,
    val note: String
)

private val presets = listOf(
    ProviderPreset(
        "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini",
        "OpenAI 官方接口，需要自己的 Key。"
    ),
    ProviderPreset(
        "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat",
        "DeepSeek 官方接口，需要自己的 Key。"
    ),
    ProviderPreset(
        "硅基流动", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct",
        "硅基流动，注册后在控制台拿 Key。"
    ),
    ProviderPreset(
        "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4.7-flash",
        "智谱 GLM，Key 在控制台申请。"
    ),
    ProviderPreset(
        "Ollama", "http://192.168.1.10:11434/v1", "qwen2.5",
        "本机 Ollama，地址要改成电脑的局域网 IP。"
    ),
    ProviderPreset(
        "B站 Index", "https://index-translate.bilibili.com/v1", "Index-Translate-35B-A3B",
        "B 站开源翻译模型的免费在线接口，不校验 Key，Key 可以空着。"
    )
)

/**
 * 翻译服务：这一页只管「模型怎么连」——服务商 / 地址 / Key / 模型。
 * 译文还是生词在播放页切，生词难度在设置页选，这一页不再掺这些。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TranslationScreen(
    settings: Settings,
    onBack: () -> Unit,
    onSave: (Settings) -> Unit,
    /** 0.4.0 P0 收尾：连接测试（测正在编辑、还没保存的值）。 */
    onTestConnection: (Settings) -> Unit = {},
    testRunning: Boolean = false,
    testResult: String? = null,
    testOk: Boolean? = null,
    onClearTestResult: () -> Unit = {}
) {
    var baseUrl by remember { mutableStateOf(settings.baseUrl) }
    var apiKey by remember { mutableStateOf(settings.apiKey) }
    var model by remember { mutableStateOf(settings.model) }

    /** 当前正在编辑的完整设置（保存与测试都用它）。 */
    fun editedSettings() = settings.copy(
        baseUrl = baseUrl.trim(),
        apiKey = apiKey.trim(),
        model = model.trim()
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("翻译服务") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        onSave(editedSettings())
                        // 从这一页点保存才回上一页；切服务商只落库、留在原页。
                        onBack()
                    }) { Text("保存") }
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
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Spacer(Modifier.height(2.dp))

            SectionTitle("服务商")
            Group {
                Column(modifier = Modifier.padding(14.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        presets.forEach { preset ->
                            val selected = baseUrl.trim().trimEnd('/')
                                .equals(preset.baseUrl.trimEnd('/'), ignoreCase = true)
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    baseUrl = preset.baseUrl
                                    model = preset.model
                                    // 点一下就生效：不需要再点右上角保存，Key 用当前输入框里的
                                    onSave(
                                        settings.copy(
                                            baseUrl = preset.baseUrl,
                                            apiKey = apiKey.trim(),
                                            model = preset.model
                                        )
                                    )
                                },
                                label = { Text(preset.label) }
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        presets.firstOrNull {
                            baseUrl.trim().trimEnd('/').equals(it.baseUrl.trimEnd('/'), ignoreCase = true)
                        }?.note ?: "点一下即切换并保存，只填地址和模型名，Key 可以空着（本地 Ollama、免鉴权中转都不用填）。Ollama 记得改成电脑的局域网 IP。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            SectionTitle("连接信息")
            Group {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("API Key") },
                        singleLine = true,
                        supportingText = {
                            Text(
                                "可以留空：本地 Ollama / 免鉴权中转不发 Authorization",
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("模型") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            enabled = !testRunning,
                            onClick = { onTestConnection(editedSettings()) }
                        ) { Text(if (testRunning) "测试中…" else "测试连接") }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            testResult ?: "Key 只存在本机，请求直连你填的地址",
                            style = MaterialTheme.typography.labelSmall,
                            color = when (testOk) {
                                true -> MaterialTheme.colorScheme.primary
                                false -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (testResult != null) {
                            TextButton(onClick = onClearTestResult) { Text("清除") }
                        }
                    }
                }
            }

            Text(
                "译文 / 生词在播放页切换，生词难度在设置页选。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 28.dp)
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp)
    )
}

@Composable
private fun Group(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column { content() }
    }
}
