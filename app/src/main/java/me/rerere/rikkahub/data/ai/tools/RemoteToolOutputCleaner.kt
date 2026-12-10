package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RemoteToolOutputCleaner"

/** SSH 工作区里大工具输出副本的保留天数，和会话索引的 30 天保留期分开：副本只是方便脚本直接读 */
internal const val REMOTE_TOOL_OUTPUT_RETENTION_DAYS = 7

/** 同一个工作区两次清理之间至少隔这么久 */
private const val CLEANUP_INTERVAL_MILLIS = 6L * 60 * 60 * 1000

/**
 * 清理 SSH 工作区 `.code_mode_cache/tool_outputs/` 里过期的大输出副本。
 *
 * 每次往远端写副本后调用 [onSaved]：同一个工作区 6 小时内最多清一次，在后台执行，
 * 失败（例如连接断开）只记日志，下次写副本时再试。
 */
class RemoteToolOutputCleaner internal constructor(
    private val scope: CoroutineScope,
    private val runCommand: suspend (workspaceId: String, command: String) -> Unit,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val lastRunAt = ConcurrentHashMap<String, Long>()

    fun onSaved(workspaceId: String, directory: String) {
        val now = clockMillis()
        var due = false
        lastRunAt.compute(workspaceId) { _, previous ->
            if (previous == null || now - previous >= CLEANUP_INTERVAL_MILLIS) {
                due = true
                now
            } else {
                previous
            }
        }
        if (!due) return
        scope.launch {
            try {
                runCommand(workspaceId, buildToolOutputPruneCommand(directory, REMOTE_TOOL_OUTPUT_RETENTION_DAYS))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 下次写副本时重试
                lastRunAt.remove(workspaceId, now)
                Log.w(TAG, "Failed to prune $directory on workspace $workspaceId", e)
            }
        }
    }
}

/** 只删 [directory] 下一层、超过 [retentionDays] 天没改过的 .txt 副本；目录不存在时什么都不做 */
internal fun buildToolOutputPruneCommand(directory: String, retentionDays: Int): String {
    val quoted = "'" + directory.trimEnd('/').replace("'", "'\\''") + "'"
    return "[ -d $quoted ] && find $quoted -maxdepth 1 -type f -name '*.txt' -mtime +$retentionDays -delete; true"
}
