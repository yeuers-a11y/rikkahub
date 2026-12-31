package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.CodeModeEmittedMediaMetadata
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.CodeModeToolTraceItem
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.data.ai.tools.CODE_EXECUTE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CodeModeApprovalDecision
import me.rerere.rikkahub.data.ai.tools.CodeModeLiveStateRegistry
import me.rerere.rikkahub.data.ai.tools.CodeModeStagedActionExecutor
import me.rerere.rikkahub.data.ai.tools.PendingCodeModeApproval
import me.rerere.rikkahub.data.ai.tools.StagedActionExecutionItemState
import me.rerere.rikkahub.data.ai.tools.StagedToolAction
import me.rerere.rikkahub.data.ai.tools.formatDisplayToolName
import me.rerere.rikkahub.data.ai.tools.reconcileStagedActionCheckedStates
import me.rerere.rikkahub.ui.components.message.DeliveredWorkspaceFile
import me.rerere.rikkahub.ui.components.message.DeliveredWorkspaceFileCard
import me.rerere.rikkahub.ui.components.message.resolveMimeType
import me.rerere.rikkahub.ui.components.richtext.ChatReplyImage
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.LocalMessageRevealCoordinator
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.ui.richtext.DiffAddedColor
import kotlin.uuid.Uuid

/**
 * 工作区代码模式（code_execute）渲染器：展示实时进度、语言、常驻会话状态、内部工具调用链、批量提案与输出
 */
object CodeExecuteToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 6

    override val toolName: String = CODE_EXECUTE_TOOL_NAME

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    private fun descriptionOf(context: ToolUIContext): String? =
        context.arguments.getStringContent("description")?.trim()?.takeIf { it.isNotEmpty() }

    private fun languageOf(context: ToolUIContext): String =
        context.arguments.getStringContent("language")?.trim()?.lowercase().let {
            if (it == "javascript" || it == "js" || it == "node") "javascript" else "python"
        }

    private fun codeModeMetadataOf(tool: UIMessagePart.Tool): CodeModeMetadata? =
        tool.output.asSequence().mapNotNull { it.metadataAs<CodeModeMetadata>() }.firstOrNull()

    private fun reusedSessionOf(tool: UIMessagePart.Tool, content: JsonElement?): Boolean =
        codeModeMetadataOf(tool)?.reusedSession == true ||
            content?.jsonObjectOrNull?.get("reusedSession")?.jsonPrimitiveOrNull?.booleanOrNull == true

    private fun variablesOf(tool: UIMessagePart.Tool, content: JsonElement?): JsonObject? =
        codeModeMetadataOf(tool)?.variables
            ?: content?.jsonObjectOrNull?.get("variables") as? JsonObject

    private fun toolCallsOf(tool: UIMessagePart.Tool, content: JsonElement?): List<CodeModeToolTraceItem> {
        val fromMetadata = tool.output.firstOrNull()?.metadataAs<CodeModeMetadata>()?.toolCalls
        if (!fromMetadata.isNullOrEmpty()) return fromMetadata
        // 兼容旧会话里直接序列化在输出 JSON 正文里的 toolCalls 字段
        return (content?.jsonObjectOrNull?.get("toolCalls") as? JsonArray)
            ?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitiveOrNull?.contentOrNull ?: return@mapNotNull null
                CodeModeToolTraceItem(
                    name = name,
                    durationMs = obj["durationMs"]?.jsonPrimitiveOrNull?.longOrNull ?: 0L,
                    ok = obj["ok"]?.jsonPrimitiveOrNull?.booleanOrNull ?: true,
                    error = obj["error"]?.jsonPrimitiveOrNull?.contentOrNull,
                )
            }
            .orEmpty()
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val desc = descriptionOf(context)
        if (desc != null) return desc
        val langLabel = if (languageOf(context) == "javascript") "JavaScript" else "Python"
        return "代码模式 ($langLabel)"
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.loading ||
            context.content != null ||
            !context.arguments.getStringContent("code").isNullOrBlank()

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Summary(context: ToolUIContext) {
        val liveStates by CodeModeLiveStateRegistry.states.collectAsState()
        val activeLive = if (context.loading) {
            context.conversationId?.let { liveStates[it] } ?: liveStates.values.singleOrNull()
        } else {
            null
        }

        if (context.loading && activeLive != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val statusLine = buildString {
                    when {
                        activeLive.awaitingApprovalTool != null ->
                            append("等待审批: ${formatDisplayToolName(activeLive.awaitingApprovalTool)}")
                        activeLive.progressMessage != null -> {
                            append(activeLive.progressMessage)
                            val current = activeLive.progressCurrent
                            val total = activeLive.progressTotal
                            if (current != null && total != null && total > 0) {
                                append(" ($current/$total)")
                            }
                        }
                        activeLive.activeToolCount > 1 ->
                            append("正在并行调用 ${activeLive.activeToolCount} 个工具")
                        activeLive.currentTool != null ->
                            append("正在调用 ${formatDisplayToolName(activeLive.currentTool)}")
                        else -> append("正在运行脚本")
                    }
                    if (activeLive.completedCalls.isNotEmpty()) {
                        append(" · 已执行 ${activeLive.completedCalls.size} 次工具")
                    }
                }
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.shimmer(isLoading = true),
                )
                val cur = activeLive.progressCurrent
                val tot = activeLive.progressTotal
                if (cur != null && tot != null && tot > 0) {
                    LinearProgressIndicator(
                        progress = { (cur.toFloat() / tot.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (activeLive.completedCalls.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        activeLive.completedCalls.takeLast(6).forEach { call ->
                            val mark = if (call.ok) "✓" else "✕"
                            ToolTagChip(
                                text = "${formatDisplayToolName(call.name)} ${call.durationMs}ms $mark",
                                isError = !call.ok,
                            )
                        }
                    }
                }
            }
            return
        }

        val content = context.content
        val calls = remember(context.tool, content) { toolCallsOf(context.tool, content) }
        val stagedActions = remember(content) { parseStagedActionsFromJson(content) }
        val ok = content?.jsonObjectOrNull?.get("ok")?.jsonPrimitiveOrNull?.booleanOrNull
        val timedOut = content?.jsonObjectOrNull?.get("timedOut")?.jsonPrimitiveOrNull?.booleanOrNull == true
        val reusedSession = remember(context.tool, content) { reusedSessionOf(context.tool, content) }
        val sessionReset = content?.jsonObjectOrNull?.get("sessionReset")?.jsonPrimitiveOrNull?.booleanOrNull == true
        val truncated = remember(context.tool) { isTruncatedToolOutput(context.tool) }
        val previewText = remember(content, context.arguments, context.tool) {
            if (content != null && ok != null) {
                val stdout = content.getStringContent("stdout")?.trim().orEmpty()
                val error = content.getStringContent("error")?.trim().orEmpty()
                val result = content.jsonObjectOrNull?.get("result")
                    ?.takeIf { it !is JsonNull }
                    ?.let { JsonInstant.encodeToString(it) }
                    .orEmpty()
                listOf(stdout, result, error).firstOrNull { it.isNotBlank() }.orEmpty()
            } else if (context.tool.isExecuted) {
                rawOutputText(context.tool)
            } else {
                context.arguments.getStringContent("code")?.trim().orEmpty()
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (content != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val statusText = when {
                        timedOut -> "执行超时"
                        ok == true -> "执行完成"
                        ok == false -> "执行失败"
                        truncated -> "输出已截断（点击查看）"
                        else -> "已执行"
                    }
                    val statusColor = when {
                        ok == true -> DiffAddedColor
                        ok == false || timedOut -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                    )
                    if (calls.isNotEmpty()) {
                        Text(
                            text = "· 调用 ${calls.size} 次工具",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (stagedActions.isNotEmpty()) {
                        Text(
                            text = "· ${stagedActions.size} 项待确认操作",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (reusedSession) {
                        ToolTagChip(text = "复用会话")
                    } else if (sessionReset) {
                        ToolTagChip(text = "会话已重置")
                    }
                }
            }

            if (calls.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    calls.take(6).forEach { call ->
                        val suffix = buildString {
                            append(" ${call.durationMs}ms")
                            append(if (call.ok) " ✓" else " ✕")
                        }
                        ToolTagChip(
                            text = "${formatDisplayToolName(call.name)}$suffix",
                            isError = !call.ok,
                        )
                    }
                    if (calls.size > 6) {
                        ToolTagChip(text = "+${calls.size - 6}")
                    }
                }
            }

            if (previewText.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .shimmer(isLoading = context.loading),
                ) {
                    Text(
                        text = previewText.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = SUMMARY_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val code = context.arguments.getStringContent("code").orEmpty()
        val language = languageOf(context)
        val content = context.content
        val calls = remember(context.tool, content) { toolCallsOf(context.tool, content) }
        val stagedActions = remember(content) { parseStagedActionsFromJson(content) }
        val variables = remember(context.tool, content) { variablesOf(context.tool, content) }
        val stdout = content?.getStringContent("stdout").orEmpty()
        val stderr = content?.getStringContent("stderr").orEmpty()
        val error = content?.getStringContent("error").orEmpty()
        val result = content?.jsonObjectOrNull?.get("result")?.takeIf { it !is JsonNull }
        val ok = content?.jsonObjectOrNull?.get("ok")?.jsonPrimitiveOrNull?.booleanOrNull

        Column(
            modifier = Modifier
                .fillMaxHeight(0.85f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val languageName = if (language == "javascript") "JavaScript" else "Python"
                Text(
                    text = descriptionOf(context) ?: "代码模式 ($languageName)",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (ok != null) {
                    Text(
                        text = if (ok) "成功" else "失败",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (ok) DiffAddedColor else MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (code.isNotBlank()) {
                HighlightCodeBlock(
                    code = code,
                    language = language,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (variables != null && variables.isNotEmpty()) {
                Text(text = "常驻会话变量 (${variables.size})", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    variables.forEach { (k, v) ->
                        ToolTagChip(text = "$k: ${v.jsonPrimitiveOrNull?.contentOrNull ?: v}")
                    }
                }
            }

            if (stagedActions.isNotEmpty()) {
                StagedActionsPanel(
                    batchKey = context.tool.toolCallId.ifBlank { "staged-${context.tool.hashCode()}" },
                    conversationId = context.conversationId,
                    actions = stagedActions,
                )
            }

            if (calls.isNotEmpty()) {
                Text(
                    text = "内部工具调用 (${calls.size})",
                    style = MaterialTheme.typography.labelMedium,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    calls.forEach { call ->
                        val name = call.name
                        val duration = call.durationMs
                        val callOk = call.ok
                        val callError = call.error
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = formatDisplayToolName(name),
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace
                                        ),
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${duration}ms " + if (callOk) "✓" else "✕",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (callOk) DiffAddedColor else MaterialTheme.colorScheme.error,
                                    )
                                }
                                if (!callError.isNullOrBlank()) {
                                    Text(
                                        text = callError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (result != null) {
                Text(text = "返回值", style = MaterialTheme.typography.labelMedium)
                HighlightCodeBlock(
                    code = JsonInstantPretty.encodeToString(result),
                    language = "json",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (stdout.isNotBlank()) {
                Text(text = "stdout", style = MaterialTheme.typography.labelMedium)
                HighlightCodeBlock(
                    code = stdout,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (stderr.isNotBlank()) {
                Text(
                    text = "stderr",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = stderr,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (error.isNotBlank()) {
                Text(
                    text = "error",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = error,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            context.tool.output.filterIsInstance<UIMessagePart.Image>().fastForEach { img ->
                ZoomableAsyncImage(
                    model = img.url,
                    contentDescription = null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 代码模式直出的富媒体（`show_image` / `emit_file`）与批量写操作提案（`stage_action`）的内联卡片区。
 */
@Composable
internal fun CodeModeDeliverablesSection(
    tool: UIMessagePart.Tool,
    workspaceId: String?,
    conversationId: Uuid?,
    modifier: Modifier = Modifier,
) {
    val outputJson = remember(tool) {
        val text = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        runCatching { JsonInstant.parseToJsonElement(text) }.getOrNull()
    }
    val images = remember(tool) { tool.output.filterIsInstance<UIMessagePart.Image>() }
    val documents = remember(tool) { tool.output.filterIsInstance<UIMessagePart.Document>() }
    val emittedMeta = remember(outputJson) {
        (outputJson?.jsonObjectOrNull?.get("emittedFiles") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
    }
    val imageCaptions = remember(images, emittedMeta) {
        resolveEmittedImageCaptions(images, emittedMeta)
    }
    val filePathsByName = remember(emittedMeta) {
        resolveEmittedFilePaths(emittedMeta)
    }
    val stagedActions = remember(outputJson) { parseStagedActionsFromJson(outputJson) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val coordinator = LocalMessageRevealCoordinator.current
        images.forEachIndexed { idx, img ->
            val caption = imageCaptions.getOrNull(idx)
            val revealKey = "code-img:${tool.toolCallId}:$idx:${img.url.hashCode()}"
            val showCaption = coordinator == null || coordinator.isRevealed(revealKey)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ChatReplyImage(
                    model = img.url,
                    contentDescription = caption,
                    revealKey = revealKey,
                )
                if (!caption.isNullOrBlank() && showCaption) {
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        documents.forEach { doc ->
            val fileName = doc.fileName.ifBlank { "file" }
            val resolvedWorkspacePath = doc.metadataAs<CodeModeEmittedMediaMetadata>()?.workspacePath
                ?: filePathsByName[fileName]
            val info = DeliveredWorkspaceFile(
                fileName = fileName,
                mimeType = resolveMimeType(fileName, doc.mime),
                sizeBytes = null,
                localUri = doc.url.takeIf { it.isNotBlank() },
                workspacePath = resolvedWorkspacePath,
            )
            DeliveredWorkspaceFileCard(
                fileInfo = info,
                workspaceId = workspaceId,
            )
        }

        if (stagedActions.isNotEmpty()) {
            StagedActionsPanel(
                batchKey = tool.toolCallId.ifBlank { "staged-${tool.hashCode()}" },
                conversationId = conversationId,
                actions = stagedActions,
            )
        }
    }
}

/**
 * 模式 B：`stage_action` 批量确认面板，支持单独取消勾选、展开 JSON 参数与一键顺序执行。
 */
@Composable
internal fun StagedActionsPanel(
    batchKey: String,
    conversationId: Uuid?,
    actions: List<StagedToolAction>,
    modifier: Modifier = Modifier,
) {
    val initialExecStates = remember(batchKey) {
        CodeModeStagedActionExecutor.currentStatesFor(batchKey)
    }
    val execStates by remember(batchKey) {
        CodeModeStagedActionExecutor.stateFlowFor(batchKey)
    }.collectAsState(initial = initialExecStates)
    // 执行在应用级作用域里进行，离开页面再回来也要能看到还在执行，避免重复点击
    val running by remember(batchKey) {
        CodeModeStagedActionExecutor.runningFlowFor(batchKey)
    }.collectAsState(initial = false)

    // 记录用户主动改过的勾选项；未主动改选的 INTERRUPTED 条目会在状态异步加载完后自动取消勾选
    val userToggled = remember(batchKey) { mutableSetOf<Int>() }
    val checkedMap = remember(batchKey, actions) {
        mutableStateMapOf<Int, Boolean>().apply {
            reconcileStagedActionCheckedStates(
                actions = actions,
                execStates = execStates,
                checkedMap = this,
                userToggled = userToggled,
            )
        }
    }
    LaunchedEffect(batchKey, actions, execStates) {
        reconcileStagedActionCheckedStates(
            actions = actions,
            execStates = execStates,
            checkedMap = checkedMap,
            userToggled = userToggled,
        )
    }
    val expandedMap = remember(batchKey) { mutableStateMapOf<Int, Boolean>() }

    val remainingPending = actions.filter {
        val status = execStates[it.index]?.status
        status != StagedActionExecutionItemState.Status.SUCCEEDED &&
            status != StagedActionExecutionItemState.Status.RUNNING
    }
    val selectedPendingCount = remainingPending.count { checkedMap[it.index] == true }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "待确认批量操作 (${actions.size})",
                    style = MaterialTheme.typography.titleSmallEmphasized,
                )
                val doneCount = actions.count {
                    execStates[it.index]?.status == StagedActionExecutionItemState.Status.SUCCEEDED
                }
                if (doneCount > 0) {
                    Text(
                        text = "已完成 $doneCount/${actions.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DiffAddedColor,
                    )
                }
            }

            actions.forEachIndexed { listIdx, action ->
                if (listIdx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
                val itemState = execStates[action.index]
                val isSucceeded = itemState?.status == StagedActionExecutionItemState.Status.SUCCEEDED
                val isRunning = itemState?.status == StagedActionExecutionItemState.Status.RUNNING
                val isExpanded = expandedMap[action.index] == true

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandedMap[action.index] = !isExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Checkbox(
                            checked = checkedMap[action.index] == true,
                            onCheckedChange = { checked ->
                                userToggled.add(action.index)
                                checkedMap[action.index] = checked
                            },
                            enabled = !running && !isSucceeded,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = action.summary.ifBlank { formatDisplayToolName(action.name) },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = formatDisplayToolName(action.name),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        when (itemState?.status) {
                            StagedActionExecutionItemState.Status.RUNNING ->
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            StagedActionExecutionItemState.Status.SUCCEEDED ->
                                ToolTagChip(text = "✓ 已完成")
                            StagedActionExecutionItemState.Status.FAILED ->
                                ToolTagChip(text = "✕ 失败", isError = true)
                            StagedActionExecutionItemState.Status.SKIPPED ->
                                ToolTagChip(text = "已跳过")
                            StagedActionExecutionItemState.Status.INTERRUPTED ->
                                ToolTagChip(text = "? 结果未知", isError = true)
                            null -> if (action.requiresApproval) {
                                ToolTagChip(text = "需审批")
                            }
                        }
                    }

                    AnimatedVisibility(visible = isExpanded) {
                        HighlightCodeBlock(
                            code = JsonInstantPretty.encodeToString(action.arguments),
                            language = "json",
                            style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }

                    val itemError = itemState?.error
                    val itemPreview = itemState?.outputPreview
                    if (!itemError.isNullOrBlank()) {
                        Text(
                            text = itemError,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    } else if (!itemPreview.isNullOrBlank() && isSucceeded) {
                        Text(
                            text = itemPreview,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }
            }

            if (remainingPending.isNotEmpty()) {
                FilledTonalButton(
                    onClick = {
                        if (running) return@FilledTonalButton
                        val selected = remainingPending
                            .filter { checkedMap[it.index] == true }
                            .mapTo(HashSet()) { it.index }
                        CodeModeStagedActionExecutor.launchSelected(
                            batchKey = batchKey,
                            conversationId = conversationId,
                            actions = actions,
                            selectedIndices = selected,
                        )
                    },
                    enabled = !running && selectedPendingCount > 0,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    if (running) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (running) "正在执行…" else "确认执行已选（$selectedPendingCount 项）",
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 模式 A：代码模式脚本中途触发需审批工具时的实时审批弹窗（执行预算自动暂停）。
 */
@Composable
internal fun CodeModeLiveApprovalDialog(
    approval: PendingCodeModeApproval,
    onDecision: (CodeModeApprovalDecision) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { /* 明确要求用户点击拒绝或允许，避免误触外部意外中断脚本 */ },
        icon = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(MaterialShapes.Cookie9Sided.toShape())
                    .background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = HugeIcons.Tools,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "代码模式请求执行工具",
                    style = MaterialTheme.typography.titleLarge,
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = formatDisplayToolName(approval.toolName),
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "脚本已暂停，超时倒计时已冻结。确认参数无误后再放行。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                HighlightCodeBlock(
                    code = JsonInstantPretty.encodeToString(approval.arguments),
                    language = "json",
                    style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                )
            }
        },
        // 拒绝 / 允许并排全宽；允许即本脚本内后续同类调用都放行
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { onDecision(CodeModeApprovalDecision.DENY) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("拒绝")
                }
                Button(
                    onClick = { onDecision(CodeModeApprovalDecision.ALLOW_FOR_SCRIPT) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("允许")
                }
            }
        },
    )
}

/**
 * 从 `emittedFiles` 元数据还原 `fileName -> workspacePath` 映射。
 * 信封省略了与 `path` 末段相同的 `fileName`，此处补回 basename 回退，防止本地缓存失效后无法回退工作区导出。
 */
internal fun resolveEmittedFilePaths(emittedMeta: List<JsonObject>): Map<String, String> =
    buildMap {
        emittedMeta.forEach { item ->
            if (item["kind"]?.jsonPrimitiveOrNull?.contentOrNull != "file") return@forEach
            val path = item["path"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
            val explicitName = item["fileName"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val resolvedName = explicitName ?: path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            if (resolvedName != null) {
                put(resolvedName, path)
            }
        }
    }

/**
 * 解析代码模式输出图片列表的图注：
 * 优先读取每张图片自带的 [CodeModeEmittedMediaMetadata]，避免普通工具返回图片与 `show_image` 混排时按索引错位；
 * 若整批图片均无该元数据（历史旧消息），再回退按 `emittedFiles` 顺序匹配。
 */
internal fun resolveEmittedImageCaptions(
    images: List<UIMessagePart.Image>,
    emittedMeta: List<JsonObject>,
): List<String?> {
    val metas = images.map { it.metadataAs<CodeModeEmittedMediaMetadata>() }
    if (metas.any { it != null }) {
        return metas.map { it?.caption }
    }
    val legacyCaptions = emittedMeta
        .filter { it["kind"]?.jsonPrimitiveOrNull?.contentOrNull == "image" }
        .map { it["caption"]?.jsonPrimitiveOrNull?.contentOrNull }
    return images.indices.map { idx -> legacyCaptions.getOrNull(idx) }
}
