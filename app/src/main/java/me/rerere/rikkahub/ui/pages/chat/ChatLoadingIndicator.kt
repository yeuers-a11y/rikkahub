package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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

private const val PHRASE_ROTATE_INTERVAL_MS = 3800L

/**
 * 无外框、左对齐锚定的聊天加载指示器：
 * - 左侧 ContainedLoadingIndicator 与助手头像左缘对齐，文案向右自然舒展
 * - 等待/思考/调用工具期间展示宏观状态、三段进度点与推进步数，不暴露思考与工具明细
 * - 正文开始流式输出或系统预处理时，自然收为单行轻量提示，不打扰阅读
 */
@Composable
internal fun ChatLoadingIndicator(
    activity: ChatLoadingActivity,
    modifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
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

    val isQuiet = activity.overrideStatus != null || activity.stage == LoadingStage.WRITING
    val headline = activity.overrideStatus ?: phrases[phraseIndex % phrases.size]
    val subtitle = when {
        activity.kind == WorkingKind.WAITING_USER -> "请先处理上方卡片"
        activity.completedSteps > 0 -> "已推进 ${activity.completedSteps} 步"
        else -> "正在认真处理"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LoadingOrb(showHalo = !isQuiet)

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            AnimatedContent(
                targetState = headline,
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds(),
                transitionSpec = {
                    (slideInVertically(motionScheme.fastSpatialSpec()) { it / 2 } +
                        fadeIn(motionScheme.fastEffectsSpec())) togetherWith
                        (slideOutVertically(motionScheme.fastSpatialSpec()) { -it / 2 } +
                            fadeOut(motionScheme.fastEffectsSpec())) using
                        SizeTransform(clip = false)
                },
                label = "LoadingHeadlineTransition",
            ) { text ->
                Text(
                    text = text,
                    style = if (isQuiet) {
                        MaterialTheme.typography.labelMedium
                    } else {
                        MaterialTheme.typography.labelLargeEmphasized
                    },
                    color = if (isQuiet) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.shimmer(isLoading = true),
                )
            }

            AnimatedVisibility(
                visible = !isQuiet,
                enter = fadeIn(motionScheme.defaultEffectsSpec()),
                exit = fadeOut(motionScheme.fastEffectsSpec()),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StageProgressDots(stage = activity.stage)
                    AnimatedContent(
                        targetState = subtitle,
                        modifier = Modifier.clipToBounds(),
                        transitionSpec = {
                            (fadeIn(motionScheme.fastEffectsSpec()) togetherWith
                                fadeOut(motionScheme.fastEffectsSpec())) using
                                SizeTransform(clip = false)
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
    }
}

@Composable
private fun LoadingOrb(showHalo: Boolean) {
    val primary = MaterialTheme.colorScheme.primary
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

    // 28.dp 与上方助手头像同宽左齐；Canvas 不裁切，光晕自然向外舒展
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (showHalo) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val pulse = haloPulseState.value
                val center = Offset(size.width / 2f, size.height / 2f)
                val baseRadius = size.minDimension * 0.56f
                val pulseRadius = baseRadius * (1f + 0.16f * pulse)
                drawCircle(
                    color = primary.copy(alpha = 0.08f + 0.10f * pulse),
                    radius = pulseRadius,
                    center = center,
                )
            }
        }

        ContainedLoadingIndicator(
            modifier = Modifier.size(28.dp),
        )
    }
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
        modifier = Modifier.width(34.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (index in 0..2) {
            val isActive = index == activeIndex
            val isDone = index < activeIndex
            val dotWidth by animateDpAsState(
                targetValue = if (isActive) 16.dp else 5.dp,
                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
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
