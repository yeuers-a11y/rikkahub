package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextAlign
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.data.ai.tools.ANNOTATE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CODE_EXECUTE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CodeModeApprovalDecision
import me.rerere.rikkahub.data.ai.tools.CodeModeLiveStateRegistry
import me.rerere.rikkahub.data.ai.tools.CodeModeStagedActionExecutor
import me.rerere.rikkahub.data.ai.tools.PendingCodeModeApproval
import me.rerere.rikkahub.data.ai.tools.SEARCH_TOOLS_NAME
import me.rerere.rikkahub.data.ai.tools.StagedActionExecutionItemState
import me.rerere.rikkahub.data.ai.tools.StagedToolAction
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
import me.rerere.ui.components.FormItem
import me.rerere.ui.richtext.DiffAddedColor
import kotlin.uuid.Uuid

private const val TRUNCATED_OUTPUT_MARKER = "[Tool output truncated:"

private fun rawOutputText(tool: UIMessagePart.Tool): String =
    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()

private fun isTruncatedToolOutput(tool: UIMessagePart.Tool): Boolean =
    tool.isExecuted && rawOutputText(tool).startsWith(TRUNCATED_OUTPUT_MARKER)

internal fun parseDisplayArguments(raw: JsonElement?): JsonElement {
    if (raw == null) return JsonObject(emptyMap())
    if (raw is JsonPrimitive && raw.isString) {
        val text = raw.contentOrNull?.trim().orEmpty()
        if (text.isNotEmpty()) {
            runCatching { JsonInstant.parseToJsonElement(text) }.getOrNull()?.let { return it }
        }
    }
    return raw
}

internal fun formatDisplayToolName(rawName: String): String {
    if (!rawName.startsWith("mcp__")) return rawName
    val rest = rawName.removePrefix("mcp__")
    val sep = rest.indexOf("__")
    return if (sep > 0) {
        "${rest.substring(0, sep)} / ${rest.substring(sep + 2)}"
    } else {
        rawName
    }
}

internal fun parseStagedActionsFromJson(content: JsonElement?): List<StagedToolAction> {
    val arr = content?.jsonObjectOrNull?.get("stagedActions") as? JsonArray ?: return emptyList()
    return arr.mapIndexedNotNull { idx, elem ->
        val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
        val name = obj["name"]?.jsonPrimitiveOrNull?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) return@mapIndexedNotNull null
        StagedToolAction(
            index = obj["index"]?.jsonPrimitiveOrNull?.intOrNull ?: idx,
            name = name,
            arguments = obj["arguments"] as? JsonObject ?: JsonObject(emptyMap()),
            summary = obj["summary"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty(),
            requiresApproval = obj["requiresApproval"]?.jsonPrimitiveOrNull?.booleanOrNull == true,
        )
    }
}

/**
 * 按需加载工具检索（search_tools）渲染器
 */
object SearchToolsUI : ToolUIRenderer {
    override val toolName: String = SEARCH_TOOLS_NAME

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Search01

    @Composable
    override fun title(context: ToolUIContext): String {
        val query = context.arguments.getStringContent("query")?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null) return "查找工具: $query"
        val names = (context.arguments.jsonObjectOrNull?.get("names") as? JsonArray)?.size ?: 0
        if (names > 0) return "加载工具定义 ($names)"
        return "查找可用工具"
    }

    private fun matchedTools(content: JsonElement?): List<JsonObject> =
        (content?.jsonObjectOrNull?.get("tools") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

    override fun hasSummary(context: ToolUIContext): Boolean =
        matchedTools(context.content).isNotEmpty() || isTruncatedToolOutput(context.tool)

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Summary(context: ToolUIContext) {
        val tools = remember(context.content) { matchedTools(context.content) }
        if (tools.isEmpty()) {
            if (isTruncatedToolOutput(context.tool)) {
                ToolTagChip(text = "结果已截断（点击查看）")
            }
            return
        }
        val maxShow = 6
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tools.take(maxShow).forEach { item ->
                val name = item["name"]?.jsonPrimitiveOrNull?.contentOrNull ?: return@forEach
                val isDep = (item["includedAsDependencyOf"] as? JsonArray)?.isNotEmpty() == true
                val label = if (isDep) "↳ ${formatDisplayToolName(name)}" else formatDisplayToolName(name)
                ToolTagChip(text = label)
            }
            if (tools.size > maxShow) {
                ToolTagChip(text = "+${tools.size - maxShow}")
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val tools = remember(context.content) { matchedTools(context.content) }
        if (tools.isEmpty()) {
            DefaultToolPreview(context = context)
            return
        }
        val contentObj = context.content?.jsonObjectOrNull
        val totalDeferred = contentObj?.get("totalDeferred")?.jsonPrimitiveOrNull?.intOrNull
        val matchedTotal = contentObj?.get("matchedTotal")?.jsonPrimitiveOrNull?.intOrNull
        val detailMode = contentObj?.get("detail")?.jsonPrimitiveOrNull?.contentOrNull
        val headerText = buildString {
            if (matchedTotal != null && matchedTotal > tools.size) {
                append("显示 ${tools.size} / 匹配 $matchedTotal 个工具")
            } else {
                append("命中 ${tools.size} 个工具")
            }
            if (totalDeferred != null) {
                append("（共 $totalDeferred 个延迟工具）")
            }
            if (!detailMode.isNullOrBlank()) {
                append(" · $detailMode")
            }
        }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = headerText,
                style = MaterialTheme.typography.titleMedium,
            )
            tools.forEach { item ->
                val name = item["name"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                val description = item["description"]?.jsonPrimitiveOrNull?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: item["summary"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                val signature = item["signature"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                val paramNotes = item["paramNotes"] as? JsonObject
                val requiresApproval = item["requiresApproval"]?.jsonPrimitiveOrNull?.booleanOrNull == true
                val mutating = item["mutating"]?.jsonPrimitiveOrNull?.booleanOrNull == true
                val readOnly = item["readOnly"]?.jsonPrimitiveOrNull?.booleanOrNull == true
                val tags = (item["tags"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
                    .orEmpty()
                val dependencies = (item["dependencies"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
                    .orEmpty()
                val depOf = (item["includedAsDependencyOf"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
                    .orEmpty()
                val note = item["note"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                val parameters = item["parameters"]
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = formatDisplayToolName(name),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            if (depOf.isNotEmpty()) {
                                ToolTagChip(text = "自动展开依赖")
                            }
                            if (mutating) {
                                ToolTagChip(text = "写操作")
                            } else if (readOnly) {
                                ToolTagChip(text = "只读")
                            }
                            if (requiresApproval) {
                                ToolTagChip(text = "需审批")
                            }
                        }
                        if (signature.isNotBlank()) {
                            Text(
                                text = signature,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (description.isNotBlank()) {
                            Text(
                                text = description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (paramNotes != null && paramNotes.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                paramNotes.forEach { (k, v) ->
                                    val desc = v.jsonPrimitiveOrNull?.contentOrNull ?: v.toString()
                                    Text(
                                        text = "• $k: $desc",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (tags.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                tags.forEach { tag ->
                                    ToolTagChip(text = "#$tag")
                                }
                            }
                        }
                        if (dependencies.isNotEmpty()) {
                            Text(
                                text = "前置依赖: ${dependencies.joinToString(" → ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (note.isNotBlank()) {
                            Text(
                                text = note,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (parameters != null) {
                            HighlightCodeBlock(
                                code = JsonInstantPretty.encodeToString(parameters),
                                language = "json",
                                style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 助手自主维护工具检索元数据（annotate_tool）渲染器
 */
object AnnotateToolUI : ToolUIRenderer {
    override val toolName: String = ANNOTATE_TOOL_NAME

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.QuillWrite01

    @Composable
    override fun title(context: ToolUIContext): String {
        val target = context.content?.jsonObjectOrNull?.get("tool")?.jsonPrimitiveOrNull?.contentOrNull
            ?: context.arguments.getStringContent("name")
        return if (!target.isNullOrBlank()) {
            "记录工具索引: ${formatDisplayToolName(target.trim())}"
        } else {
            "记录工具索引"
        }
    }

    private fun extractTags(context: ToolUIContext): List<String> {
        val metaTags = (context.content?.jsonObjectOrNull?.get("metadata")?.jsonObjectOrNull?.get("tags") as? JsonArray)
            ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
        if (!metaTags.isNullOrEmpty()) return metaTags
        val argObj = context.arguments.jsonObjectOrNull ?: return emptyList()
        return ((argObj["add_tags"] as? JsonArray) ?: (argObj["tags"] as? JsonArray))
            ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
            .orEmpty()
    }

    override fun hasSummary(context: ToolUIContext): Boolean {
        if (extractTags(context).isNotEmpty()) return true
        val meta = context.content?.jsonObjectOrNull?.get("metadata")?.jsonObjectOrNull
        val summary = meta?.get("summary")?.jsonPrimitiveOrNull?.contentOrNull
            ?: context.arguments.getStringContent("summary")
        return !summary.isNullOrBlank()
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Summary(context: ToolUIContext) {
        val tags = remember(context.content, context.arguments) { extractTags(context) }
        val summary = remember(context.content, context.arguments) {
            context.content?.jsonObjectOrNull?.get("metadata")?.jsonObjectOrNull
                ?.get("summary")?.jsonPrimitiveOrNull?.contentOrNull
                ?: context.arguments.getStringContent("summary").orEmpty()
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (summary.isNotBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    tags.take(6).forEach { tag ->
                        ToolTagChip(text = "#$tag")
                    }
                    if (tags.size > 6) {
                        ToolTagChip(text = "+${tags.size - 6}")
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val contentObj = context.content?.jsonObjectOrNull
        val meta = contentObj?.get("metadata")?.jsonObjectOrNull
        if (meta == null) {
            DefaultToolPreview(context = context)
            return
        }
        val toolName = contentObj["tool"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: context.arguments.getStringContent("name").orEmpty()
        val tags = (meta["tags"] as? JsonArray)?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }.orEmpty()
        val summary = meta["summary"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
        val note = meta["note"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
        val deps = (meta["dependencies"] as? JsonArray)?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }.orEmpty()

        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = formatDisplayToolName(toolName.ifBlank { ANNOTATE_TOOL_NAME }),
                style = MaterialTheme.typography.titleMedium,
            )
            if (summary.isNotBlank()) {
                FormItem(label = { Text("短摘要") }) {
                    Text(text = summary, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (tags.isNotEmpty()) {
                FormItem(label = { Text("检索别名") }) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        tags.forEach { ToolTagChip(text = "#$it") }
                    }
                }
            }
            if (deps.isNotEmpty()) {
                FormItem(label = { Text("前置依赖") }) {
                    Text(text = deps.joinToString(" → "), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (note.isNotBlank()) {
                FormItem(label = { Text("使用备注") }) {
                    Text(text = note, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * 代理调用延迟工具（call_tool）渲染器，支持单次与批量并发调用展示
 */
object CallToolUI : ToolUIRenderer {
    override val toolName: String = CALL_TOOL_NAME

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Tools

    private fun batchCallsOf(args: JsonElement): List<JsonObject> =
        (args.jsonObjectOrNull?.get("calls") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

    private fun batchResultsOf(content: JsonElement?): List<JsonObject> =
        (content?.jsonObjectOrNull?.get("results") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

    @Composable
    override fun title(context: ToolUIContext): String {
        val batchCalls = batchCallsOf(context.arguments)
        if (batchCalls.isNotEmpty()) {
            return "批量调用工具 (${batchCalls.size})"
        }
        val targetName = context.arguments.getStringContent("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return "调用工具"
        return formatDisplayToolName(targetName)
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        batchCallsOf(context.arguments).isNotEmpty()

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Summary(context: ToolUIContext) {
        val batchCalls = remember(context.arguments) { batchCallsOf(context.arguments) }
        val batchResults = remember(context.content) { batchResultsOf(context.content) }
        if (batchCalls.isEmpty()) return
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            batchCalls.forEachIndexed { idx, item ->
                val name = item["name"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                val res = batchResults.getOrNull(idx)
                val ok = res?.get("ok")?.jsonPrimitiveOrNull?.booleanOrNull
                val suffix = when (ok) {
                    true -> " ✓"
                    false -> " ✕"
                    null -> ""
                }
                ToolTagChip(
                    text = "${formatDisplayToolName(name)}$suffix",
                    isError = ok == false,
                )
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val batchCalls = remember(context.arguments) { batchCallsOf(context.arguments) }
        val batchResults = remember(context.content) { batchResultsOf(context.content) }
        if (batchCalls.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxHeight(0.85f)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "批量调用工具 (${batchCalls.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
                batchCalls.forEachIndexed { idx, callObj ->
                    val name = callObj["name"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                    val callArgs = parseDisplayArguments(callObj["arguments"])
                    val resObj = batchResults.getOrNull(idx)
                    val ok = resObj?.get("ok")?.jsonPrimitiveOrNull?.booleanOrNull
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${idx + 1}. ${formatDisplayToolName(name)}",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                if (ok != null) {
                                    Text(
                                        text = if (ok) "成功 ✓" else "失败 ✕",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (ok) DiffAddedColor else MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            HighlightCodeBlock(
                                code = JsonInstantPretty.encodeToString(callArgs),
                                language = "json",
                                style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                            )
                            val resultElem = resObj?.get("result")
                            val errorText = resObj?.get("error")?.jsonPrimitiveOrNull?.contentOrNull
                            if (resultElem != null) {
                                HighlightCodeBlock(
                                    code = JsonInstantPretty.encodeToString(resultElem),
                                    language = "json",
                                    style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                                )
                            } else if (!errorText.isNullOrBlank()) {
                                Text(
                                    text = errorText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            return
        }

        val targetName = context.arguments.getStringContent("name").orEmpty()
        val targetArgs = remember(context.arguments) {
            parseDisplayArguments(context.arguments.jsonObjectOrNull?.get("arguments"))
        }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = formatDisplayToolName(targetName.ifBlank { CALL_TOOL_NAME }),
                style = MaterialTheme.typography.titleMedium,
            )
            FormItem(label = { Text("参数") }) {
                HighlightCodeBlock(
                    code = JsonInstantPretty.encodeToString(targetArgs),
                    language = "json",
                    style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                )
            }
            if (context.tool.output.isNotEmpty()) {
                FormItem(label = { Text("结果") }) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        context.tool.output.fastForEach { part ->
                            when (part) {
                                is UIMessagePart.Text -> HighlightCodeBlock(
                                    code = runCatching {
                                        JsonInstantPretty.encodeToString(JsonInstant.parseToJsonElement(part.text))
                                    }.getOrElse { part.text },
                                    language = "json",
                                    style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                                )

                                is UIMessagePart.Image -> ZoomableAsyncImage(
                                    model = part.url,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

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

    private fun toolCallsOf(content: JsonElement?): List<JsonObject> =
        (content?.jsonObjectOrNull?.get("toolCalls") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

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
                            if (activeLive.progressCurrent != null && activeLive.progressTotal != null && activeLive.progressTotal > 0) {
                                append(" (${activeLive.progressCurrent}/${activeLive.progressTotal})")
                            }
                        }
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
                            ToolTagChip(
                                text = "${formatDisplayToolName(call.name)} ${call.durationMs}ms ${if (call.ok) "✓" else "✕"}",
                                isError = !call.ok,
                            )
                        }
                    }
                }
            }
            return
        }

        val content = context.content
        val calls = remember(content) { toolCallsOf(content) }
        val stagedActions = remember(content) { parseStagedActionsFromJson(content) }
        val ok = content?.jsonObjectOrNull?.get("ok")?.jsonPrimitiveOrNull?.booleanOrNull
        val timedOut = content?.jsonObjectOrNull?.get("timedOut")?.jsonPrimitiveOrNull?.booleanOrNull == true
        val reusedSession = content?.jsonObjectOrNull?.get("reusedSession")?.jsonPrimitiveOrNull?.booleanOrNull == true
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
                        val name = call["name"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                        val callOk = call["ok"]?.jsonPrimitiveOrNull?.booleanOrNull ?: true
                        val duration = call["durationMs"]?.jsonPrimitiveOrNull?.longOrNull
                        val suffix = buildString {
                            if (duration != null) append(" ${duration}ms")
                            append(if (callOk) " ✓" else " ✕")
                        }
                        ToolTagChip(
                            text = "${formatDisplayToolName(name)}$suffix",
                            isError = !callOk,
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
        val calls = remember(content) { toolCallsOf(content) }
        val stagedActions = remember(content) { parseStagedActionsFromJson(content) }
        val variables = content?.jsonObjectOrNull?.get("variables") as? JsonObject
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
                Text(
                    text = descriptionOf(context) ?: "代码模式 (${if (language == "javascript") "JavaScript" else "Python"})",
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
                        val name = call["name"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                        val duration = call["durationMs"]?.jsonPrimitiveOrNull?.longOrNull ?: 0L
                        val callOk = call["ok"]?.jsonPrimitiveOrNull?.booleanOrNull ?: true
                        val callError = call["error"]?.jsonPrimitiveOrNull?.contentOrNull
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
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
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
    val imageCaptions = remember(emittedMeta) {
        emittedMeta
            .filter { it["kind"]?.jsonPrimitiveOrNull?.contentOrNull == "image" }
            .map { it["caption"]?.jsonPrimitiveOrNull?.contentOrNull }
    }
    val filePathsByName = remember(emittedMeta) {
        emittedMeta
            .filter { it["kind"]?.jsonPrimitiveOrNull?.contentOrNull == "file" }
            .associate {
                it["fileName"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty() to
                    it["path"]?.jsonPrimitiveOrNull?.contentOrNull
            }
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
            val info = DeliveredWorkspaceFile(
                fileName = fileName,
                mimeType = resolveMimeType(fileName, doc.mime),
                sizeBytes = null,
                localUri = doc.url.takeIf { it.isNotBlank() },
                workspacePath = filePathsByName[fileName],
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
    val execStates by remember(batchKey) {
        CodeModeStagedActionExecutor.stateFlowFor(batchKey)
    }.collectAsState(initial = emptyMap())
    // 执行在应用级作用域里进行，离开页面再回来也要能看到还在执行，避免重复点击
    val running by remember(batchKey) {
        CodeModeStagedActionExecutor.runningFlowFor(batchKey)
    }.collectAsState(initial = false)

    // 结果未知（上次执行被中断）的条目默认不勾选，需要用户确认没生效后手动勾选重试
    val checkedMap = remember(batchKey, actions) {
        mutableStateMapOf<Int, Boolean>().apply {
            actions.forEach {
                put(it.index, execStates[it.index]?.status != StagedActionExecutionItemState.Status.INTERRUPTED)
            }
        }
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
                            onCheckedChange = { checkedMap[action.index] = it },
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

@Composable
private fun ToolTagChip(
    text: String,
    isError: Boolean = false,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
