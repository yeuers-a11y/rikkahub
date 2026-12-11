package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.data.ai.tools.ANNOTATE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.SEARCH_TOOLS_NAME
import me.rerere.rikkahub.data.ai.tools.StagedToolAction
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.ui.components.FormItem
import me.rerere.ui.richtext.DiffAddedColor

private const val TRUNCATED_OUTPUT_MARKER = "[Tool output truncated:"

internal fun rawOutputText(tool: UIMessagePart.Tool): String =
    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()

internal fun isTruncatedToolOutput(tool: UIMessagePart.Tool): Boolean =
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

@Composable
internal fun ToolTagChip(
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
