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
import me.rerere.rikkahub.data.ai.tools.ANNOTATE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CODE_EXECUTE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CodeModeLiveState
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.SEARCH_TOOLS_NAME
import me.rerere.rikkahub.data.ai.tools.WORKSPACE_SEND_FILE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.components.message.tools.formatDisplayToolName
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
    codeModeLiveState: CodeModeLiveState? = null,
): ChatLoadingActivity {
    if (compressing || !processingStatus.isNullOrBlank()) {
        return ChatLoadingActivity(
            stage = LoadingStage.PREPARING,
            kind = WorkingKind.UNDERSTANDING,
            completedSteps = 0,
            overrideStatus = processingStatus?.takeIf { it.isNotBlank() },
        )
    }

    if (codeModeLiveState != null) {
        if (codeModeLiveState.awaitingApprovalTool != null) {
            return ChatLoadingActivity(
                stage = LoadingStage.WORKING,
                kind = WorkingKind.WAITING_USER,
                completedSteps = codeModeLiveState.completedCalls.size,
                overrideStatus = "等待审批: ${formatDisplayToolName(codeModeLiveState.awaitingApprovalTool)}",
            )
        }
        val liveHeadline = when {
            !codeModeLiveState.progressMessage.isNullOrBlank() -> {
                val cur = codeModeLiveState.progressCurrent
                val tot = codeModeLiveState.progressTotal
                if (cur != null && tot != null && tot > 0) {
                    "${codeModeLiveState.progressMessage} ($cur/$tot)"
                } else {
                    codeModeLiveState.progressMessage
                }
            }
            codeModeLiveState.currentTool != null -> {
                val count = codeModeLiveState.completedCalls.size
                val base = "正在调用 ${formatDisplayToolName(codeModeLiveState.currentTool)}"
                if (count > 0) "$base · 已执行 $count 次" else base
            }
            else -> null
        }
        if (liveHeadline != null) {
            return ChatLoadingActivity(
                stage = LoadingStage.WORKING,
                kind = WorkingKind.COMPUTING,
                completedSteps = codeModeLiveState.completedCalls.size,
                overrideStatus = liveHeadline,
            )
        }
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
    "search_web", "scrape_web", SEARCH_TOOLS_NAME -> WorkingKind.SEARCHING
    "workspace_read_file", "workspace_write_file", "workspace_edit_file", WORKSPACE_SEND_FILE_TOOL_NAME -> WorkingKind.FILES
    "workspace_shell", "workspace_shell_output", "workspace_shell_kill", "eval_javascript", CODE_EXECUTE_TOOL_NAME -> WorkingKind.COMPUTING
    MemoryToolNames.READ,
    MemoryToolNames.WRITE,
    MemoryToolNames.STR_REPLACE,
    MemoryToolNames.APPEND,
    MemoryToolNames.DELETE,
    MemoryToolNames.LIST,
    "recent_chats",
    "conversation_search",
    "conversation_read",
    ANNOTATE_TOOL_NAME,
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
        "正在细读你的需求",
        "正在捕捉关键信息",
        "正在拆解问题要点",
        "正在梳理上下文脉络",
        "正在明确你的核心诉求",
        "正在为你规划解答路径",
        "正在定位问题切入点",
        "正在快速进入状态",
        "正在整理思路起点",
    )

    WorkingKind.THINKING -> listOf(
        "正在理清思路",
        "正在仔细推敲细节",
        "正在权衡最优方案",
        "正在梳理回答框架",
        "正在反复核对逻辑",
        "正在把复杂问题拆细",
        "正在从不同角度审视",
        "正在筛除干扰信息",
        "正在打磨核心观点",
        "正在串联前后关联",
        "正在检查有没有遗漏",
        "正在推演几种可能",
        "正在提炼更有用的结论",
        "正在斟酌更清晰的表达",
        "正在校准判断依据",
        "正在组织更有条理的层次",
        "正在聚焦最关键的一环",
        "正在为结论做最后确认",
    )

    WorkingKind.SEARCHING -> listOf(
        "正在搜集相关资料",
        "正在查阅最新信息",
        "正在比对检索结果",
        "正在筛查可靠来源",
        "正在翻找一手信息",
        "正在交叉核验资料",
        "正在补充背景信息",
        "正在追踪最新进展",
        "正在挑出高相关内容",
        "正在过滤冗余结果",
        "正在汇总多方说法",
        "正在确认关键事实",
    )

    WorkingKind.FILES -> listOf(
        "正在查阅相关文件",
        "正在整理文档内容",
        "正在逐段核对资料",
        "正在定位文件中的关键处",
        "正在梳理文档结构",
        "正在提取核心内容",
        "正在比对上下文细节",
        "正在仔细整理改动",
        "正在核实文件内容",
        "正在把材料归拢清楚",
    )

    WorkingKind.COMPUTING -> listOf(
        "正在分析计算中",
        "正在验证推算结果",
        "正在运行核验流程",
        "正在反复校对数据",
        "正在逐步推导细节",
        "正在检验边界情况",
        "正在做定量分析",
        "正在比对运算输出",
        "正在确认结果准确性",
        "正在复核关键指标",
    )

    WorkingKind.RECALLING -> listOf(
        "正在翻阅相关记录",
        "正在关联上下文信息",
        "正在回顾之前的约定",
        "正在检索过往线索",
        "正在衔接历史脉络",
        "正在找回相关背景",
        "正在对照先前讨论",
        "正在唤醒相关记忆",
        "正在补齐前情提要",
        "正在确认既有偏好",
    )

    WorkingKind.SCHEDULING -> listOf(
        "正在核对时间信息",
        "正在查看相关安排",
        "正在确认日程空闲",
        "正在梳理时间节点",
        "正在对齐日程细节",
        "正在检查时间冲突",
        "正在整理待办排期",
        "正在核实具体时刻",
    )

    WorkingKind.CHARTING -> listOf(
        "正在准备数据图表",
        "正在梳理可视化维度",
        "正在校验图表数据",
        "正在调整呈现比例",
        "正在让数据更直观",
        "正在生成清晰图示",
    )

    WorkingKind.SKILL -> listOf(
        "正在调动专业能力",
        "正在协作处理任务",
        "正在按流程稳步推进",
        "正在调用专项方法",
        "正在执行细分步骤",
        "正在精细打磨处理过程",
        "正在配合完成当前环节",
        "正在衔接下一步动作",
        "正在确保每一步到位",
        "正在有序推进任务",
    )

    WorkingKind.TOOL_GENERIC -> listOf(
        "正在查询相关资料",
        "正在调用能力协作",
        "正在核对外部信息",
        "正在拉取所需数据",
        "正在获取补充信息",
        "正在协同处理请求",
        "正在查证相关条目",
        "正在同步最新数据",
        "正在核验外部反馈",
        "正在采集关键字段",
        "正在对接信息来源",
        "正在整理返回结果",
    )

    WorkingKind.SYNTHESIZING -> listOf(
        "正在汇总已获信息",
        "正在整合关键要点",
        "正在把线索拼成完整答案",
        "正在去粗取精，提炼重点",
        "正在把结论理顺",
        "正在统一前后口径",
        "正在梳理最终呈现顺序",
        "正在打包整理好结果",
        "正在为回复做最后润色",
        "准备就绪，即将呈现",
        "马上开始组织回复",
        "最后收口中，马上就好",
    )

    WorkingKind.WAITING_USER -> listOf(
        "等待你的确认",
        "需要你帮忙决定一下",
        "等你确认后继续",
    )

    WorkingKind.WRITING -> listOf(
        "正在组织回复",
        "正在继续完善内容",
        "正在逐句落笔",
        "正在补充关键细节",
        "正在顺畅展开说明",
        "正在把要点写清楚",
        "正在细化表达",
        "正在收尾润色",
    )
}

private val IdleSubtitles = listOf(
    "正在认真处理",
    "为你仔细把关中",
    "正在全力准备中",
    "耐心打磨更准确的回答",
    "好答案值得多推敲一会",
    "马上就好，请稍候",
)

private val StepProgressTails = listOf(
    "正在衔接下一步",
    "思路越来越清晰",
    "正在深入核对",
    "全力整理中",
    "稳步推进中",
    "马上接近终点",
)

private const val PHRASE_ROTATE_INTERVAL_MS = 3000L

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
    val phrases = remember(activity.kind) { phrasesFor(activity.kind).shuffled() }
    val idleSubtitles = remember { IdleSubtitles.shuffled() }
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

    val isMinimalWriting = activity.stage == LoadingStage.WRITING && activity.overrideStatus == null
    val isQuiet = activity.overrideStatus != null || activity.stage == LoadingStage.WRITING
    val headline = activity.overrideStatus ?: phrases[phraseIndex % phrases.size]
    val subtitle = when {
        activity.kind == WorkingKind.WAITING_USER -> "请先处理上方卡片"
        activity.completedSteps > 0 -> {
            val tail = StepProgressTails[(activity.completedSteps - 1) % StepProgressTails.size]
            "已推进 ${activity.completedSteps} 步 · $tail"
        }

        else -> idleSubtitles[(phraseIndex / 2) % idleSubtitles.size]
    }

    AnimatedContent(
        targetState = isMinimalWriting,
        modifier = modifier.fillMaxWidth(),
        transitionSpec = {
            fadeIn(motionScheme.defaultEffectsSpec()) togetherWith
                fadeOut(motionScheme.fastEffectsSpec()) using
                SizeTransform(clip = false)
        },
        label = "LoadingModeTransition",
    ) { minimalWriting ->
        if (minimalWriting) {
            // 正文流式吐字期间切为极简克制的呼吸圆点，避免旋转图标与滚动提示语分散阅读注意力
            WritingPulseIndicator()
        } else {
            Row(
                modifier = Modifier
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
    }
}

@Composable
private fun WritingPulseIndicator() {
    val primary = MaterialTheme.colorScheme.primary
    val infiniteTransition = rememberInfiniteTransition(label = "WritingPulseTransition")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "WritingPulseValue",
    )

    Box(
        modifier = Modifier
            .padding(start = 4.dp, top = 2.dp, bottom = 4.dp)
            .size(18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val coreRadius = size.minDimension * (0.22f + 0.04f * pulse)
            val haloRadius = size.minDimension * (0.38f + 0.16f * pulse)
            drawCircle(
                color = primary.copy(alpha = 0.12f + 0.14f * pulse),
                radius = haloRadius,
                center = center,
            )
            drawCircle(
                color = primary.copy(alpha = 0.72f + 0.28f * pulse),
                radius = coreRadius,
                center = center,
            )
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
