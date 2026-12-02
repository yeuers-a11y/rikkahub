package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiSparkles
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.modifier.shimmer

/**
 * 聊天生成加载指示器的大阶段，控制进度点与胶囊形态（等待展开 / 正文输出紧凑）。
 */
internal enum class LoadingStage {
    /** 刚发出请求、等待首个响应，或系统预处理中（压缩/OCR/重试） */
    PREPARING,

    /** 思考或后台工具准备中（不展示明细，只展示宏观状态与推进步数） */
    WORKING,

    /** 已开始流式输出正文，切换为轻量紧凑态避免干扰阅读 */
    WRITING,
}

/**
 * 不暴露具体推理内容、工具名与参数的宏观工作状态。
 */
internal enum class WorkingKind {
    UNDERSTANDING,
    THINKING,
    SEARCHING,
    FILES,
    COMPUTING,
    RECALLING,
    SCHEDULING,
    CHARTING,
    SKILL,
    TOOL_GENERIC,
    SYNTHESIZING,
    WAITING_USER,
    WRITING,
}

/**
 * 从当前消息提炼出的不可变加载快照，避免流式 token 更新导致加载组件频繁重组。
 */
@Immutable
internal data class ChatLoadingActivity(
    val stage: LoadingStage,
    val kind: WorkingKind,
    val completedSteps: Int,
    val overrideStatus: String? = null,
)

/**
 * 从当前最后一条消息推导出对用户友好且不泄露思考/工具明细的实时活动状态。
 */
internal fun deriveChatLoadingActivity(
    message: UIMessage?,
    compressing: Boolean,
    processingStatus: String?,
): ChatLoadingActivity {
    if (compressing || !processingStatus.isNullOrBlank()) {
        return ChatLoadingActivity(
            stage = LoadingStage.PREPARING,
            kind = WorkingKind.UNDERSTANDING,
            completedSteps = 0,
            overrideStatus = processingStatus?.takeIf { it.isNotBlank() },
        )
    }

    if (message == null || message.role != MessageRole.ASSISTANT) {
        return ChatLoadingActivity(
            stage = LoadingStage.PREPARING,
            kind = WorkingKind.UNDERSTANDING,
            completedSteps = 0,
        )
    }

    val parts = message.parts
    var completedSteps = 0
    var hasPendingUserAction = false
    var activeTool: UIMessagePart.Tool? = null
    var activeServerTool: UIMessagePart.ServerTool? = null
    var activeReasoning: UIMessagePart.Reasoning? = null
    var hasVisibleContent = false

    for (part in parts) {
        when (part) {
            is UIMessagePart.Reasoning -> {
                if (part.finishedAt == null) {
                    activeReasoning = part
                } else if (part.reasoning.isNotBlank()) {
                    completedSteps++
                }
            }

            is UIMessagePart.Tool -> {
                if (part.isPending || (!part.isExecuted && part.toolName == ASK_USER_TOOL_NAME)) {
                    hasPendingUserAction = true
                } else if (!part.isExecuted) {
                    activeTool = part
                } else if (part.toolName != ASK_USER_TOOL_NAME) {
                    completedSteps++
                }
            }

            is UIMessagePart.ServerTool -> {
                if (!part.isFinished) {
                    activeServerTool = part
                } else {
                    completedSteps++
                }
            }

            is UIMessagePart.Text -> {
                if (part.text.isNotBlank()) {
                    hasVisibleContent = true
                }
            }

            is UIMessagePart.Image -> {
                if (part.url.isNotBlank()) {
                    hasVisibleContent = true
                }
            }

            is UIMessagePart.Audio -> {
                if (part.url.isNotBlank()) {
                    hasVisibleContent = true
                }
            }

            is UIMessagePart.Video -> {
                if (part.url.isNotBlank()) {
                    hasVisibleContent = true
                }
            }

            else -> Unit
        }
    }

    return when {
        hasPendingUserAction -> ChatLoadingActivity(
            stage = LoadingStage.WORKING,
            kind = WorkingKind.WAITING_USER,
            completedSteps = completedSteps,
        )

        activeTool != null -> ChatLoadingActivity(
            stage = LoadingStage.WORKING,
            kind = classifyClientToolKind(activeTool.toolName),
            completedSteps = completedSteps,
        )

        activeServerTool != null -> ChatLoadingActivity(
            stage = LoadingStage.WORKING,
            kind = classifyServerToolKind(activeServerTool.toolName),
            completedSteps = completedSteps,
        )

        activeReasoning != null -> ChatLoadingActivity(
            stage = LoadingStage.WORKING,
            kind = WorkingKind.THINKING,
            completedSteps = completedSteps,
        )

        hasVisibleContent -> ChatLoadingActivity(
            stage = LoadingStage.WRITING,
            kind = WorkingKind.WRITING,
            completedSteps = completedSteps,
        )

        completedSteps > 0 -> ChatLoadingActivity(
            stage = LoadingStage.WORKING,
            kind = WorkingKind.SYNTHESIZING,
            completedSteps = completedSteps,
        )

        else -> ChatLoadingActivity(
            stage = LoadingStage.PREPARING,
            kind = WorkingKind.UNDERSTANDING,
            completedSteps = 0,
        )
    }
}

private fun classifyClientToolKind(toolName: String): WorkingKind = when (toolName) {
    "search_web", "scrape_web" -> WorkingKind.SEARCHING
    "workspace_read_file", "workspace_write_file", "workspace_edit_file" -> WorkingKind.FILES
    "workspace_shell", "workspace_shell_output", "workspace_shell_kill", "eval_javascript" -> WorkingKind.COMPUTING
    MemoryToolNames.READ,
    MemoryToolNames.WRITE,
    MemoryToolNames.STR_REPLACE,
    MemoryToolNames.APPEND,
    MemoryToolNames.DELETE,
    MemoryToolNames.LIST,
    "recent_chats",
    "conversation_search",
    "conversation_read",
    -> WorkingKind.RECALLING
    "calendar_query", "calendar_create", "get_time_info" -> WorkingKind.SCHEDULING
    "chart_display" -> WorkingKind.CHARTING
    "use_skill", "phone_use" -> WorkingKind.SKILL
    else -> WorkingKind.TOOL_GENERIC
}

private fun classifyServerToolKind(toolName: String): WorkingKind {
    val normalized = toolName.lowercase()
    return when {
        "search" in normalized || "web" in normalized || "browse" in normalized || "url" in normalized ->
            WorkingKind.SEARCHING
        "code" in normalized || "exec" in normalized || "python" in normalized || "calc" in normalized ->
            WorkingKind.COMPUTING
        "file" in normalized || "doc" in normalized ->
            WorkingKind.FILES
        else -> WorkingKind.TOOL_GENERIC
    }
}

private fun phrasesFor(kind: WorkingKind): List<String> = when (kind) {
    WorkingKind.UNDERSTANDING -> listOf(
        "正在理解你的问题",
        "正在梳理关键信息",
        "正在分析你的需求",
    )

    WorkingKind.THINKING -> listOf(
        "正在理清思路",
        "正在仔细推敲细节",
        "正在权衡最佳方案",
        "正在整理回答框架",
        "正在反复核对逻辑",
    )

    WorkingKind.SEARCHING -> listOf(
        "正在搜集相关资料",
        "正在查阅最新信息",
        "正在比对检索结果",
    )

    WorkingKind.FILES -> listOf(
        "正在查阅处理文件",
        "正在整理文档内容",
    )

    WorkingKind.COMPUTING -> listOf(
        "正在分析计算中",
        "正在验证推算结果",
    )

    WorkingKind.RECALLING -> listOf(
        "正在翻阅相关记录",
        "正在关联上下文信息",
    )

    WorkingKind.SCHEDULING -> listOf(
        "正在核对时间信息",
        "正在查看相关安排",
    )

    WorkingKind.CHARTING -> listOf(
        "正在准备数据图表",
    )

    WorkingKind.SKILL -> listOf(
        "正在调动专业能力",
        "正在协作处理任务",
    )

    WorkingKind.TOOL_GENERIC -> listOf(
        "正在查询相关资料",
        "正在调用能力协作",
        "正在核对外部信息",
        "正在拉取所需数据",
    )

    WorkingKind.SYNTHESIZING -> listOf(
        "正在汇总已获信息",
        "正在整合要点",
        "马上开始组织回复",
    )

    WorkingKind.WAITING_USER -> listOf(
        "等待你的确认",
    )

    WorkingKind.WRITING -> listOf(
        "正在组织回复",
        "正在继续完善内容",
    )
}

private fun cheerReplyFor(cheerCount: Int): String = when (cheerCount) {
    1 -> "收到加油，正在全力处理！"
    2 -> "能量 +1，马力全开中！"
    3 -> "干劲十足，好内容马上到！"
    4 -> "正在快马加鞭整理中～"
    else -> {
        val extras = listOf(
            "收到满满动力，冲刺中！",
            "全力以赴，马上就好！",
            "能量爆棚，加紧收尾中！",
            "已经开足马力啦！",
        )
        extras[(cheerCount - 5) % extras.size]
    }
}

private const val PHRASE_ROTATE_INTERVAL_MS = 3800L
private const val CHEER_FEEDBACK_DURATION_MS = 2200L
private const val TAP_HINT_DELAY_MS = 2800L

/**
 * 聊天加载状态胶囊：
 * - 等待/思考/调用工具期间，结合 ContainedLoadingIndicator 展示实时宏观状态、阶段进度条与推进步数
 * - 支持轻点给 AI 打气（触觉反馈 + 弹性回弹 + 主题色微星芒动效 + 互动回应）
 * - 正文开始流式输出或系统预处理（压缩/OCR/重试）时，自动收拢为紧凑单行胶囊，避免干扰阅读
 */
@Composable
internal fun ChatLoadingIndicator(
    activity: ChatLoadingActivity,
    modifier: Modifier = Modifier,
    cheerCount: Int = 0,
    onCheer: (() -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val motionScheme = MaterialTheme.motionScheme

    var localCheerCount by remember { mutableIntStateOf(0) }
    val effectiveCheerCount = if (onCheer != null) cheerCount else localCheerCount

    var activeCheerReply by remember { mutableStateOf<String?>(null) }
    var cheerTriggerToken by remember { mutableIntStateOf(0) }
    var showTapHint by remember { mutableStateOf(false) }

    val indicatorScale = remember { Animatable(1f) }
    val badgeScale = remember { Animatable(1f) }
    val burstProgress = remember { Animatable(1f) }

    val phrases = remember(activity.kind) { phrasesFor(activity.kind) }
    var phraseIndex by remember(activity.kind) { mutableIntStateOf(0) }

    // 长时间停留在同一阶段时平滑轮换提示语，减少等待枯燥感
    LaunchedEffect(activity.kind, activity.overrideStatus) {
        phraseIndex = 0
        if (activity.overrideStatus != null || phrases.size <= 1) return@LaunchedEffect
        while (true) {
            delay(PHRASE_ROTATE_INTERVAL_MS)
            phraseIndex = (phraseIndex + 1) % phrases.size
        }
    }

    // 等待稍久且用户还没点过时，轻声提示可以点击打气
    LaunchedEffect(Unit) {
        delay(TAP_HINT_DELAY_MS)
        showTapHint = true
    }

    // 每次打气展示一小段互动文案，随后平滑切回真实工作状态
    LaunchedEffect(cheerTriggerToken) {
        if (cheerTriggerToken == 0) return@LaunchedEffect
        delay(CHEER_FEEDBACK_DURATION_MS)
        activeCheerReply = null
    }

    val isCompact = activity.overrideStatus != null || activity.stage == LoadingStage.WRITING
    val isInteractive = !isCompact && activity.kind != WorkingKind.WAITING_USER

    val headline = when {
        activity.overrideStatus != null -> activity.overrideStatus
        activeCheerReply != null && isInteractive -> activeCheerReply!!
        else -> phrases[phraseIndex % phrases.size]
    }
    val isShowingCheerReply = activeCheerReply != null && isInteractive

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val cardScale by animateFloatAsState(
        targetValue = if (isPressed && isInteractive) 0.97f else 1f,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "LoadingCardPressScale",
    )

    val triggerCheer: () -> Unit = {
        val nextCount = effectiveCheerCount + 1
        if (onCheer != null) {
            onCheer()
        } else {
            localCheerCount = nextCount
        }
        activeCheerReply = cheerReplyFor(nextCount)
        cheerTriggerToken++
        haptic.performHapticFeedback(HapticFeedbackType.KeyboardTap)

        scope.launch {
            indicatorScale.snapTo(1.22f)
            indicatorScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
        }
        scope.launch {
            badgeScale.snapTo(1.26f)
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
        }
        scope.launch {
            burstProgress.snapTo(0f)
            burstProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing),
            )
        }
    }

    val shape = RoundedCornerShape(if (isCompact) 999.dp else 22.dp)
    val containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    val borderColor = if (isShowingCheerReply) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }
    val animatedBorderColor by animateColorAsState(
        targetValue = borderColor,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "LoadingBorderColor",
    )

    Surface(
        modifier = modifier
            .padding(vertical = 4.dp)
            .graphicsLayer {
                scaleX = cardScale
                scaleY = cardScale
            }
            .widthIn(max = 320.dp)
            .animateContentSize(animationSpec = motionScheme.defaultSpatialSpec()),
        shape = shape,
        color = containerColor,
        border = BorderStroke(1.dp, animatedBorderColor),
    ) {
        Row(
            modifier = Modifier
                .clip(shape)
                .then(
                    if (isInteractive) {
                        Modifier.clickable(
                            interactionSource = interactionSource,
                            indication = ripple(color = MaterialTheme.colorScheme.primary),
                            onClick = triggerCheer,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(
                    horizontal = if (isCompact) 12.dp else 14.dp,
                    vertical = if (isCompact) 7.dp else 10.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isCompact) 8.dp else 12.dp),
        ) {
            LoadingOrbWithSparks(
                compact = isCompact,
                scaleProvider = { indicatorScale.value },
                burstProgressProvider = { burstProgress.value },
            )

            Column(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AnimatedContent(
                    targetState = headline,
                    transitionSpec = {
                        (slideInVertically(motionScheme.fastSpatialSpec()) { it / 2 } +
                            fadeIn(motionScheme.fastEffectsSpec())) togetherWith
                            (slideOutVertically(motionScheme.fastSpatialSpec()) { -it / 2 } +
                                fadeOut(motionScheme.fastEffectsSpec()))
                    },
                    label = "LoadingHeadlineTransition",
                ) { text ->
                    Text(
                        text = text,
                        style = if (isCompact) {
                            MaterialTheme.typography.labelMedium
                        } else {
                            MaterialTheme.typography.labelLargeEmphasized
                        },
                        color = when {
                            isShowingCheerReply -> MaterialTheme.colorScheme.primary
                            isCompact -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.shimmer(isLoading = !isShowingCheerReply),
                    )
                }

                AnimatedVisibility(
                    visible = !isCompact,
                    enter = fadeIn(motionScheme.defaultEffectsSpec()),
                    exit = fadeOut(motionScheme.fastEffectsSpec()),
                ) {
                    val subtitle = when {
                        activity.kind == WorkingKind.WAITING_USER -> "请先处理上方卡片"
                        activity.completedSteps > 0 -> "已推进 ${activity.completedSteps} 步"
                        effectiveCheerCount > 0 -> "已收到你的打气"
                        showTapHint -> "轻点给助手打打气"
                        else -> "正在认真处理"
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StageProgressDots(stage = activity.stage)
                        AnimatedContent(
                            targetState = subtitle,
                            transitionSpec = {
                                fadeIn(motionScheme.fastEffectsSpec()) togetherWith
                                    fadeOut(motionScheme.fastEffectsSpec())
                            },
                            label = "LoadingSubtitleTransition",
                        ) { subText ->
                            Text(
                                text = subText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = isInteractive,
                enter = fadeIn(motionScheme.defaultEffectsSpec()) + scaleIn(motionScheme.defaultSpatialSpec()),
                exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastSpatialSpec()),
            ) {
                CheerBadge(
                    cheerCount = effectiveCheerCount,
                    scaleProvider = { badgeScale.value },
                    nudgeHighlight = showTapHint && effectiveCheerCount == 0,
                )
            }
        }
    }
}

@Composable
private fun LoadingOrbWithSparks(
    compact: Boolean,
    scaleProvider: () -> Float,
    burstProgressProvider: () -> Float,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val secondary = MaterialTheme.colorScheme.secondary

    val infiniteTransition = rememberInfiniteTransition(label = "LoadingHaloTransition")
    val haloPulseState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "HaloPulse",
    )

    val boxSize = if (compact) 28.dp else 36.dp
    val indicatorSize = if (compact) 26.dp else 30.dp

    Box(
        modifier = Modifier.size(boxSize),
        contentAlignment = Alignment.Center,
    ) {
        if (!compact) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val pulse = haloPulseState.value
                val center = Offset(size.width / 2f, size.height / 2f)
                val baseRadius = size.minDimension * 0.48f
                val pulseRadius = baseRadius * (1f + 0.14f * pulse)
                drawCircle(
                    color = primary.copy(alpha = 0.08f + 0.10f * pulse),
                    radius = pulseRadius,
                    center = center,
                )
            }
        }

        ContainedLoadingIndicator(
            modifier = Modifier
                .size(indicatorSize)
                .graphicsLayer {
                    val scale = scaleProvider()
                    scaleX = scale
                    scaleY = scale
                },
        )

        Canvas(modifier = Modifier.matchParentSize()) {
            val burstProgress = burstProgressProvider()
            if (burstProgress >= 1f) return@Canvas
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxDistance = size.minDimension * 0.78f
            val alpha = (1f - burstProgress).coerceIn(0f, 1f)
            val particleColors = listOf(primary, tertiary, secondary)
            val particleCount = 6

            for (i in 0 until particleCount) {
                val angle = (-PI / 2.0) + (2.0 * PI * i / particleCount) + 0.25
                val distance = size.minDimension * 0.25f + maxDistance * burstProgress
                val x = center.x + (cos(angle) * distance).toFloat()
                val y = center.y + (sin(angle) * distance).toFloat()
                val color = particleColors[i % particleColors.size].copy(alpha = alpha * 0.9f)
                val radius = (3.4.dp.toPx() * (1f - burstProgress * 0.45f)).coerceAtLeast(1f)

                if (i % 2 == 0) {
                    drawSparkleDiamond(
                        center = Offset(x, y),
                        radius = radius * 1.25f,
                        color = color,
                    )
                } else {
                    drawCircle(
                        color = color,
                        radius = radius * 0.75f,
                        center = Offset(x, y),
                    )
                }
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSparkleDiamond(
    center: Offset,
    radius: Float,
    color: Color,
) {
    val inner = radius * 0.35f
    val path = Path().apply {
        moveTo(center.x, center.y - radius)
        lineTo(center.x + inner, center.y - inner)
        lineTo(center.x + radius, center.y)
        lineTo(center.x + inner, center.y + inner)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - inner, center.y + inner)
        lineTo(center.x - radius, center.y)
        lineTo(center.x - inner, center.y - inner)
        close()
    }
    drawPath(path = path, color = color)
}

@Composable
private fun StageProgressDots(stage: LoadingStage) {
    val activeIndex = when (stage) {
        LoadingStage.PREPARING -> 0
        LoadingStage.WORKING -> 1
        LoadingStage.WRITING -> 2
    }
    val infiniteTransition = rememberInfiniteTransition(label = "StageDotPulse")
    val activeAlphaState = infiniteTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ActiveDotAlpha",
    )

    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (index in 0..2) {
            val isActive = index == activeIndex
            val isDone = index < activeIndex
            val dotWidth by animateDpAsState(
                targetValue = if (isActive) 16.dp else 5.dp,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "StageDotWidth$index",
            )
            val baseColor = when {
                isActive -> MaterialTheme.colorScheme.primary
                isDone -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            }
            Box(
                modifier = Modifier
                    .width(dotWidth)
                    .height(4.dp)
                    .graphicsLayer {
                        if (isActive) alpha = activeAlphaState.value
                    }
                    .clip(CircleShape)
                    .background(baseColor),
            )
        }
    }
}

@Composable
private fun CheerBadge(
    cheerCount: Int,
    scaleProvider: () -> Float,
    nudgeHighlight: Boolean,
) {
    val active = cheerCount > 0
    val containerColor by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "CheerBadgeContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.primary
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "CheerBadgeContent",
    )

    val nudgeScale = remember { Animatable(1f) }
    LaunchedEffect(nudgeHighlight) {
        if (!nudgeHighlight) return@LaunchedEffect
        nudgeScale.animateTo(1.14f, tween(220, easing = FastOutSlowInEasing))
        nudgeScale.animateTo(
            1f,
            spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMedium,
            ),
        )
    }

    Surface(
        shape = CircleShape,
        color = containerColor,
        modifier = Modifier
            .graphicsLayer {
                val combined = scaleProvider() * nudgeScale.value
                scaleX = combined
                scaleY = combined
            }
            .animateContentSize(animationSpec = MaterialTheme.motionScheme.fastSpatialSpec()),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (active) 8.dp else 7.dp,
                vertical = 5.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = HugeIcons.AiSparkles,
                contentDescription = "给助手加油",
                tint = contentColor,
                modifier = Modifier.size(14.dp),
            )
            if (active) {
                Text(
                    text = "+$cheerCount",
                    style = MaterialTheme.typography.labelSmallEmphasized,
                    color = contentColor,
                    maxLines = 1,
                )
            }
        }
    }
}
