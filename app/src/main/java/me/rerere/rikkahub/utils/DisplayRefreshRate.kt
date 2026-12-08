package me.rerere.rikkahub.utils

import android.app.Activity
import android.os.Build
import android.view.Display
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 屏幕刷新率偏好。
 *
 * 不少系统（尤其是国产 ROM）默认把第三方应用锁在 60Hz，只有应用主动声明想要的显示模式才会放开到 90/120Hz。
 * 这里按设置选一个和当前分辨率相同、刷新率最接近的显示模式交给窗口；选「跟随系统」时清掉偏好，交还给系统调度。
 */
object DisplayRefreshRate {
    /** 跟随系统，不指定刷新率 */
    const val FOLLOW_SYSTEM = 0

    /** 当前屏幕在当前分辨率下支持的刷新率，取整去重后升序排列 */
    fun supportedRates(activity: Activity): List<Int> {
        val display = activity.currentDisplay() ?: return emptyList()
        return display.sameResolutionModes()
            .map { it.refreshRate.roundToInt() }
            .distinct()
            .sorted()
    }

    fun apply(activity: Activity, preferredRate: Int) {
        val window = activity.window ?: return
        val params = window.attributes
        val (modeId, refreshRate) = if (preferredRate <= FOLLOW_SYSTEM) {
            0 to 0f
        } else {
            val display = activity.currentDisplay() ?: return
            val mode = display.sameResolutionModes()
                .minWithOrNull(
                    compareBy<Display.Mode> { abs(it.refreshRate - preferredRate) }
                        // 同样接近时取刷新率高的那个
                        .thenByDescending { it.refreshRate },
                ) ?: return
            mode.modeId to mode.refreshRate
        }
        if (params.preferredDisplayModeId == modeId && params.preferredRefreshRate == refreshRate) return
        params.preferredDisplayModeId = modeId
        params.preferredRefreshRate = refreshRate
        window.attributes = params
    }

    @Suppress("DEPRECATION")
    private fun Activity.currentDisplay(): Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { display }.getOrNull()
    } else {
        windowManager.defaultDisplay
    }

    // 只在当前分辨率的模式里挑，避免切刷新率时顺带把分辨率也改了
    private fun Display.sameResolutionModes(): List<Display.Mode> {
        val current = mode
        return supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }.ifEmpty { listOf(current) }
    }
}
