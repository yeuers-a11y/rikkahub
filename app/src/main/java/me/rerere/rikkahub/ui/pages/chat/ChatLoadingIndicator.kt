package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.scaleOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LoadingIndicator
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ANNOTATE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CODE_EXECUTE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CONTEXT_READ_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CONTEXT_SEARCH_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CodeModeLiveState
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.SEARCH_TOOLS_NAME
import me.rerere.rikkahub.data.ai.tools.USE_MCP_SKILL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.WORKSPACE_SEND_FILE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.formatDisplayToolName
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
            codeModeLiveState.activeToolCount > 1 -> {
                val count = codeModeLiveState.completedCalls.size
                val base = "正在并行调用 ${codeModeLiveState.activeToolCount} 个工具"
                if (count > 0) "$base · 已执行 $count 次" else base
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
    "search_web", "scrape_web", SEARCH_TOOLS_NAME, CONTEXT_SEARCH_TOOL_NAME, CONTEXT_READ_TOOL_NAME -> WorkingKind.SEARCHING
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
    "get_time_info" -> WorkingKind.SCHEDULING
    "chart_display" -> WorkingKind.CHARTING
    "use_skill", USE_MCP_SKILL_TOOL_NAME -> WorkingKind.SKILL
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

private const val PHRASE_ROTATE_INTERVAL_MS = 3200L

/**
 * 极简克制的单行状态提示：
 * - 从发起请求到整条回复完全落定前持续稳定显示，避免在思考 / 工具 / 正文切换时一闪一闪；
 * - 统一以 6dp 轻呼吸小点 + 单行柔和闪烁文案呈现，无旋转光球与多段进度点。
 */
@Composable
internal fun ChatLoadingIndicator(
    activity: ChatLoadingActivity,
    modifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
    val phrases = remember(activity.kind) { phrasesFor(activity.kind).shuffled() }
    var phraseIndex by remember(activity.kind) { mutableIntStateOf(0) }

    LaunchedEffect(activity.kind, activity.overrideStatus) {
        phraseIndex = 0
        if (activity.overrideStatus != null || phrases.size <= 1) return@LaunchedEffect
        while (true) {
            delay(PHRASE_ROTATE_INTERVAL_MS)
            phraseIndex = (phraseIndex + 1) % phrases.size
        }
    }

    val baseHeadline = activity.overrideStatus ?: phrases[phraseIndex % phrases.size]
    val statusText = when {
        activity.overrideStatus != null -> baseHeadline
        activity.kind == WorkingKind.WAITING_USER -> "$baseHeadline · 请先处理上方卡片"
        else -> baseHeadline
    }
    // 推进步数单独做成小徽标，步数变化时只翻动数字，不打断文案
    val showSteps = activity.overrideStatus == null &&
        activity.kind != WorkingKind.WAITING_USER &&
        activity.stage != LoadingStage.WRITING &&
        activity.completedSteps > 0
    val indicatorColor = if (activity.kind == WorkingKind.WAITING_USER) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.primary
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // MD3 Expressive 形变加载指示器，比呼吸小点更有生气又不喧宾夺主
        LoadingIndicator(
            color = indicatorColor,
            modifier = Modifier.size(22.dp),
        )

        AnimatedContent(
            targetState = statusText,
            modifier = Modifier
                .weight(1f, fill = false)
                .clipToBounds(),
            transitionSpec = {
                (slideInVertically(motionScheme.fastSpatialSpec()) { it / 2 } +
                    fadeIn(motionScheme.fastEffectsSpec())) togetherWith
                    (slideOutVertically(motionScheme.fastSpatialSpec()) { -it / 2 } +
                        fadeOut(motionScheme.fastEffectsSpec())) using
                    SizeTransform(clip = false)
            },
            label = "LoadingStatusTransition",
        ) { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.shimmer(isLoading = true),
            )
        }

        AnimatedVisibility(
            visible = showSteps,
            enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastSpatialSpec(), initialScale = 0.8f),
            exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastSpatialSpec(), targetScale = 0.8f),
        ) {
            Row(
                modifier = Modifier
                    .padding(start = 2.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AnimatedContent(
                    targetState = activity.completedSteps,
                    transitionSpec = {
                        (slideInVertically(motionScheme.fastSpatialSpec()) { it } +
                            fadeIn(motionScheme.fastEffectsSpec())) togetherWith
                            (slideOutVertically(motionScheme.fastSpatialSpec()) { -it } +
                                fadeOut(motionScheme.fastEffectsSpec()))
                    },
                    label = "LoadingStepCount",
                ) { steps ->
                    Text(
                        text = "$steps",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Text(
                    text = " 步",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}
