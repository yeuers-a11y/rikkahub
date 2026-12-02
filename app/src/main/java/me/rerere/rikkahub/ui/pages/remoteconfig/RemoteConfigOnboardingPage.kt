package me.rerere.rikkahub.ui.pages.remoteconfig

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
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

    fun submit() {
        if (syncing || code.length < 6) return
        val submittedCode = code
        syncing = true
        scope.launch {
            // 先拿这个码同步，成功才写进设置：写早了引导页会立刻消失，
            // 同步失败的提示用户根本看不到
            val result = remoteConfigSync.syncNow(userCodeOverride = submittedCode)
            if (result is RemoteSyncResult.Success || result is RemoteSyncResult.UpToDate) {
                settingsStore.update { it.copy(remoteConfigUserCode = submittedCode) }
            }
            syncing = false
            message = when (result) {
                is RemoteSyncResult.Success -> "配置已下发，正在进入应用"
                is RemoteSyncResult.Failed -> "同步失败：${result.reason}"
                RemoteSyncResult.UpToDate -> "配置已是最新"
                RemoteSyncResult.NotConfigured -> "还没有开启配置下发"
            }
        }
    }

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
                text = "请输入用户识别码",
                style = MaterialTheme.typography.headlineSmall,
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
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.NumberPassword,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.widthIn(max = 240.dp),
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { submit() },
                enabled = code.length == 6 && !syncing,
                modifier = Modifier.widthIn(max = 240.dp),
            ) {
                if (syncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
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
        }
    }
}

/**
 * 引导页的显示条件：本地设置已加载完成、开了配置下发、还没填识别码、也没被跳过。
 *
 * 必须等 [loaded] 为 true 才判断，避免冷启动读盘期间用默认的空识别码短暂闪现引导页。
 */
fun shouldShowRemoteConfigOnboarding(
    loaded: Boolean,
    enabled: Boolean,
    userCode: String,
    skipped: Boolean,
): Boolean = loaded && enabled && userCode.isBlank() && !skipped
