package me.rerere.rikkahub.utils

import android.os.Process
import android.os.SystemClock
import android.util.Log
import me.rerere.rikkahub.BuildConfig

/**
 * 冷启动耗时打点，只在 debug 包里输出日志。
 *
 * 以进程创建时间为起点，方便把 Application 初始化和首帧卡顿分开看。
 */
object StartupTrace {
    private const val TAG = "StartupTrace"
    private val appStartUptime = Process.getStartUptimeMillis()

    private val marks = mutableListOf<Pair<String, Long>>()

    fun mark(label: String) {
        if (!BuildConfig.DEBUG) return
        marks += label to SystemClock.uptimeMillis()
        Log.i(TAG, "$label: +${SystemClock.uptimeMillis() - appStartUptime}ms (process start)")
    }

    fun dump() {
        if (!BuildConfig.DEBUG) return
        val report = buildString {
            appendLine("冷启动各阶段（相对进程创建）：")
            marks.forEach { (label, at) ->
                appendLine("  $label: +${at - appStartUptime}ms")
            }
        }
        Log.i(TAG, report)
    }
}
