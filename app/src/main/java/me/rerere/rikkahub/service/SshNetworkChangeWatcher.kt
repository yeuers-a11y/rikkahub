package me.rerere.rikkahub.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.CodeModeSessionManager
import me.rerere.workspace.ssh.SshConnectionPool
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SshNetworkWatcher"

/** 代码模式会话因网络切换被重建时回传给模型的原因 */
internal const val CODE_MODE_RESET_NETWORK_CHANGED = "network_changed"

/**
 * 默认网络变化时让 SSH 工作区重新建连。
 *
 * 切换网络 (WiFi ↔ 流量、连上/断开 VPN) 后, 连接池里的旧连接仍绑在上一个网络上,
 * 那个网络不通时要等 keepalive 连续超时 (约 90 秒) 才会发现断开, 期间工具调用和代码模式都会卡住。
 * 这里在默认网络变成另一个网络时作废连接池里的连接, 并回收挂在这些连接上的空闲代码模式 Worker。
 * 正在使用的终端和执行中的命令不会被打断。
 */
class SshNetworkChangeWatcher(
    private val context: Context,
    private val sshPool: SshConnectionPool,
    private val codeModeSessionManager: CodeModeSessionManager,
    private val scope: AppScope,
) {
    private val started = AtomicBoolean(false)
    private val tracker = DefaultNetworkTracker<Network>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (tracker.onDefaultNetworkAvailable(network)) onDefaultNetworkChanged()
                }
            })
        }.onFailure {
            started.set(false)
            Log.w(TAG, "registerDefaultNetworkCallback failed", it)
        }
    }

    private fun onDefaultNetworkChanged() {
        // 回调跑在系统的 ConnectivityThread 上, 断开连接可能阻塞, 挪到 IO 线程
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
}

/**
 * 记录当前默认网络, 判断一次 onAvailable 是否意味着换了网络。
 *
 * 注册回调时系统会先就当前默认网络回调一次, 那次不算变化;
 * 断网期间不清空记录, 恢复后连上的是不同网络 (Android 每次重连都会分配新的 Network) 也算变化。
 */
internal class DefaultNetworkTracker<N : Any> {
    private var current: N? = null

    @Synchronized
    fun onDefaultNetworkAvailable(network: N): Boolean {
        val previous = current
        current = network
        return previous != null && previous != network
    }
}
