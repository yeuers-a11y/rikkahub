package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal const val MAX_BATCH_CALLS = 10

internal const val MAX_LOCAL_TAGS = 15

internal const val MAX_TAG_LENGTH = 24

private const val MAX_SUMMARY_LENGTH = 60

private const val MAX_NOTE_LENGTH = 200

private const val MIN_BATCH_ITEM_RESULT_CHARS = 2 * 1024

private const val MAX_BATCH_ITEM_ERROR_CHARS = 2 * 1024

/**
 * 把批量调用里被截短的单项完整输出存进会话索引，返回来源 id；没开索引或失败时返回 null。
 */
internal typealias BatchItemOutputIndexer = suspend (toolName: String, arguments: JsonObject, fullText: String) -> String?

internal fun buildCallToolTool(
    state: SharedToolCatalogState,
    codeModeEnabled: Boolean,
    onToolCalledSuccessfully: suspend (CatalogToolEntry) -> Unit,
    indexBatchItemOutput: BatchItemOutputIndexer? = null,
): Tool = Tool(
    name = CALL_TOOL_NAME,
    description = """
        Call a full tool name (`mcp__<server>__<tool>`) or up to $MAX_BATCH_CALLS via `calls`;
        inspect args with `search_tools(names=...)` first when unsure.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact full name (not with `calls`)")
                })
                put("arguments", buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "Args object; keep numeric-looking codes/IDs as strings"
                    )
                })
                put("calls", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("name", buildJsonObject {
                                put("type", "string")
                                put("description", "Exact name")
                            })
                            put("arguments", buildJsonObject {
                                put("type", "object")
                                put(
                                    "description",
                                    "Args object; keep numeric-looking codes/IDs as strings"
                                )
                            })
                        })
                        put("required", buildJsonArray { add(JsonPrimitive("name")) })
                    })
                    put(
                        "description",
                        "Up to $MAX_BATCH_CALLS concurrent calls, results in order (not with `name`)."
                    )
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = { input ->
        val obj = runCatching { coerceArgumentsObject(input) }.getOrNull()
        val callsArray = obj?.get("calls")?.let { runCatching { coerceCallsArray(it) }.getOrNull() }
        if (callsArray != null && callsArray.isNotEmpty()) {
            // 批量模式审批门控：任一可解析条目需要审批或判定抛异常，整体 fail-closed 返回 true
            callsArray.any { item ->
                val itemObj = item as? JsonObject ?: return@any false
                val itemName = (itemObj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
                val entry = itemName?.let {
                    resolveEntry(it, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                } ?: return@any false
                val rawItemArgs = runCatching {
                    itemObj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())
                }.getOrNull() ?: return@any false
                val itemArgs = normalizeArgumentsForSchema(entry.tool.parameters(), rawItemArgs).arguments
                runCatching { entry.tool.needsApproval(itemArgs) }.getOrDefault(true)
            }
        } else {
            val rawName = (obj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()
            val entry = rawName?.let { resolveEntry(it, state.indexedCatalog.byName, state.indexedCatalog.catalog) }
            val rawArgs = runCatching { obj?.get("arguments")?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap()) }
                .getOrNull()
            if (entry == null || rawArgs == null) {
                // 畸形入参交给 execute 阶段向模型返回可读错误，不在这里抛异常打断整轮生成
                false
            } else {
                val args = normalizeArgumentsForSchema(entry.tool.parameters(), rawArgs).arguments
                // 目标工具自身审批判断异常时 fail-closed，避免静默绕过审批
                runCatching { entry.tool.needsApproval(args) }.getOrDefault(true)
            }
        }
    },
    execute = { input ->
        val obj = coerceArgumentsObject(input)
        val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val callsElem = obj["calls"]?.takeUnless { it is JsonNull }

        if (rawName != null && callsElem != null) {
            throw ToolExecutionException(
                message = "Provide either 'name' (single call) or 'calls' (batch calls), not both.",
                code = "invalid_arguments",
            )
        }

        if (callsElem != null) {
            val callsArray = coerceCallsArray(callsElem)
                ?: throw ToolExecutionException(
                    message = "'calls' must be a JSON array of {name, arguments?} objects.",
                    code = "invalid_arguments",
                )
            if (callsArray.isEmpty()) {
                throw ToolExecutionException(
                    message = "'calls' must contain at least 1 tool call.",
                    code = "invalid_arguments",
                )
            }
            if (callsArray.size > MAX_BATCH_CALLS) {
                throw ToolExecutionException(
                    message = "Batch call limit exceeded: got ${callsArray.size}, max is $MAX_BATCH_CALLS. Use $CODE_EXECUTE_TOOL_NAME for larger loops.",
                    code = "limit_exceeded",
                )
            }
            val perItemResultChars = maxOf(
                MIN_BATCH_ITEM_RESULT_CHARS,
                MAX_TOOL_OUTPUT_CHARS / callsArray.size,
            )

            data class BatchItemOutcome(
                val json: JsonObject,
                val extraParts: List<UIMessagePart>,
                val succeededEntry: CatalogToolEntry?,
            )

            val outcomes = coroutineScope {
                callsArray.map { rawItem ->
                    async {
                        val itemObj = rawItem as? JsonObject
                        val itemName = (itemObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (itemObj == null || itemName.isEmpty()) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", itemName)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put("error", "Each batch call item must be an object with a non-empty 'name'.")
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val entry = resolveEntry(itemName, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                        if (entry == null) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", itemName)
                                    put("ok", false)
                                    put("errorCode", "tool_not_found")
                                    put(
                                        "error",
                                        truncateJsonText(
                                            buildUnknownToolError(itemName, state.deferredIndexed),
                                            MAX_BATCH_ITEM_ERROR_CHARS,
                                        ),
                                    )
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val rawArgs = try {
                            itemObj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())
                        } catch (e: Exception) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put(
                                        "error",
                                        truncateJsonText(
                                            e.message ?: "arguments must be a JSON object",
                                            MAX_BATCH_ITEM_ERROR_CHARS,
                                        ),
                                    )
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val targetSchema = entry.tool.parameters()
                        val normalized = normalizeArgumentsForSchema(targetSchema, rawArgs)
                        if (normalized.coercions.isNotEmpty()) {
                            logArgumentCoercions("call_tool_batch", entry.tool.name, normalized.coercions)
                        }
                        val args = normalized.arguments

                        val issues = validateTopLevelArguments(targetSchema, args)
                        if (issues.isNotEmpty()) {
                            val errMsg = truncateJsonText(
                                formatArgumentValidationError(entry.tool, issues),
                                MAX_BATCH_ITEM_ERROR_CHARS,
                            )
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put("error", errMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        try {
                            val rawOutput = entry.tool.execute(args)
                            val augmented = augmentToolOutputWithHints(
                                tool = entry.tool,
                                parts = rawOutput,
                                codeModeEnabled = codeModeEnabled,
                            )
                            val originalText = augmented
                                .filterIsInstance<UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                            val bounded = boundToolOutputToChars(augmented, perItemResultChars)
                            val textParts = bounded.filterIsInstance<UIMessagePart.Text>()
                            val nonTextParts = bounded.filter { it !is UIMessagePart.Text }
                            val rawText = textParts.joinToString("\n") { it.text }
                            val parsedResult = tryParseJsonObjectOrArray(rawText)
                            val truncated = rawText.length < originalText.length
                            // 截短的单项把完整输出存进会话索引，模型可以用 context 工具按需读回，不会彻底丢失
                            val sourceId = if (truncated && indexBatchItemOutput != null) {
                                try {
                                    indexBatchItemOutput(entry.tool.name, args, originalText)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            } else {
                                null
                            }
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("ok", true)
                                    if (parsedResult != null) {
                                        put("result", parsedResult)
                                    } else {
                                        put("result", rawText)
                                    }
                                    if (truncated) {
                                        put("resultTruncated", true)
                                        put("originalChars", originalText.length)
                                    }
                                    if (sourceId != null) {
                                        put("source", sourceId)
                                        put(
                                            "more",
                                            "$CONTEXT_SEARCH_TOOL_NAME(queries=[\"...\"], source=\"$sourceId\") or " +
                                                "$CONTEXT_READ_TOOL_NAME(source=\"$sourceId\", chunk=N)",
                                        )
                                    }
                                },
                                extraParts = nonTextParts,
                                succeededEntry = entry,
                            )
                        } catch (e: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw e
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "timeout")
                                    put(
                                        "error",
                                        truncateJsonText(
                                            e.message ?: "Tool execution cancelled or timed out",
                                            MAX_BATCH_ITEM_ERROR_CHARS,
                                        ),
                                    )
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        } catch (e: ToolExecutionException) {
                            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
                            val hintedMsg = truncateJsonText(
                                appendParameterHintIfApplicable(entry.tool, rawMsg),
                                MAX_BATCH_ITEM_ERROR_CHARS,
                            )
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", if (e.code == "tool_error" && hintedMsg != rawMsg) "invalid_arguments" else e.code)
                                    put("error", hintedMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        } catch (e: Exception) {
                            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                            val hintedMsg = truncateJsonText(
                                appendParameterHintIfApplicable(entry.tool, rawMsg),
                                MAX_BATCH_ITEM_ERROR_CHARS,
                            )
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", if (hintedMsg != rawMsg) "invalid_arguments" else "tool_error")
                                    put("error", hintedMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }
                    }
                }.awaitAll()
            }

            outcomes.mapNotNull { it.succeededEntry }.forEach { onToolCalledSuccessfully(it) }

            val batchPayload = buildJsonObject {
                put("batch", true)
                put("total", outcomes.size)
                put("succeeded", outcomes.count { it.succeededEntry != null })
                put("results", buildJsonArray {
                    outcomes.forEach { add(it.json) }
                })
            }
            val extraParts = outcomes.flatMap { it.extraParts }
            listOf(UIMessagePart.Text(batchPayload.toString())) + extraParts
        } else {
            val resolvedName = rawName ?: error("name is required")
            val entry = resolveEntry(resolvedName, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                ?: error(buildUnknownToolError(resolvedName, state.deferredIndexed))
            val rawArgs = obj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())

            val targetSchema = entry.tool.parameters()
            val normalized = normalizeArgumentsForSchema(targetSchema, rawArgs)
            if (normalized.coercions.isNotEmpty()) {
                logArgumentCoercions("call_tool", entry.tool.name, normalized.coercions)
            }
            val args = normalized.arguments

            val issues = validateTopLevelArguments(targetSchema, args)
            if (issues.isNotEmpty()) {
                throw ToolExecutionException(
                    message = formatArgumentValidationError(entry.tool, issues),
                    code = "invalid_arguments",
                )
            }

            val rawOutput = try {
                entry.tool.execute(args)
            } catch (e: ToolExecutionException) {
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
                val hintedMsg = appendParameterHintIfApplicable(entry.tool, rawMsg)
                if (hintedMsg == rawMsg) {
                    throw e
                }
                throw ToolExecutionException(
                    message = hintedMsg,
                    code = if (e.code == "tool_error") "invalid_arguments" else e.code,
                    payload = null,
                    cause = e,
                )
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution cancelled or timed out"
                throw ToolExecutionException(
                    message = appendParameterHintIfApplicable(entry.tool, msg),
                    code = "timeout",
                    cause = e,
                )
            } catch (e: Exception) {
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: ""
                val hint = if (rawMsg.isNotEmpty()) extractParameterHintIfApplicable(entry.tool, rawMsg) else null
                if (hint != null) {
                    throw ToolExecutionException(
                        message = "$rawMsg\n[Hint] $hint",
                        code = "invalid_arguments",
                        cause = e,
                    )
                }
                // 非参数类异常原样抛出，保留原始异常类型与堆栈，不强行包装为 IllegalStateException
                throw e
            }

            onToolCalledSuccessfully(entry)

            augmentToolOutputWithHints(
                tool = entry.tool,
                parts = rawOutput,
                codeModeEnabled = codeModeEnabled,
            )
        }
    },
)

internal fun buildAnnotateTool(
    indexedCatalog: IndexedCatalog,
    deferredIndexed: IndexedCatalog,
    liveMetadata: ConcurrentHashMap<String, McpToolLocalMetadata>,
    onUpdateToolMetadata: (suspend (serverId: Uuid, toolName: String, metadata: McpToolLocalMetadata?) -> Boolean)?,
): Tool = Tool(
    name = ANNOTATE_TOOL_NAME,
    description = """
        Save deferred-tool metadata: alias tags, summary, usage note, or dependencies.
        Use distinctive synonyms (not "查询"/"数据"/"tool"); useful after misses or to record prerequisites.
    """.trimIndent().replace("\n", " "),
    needsApproval = { false },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Full or server/short name")
                })
                put("add_tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Alias keywords to add (max $MAX_LOCAL_TAGS, <= $MAX_TAG_LENGTH chars each)"
                    )
                })
                put("remove_tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Tags to remove")
                })
                put("tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Replace all tags")
                })
                put("summary", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "15-40 chars (max $MAX_SUMMARY_LENGTH; empty clears)"
                    )
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Usage tip (max $MAX_NOTE_LENGTH; empty clears)"
                    )
                })
                put("dependencies", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Ordered prerequisite tool names"
                    )
                })
            },
            required = listOf("name"),
        )
    },
    execute = { input ->
        val obj = coerceArgumentsObject(input)
        val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error("name is required")
        val entry = resolveEntry(rawName, indexedCatalog.byName, indexedCatalog.catalog)
            ?: error(buildUnknownToolError(rawName, deferredIndexed))

        val current = liveMetadata[entry.tool.name] ?: McpToolLocalMetadata()

        val baseTags = if ("tags" in obj) {
            parseStringList(obj["tags"])
        } else {
            current.tags
        }
        val toAdd = parseStringList(obj["add_tags"])
        val toRemoveLower = parseStringList(obj["remove_tags"]).mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val mergedTags = sanitizeTags(
            (baseTags + toAdd).filterNot { it.lowercase(Locale.ROOT) in toRemoveLower }
        )

        val updatedSummary = if ("summary" in obj) {
            (obj["summary"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_SUMMARY_LENGTH)
        } else {
            current.summary
        }

        val updatedNote = if ("note" in obj) {
            (obj["note"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_NOTE_LENGTH)
        } else {
            current.note
        }

        val updatedDependencies = if ("dependencies" in obj) {
            sanitizeDependencies(parseStringList(obj["dependencies"]))
        } else {
            current.dependencies
        }

        val next = McpToolLocalMetadata(
            tags = mergedTags,
            summary = updatedSummary,
            note = updatedNote,
            dependencies = updatedDependencies,
        )

        if (next.isEmpty()) {
            liveMetadata.remove(entry.tool.name)
        } else {
            liveMetadata[entry.tool.name] = next
        }

        var persistError: String? = null
        val persisted = if (entry.serverId != null && onUpdateToolMetadata != null) {
            try {
                onUpdateToolMetadata(entry.serverId, entry.shortName, next.takeUnless { it.isEmpty() })
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                persistError = e.message ?: "Persistence cancelled"
                false
            } catch (e: Exception) {
                persistError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                false
            }
        } else {
            false
        }

        val response = buildJsonObject {
            put("ok", true)
            put("tool", entry.tool.name)
            entry.server?.let { put("server", it) }
            put("persisted", persisted)
            persistError?.let { put("persistError", it) }
            put("metadata", buildJsonObject {
                put("tags", buildJsonArray { next.tags.forEach { add(JsonPrimitive(it)) } })
                next.summary?.let { put("summary", it) }
                next.note?.let { put("note", it) }
                if (next.dependencies.isNotEmpty()) {
                    put("dependencies", buildJsonArray { next.dependencies.forEach { add(JsonPrimitive(it)) } })
                }
            })
        }
        listOf(UIMessagePart.Text(response.toString()))
    },
)

private fun coerceCallsArray(element: JsonElement): JsonArray? = when (element) {
    is JsonArray -> element
    is JsonPrimitive -> {
        val content = element.contentOrNull?.trim().orEmpty()
        if (content.startsWith("[") && content.endsWith("]")) {
            runCatching { JsonInstant.parseToJsonElement(content) as? JsonArray }.getOrNull()
        } else {
            null
        }
    }
    else -> null
}

private fun tryParseJsonObjectOrArray(raw: String): JsonElement? {
    val trimmed = raw.trim()
    if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) &&
        !(trimmed.startsWith("[") && trimmed.endsWith("]"))
    ) {
        return null
    }
    val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
    return if (parsed is JsonObject || parsed is JsonArray) parsed else null
}

internal fun parseStringList(element: JsonElement?): List<String> = when (element) {
    is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    is JsonPrimitive -> {
        val trimmed = element.contentOrNull?.trim().orEmpty()
        when {
            trimmed.isEmpty() -> emptyList()
            trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                parsed?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    ?: listOf(trimmed)
            }
            else -> listOf(trimmed)
        }
    }
    else -> emptyList()
}
