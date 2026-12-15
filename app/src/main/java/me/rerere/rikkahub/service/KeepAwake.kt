package me.rerere.rikkahub.service

import android.content.Context
import android.os.PowerManager
import android.util.Log

private const val TAG = "KeepAwake"

/**
 * 让 CPU 在息屏后继续运行。前台服务只保证进程不被回收，息屏一会儿之后 CPU 照样会休眠：
 * 流式输出停在半路，计时、重试和轮询也都不走，直到有别的事情把手机唤醒。
 *
 * 每次 [acquire] 最多保持 [timeoutMillis]，到时自动放开，卡住或者漏了释放也不会一直耗电。
 */
internal class KeepAwake(context: Context, name: String, private val timeoutMillis: Long) {
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RikkaHub:$name")
        .apply { setReferenceCounted(false) }

    /** 已经持有时重新计时 */
    fun acquire() {
        runCatching { wakeLock.acquire(timeoutMillis) }
            .onFailure { Log.w(TAG, "Unable to acquire wake lock", it) }
    }

    fun release() {
        runCatching { if (wakeLock.isHeld) wakeLock.release() }
            .onFailure { Log.w(TAG, "Unable to release wake lock", it) }
    }
}
