package me.rerere.rikkahub.ui.components.richtext

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import me.rerere.bettertext.text.BetterText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Image02
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.ui.components.LocalExportContext
import kotlin.math.max
import kotlin.math.min

/**
 * 单个刚浮现字符区间的半透明渐显快照。
 */
@Immutable
data class StreamingFadeSpan(
    val start: Int,
    val end: Int,
    val alpha: Float,
)

/**
 * 正在完整缓冲中、即将一次性呈现的富文本卡片类型，用于在展示前呈现骨架加载动画作为铺垫。
 */
enum class PendingRichBlockType {
    TABLE,
    MATH,
    DIAGRAM,
}

/**
 * 流式输出平滑吐字状态。
 *
 * @param text 当前应当渲染到界面上的文本前缀
 * @param isAnimating 仍在流式生成，或缓冲队列里还有未吐完/未渐显完的字符
 * @param fadeSpans 末尾刚浮现字符的半透明渐显区间（从左到右逐字由透明淡入到清晰）
 * @param pendingRichBlock 当前正在缓冲等待完整呈现的富文本卡片类型（表格/公式/图表）
 * @param pendingRichBlockReadyText 富文本块完整接收后的源码（用于让骨架提前贴合真实高度并在原位淡入，避免高度跳变）
 * @param richBlockRevealProgress 富文本块从骨架淡入到真实内容的进度（0f..1f）
 */
@Immutable
data class SmoothStreamingState(
    val text: String,
    val isAnimating: Boolean,
    val fadeSpans: List<StreamingFadeSpan> = emptyList(),
    val pendingRichBlock: PendingRichBlockType? = null,
    val pendingRichBlockReadyText: String? = null,
    val richBlockRevealProgress: Float = 0f,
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
 * 单条助手消息内图表与图片的串行呈现协调器：
 * - 历史消息（`isLiveSession == false`）全部零延迟直接展示；
 * - 流式/新生成的回复中，所有注册的图表与图片按顺序逐个进入视口，每个至少展示 1 秒骨架微光动画后原地淡入。
 */
@Stable
internal class MessageRevealCoordinator(
    initiallyStreaming: Boolean,
) {
    var isLiveSession by mutableStateOf(initiallyStreaming)
        private set

    private val queue = mutableStateListOf<String>()
    private val revealed = mutableStateMapOf<String, Boolean>()

    val isAnimating: Boolean
        get() = isLiveSession && queue.any { revealed[it] != true }

    fun markLive() {
        if (!isLiveSession) isLiveSession = true
    }

    fun register(id: String) {
        if (!isLiveSession) {
            if (revealed[id] != true) revealed[id] = true
            return
        }
        if (id !in queue) {
            queue.add(id)
        }
    }

    fun isVisible(id: String): Boolean {
        if (!isLiveSession) return true
        if (revealed[id] == true) return true
        val head = queue.firstOrNull { revealed[it] != true }
        return head == id
    }

    fun isRevealed(id: String): Boolean {
        if (!isLiveSession) return true
        return revealed[id] == true
    }

    fun markRevealed(id: String) {
        revealed[id] = true
    }
}

internal val LocalMessageRevealCoordinator = compositionLocalOf<MessageRevealCoordinator?> { null }

/**
 * 等高原位淡入容器：真实内容始终参与测量以锁定最终高度，骨架层以 `matchParentSize()` 覆盖其上。
 * 切换瞬间容器高度变化为 0px，彻底消除「先在底部闪出多余高度、再瞬间上移补全」的二次闪烁。
 */
@Composable
internal fun ExactHeightRevealBox(
    revealed: Boolean,
    modifier: Modifier = Modifier,
    loadingContent: @Composable BoxScope.() -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val contentAlpha by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "RevealContentAlpha",
    )
    val skeletonAlpha by animateFloatAsState(
        targetValue = if (revealed) 0f else 1f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "RevealSkeletonAlpha",
    )
    Box(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = contentAlpha },
            content = content,
        )
        if (skeletonAlpha > 0.005f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = skeletonAlpha },
                content = loadingContent,
            )
        }
    }
}

/**
 * 聊天回复中的全宽圆角图片组件：
 * - 历史消息直接通过 [ZoomableAsyncImage] 零延迟展示；
 * - 新生成的流式回复接入 [LocalMessageRevealCoordinator]，强制至少展示 1 秒柔和微光加载动画，
 *   并在加载期内预先锁定图片真实纵横比高度，1 秒后原位平滑淡入（零高度跳变、多图逐个串行）。
 */
@Composable
internal fun ChatReplyImage(
    model: String?,
    contentDescription: String?,
    revealKey: String,
    modifier: Modifier = Modifier,
    isSourcePending: Boolean = false,
) {
    val coordinator = LocalMessageRevealCoordinator.current
    if (coordinator == null || !coordinator.isLiveSession) {
        if (isSourcePending || model.isNullOrBlank()) {
            ImageLoadingSkeleton(
                modifier = modifier
                    .fillMaxWidth()
                    .height(180.dp),
            )
        } else {
            ZoomableAsyncImage(
                model = model,
                contentDescription = contentDescription,
                contentScale = ContentScale.FillWidth,
                modifier = modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large),
            )
        }
        return
    }

    remember(coordinator, revealKey) {
        coordinator.register(revealKey)
        Unit
    }
    if (!coordinator.isVisible(revealKey)) return

    val context = LocalContext.current
    val export = LocalExportContext.current
    var showImageViewer by remember(revealKey) { mutableStateOf(false) }
    // 0 = 加载中, 1 = 解码成功, 2 = 加载失败
    var loadState by remember(revealKey, model) { mutableIntStateOf(0) }
    val startedAtMs = remember(revealKey) { SystemClock.elapsedRealtime() }
    val isRevealed = coordinator.isRevealed(revealKey)

    LaunchedEffect(revealKey, isSourcePending, loadState, isRevealed) {
        if (!isRevealed && !isSourcePending && !model.isNullOrBlank() && loadState != 0) {
            val remaining = MIN_IMAGE_LOADING_MS - (SystemClock.elapsedRealtime() - startedAtMs)
            if (remaining > 0L) delay(remaining)
            coordinator.markRevealed(revealKey)
        }
    }

    val imageAlpha by animateFloatAsState(
        targetValue = if (isRevealed) 1f else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "ReplyImageAlpha",
    )
    val skeletonAlpha by animateFloatAsState(
        targetValue = if (isRevealed) 0f else 1f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "ReplyImageSkeletonAlpha",
    )

    val shape = MaterialTheme.shapes.large
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .animateContentSize(
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
            ),
    ) {
        if (!isSourcePending && !model.isNullOrBlank()) {
            val coilModel = remember(context, model, export) {
                ImageRequest.Builder(context)
                    .data(model)
                    .crossfade(false)
                    .allowHardware(!export)
                    .build()
            }
            AsyncImage(
                model = coilModel,
                contentDescription = contentDescription,
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (loadState != 1) Modifier.height(180.dp) else Modifier)
                    .graphicsLayer { alpha = imageAlpha }
                    .then(
                        if (isRevealed && loadState == 1) {
                            Modifier.clickable { showImageViewer = true }
                        } else {
                            Modifier
                        },
                    ),
                onSuccess = { loadState = 1 },
                onError = { loadState = 2 },
            )
            if (isRevealed && loadState == 2) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "图片加载失败",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp),
            )
        }

        if (skeletonAlpha > 0.005f) {
            ImageLoadingSkeleton(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = skeletonAlpha },
            )
        }
    }

    if (showImageViewer && !model.isNullOrBlank()) {
        ImagePreviewDialog(images = listOf(model)) {
            showImageViewer = false
        }
    }
}

/**
 * 无边框全宽圆角图片加载微光占位，视觉语言与无卡片全宽圆角图片保持一致。
 */
@Composable
internal fun ImageLoadingSkeleton(
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.large
    Box(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .shimmer(isLoading = true),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Image02,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.size(26.dp),
            )
            Text(
                text = "正在加载图片...",
                fontSize = 12.sp,
                lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
            )
        }
    }
}

private const val MIN_IMAGE_LOADING_MS = 1000L

private data class CharRevealRecord(
    val start: Int,
    val end: Int,
    val revealedAtSec: Float,
)

/**
 * 自适应平滑吐字调度器（仿 Claude 的「逐行、从左到右、逐字渐显且从容不迫」节奏）。
 *
 * 设计要点：
 * - 历史消息（首次组合时 `initialStreaming == false`）直接 100% 展示，零动画延迟。
 * - 记录每个新浮现字符的精确出现时刻，在 260ms 内从半透明平滑淡入到 100% 清晰，形成从左到右的「从无到有」波纹。
 * - 富文本块（Markdown 表格、独立公式块、Mermaid/SVG/HTML 图表块）完整加载后至少展示 1 秒等高骨架微光，再原位淡入。
 * - 行首标题/列表/引用及行内强调符号原子跨过，避免格式来回切换引起闪烁。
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
    private var elapsedSec: Float = 0f
    private val recentReveals = ArrayDeque<CharRevealRecord>()
    private var activeRichBlockStart: Int = -1
    private var activeRichBlockStartedAtSec: Float = 0f
    var pendingRichBlock: PendingRichBlockType? = null
        private set
    var pendingRichBlockReadyText: String? = null
        private set
    var richBlockRevealProgress: Float = 0f
        private set

    val displayedText: String
        get() = if (displayedLength >= targetText.length) {
            targetText
        } else {
            targetText.substring(0, displayedLength)
        }

    val hasPendingChars: Boolean
        get() = displayedLength < targetText.length

    val hasActiveFades: Boolean
        get() = recentReveals.isNotEmpty()

    val needsFrame: Boolean
        get() = hasPendingChars || hasActiveFades

    val isAnimating: Boolean
        get() = isStreaming || hasPendingChars || hasActiveFades

    fun currentFadeSpans(): List<StreamingFadeSpan> {
        if (recentReveals.isEmpty()) return emptyList()
        return buildList(recentReveals.size) {
            for (record in recentReveals) {
                val age = elapsedSec - record.revealedAtSec
                val t = (age / CHAR_FADE_DURATION_SEC).coerceIn(0f, 1f)
                // 二次缓出：起手柔和半透，快速顺滑落定到清晰
                val eased = 1f - (1f - t) * (1f - t)
                val alpha = MIN_CHAR_FADE_ALPHA + (1f - MIN_CHAR_FADE_ALPHA) * eased
                if (alpha < 0.995f && record.end <= displayedLength) {
                    add(StreamingFadeSpan(record.start, record.end, alpha))
                }
            }
        }
    }

    fun updateTarget(newText: String, streaming: Boolean) {
        val previousDisplayed = displayedText
        targetText = newText
        isStreaming = streaming

        // 非流式且从未处于动画追赶中，直接全量显示
        if (!streaming && displayedLength == previousDisplayed.length && previousDisplayed == newText && recentReveals.isEmpty()) {
            displayedLength = newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
            return
        }

        if (displayedLength > newText.length) {
            displayedLength = newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
            recentReveals.clear()
            clearPendingRichBlock()
        } else if (displayedLength > 0 && !newText.startsWith(previousDisplayed)) {
            // 重试或生成结束后的正则后处理改写了已展示前缀：对齐到公共前缀，避免错位
            val common = commonPrefixLength(previousDisplayed, newText)
            displayedLength = if (streaming) common else newText.length
            charBudget = 0f
            pauseRemainingSec = 0f
            recentReveals.clear()
            clearPendingRichBlock()
        }
    }

    private fun clearPendingRichBlock() {
        activeRichBlockStart = -1
        pendingRichBlock = null
        pendingRichBlockReadyText = null
        richBlockRevealProgress = 0f
    }

    /**
     * 推进一帧，更新吐字游标、末尾字符的半透明渐显进度与富文本块等高淡入进度。
     */
    fun step(deltaSeconds: Float): String {
        val dt = deltaSeconds.coerceIn(0f, MAX_FRAME_DELTA_SEC)
        if (dt <= 0f) return displayedText

        elapsedSec += dt
        pruneExpiredReveals()

        if (displayedLength >= targetText.length) {
            clearPendingRichBlock()
            return displayedText
        }

        // 若当前游标正停在富文本块上，每帧直接刷新 1 秒铺垫计时与原位淡入进度，保证 60/120fps 顺滑过渡
        if (activeRichBlockStart == displayedLength) {
            val richNext = tryConsumeRichBlock(targetText, displayedLength)
            if (richNext == displayedLength) {
                charBudget = 0f
                return displayedText
            }
            if (richNext > displayedLength) {
                displayedLength = richNext
                charBudget = 0f
                pauseRemainingSec = 0f
                return displayedText
            }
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
            // 返回 prevIndex 表示遇到了尚未加载完毕或仍在 1 秒铺垫/淡入中的富文本块，暂缓推进
            if (nextIndex == prevIndex) {
                charBudget = 0f
                break
            }
            val revealedRichBlock = (nextIndex - prevIndex) > 16
            displayedLength = nextIndex
            // 普通逐字推进记录渐显时间；整块富文本呈现后本帧收住，确保多个块严格逐个依次加载
            if (revealedRichBlock) {
                charBudget = 0f
                break
            } else {
                recentReveals.addLast(CharRevealRecord(prevIndex, nextIndex, elapsedSec))
            }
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

    private fun pruneExpiredReveals() {
        while (recentReveals.isNotEmpty() && elapsedSec - recentReveals.first().revealedAtSec >= CHAR_FADE_DURATION_SEC) {
            recentReveals.removeFirst()
        }
    }

    private fun computeSpeed(remaining: Int, streaming: Boolean): Float {
        if (!streaming) {
            return max(FINISH_MIN_CHARS_PER_SEC, BASE_CHARS_PER_SEC + remaining * FINISH_CATCHUP_FACTOR)
                .coerceAtMost(FINISH_MAX_CHARS_PER_SEC)
        }
        return (BASE_CHARS_PER_SEC + remaining * STREAM_CATCHUP_FACTOR)
            .coerceAtMost(MAX_STREAMING_CHARS_PER_SEC)
    }

    private fun advanceAtomically(text: String, index: Int): Int {
        if (index >= text.length) return text.length
        val ch = text[index]
        val atLineStart = index == 0 || text[index - 1] == '\n'

        // 0. 富文本块整块缓冲：表格、独立公式块、Mermaid/SVG/HTML 块未完整到达前暂缓输出
        if (atLineStart) {
            val richBlockResult = tryConsumeRichBlock(text, index)
            if (richBlockResult != RICH_BLOCK_NOT_MATCHED) {
                return richBlockResult
            }
        }

        // 1. 跳过完整的 Markdown 链接目标 `](url)`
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

        // 3. 行首标题（`## `）、引用（`> `）、列表标记（`- ` / `1. `）：连同首个正文字符一起跨过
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

    private fun tryConsumeRichBlock(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i] == ' ' && i - start < 3) i++
        if (i >= text.length) return RICH_BLOCK_NOT_MATCHED

        // A. Markdown 表格（行首以 `|` 开头）
        if (text[i] == '|') {
            var cursor = start
            var readyEnd = -1
            while (cursor < text.length) {
                val nl = text.indexOf('\n', startIndex = cursor)
                val lineEnd = if (nl == -1) text.length else nl
                val lineTrimmed = text.substring(cursor, lineEnd).trim()
                if (!lineTrimmed.startsWith("|")) {
                    readyEnd = cursor
                    break
                }
                if (nl == -1) {
                    if (!isStreaming) readyEnd = text.length
                    break
                }
                cursor = nl + 1
            }
            if (readyEnd == -1 && !isStreaming) readyEnd = text.length
            return holdOrRevealRichBlock(text, start, readyEnd, PendingRichBlockType.TABLE)
        }

        // B. 独立公式块（`$$` 或 `\[` 开头）
        if (text.startsWith("$$", i) || text.startsWith("\\[", i)) {
            val endMarker = if (text.startsWith("$$", i)) "$$" else "\\]"
            val closePos = text.indexOf(endMarker, startIndex = i + 2)
            val readyEnd = when {
                closePos != -1 -> {
                    val afterClose = closePos + endMarker.length
                    if (afterClose < text.length && text[afterClose] == '\n') afterClose + 1 else afterClose
                }
                !isStreaming -> text.length
                else -> -1
            }
            return holdOrRevealRichBlock(text, start, readyEnd, PendingRichBlockType.MATH)
        }

        // C. 可渲染图表/预览代码块（```mermaid / ```svg / ```html）
        val ch = text[i]
        if (ch == '`' || ch == '~') {
            var fenceLen = 0
            while (i + fenceLen < text.length && text[i + fenceLen] == ch) fenceLen++
            if (fenceLen >= 3) {
                val firstNl = text.indexOf('\n', startIndex = i + fenceLen)
                if (firstNl == -1) {
                    return if (isStreaming) start else RICH_BLOCK_NOT_MATCHED
                }
                val lang = text.substring(i + fenceLen, firstNl).trim().lowercase()
                if (lang == "mermaid" || lang == "svg" || lang == "html") {
                    val fence = ch.toString().repeat(fenceLen)
                    var cursor = firstNl + 1
                    var readyEnd = -1
                    while (cursor < text.length) {
                        val nl = text.indexOf('\n', startIndex = cursor)
                        val lineEnd = if (nl == -1) text.length else nl
                        val trimmed = text.substring(cursor, lineEnd).trim()
                        if (trimmed.startsWith(fence) && trimmed.all { it == ch }) {
                            readyEnd = if (nl == -1) text.length else nl + 1
                            break
                        }
                        if (nl == -1) break
                        cursor = nl + 1
                    }
                    if (readyEnd == -1 && !isStreaming) readyEnd = text.length
                    // Mermaid 由组件自身接入 MessageRevealCoordinator 完成至少 1 秒串行加载与原位淡入，
                    // 避免先在铺垫槽创建临时 WebView、合入正文后又销毁重建导致二次白屏闪烁
                    if (lang == "mermaid") {
                        return if (readyEnd == -1) {
                            pendingRichBlock = PendingRichBlockType.DIAGRAM
                            pendingRichBlockReadyText = null
                            richBlockRevealProgress = 0f
                            start
                        } else {
                            clearPendingRichBlock()
                            readyEnd
                        }
                    }
                    return holdOrRevealRichBlock(text, start, readyEnd, PendingRichBlockType.DIAGRAM)
                }
            }
        }

        clearPendingRichBlock()
        return RICH_BLOCK_NOT_MATCHED
    }

    /**
     * 确保每个富文本卡片（表格 / 公式 / 图表）在呈现前都至少展示 [RICH_BLOCK_MIN_LOADING_SEC]（1 秒）
     * 的等高骨架加载动画，并在随后 [RICH_BLOCK_REVEAL_FADE_SEC]（260ms）内原位交叉淡入真实内容，
     * 切换瞬间 0px 高度跳变，且多个块之间严格逐个串行加载。
     */
    private fun holdOrRevealRichBlock(
        text: String,
        start: Int,
        readyEnd: Int,
        type: PendingRichBlockType,
    ): Int {
        if (activeRichBlockStart != start) {
            activeRichBlockStart = start
            activeRichBlockStartedAtSec = elapsedSec
        }
        val elapsedSinceStart = elapsedSec - activeRichBlockStartedAtSec
        if (readyEnd == -1) {
            pendingRichBlock = type
            pendingRichBlockReadyText = null
            richBlockRevealProgress = 0f
            return start
        }
        val readyText = text.substring(start, readyEnd)
        if (elapsedSinceStart < RICH_BLOCK_MIN_LOADING_SEC) {
            pendingRichBlock = type
            pendingRichBlockReadyText = readyText
            richBlockRevealProgress = 0f
            return start
        }
        val revealElapsed = elapsedSinceStart - RICH_BLOCK_MIN_LOADING_SEC
        if (revealElapsed < RICH_BLOCK_REVEAL_FADE_SEC) {
            pendingRichBlock = type
            pendingRichBlockReadyText = readyText
            val t = (revealElapsed / RICH_BLOCK_REVEAL_FADE_SEC).coerceIn(0f, 1f)
            richBlockRevealProgress = 1f - (1f - t) * (1f - t)
            return start
        }
        clearPendingRichBlock()
        return readyEnd
    }

    private fun matchBlockPrefixEnd(text: String, start: Int): Int {
        var i = start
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
        private const val MAX_BUDGET_PER_FRAME = 2.0f

        // 黄金从容档位：基础 25 字/秒，流式上限 52 字/秒，收尾 42~60 字/秒
        private const val BASE_CHARS_PER_SEC = 25f
        private const val STREAM_CATCHUP_FACTOR = 0.12f
        private const val MAX_STREAMING_CHARS_PER_SEC = 52f

        private const val FINISH_MIN_CHARS_PER_SEC = 42f
        private const val FINISH_CATCHUP_FACTOR = 0.12f
        private const val FINISH_MAX_CHARS_PER_SEC = 60f

        // 新字符从半透明到完全清晰的渐显时长（260ms）
        private const val CHAR_FADE_DURATION_SEC = 0.26f
        private const val MIN_CHAR_FADE_ALPHA = 0.06f
        // 每个富文本卡片（表格 / 公式 / 图表）呈现前至少展示 1 秒等高骨架微光，再 260ms 原位交叉淡入
        private const val RICH_BLOCK_MIN_LOADING_SEC = 1.0f
        private const val RICH_BLOCK_REVEAL_FADE_SEC = 0.26f

        // 柔和的逐行与句末呼吸停顿
        private const val CADENCE_BACKLOG_CUTOFF = 120
        private const val NEWLINE_PAUSE_SEC = 0.036f
        private const val PUNCTUATION_PAUSE_SEC = 0.018f

        private val SENTENCE_END_PUNCTUATION = setOf('。', '！', '？', '.', '!', '?')
    }
}

/**
 * 将流式到达的原始文本平滑转换为按帧逐字浮现 + 逐字半透明渐显的展示状态。
 *
 * 非流式历史消息零开销直接返回原文；流式消息仅在存在待吐出或正在渐显的字符时运行帧循环。
 */
@Composable
fun rememberSmoothStreamingText(
    content: String,
    streaming: Boolean,
): SmoothStreamingState {
    val pacer = remember { StreamingTextPacer(content, streaming) }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    var renderedText by remember { mutableStateOf(pacer.displayedText) }
    var fadeSpans by remember { mutableStateOf<List<StreamingFadeSpan>>(emptyList()) }
    var pendingRichBlock by remember { mutableStateOf<PendingRichBlockType?>(pacer.pendingRichBlock) }
    var pendingRichBlockReadyText by remember { mutableStateOf<String?>(pacer.pendingRichBlockReadyText) }
    var richBlockRevealProgress by remember { mutableStateOf(pacer.richBlockRevealProgress) }
    var isAnimating by remember { mutableStateOf(pacer.isAnimating) }

    // 同步最新目标文本与流式标记；历史消息零开销直接输出
    pacer.updateTarget(content, streaming)
    if (pacer.needsFrame) {
        if (!isAnimating) isAnimating = true
        wakeChannel.trySend(Unit)
    } else {
        if (renderedText != pacer.displayedText) renderedText = pacer.displayedText
        if (fadeSpans.isNotEmpty()) fadeSpans = emptyList()
        if (pendingRichBlock != null) pendingRichBlock = null
        if (pendingRichBlockReadyText != null) pendingRichBlockReadyText = null
        if (richBlockRevealProgress != 0f) richBlockRevealProgress = 0f
        if (isAnimating != pacer.isAnimating) isAnimating = pacer.isAnimating
    }

    LaunchedEffect(pacer) {
        while (true) {
            if (!pacer.needsFrame) {
                if (renderedText != pacer.displayedText) renderedText = pacer.displayedText
                if (fadeSpans.isNotEmpty()) fadeSpans = emptyList()
                if (pendingRichBlock != pacer.pendingRichBlock) pendingRichBlock = pacer.pendingRichBlock
                if (pendingRichBlockReadyText != pacer.pendingRichBlockReadyText) {
                    pendingRichBlockReadyText = pacer.pendingRichBlockReadyText
                }
                if (richBlockRevealProgress != pacer.richBlockRevealProgress) {
                    richBlockRevealProgress = pacer.richBlockRevealProgress
                }
                if (isAnimating != pacer.isAnimating) isAnimating = pacer.isAnimating
                wakeChannel.receive()
                continue
            }
            isAnimating = true
            var lastFrameNanos = 0L
            while (pacer.needsFrame) {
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
                    fadeSpans = pacer.currentFadeSpans()
                    if (pendingRichBlock != pacer.pendingRichBlock) {
                        pendingRichBlock = pacer.pendingRichBlock
                    }
                    if (pendingRichBlockReadyText != pacer.pendingRichBlockReadyText) {
                        pendingRichBlockReadyText = pacer.pendingRichBlockReadyText
                    }
                    if (richBlockRevealProgress != pacer.richBlockRevealProgress) {
                        richBlockRevealProgress = pacer.richBlockRevealProgress
                    }
                }
            }
            renderedText = pacer.displayedText
            fadeSpans = emptyList()
            pendingRichBlock = null
            pendingRichBlockReadyText = null
            richBlockRevealProgress = 0f
            isAnimating = pacer.isAnimating
        }
    }

    return SmoothStreamingState(
        text = renderedText,
        isAnimating = isAnimating,
        fadeSpans = fadeSpans,
        pendingRichBlock = pendingRichBlock,
        pendingRichBlockReadyText = pendingRichBlockReadyText,
        richBlockRevealProgress = richBlockRevealProgress,
    )
}

/**
 * 支持「从左到右逐字半透明渐显」与「富文本块等高原位交叉淡入」的流式 Markdown 渲染器：
 * - 已完成的上方段落交由 [MarkdownBlock] 零重排渲染；
 * - 末尾正在流式吐字的普通正文段落（含 `**加粗**`）交由同引擎 [BetterText] 按字符绘制半透明渐显波纹；
 * - 富文本块（表格/公式/图表）在 1 秒铺垫期内提前以真实高度撑开等高骨架，1 秒后原位交叉淡入再无缝并入正文，
 *   消除「骨架 50 -> 卡片 80」引起的底部闪现与二次跳动。
 */
@Composable
fun StreamingMarkdownBlock(
    state: SmoothStreamingState,
    onClickCitation: (String) -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
) {
    if (!state.isAnimating || (state.fadeSpans.isEmpty() && state.pendingRichBlock == null)) {
        MarkdownBlock(
            content = state.text,
            modifier = modifier,
            style = style,
            streaming = state.isAnimating,
            onClickCitation = onClickCitation,
        )
        return
    }

    val merged = LocalTextStyle.current.merge(style)
    val resolvedStyle = merged.copy(color = merged.color.takeOrElse { LocalContentColor.current })
    val density = LocalDensity.current
    val blockSpacing = if (resolvedStyle.fontSize.isSp) {
        with(density) { resolvedStyle.fontSize.toDp() }
    } else {
        12.dp
    }

    val split = remember(state.text, state.fadeSpans.isNotEmpty()) {
        if (state.fadeSpans.isNotEmpty()) splitTrailingFadeParagraph(state.text) else null
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(blockSpacing),
    ) {
        if (split != null) {
            if (split.stablePrefix.isNotEmpty()) {
                MarkdownBlock(
                    content = split.stablePrefix,
                    style = style,
                    streaming = false,
                    onClickCitation = onClickCitation,
                )
            }
            val annotated = buildStreamingFadeAnnotatedString(
                paragraph = split.trailingParagraph,
                paragraphOffset = split.trailingOffset,
                baseColor = resolvedStyle.color,
                fadeSpans = state.fadeSpans,
            )
            BetterText(
                text = annotated,
                style = resolvedStyle,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        } else if (state.text.isNotEmpty()) {
            MarkdownBlock(
                content = state.text,
                style = style,
                streaming = true,
                onClickCitation = onClickCitation,
            )
        }

        // 等高原位富文本铺垫槽：真实内容完整到达后立即在底层以 alpha=0 锁定最终高度，
        // 骨架覆盖在正上方展示至少 1 秒，随后 260ms 原位淡入再无缝并入正文，零重叠零高度跳变
        val pendingType = state.pendingRichBlock
        if (pendingType != null) {
            val readyText = state.pendingRichBlockReadyText
            val revealAlpha = state.richBlockRevealProgress.coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(
                        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                    ),
            ) {
                if (readyText != null) {
                    MarkdownBlock(
                        content = readyText,
                        style = style,
                        streaming = false,
                        onClickCitation = onClickCitation,
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer { alpha = revealAlpha },
                    )
                    if (revealAlpha < 0.995f) {
                        RichBlockLoadingCard(
                            type = pendingType,
                            fillHeight = true,
                            modifier = Modifier
                                .matchParentSize()
                                .padding(horizontal = 4.dp)
                                .graphicsLayer { alpha = 1f - revealAlpha },
                        )
                    }
                } else {
                    RichBlockLoadingCard(
                        type = pendingType,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp)
                            .padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

/**
 * 富文本卡片加载铺垫骨架：外形与真实表格/公式/图表卡片保持一致，支持 `matchParentSize()` 自适应真实卡片高度。
 */
@Composable
internal fun RichBlockLoadingCard(
    type: PendingRichBlockType,
    modifier: Modifier = Modifier,
    fillHeight: Boolean = false,
) {
    val shape = MaterialTheme.shapes.large
    val barColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.14f)
    val barShape = RoundedCornerShape(6.dp)

    val (title, status) = when (type) {
        PendingRichBlockType.TABLE -> "表格" to "正在整理数据..."
        PendingRichBlockType.MATH -> "公式" to "正在排版公式..."
        PendingRichBlockType.DIAGRAM -> "图表" to "正在绘制图示..."
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)), shape)
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                fontSize = 12.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = status,
                fontSize = 11.sp,
                lineHeight = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.shimmer(isLoading = true),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fillHeight) Modifier.weight(1f) else Modifier.heightIn(min = 104.dp)),
            contentAlignment = Alignment.Center,
        ) {
            when (type) {
                PendingRichBlockType.TABLE -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                            .shimmer(isLoading = true),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val rowWidths = listOf(
                            Triple(0.24f, 0.34f, 0.28f),
                            Triple(0.28f, 0.30f, 0.24f),
                            Triple(0.20f, 0.36f, 0.30f),
                        )
                        rowWidths.forEach { (w1, w2, w3) ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(Modifier.weight(w1).height(12.dp).clip(barShape).background(barColor))
                                Box(Modifier.weight(w2).height(12.dp).clip(barShape).background(barColor))
                                Box(Modifier.weight(w3).height(12.dp).clip(barShape).background(barColor))
                            }
                        }
                    }
                }

                PendingRichBlockType.MATH -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 18.dp)
                            .shimmer(isLoading = true),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(Modifier.fillMaxWidth(0.58f).height(14.dp).clip(barShape).background(barColor))
                        Box(Modifier.fillMaxWidth(0.36f).height(12.dp).clip(barShape).background(barColor))
                    }
                }

                PendingRichBlockType.DIAGRAM -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                            .shimmer(isLoading = true),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.fillMaxWidth(0.42f).height(22.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
                        Row(
                            modifier = Modifier.fillMaxWidth(0.78f),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
                            Box(Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
                        }
                        Box(Modifier.fillMaxWidth(0.52f).height(20.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
                    }
                }
            }
        }
    }
}

private data class TrailingParagraphSplit(
    val stablePrefix: String,
    val trailingParagraph: String,
    val trailingOffset: Int,
)

/**
 * 将文本拆分为「已稳定的上方 Markdown 块」与「末尾可逐字渐显的普通正文段落（支持 `**加粗**`）」。
 * 若末尾处于代码块/公式块/表格/列表/标题/链接/行内代码等复杂语法中，返回 null 交给完整的 [MarkdownBlock]。
 */
private fun splitTrailingFadeParagraph(text: String): TrailingParagraphSplit? {
    if (text.isEmpty()) return null

    // 扫描围栏代码块与独立公式块，找到最后一个「块外空行」作为切分点
    var fence: String? = null
    var mathEnd: String? = null
    var lastSplitEnd = 0
    var pos = 0

    while (pos <= text.length) {
        val nl = text.indexOf('\n', startIndex = pos)
        val lineEnd = if (nl == -1) text.length else nl
        val line = text.substring(pos, lineEnd)
        val trimmed = line.trim()

        when {
            fence != null -> {
                if (trimmed.startsWith(fence) && trimmed.all { it == fence[0] }) fence = null
            }

            mathEnd != null -> {
                if (trimmed == mathEnd) mathEnd = null
            }

            trimmed.isEmpty() -> {
                if (nl != -1) {
                    lastSplitEnd = nl + 1
                }
            }

            else -> {
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    val ch = trimmed[0]
                    var count = 0
                    while (count < trimmed.length && trimmed[count] == ch) count++
                    fence = ch.toString().repeat(count)
                } else if (trimmed == "$$") {
                    mathEnd = "$$"
                } else if (trimmed == "\\[") {
                    mathEnd = "\\]"
                }
            }
        }

        if (nl == -1) break
        pos = nl + 1
    }

    // 若文本仍在未闭合的代码块或公式块内，不拆分
    if (fence != null || mathEnd != null) return null

    val trailing = text.substring(lastSplitEnd)
    if (trailing.isBlank() || !isFadeEligibleParagraph(trailing)) return null

    val stablePrefix = text.substring(0, lastSplitEnd).trimEnd('\n')
    return TrailingParagraphSplit(
        stablePrefix = stablePrefix,
        trailingParagraph = trailing,
        trailingOffset = lastSplitEnd,
    )
}

private fun isFadeEligibleParagraph(paragraph: String): Boolean {
    for (line in paragraph.lines()) {
        val trimmed = line.trimStart()
        if (trimmed.isEmpty()) continue
        // 块级 Markdown 语法交由 BetterMarkdown 完整渲染
        if (
            trimmed.startsWith("#") ||
            trimmed.startsWith(">") ||
            trimmed.startsWith("|") ||
            trimmed.startsWith("```") ||
            trimmed.startsWith("~~~") ||
            trimmed.startsWith("$$") ||
            trimmed.startsWith("\\[") ||
            trimmed.startsWith("- ") ||
            trimmed.startsWith("* ") ||
            trimmed.startsWith("+ ") ||
            trimmed == "---" ||
            trimmed == "***"
        ) {
            return false
        }
        // 有序列表 `1. ` / `1) `
        var i = 0
        while (i < trimmed.length && trimmed[i] in '0'..'9' && i < 4) i++
        if (i > 0 && i + 1 < trimmed.length && (trimmed[i] == '.' || trimmed[i] == ')') && trimmed[i + 1] == ' ') {
            return false
        }
    }

    // 检查行内复杂语法：只允许纯文本与 `**加粗**`；其余（链接、行内代码、公式、斜体、HTML、删除线）交给 BetterMarkdown
    var i = 0
    while (i < paragraph.length) {
        when (val c = paragraph[i]) {
            '*' -> {
                if (i + 1 < paragraph.length && paragraph[i + 1] == '*') {
                    i += 2
                    continue
                }
                return false
            }

            '`', '_', '~', '$', '[', ']', '<', '>', '\\' -> return false
        }
        i++
    }
    return true
}

private fun buildStreamingFadeAnnotatedString(
    paragraph: String,
    paragraphOffset: Int,
    baseColor: Color,
    fadeSpans: List<StreamingFadeSpan>,
): AnnotatedString = buildAnnotatedString {
    var bold = false
    var i = 0
    while (i < paragraph.length) {
        if (paragraph[i] == '*' && i + 1 < paragraph.length && paragraph[i + 1] == '*') {
            bold = !bold
            i += 2
            continue
        }
        val nextI = if (
            Character.isHighSurrogate(paragraph[i]) &&
            i + 1 < paragraph.length &&
            Character.isLowSurrogate(paragraph[i + 1])
        ) {
            i + 2
        } else {
            i + 1
        }
        val globalIndex = paragraphOffset + i
        val alpha = resolveFadeAlpha(globalIndex, fadeSpans)
        val startOut = length
        append(paragraph, i, nextI)
        if (alpha < 0.995f || bold) {
            addStyle(
                style = SpanStyle(
                    color = if (alpha < 0.995f) baseColor.copy(alpha = alpha) else Color.Unspecified,
                    fontWeight = if (bold) FontWeight.Bold else null,
                ),
                start = startOut,
                end = length,
            )
        }
        i = nextI
    }
}

private fun resolveFadeAlpha(globalIndex: Int, fadeSpans: List<StreamingFadeSpan>): Float {
    for (j in fadeSpans.lastIndex downTo 0) {
        val span = fadeSpans[j]
        if (globalIndex in span.start until span.end) {
            return span.alpha
        }
    }
    return 1f
}
