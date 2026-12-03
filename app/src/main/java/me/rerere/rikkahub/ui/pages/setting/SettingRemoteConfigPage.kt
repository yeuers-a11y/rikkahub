package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.remote.config.REMOTE_CONFIG_ENDPOINT
import me.rerere.rikkahub.data.remote.config.RemoteConfigSync
import me.rerere.rikkahub.data.remote.config.RemoteSyncResult
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

@Composable
fun SettingRemoteConfigPage() {
    val settingsStore: SettingsStore = koinInject()
    val remoteConfigSync: RemoteConfigSync = koinInject()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var userCodeText by remember(settings.remoteConfigUserCode) {
        mutableStateOf(settings.remoteConfigUserCode)
    }
    var syncing by remember { mutableStateOf(false) }

    fun syncNow(codeOverride: String? = null) {
        if (syncing) return
        syncing = true
        scope.launch {
            val result = remoteConfigSync.syncNow(userCodeOverride = codeOverride ?: userCodeText)
            syncing = false
            val message = when (result) {
                is RemoteSyncResult.Success -> {
                    val skillPart = buildList {
                        if (result.addedSkills > 0) add("新增 ${result.addedSkills} 个技能")
                        if (result.updatedSkills > 0) add("更新 ${result.updatedSkills} 个技能")
                        if (result.removedSkills > 0) add("移除 ${result.removedSkills} 个技能")
                    }.joinToString("、")
                    "已应用配置 v${result.version}：" +
                        "新增 ${result.addedProviders} 个提供商、" +
                        "${result.addedAssistants} 个助手、" +
                        "${result.addedMcpServers} 个 MCP 服务、" +
                        "${result.addedWorkspaces} 个工作区" +
                        if (skillPart.isNotEmpty()) "，$skillPart" else ""
                }

                is RemoteSyncResult.Failed -> "同步失败：${result.reason}"
                RemoteSyncResult.UpToDate -> "配置已是最新"
                RemoteSyncResult.NotConfigured -> "请先开启开关并填写用户识别码"
            }
            toaster.show(message)
        }
    }

    // 填满 6 位且与上次同步的识别码不同时自动同步一次，省得用户还要再点「立即同步」
    LaunchedEffect(userCodeText, settings.remoteConfigEnabled) {
        if (
            settings.remoteConfigEnabled &&
            userCodeText.length == 6 &&
            userCodeText != settings.remoteConfigLastUserCode
        ) {
            delay(500)
            syncNow(userCodeText)
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("配置下发") },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { syncNow() },
                icon = {
                    if (syncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 3.dp,
                        )
                    } else {
                        Icon(
                            imageVector = HugeIcons.Refresh,
                            contentDescription = null,
                        )
                    }
                },
                text = { Text("立即同步") },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = { Text("启用远程配置") },
                        supportingContent = {
                            Text("开启后应用会按设定周期拉取后台配置，合并默认助手、AI 提供商和 MCP 服务")
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.remoteConfigEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.update {
                                            it.copy(remoteConfigEnabled = checked)
                                        }
                                    }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("用户识别码") },
                        supportingContent = {
                            Text("向管理员领取的 6 位数字，决定后台下发给你的配置（不同的 MCP 密钥等）")
                        },
                        trailingContent = {
                            TextField(
                                value = userCodeText,
                                onValueChange = { value ->
                                    val digits = value.filter { it.isDigit() }.take(6)
                                    userCodeText = digits
                                    scope.launch {
                                        settingsStore.update {
                                            it.copy(remoteConfigUserCode = digits)
                                        }
                                    }
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(160.dp),
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    errorIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent
                                )
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("配置地址") },
                        supportingContent = { Text(REMOTE_CONFIG_ENDPOINT) },
                    )
                }
            }
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = { Text("当前状态") },
                        supportingContent = {
                            val lastSync = settings.remoteConfigLastSyncAt
                            Text(
                                if (lastSync > 0) {
                                    "版本 v${settings.remoteConfigLastVersion}，" +
                                        "上次同步 ${timeFormatter.format(Instant.ofEpochMilli(lastSync))}"
                                } else {
                                    "尚未同步过"
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("识别码有效期") },
                        supportingContent = {
                            val expiresAt = settings.remoteConfigCodeExpiresAt
                            Text(
                                when {
                                    expiresAt <= 0 -> "后台还没有下发有效期，同步一次就能看到"
                                    expiresAt < System.currentTimeMillis() ->
                                        "已于 ${timeFormatter.format(Instant.ofEpochMilli(expiresAt))} 过期，" +
                                            "请联系管理员续期"

                                    else -> {
                                        // 向上取整：剩 1 小时也是「还剩 1 天」，
                                        // 向下取整会显示成 0 天，看着像已经到期了
                                        val remaining = expiresAt - System.currentTimeMillis()
                                        val days = (remaining + 86_400_000L - 1) / 86_400_000L
                                        "有效期至 ${timeFormatter.format(Instant.ofEpochMilli(expiresAt))}" +
                                            "，还剩约 $days 天"
                                    }
                                }
                            )
                        },
                    )
                    if (settings.remoteConfigManagedKeys.isNotEmpty()) {
                        item(
                            headlineContent = { Text("由后台管理的配置") },
                            supportingContent = {
                                Text(
                                    "这些条目每次同步都会被后台配置覆盖：" +
                                        settings.remoteConfigManagedKeys.joinToString("、")
                                )
                            },
                        )
                    }
                    if (settings.remoteConfigManagedSkills.isNotEmpty()) {
                        item(
                            headlineContent = { Text("已下发的技能") },
                            supportingContent = {
                                Text(
                                    "由后台统一下发并自动启用：" +
                                        settings.remoteConfigManagedSkills.keys.sorted().joinToString("、")
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}
