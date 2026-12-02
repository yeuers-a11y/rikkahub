package me.rerere.rikkahub.ui.pages.remoteconfig

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.remote.config.RemoteConfigSync
import me.rerere.rikkahub.data.remote.config.RemoteSyncResult
import org.koin.compose.koinInject

/**
 * 首次使用的引导页。
 *
 * 公司内部的分发靠后台配置下发，每个人的 MCP 密钥不一样，所以第一次打开应用要问用户要
 * 后台生成的用户识别码。填完就带着这个码去拉专属配置。
 */
@Composable
fun RemoteConfigOnboardingPage(modifier: Modifier = Modifier) {
    val settingsStore: SettingsStore = koinInject()
    val remoteConfigSync: RemoteConfigSync = koinInject()
    val scope = rememberCoroutineScope()

    var code by remember { mutableStateOf("") }
    var syncing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "配置你的账号",
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "向管理员领取一个 6 位数字的用户识别码，" +
                    "填好后会自动拉取公司给你准备好的助手、模型和 MCP 服务。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { value ->
                    code = value.filter { it.isDigit() }.take(6)
                    message = null
                },
                label = { Text("用户识别码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.widthIn(max = 240.dp),
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    if (syncing || code.length < 6) return@Button
                    syncing = true
                    scope.launch {
                        // 先拿这个码同步，成功才写进设置：写早了引导页会立刻消失，
                        // 同步失败的提示用户根本看不到
                        val result = remoteConfigSync.syncNow(userCodeOverride = code)
                        if (result is RemoteSyncResult.Success || result is RemoteSyncResult.UpToDate) {
                            settingsStore.update { it.copy(remoteConfigUserCode = code) }
                        }
                        syncing = false
                        message = when (result) {
                            is RemoteSyncResult.Success -> "配置已下发，正在进入应用"
                            is RemoteSyncResult.Failed -> "同步失败：${result.reason}"
                            RemoteSyncResult.UpToDate -> "配置已是最新"
                            RemoteSyncResult.NotConfigured -> "还没有开启配置下发"
                        }
                    }
                },
                enabled = code.length == 6 && !syncing,
                modifier = Modifier.widthIn(max = 240.dp),
            ) {
                if (syncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.height(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("确认并同步")
                }
            }
            if (message != null) {
                Spacer(Modifier.height(14.dp))
                Text(
                    text = message!!,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(10.dp))
            TextButton(
                onClick = {
                    scope.launch {
                        settingsStore.update { it.copy(remoteConfigOnboardingSkipped = true) }
                    }
                },
            ) {
                Text("稍后再说")
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "也可以随时在「设置 → 企业配置下发」里填写",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 引导页的显示条件：开了配置下发、还没填识别码、也没被跳过。
 */
fun shouldShowRemoteConfigOnboarding(
    enabled: Boolean,
    userCode: String,
    skipped: Boolean,
): Boolean = enabled && userCode.isBlank() && !skipped
