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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.rikkahub.data.datastore.SettingsStore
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

    var endpointText by remember(settings.remoteConfigEndpoint) {
        mutableStateOf(settings.remoteConfigEndpoint)
    }
    var syncing by remember { mutableStateOf(false) }

    fun syncNow() {
        if (syncing) return
        syncing = true
        scope.launch {
            val result = remoteConfigSync.syncNow()
            syncing = false
            val message = when (result) {
                is RemoteSyncResult.Success -> {
                    "已应用配置 v${result.version}：" +
                        "新增 ${result.addedProviders} 个提供商、" +
                        "${result.addedAssistants} 个助手、" +
                        "${result.addedMcpServers} 个 MCP 服务"
                }

                is RemoteSyncResult.Failed -> "同步失败：${result.reason}"
                RemoteSyncResult.UpToDate -> "配置已是最新"
                RemoteSyncResult.NotConfigured -> "请先填写配置地址并开启开关"
            }
            toaster.show(message)
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("企业配置下发") },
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
                        headlineContent = { Text("配置地址") },
                        supportingContent = {
                            Text("指向后台提供的一份 JSON 文件，例如 https://config.example.com/rikkahub.json")
                        },
                        trailingContent = {
                            TextField(
                                value = endpointText,
                                onValueChange = { value ->
                                    endpointText = value
                                    scope.launch {
                                        settingsStore.update {
                                            it.copy(remoteConfigEndpoint = value.trim())
                                        }
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.width(200.dp),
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
                }
            }
        }
    }
}
