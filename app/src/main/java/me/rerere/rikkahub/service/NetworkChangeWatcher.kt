package me.rerere.rikkahub.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.CodeModeSessionManager
import me.rerere.rikkahub.data.remote.config.RemoteConfigSync
import me.rerere.workspace.ssh.SshConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "NetworkChangeWatcher"

/** 代码模式会话因网络切换被重建时回传给模型的原因 */
internal const val CODE_MODE_RESET_NETWORK_CHANGED = "network_changed"

/**
 * 网络变化时让各类长连接恢复过来。
 *
 * - 默认网络换成另一个网络 (WiFi ↔ 流量、连上/断开 VPN): 连接池里的 SSH 旧连接仍绑在上一个网络上,
 *   那个网络不通时要等 keepalive 连续超时 (约 90 秒) 才会发现断开, 期间工具调用和代码模式都会卡住。
 *   这里作废连接池里的连接, 并回收挂在这些连接上的空闲代码模式 Worker。正在使用的终端和执行中的命令不会被打断。
 * - 网络切换或断网后恢复: 把没连上的 MCP 服务器重连一遍, 远程配置上次没拉成功的话补拉一次。
 *   闲置的 HTTP 连接也一起丢掉, 否则下一个请求可能发到旧网络的连接上, 干等到超时才发现。
 * - 应用回到前台: 同样把没连上的 MCP 服务器重连一遍 (有节流)。
 *
 * 同时更新 [NetworkState], 失败后在等重试的任务据此等到网络恢复。
 */
class NetworkChangeWatcher(
    private val context: Context,
    private val sshPool: SshConnectionPool,
    private val codeModeSessionManager: CodeModeSessionManager,
    private val mcpManager: Lazy<McpManager>,
    private val remoteConfigSync: Lazy<RemoteConfigSync>,
    private val httpClient: Lazy<OkHttpClient>,
    private val networkState: NetworkState,
    private val scope: AppScope,
) {
    private val started = AtomicBoolean(false)
    private val tracker = DefaultNetworkTracker<Network>()

    /** 需在主线程调用：要注册进程生命周期观察者 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            // 离线启动时没有初始回调，第一次连上网就算恢复
            if (connectivityManager.activeNetwork == null) {
                tracker.onDefaultNetworkLost()
                networkState.setOnline(false)
            }
            connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                // 当前网络上的限制, 换了网络系统会重新回调; 所有回调都在同一个线程上
                private var blocked = false
                private var suspended = false

                override fun onAvailable(network: Network) {
                    blocked = false
                    suspended = false
                    networkState.setOnline(true)
                    when (tracker.onDefaultNetworkAvailable(network)) {
                        NetworkEvent.CHANGED -> {
                            networkState.onReconnected()
                            onDefaultNetworkChanged()
                            onConnectivityRegained()
                        }

                        NetworkEvent.RESTORED -> onConnectivityRegained()
                        NetworkEvent.UNCHANGED -> Unit
                    }
                }

                // 息屏省电、流量限制等原因下, 系统会禁止应用使用仍然连着的网络
                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                    this.blocked = blocked
                    networkState.setOnline(!blocked && !suspended)
                }

                // 进电梯、隧道没了信号时, 流量网络只是挂起, 系统不会报断开
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    suspended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                    networkState.setOnline(!blocked && !suspended)
                }

                override fun onLost(network: Network) {
                    tracker.onDefaultNetworkLost()
                    networkState.setOnline(false)
                }
            })
        }.onFailure {
            started.set(false)
            networkState.setOnline(true)
            Log.w(TAG, "registerDefaultNetworkCallback failed", it)
        }
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_START) {
                        scope.launch { mcpManager.value.retryDisconnected() }
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "register lifecycle observer failed", it)
        }
    }

    private fun onDefaultNetworkChanged() {
        // 回调跑在系统的 ConnectivityThread 上, 断开连接可能阻塞, 挪到 IO 线程
        scope.launch(Dispatchers.IO) {
            runCatching { mcpManager.value.onDefaultNetworkChanged() }
                .onFailure { Log.w(TAG, "MCP network change handling failed", it) }
        }
        scope.launch(Dispatchers.IO) {
            val workspaceIds = sshPool.invalidateAll()
            if (workspaceIds.isEmpty()) return@launch
            val reset = codeModeSessionManager.resetIdleWorkers(workspaceIds, CODE_MODE_RESET_NETWORK_CHANGED)
            Log.i(
                TAG,
                "Default network changed: invalidated ${workspaceIds.size} SSH connection(s), reset $reset worker(s)"
            )
        }
    }

    private fun onConnectivityRegained() {
        scope.launch(Dispatchers.IO) {
            runCatching { httpClient.value.connectionPool.evictAll() }
                .onFailure { Log.w(TAG, "Dropping idle HTTP connections failed", it) }
        }
        scope.launch {
            runCatching { mcpManager.value.retryDisconnected() }
                .onFailure { Log.w(TAG, "MCP recovery failed", it) }
            runCatching { remoteConfigSync.value.syncAfterNetworkRestored() }
                .onFailure { Log.w(TAG, "Remote config recovery failed", it) }
        }
    }
}

internal enum class NetworkEvent {
    /** 注册时的初始回调，或同一网络重复回调 */
    UNCHANGED,

    /** 默认网络换成了另一个网络 */
    CHANGED,

    /** 断网（或离线启动）后重新连上，且无法判断是否换了网络 */
    RESTORED,
}

/**
 * 记录当前默认网络, 判断一次 onAvailable 是否意味着换了网络或者恢复了网络。
 *
 * 注册回调时系统会先就当前默认网络回调一次, 那次不算变化;
 * 断网期间不清空记录, 恢复后连上的是不同网络 (Android 每次重连都会分配新的 Network) 也算变化。
 * 离线启动时先调用 [onDefaultNetworkLost], 第一次连上网算作恢复。
 */
internal class DefaultNetworkTracker<N : Any> {
    private var current: N? = null
    private var lost = false

    @Synchronized
    fun onDefaultNetworkAvailable(network: N): NetworkEvent {
        val previous = current
        val wasLost = lost
        current = network
        lost = false
        return when {
            previous != null && previous != network -> NetworkEvent.CHANGED
            wasLost -> NetworkEvent.RESTORED
            else -> NetworkEvent.UNCHANGED
        }
    }

    @Synchronized
    fun onDefaultNetworkLost() {
        lost = true
    }
}
