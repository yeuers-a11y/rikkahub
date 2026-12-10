package me.rerere.rikkahub.data.remote.config

import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "RemoteConfigSync"

/** 两次自动同步之间的最小间隔 */
private const val SYNC_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L

/** 上次有技能/工作区没落地成功时，提前补同步的最小间隔 */
private const val INCOMPLETE_RETRY_INTERVAL_MILLIS = 15 * 60 * 1000L

/**
 * 远程配置的自动同步调度。
 *
 * 启动后同步一次，之后每次应用回到前台时检查距上次同步是否超过间隔。
 * 不用 WorkManager：定时任务的调度在这里没必要，启动和回前台这两个时机已经覆盖了实际使用场景。
 */
class RemoteConfigSync(
    private val settingsStore: SettingsStore,
    private val manager: RemoteConfigManager,
    private val scope: AppScope,
) {
    private val started = AtomicBoolean(false)

    @Volatile
    private var lastAttemptAt = 0L

    fun start() {
        if (!started.compareAndSet(false, true)) return
        // ProcessLifecycleOwner 在应用已处于前台时会立即回调一次 ON_START，
        // 既覆盖冷启动又覆盖后续回前台，无需再额外 launch 导致重复请求
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    scope.launch { syncIfDue() }
                }
            }
        )
    }

    /** 手动同步：忽略间隔限制 */
    suspend fun syncNow(
        force: Boolean = true,
        userCodeOverride: String? = null,
    ): RemoteSyncResult {
        val result = manager.sync(force, userCodeOverride)
        logResult(result, forced = true)
        return result
    }

    /** 断网恢复或换了网络：上次没拉成功（同步时间没更新）就补拉一次，拉成功过的按间隔走 */
    suspend fun syncAfterNetworkRestored() {
        if (!started.get()) return
        syncIfDue()
    }

    private suspend fun syncIfDue() {
        val settings = settingsStore.awaitLoaded()
        if (!settings.remoteConfigEnabled) return
        // 还没填用户识别码，同步不了，等用户填了再说
        if (settings.remoteConfigUserCode.isBlank()) return
        val now = System.currentTimeMillis()
        val lastSyncAt = settings.remoteConfigLastSyncAt
        val due = lastSyncAt <= 0 || now - lastSyncAt >= SYNC_INTERVAL_MILLIS
        // 配置拉到了但技能下载失败时同步时间已经更新，不提前补的话要等 6 小时
        val retryIncomplete = manager.lastApplyIncomplete && now - lastAttemptAt >= INCOMPLETE_RETRY_INTERVAL_MILLIS
        if (!due && !retryIncomplete) return
        lastAttemptAt = now
        val result = manager.sync()
        logResult(result, forced = false)
    }

    private fun logResult(result: RemoteSyncResult, forced: Boolean) {
        when (result) {
            is RemoteSyncResult.Success -> Log.i(TAG, "Remote config synced (forced=$forced): v${result.version}")
            is RemoteSyncResult.Failed -> Log.w(TAG, "Remote config sync failed: ${result.reason}")
            RemoteSyncResult.UpToDate -> Log.i(TAG, "Remote config up to date")
            RemoteSyncResult.NotConfigured -> Log.i(TAG, "Remote config not configured")
        }
    }
}
