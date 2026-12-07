package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlin.math.max
import kotlin.math.min

/**
 * 流式输出平滑吐字状态。
 *
 * @param text 当前应当渲染到界面上的文本前缀
 * @param isAnimating 仍在流式生成，或缓冲队列里还有未吐完的字符
 */
@Immutable
data class SmoothStreamingState(
    val text: String,
    val isAnimating: Boolean,
)

/**
 * 无回弹、跟手顺滑的流式高度展开动画：新行折行出现时平滑舒展，不跳动、不回弹。
 */
fun Modifier.smoothContentSize(): Modifier = animateContentSize(
    animationSpec = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 700f,
        visibilityThreshold = IntSize(1, 1),
    ),
)

private const val MAX_OFFSCREEN_FADE_HEIGHT_PX = 3600f

/**
 * 仅在流式生成期间作用于正文底部的柔和透明度渐隐遮罩：
 * 让新浮现的文字在底部呈现朦胧渐入的过渡，自然衔接下方的单行状态提示；
 * 生成结束后遮罩在 360ms 内柔和散去，恢复 100% 清晰，归零后关闭离屏合成（零额外开销）。
 */
@Composable
fun Modifier.streamingBottomFade(
    active: Boolean,
    fadeHeight: Dp = 38.dp,
): Modifier {
    val progress by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = if (active) {
            tween(durationMillis = 220, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 360, easing = FastOutSlowInEasing)
        },
        label = "StreamingBottomFadeProgress",
    )
    if (progress <= 0.001f) return this

    val fallbackBg = MaterialTheme.colorScheme.background
    return this
        .graphicsLayer {
            // 合理高度内启用离屏合成做真透明渐隐（适配任意背景图与渐变）；超长消息自动退回背景色柔化避免超出 GPU 纹理上限
            compositingStrategy = if (size.height <= MAX_OFFSCREEN_FADE_HEIGHT_PX) {
                CompositingStrategy.Offscreen
            } else {
                CompositingStrategy.Auto
            }
        }
        .drawWithContent {
            drawContent()
            if (size.height <= 1f) return@drawWithContent
            val effectiveFade = min(fadeHeight.toPx(), size.height * 0.42f)
            if (effectiveFade <= 1f) return@drawWithContent
            val startY = size.height - effectiveFade

            if (size.height <= MAX_OFFSCREEN_FADE_HEIGHT_PX) {
                val brush = Brush.verticalGradient(
                    0.0f to Color.Black,
                    0.42f to Color.Black.copy(alpha = 1f - 0.28f * progress),
                    0.78f to Color.Black.copy(alpha = 1f - 0.74f * progress),
                    1.0f to Color.Black.copy(alpha = 1f - 0.96f * progress),
                    startY = startY,
                    endY = size.height,
                )
                drawRect(
                    brush = brush,
                    topLeft = Offset(0f, startY),
                    size = Size(size.width, effectiveFade),
                    blendMode = BlendMode.DstIn,
                )
            } else {
                val veil = Brush.verticalGradient(
                    0.0f to Color.Transparent,
                    0.5f to fallbackBg.copy(alpha = 0.45f * progress),
                    1.0f to fallbackBg.copy(alpha = 0.92f * progress),
                    startY = startY,
                    endY = size.height,
                )
                drawRect(
                    brush = veil,
                    topLeft = Offset(0f, startY),
                    size = Size(size.width, effectiveFade),
                )
            }
        }
}

/**
 * 自适应平滑吐字调度器（仿 Claude 的「逐行、从左到右、从容不迫且不显拖沓」节奏）。
 *
 * 设计要点：
 * - 历史消息（首次组合时 `initialStreaming == false`）直接 100% 展示，零动画延迟。
 * - 网络包往往成批到达（一次 20~80 字再停顿），调度器按屏幕刷新帧平滑拆解输出：
 *   - 积压少时保持温和可读的基础流速，逐字从左向右浮现；
 *   - 积压多时按积压量线性提速追赶，确保高吞吐模型也不会显得缓慢或落后；
 *   - 跨换行与句末标点时在低积压下加入极轻微的呼吸停顿，形成「一行一行」的从容节奏，
 *     一旦积压升高则自动归零，绝不拖慢整体速度；
 *   - 遇到 Markdown 链接目标 `](...)` 或代码围栏头时整段跨过，避免裸语法闪烁；
 *   - 生成结束后快速平滑收尾，让最后几个字自然落地而不是生硬跳出。
 */
internal class StreamingTextPacer(
    initialText: String,
    initialStreaming: Boolean,
) {
    private var targetText: String = initialText
    private var isStreaming: Boolean = initialStreaming

    // 首次进入页面时若消息已在后台流式输出了很长一段，直接从当前长度接续，不从头重放
    private var displayedLength: Int = if (initialStreaming && initialText.length <= INITIAL_REPLAY_LIMIT) {
        0
    } else {
        initialText.length
    }

    private var charBudget: Float = 0f
    private var pauseRemainingSec: Float = 0f

    val displayedText: String
        get() = if (displayedLength >= targetText.length) {
            targetText
        } else {
            targetText.substring(0, displayedLength)
        }

    val isAnimating: Boolean
        get() = isStreaming || displayedLength < targetText.length

    val hasPendingChars: Boolean
        get() = displayedLength < targetText.length

    fun updateTarget(newText: String, streaming: Boolean) {
        val previousDisplayed = displayedText
        targetText = newText
        isStreaming = streaming

        // 非流式且从未处于动画追赶中，直接全量显示
        if (!streaming && displayedLength == previousDisplayed.length && previousDisplayed == newText) {
            displayedLength = newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
            return
        }

        if (displayedLength > newText.length) {
            displayedLength = newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
        } else if (displayedLength > 0 && !newText.startsWith(previousDisplayed)) {
            // 重试或生成结束后的正则后处理改写了已展示前缀：对齐到公共前缀，避免错位
            val common = commonPrefixLength(previousDisplayed, newText)
            displayedLength = if (streaming) common else newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
        }
    }

    /**
     * 推进一帧，返回当前应当展示的文本。
     */
    fun step(deltaSeconds: Float): String {
        val dt = deltaSeconds.coerceIn(0f, MAX_FRAME_DELTA_SEC)
        if (displayedLength >= targetText.length || dt <= 0f) {
            return displayedText
        }

        val remaining = targetText.length - displayedLength
        // 积压升高或已进入收尾阶段时立即取消微停顿，确保追赶干脆利落
        if (pauseRemainingSec > 0f) {
            if (!isStreaming || remaining >= CADENCE_BACKLOG_CUTOFF) {
                pauseRemainingSec = 0f
            } else {
                pauseRemainingSec -= dt
                if (pauseRemainingSec > 0f) return displayedText
                pauseRemainingSec = 0f
            }
        }

        val charsPerSec = computeSpeed(remaining, isStreaming)
        charBudget = min(charBudget + charsPerSec * dt, MAX_BUDGET_PER_FRAME)

        var steps = charBudget.toInt()
        if (steps <= 0) {
            return displayedText
        }
        charBudget -= steps

        while (steps > 0 && displayedLength < targetText.length) {
            val prevIndex = displayedLength
            val nextIndex = advanceAtomically(targetText, prevIndex)
            val advanced = nextIndex - prevIndex
            displayedLength = nextIndex
            steps = (steps - advanced).coerceAtLeast(0)

            val newRemaining = targetText.length - displayedLength
            if (isStreaming && newRemaining in 1 until CADENCE_BACKLOG_CUTOFF) {
                val pause = cadencePauseFor(targetText, nextIndex, newRemaining)
                if (pause > 0f) {
                    pauseRemainingSec = pause
                    // 跨过换行后在本帧收住，形成清晰的逐行浮现感
                    charBudget = 0f
                    break
                }
            }
        }

        if (displayedLength >= targetText.length) {
            displayedLength = targetText.length
            charBudget = 0f
            pauseRemainingSec = 0f
        }
        return displayedText
    }

    private fun computeSpeed(remaining: Int, streaming: Boolean): Float {
        if (!streaming) {
            // 小模型常在 1~2 秒内提前结束流式，收尾同样受柔和上限约束，避免末尾整段倾泻
            return max(FINISH_MIN_CHARS_PER_SEC, BASE_CHARS_PER_SEC + remaining * FINISH_CATCHUP_FACTOR)
                .coerceAtMost(FINISH_MAX_CHARS_PER_SEC)
        }
        return (BASE_CHARS_PER_SEC + remaining * STREAM_CATCHUP_FACTOR)
            .coerceAtMost(MAX_STREAMING_CHARS_PER_SEC)
    }

    /**
     * 按字符推进，同时保护 UTF-16 代理对并整段跨过完整的 Markdown 链接目标 / 代码围栏头，
     * 避免渲染层出现半截语法闪烁。
     */
    private fun advanceAtomically(text: String, index: Int): Int {
        if (index >= text.length) return text.length
        val ch = text[index]

        // 跳过完整的 Markdown 链接目标 `](url)`，避免在屏幕上闪现原始 URL
        if (ch == ']' && index + 1 < text.length && text[index + 1] == '(') {
            val closeParen = text.indexOf(')', startIndex = index + 2)
            val nextNewline = text.indexOf('\n', startIndex = index + 2)
            if (closeParen != -1 && (nextNewline == -1 || closeParen < nextNewline) && closeParen - index <= 256) {
                return closeParen + 1
            }
        }

        // 行首代码围栏 ```lang\n 整行跨过，避免代码块标题闪动
        if ((ch == '`' || ch == '~') && (index == 0 || text[index - 1] == '\n')) {
            var count = 0
            while (index + count < text.length && text[index + count] == ch) count++
            if (count >= 3) {
                val lineEnd = text.indexOf('\n', startIndex = index + count)
                if (lineEnd != -1 && lineEnd - index <= 48) {
                    return lineEnd + 1
                }
            }
        }

        // 保护 Emoji / 增补平面字符的高低代理对
        return if (Character.isHighSurrogate(ch) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1])) {
            index + 2
        } else {
            index + 1
        }
    }

    private fun cadencePauseFor(text: String, nextIndex: Int, remaining: Int): Float {
        val lastChar = text[nextIndex - 1]
        val scale = 1f - (remaining.toFloat() / CADENCE_BACKLOG_CUTOFF)
        return when {
            lastChar == '\n' -> NEWLINE_PAUSE_SEC * scale
            lastChar in SENTENCE_END_PUNCTUATION && isSentenceBoundary(text, nextIndex) ->
                PUNCTUATION_PAUSE_SEC * scale
            else -> 0f
        }
    }

    private fun isSentenceBoundary(text: String, nextIndex: Int): Boolean {
        if (nextIndex >= text.length) return true
        val next = text[nextIndex]
        return next == ' ' || next == '\n' || next == '\t' || next.code > 0x2E7F
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = min(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        // 不把代理对从中间截断
        if (i > 0 && i < a.length && Character.isHighSurrogate(a[i - 1])) {
            i--
        }
        return i
    }

    companion object {
        private const val INITIAL_REPLAY_LIMIT = 160
        private const val MAX_FRAME_DELTA_SEC = 0.05f
        // 单帧最多推进 2 个字，确保高吞吐小模型也保持清晰的逐字从左向右浮现
        private const val MAX_BUDGET_PER_FRAME = 2.5f

        // 更从容的阅读流速（整体再下调 ~25%）：基础 ~27 字/秒，严格封顶在 78 字/秒
        private const val BASE_CHARS_PER_SEC = 27f
        private const val STREAM_CATCHUP_FACTOR = 0.30f
        private const val MAX_STREAMING_CHARS_PER_SEC = 78f

        // 生成结束后保持从容收尾，封顶在 92 字/秒
        private const val FINISH_MIN_CHARS_PER_SEC = 50f
        private const val FINISH_CATCHUP_FACTOR = 0.40f
        private const val FINISH_MAX_CHARS_PER_SEC = 92f

        // 低中积压时的轻节奏呼吸：跨行 38ms、句末 20ms，积压 >= 80 字时归零
        private const val CADENCE_BACKLOG_CUTOFF = 80
        private const val NEWLINE_PAUSE_SEC = 0.038f
        private const val PUNCTUATION_PAUSE_SEC = 0.020f

        private val SENTENCE_END_PUNCTUATION = setOf('。', '！', '？', '.', '!', '?')
    }
}

/**
 * 将流式到达的原始文本平滑转换为按帧逐字浮现的展示状态。
 *
 * 非流式历史消息零开销直接返回原文；流式消息仅在存在待吐出字符时运行帧循环，追平后自动挂起。
 */
@Composable
fun rememberSmoothStreamingText(
    content: String,
    streaming: Boolean,
): SmoothStreamingState {
    val pacer = remember { StreamingTextPacer(content, streaming) }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    var renderedText by remember { mutableStateOf(pacer.displayedText) }
    var isAnimating by remember { mutableStateOf(pacer.isAnimating) }

    // 同步最新目标文本与流式标记；历史消息零开销直接输出
    pacer.updateTarget(content, streaming)
    if (pacer.hasPendingChars) {
        if (!isAnimating) isAnimating = true
        wakeChannel.trySend(Unit)
    } else {
        if (renderedText != pacer.displayedText) renderedText = pacer.displayedText
        if (isAnimating != pacer.isAnimating) isAnimating = pacer.isAnimating
    }

    LaunchedEffect(pacer) {
        while (true) {
            if (!pacer.hasPendingChars) {
                if (renderedText != pacer.displayedText) renderedText = pacer.displayedText
                if (isAnimating != pacer.isAnimating) isAnimating = pacer.isAnimating
                wakeChannel.receive()
                continue
            }
            isAnimating = true
            var lastFrameNanos = 0L
            while (pacer.hasPendingChars) {
                withFrameNanos { frameNanos ->
                    val deltaSec = if (lastFrameNanos == 0L) {
                        1f / 60f
                    } else {
                        (frameNanos - lastFrameNanos) / 1_000_000_000f
                    }
                    lastFrameNanos = frameNanos
                    val next = pacer.step(deltaSec)
                    if (next != renderedText) {
                        renderedText = next
                    }
                }
            }
            renderedText = pacer.displayedText
            isAnimating = pacer.isAnimating
        }
    }

    return SmoothStreamingState(
        text = renderedText,
        isAnimating = isAnimating,
    )
}
