package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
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
 * 无回弹、跟手顺滑的内容高度过渡（仅用于非流式静态状态切换，如气泡/翻译展开）。
 */
fun Modifier.smoothContentSize(): Modifier = animateContentSize(
    animationSpec = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 700f,
        visibilityThreshold = IntSize(1, 1),
    ),
)

/**
 * 自适应平滑吐字调度器（仿 Claude 的「逐行、从左到右、从容不迫」节奏）。
 *
 * 设计要点：
 * - 历史消息（首次组合时 `initialStreaming == false`）直接 100% 展示，零动画延迟。
 * - 严格限速且单帧最多推进 1 个有效字符/原子语法单元，即使 150-250 tok/s 的高速小模型也能从容逐字浮现。
 * - 遇到行首 Markdown 标题（`## `）、列表项（`- ` / `1. `）、引用（`> `）、行内强调（`**` / `` ` ``）、
 *   链接目标 `](url)` 或代码围栏头时整段原子跨过并带上首个可见字符，彻底消除格式来回跳变导致的闪烁抽动。
 * - 跨换行与句末标点时在低中积压下加入柔和呼吸停顿，形成「一行一行」的自然阅读节奏。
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
        // 积压很高或已进入收尾阶段时取消微停顿，保持稳定推进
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
            // 返回 prevIndex 表示遇到了尚未加载完毕的富文本块（如表格、公式块、Mermaid 图表），
            // 像 Claude 一样暂缓展示，等整个块完整到达后再一次性呈现，避免半截表格/公式反复跳动闪烁
            if (nextIndex == prevIndex) {
                charBudget = 0f
                break
            }
            displayedLength = nextIndex
            // 每个原子单元按 1 步计，保证 Markdown 标记原子跳过后不会吞掉后续帧预算
            steps--

            val newRemaining = targetText.length - displayedLength
            if (isStreaming && newRemaining in 1 until CADENCE_BACKLOG_CUTOFF) {
                val pause = cadencePauseFor(targetText, nextIndex, newRemaining)
                if (pause > 0f) {
                    pauseRemainingSec = pause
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
            // 生成结束后仍保持从容匀速落定，避免小模型提前结束时末尾突然加速
            return max(FINISH_MIN_CHARS_PER_SEC, BASE_CHARS_PER_SEC + remaining * FINISH_CATCHUP_FACTOR)
                .coerceAtMost(FINISH_MAX_CHARS_PER_SEC)
        }
        return (BASE_CHARS_PER_SEC + remaining * STREAM_CATCHUP_FACTOR)
            .coerceAtMost(MAX_STREAMING_CHARS_PER_SEC)
    }

    /**
     * 按单个可见字符推进，同时：
     * - 富文本块（Markdown 表格、独立公式块 `$$`/`\[`、Mermaid 图表块）在流式未闭合时返回 `index` 暂缓展示，
     *   等完整加载后再一次性整块呈现（仿 Claude 处理方式）；
     * - 普通 Markdown 语法前缀/闭合标记原子跨过，避免「半截语法 -> 完整语法」来回跳变。
     */
    private fun advanceAtomically(text: String, index: Int): Int {
        if (index >= text.length) return text.length
        val ch = text[index]
        val atLineStart = index == 0 || text[index - 1] == '\n'

        // 0. 富文本块整块缓冲：表格、独立公式块、Mermaid 图表块未完整到达前暂缓输出，完整后一次性展示
        if (atLineStart) {
            val richBlockResult = tryConsumeRichBlock(text, index)
            if (richBlockResult != RICH_BLOCK_NOT_MATCHED) {
                return richBlockResult
            }
        }

        // 1. 跳过完整的 Markdown 链接目标 `](url)`，避免屏幕上闪现原始 URL
        if (ch == ']' && index + 1 < text.length && text[index + 1] == '(') {
            val closeParen = text.indexOf(')', startIndex = index + 2)
            val nextNewline = text.indexOf('\n', startIndex = index + 2)
            if (closeParen != -1 && (nextNewline == -1 || closeParen < nextNewline) && closeParen - index <= 256) {
                return closeParen + 1
            }
        }

        // 2. 行首普通代码围栏 ```lang\n 整行跨过
        if (atLineStart && (ch == '`' || ch == '~')) {
            var count = 0
            while (index + count < text.length && text[index + count] == ch) count++
            if (count >= 3) {
                val lineEnd = text.indexOf('\n', startIndex = index + count)
                if (lineEnd != -1 && lineEnd - index <= 48) {
                    return lineEnd + 1
                }
            }
        }

        // 3. 行首标题（`## `）、引用（`> `）、无序/有序列表标记（`- ` / `1. `）：连同首个正文字符一起跨过，
        //    避免先以普通段落渲染 `#` 再突然跳成大号标题导致整行高度抽动
        if (atLineStart) {
            val blockPrefixEnd = matchBlockPrefixEnd(text, index)
            if (blockPrefixEnd != -1 && blockPrefixEnd < text.length) {
                return advanceCodePoint(text, blockPrefixEnd)
            }
        }

        // 4. 行内强调/行内代码起始标记（`**`、`__`、`~~`、`` ` ``）：若后面已有内容字符则连同首字符一起跨过
        if (ch == '*' || ch == '_' || ch == '~' || ch == '`') {
            var markerEnd = index
            while (markerEnd < text.length && text[markerEnd] == ch && markerEnd - index < 3) {
                markerEnd++
            }
            if (markerEnd < text.length && text[markerEnd] != '\n' && text[markerEnd] != ' ') {
                return advanceCodePoint(text, markerEnd)
            }
        }

        return advanceCodePoint(text, index)
    }

    /**
     * 检查 `start`（行首）是否是一个需要「完整加载后一次性展示」的富文本块：
     * - 返回 `RICH_BLOCK_NOT_MATCHED`（-1）：不是富文本块，走普通逐字推进；
     * - 返回 `start`：富文本块尚未接收完毕，暂缓推进等待后续 chunk；
     * - 返回 `endIndex > start`：富文本块已完整，一次性展示到 `endIndex`。
     */
    private fun tryConsumeRichBlock(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i] == ' ' && i - start < 3) i++
        if (i >= text.length) return RICH_BLOCK_NOT_MATCHED

        // A. Markdown 表格（行首以 `|` 开头）
        if (text[i] == '|') {
            var cursor = start
            while (cursor < text.length) {
                val nl = text.indexOf('\n', startIndex = cursor)
                val lineEnd = if (nl == -1) text.length else nl
                val lineTrimmed = text.substring(cursor, lineEnd).trim()
                if (!lineTrimmed.startsWith("|")) {
                    // 已经遇到表格之后的非表格行 -> 整张表格完整，一次性展示
                    return cursor
                }
                if (nl == -1) {
                    // 文本末尾仍在表格行内：流式进行中则等待，流式结束则完整展示
                    return if (isStreaming) start else text.length
                }
                cursor = nl + 1
            }
            return if (isStreaming) start else text.length
        }

        // B. 独立公式块（`$$` 或 `\[` 开头）
        if (text.startsWith("$$", i) || text.startsWith("\\[", i)) {
            val endMarker = if (text.startsWith("$$", i)) "$$" else "\\]"
            val closePos = text.indexOf(endMarker, startIndex = i + 2)
            if (closePos == -1) {
                return if (isStreaming) start else text.length
            }
            val afterClose = closePos + endMarker.length
            return if (afterClose < text.length && text[afterClose] == '\n') afterClose + 1 else afterClose
        }

        // C. 可渲染图表/预览代码块（```mermaid / ```svg / ```html）
        val ch = text[i]
        if (ch == '`' || ch == '~') {
            var fenceLen = 0
            while (i + fenceLen < text.length && text[i + fenceLen] == ch) fenceLen++
            if (fenceLen >= 3) {
                val firstNl = text.indexOf('\n', startIndex = i + fenceLen)
                if (firstNl == -1) {
                    // 围栏头还没传完，暂缓等待确认语言类型
                    return if (isStreaming) start else RICH_BLOCK_NOT_MATCHED
                }
                val lang = text.substring(i + fenceLen, firstNl).trim().lowercase()
                if (lang == "mermaid" || lang == "svg" || lang == "html") {
                    val fence = ch.toString().repeat(fenceLen)
                    var cursor = firstNl + 1
                    while (cursor < text.length) {
                        val nl = text.indexOf('\n', startIndex = cursor)
                        val lineEnd = if (nl == -1) text.length else nl
                        val trimmed = text.substring(cursor, lineEnd).trim()
                        if (trimmed.startsWith(fence) && trimmed.all { it == ch }) {
                            return if (nl == -1) text.length else nl + 1
                        }
                        if (nl == -1) break
                        cursor = nl + 1
                    }
                    return if (isStreaming) start else text.length
                }
            }
        }

        return RICH_BLOCK_NOT_MATCHED
    }

    private fun matchBlockPrefixEnd(text: String, start: Int): Int {
        var i = start
        // 允许最多 3 个缩进空格
        while (i < text.length && text[i] == ' ' && i - start < 3) i++
        if (i >= text.length) return -1
        return when (val c = text[i]) {
            '#' -> {
                var j = i
                while (j < text.length && text[j] == '#' && j - i < 6) j++
                if (j < text.length && text[j] == ' ') j + 1 else -1
            }

            '>' -> if (i + 1 < text.length && text[i + 1] == ' ') i + 2 else -1

            '-', '*', '+' -> if (i + 1 < text.length && text[i + 1] == ' ') i + 2 else -1

            in '0'..'9' -> {
                var j = i
                while (j < text.length && text[j] in '0'..'9' && j - i < 4) j++
                if (j + 1 < text.length && (text[j] == '.' || text[j] == ')') && text[j + 1] == ' ') {
                    j + 2
                } else {
                    -1
                }
            }

            else -> -1
        }
    }

    private fun advanceCodePoint(text: String, index: Int): Int {
        if (index >= text.length) return text.length
        val ch = text[index]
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
        if (i > 0 && i < a.length && Character.isHighSurrogate(a[i - 1])) {
            i--
        }
        return i
    }

    companion object {
        private const val RICH_BLOCK_NOT_MATCHED = -1
        private const val INITIAL_REPLAY_LIMIT = 160
        private const val MAX_FRAME_DELTA_SEC = 0.05f
        // 单帧最多推进 1 个字，保证肉眼清晰可见的逐字从左向右浮现
        private const val MAX_BUDGET_PER_FRAME = 1.5f

        // 真正从容的阅读流速：基础 ~18 字/秒（约 1 秒一行），积压大时温和提速并严格封顶在 38 字/秒
        private const val BASE_CHARS_PER_SEC = 18f
        private const val STREAM_CATCHUP_FACTOR = 0.08f
        private const val MAX_STREAMING_CHARS_PER_SEC = 38f

        // 生成结束后同样保持从容不迫，封顶在 44 字/秒平稳收尾
        private const val FINISH_MIN_CHARS_PER_SEC = 32f
        private const val FINISH_CATCHUP_FACTOR = 0.08f
        private const val FINISH_MAX_CHARS_PER_SEC = 44f

        // 柔和的逐行与句末呼吸停顿
        private const val CADENCE_BACKLOG_CUTOFF = 120
        private const val NEWLINE_PAUSE_SEC = 0.045f
        private const val PUNCTUATION_PAUSE_SEC = 0.025f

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
