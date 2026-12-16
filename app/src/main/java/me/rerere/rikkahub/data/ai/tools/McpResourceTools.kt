package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.formatResourceListing
import me.rerere.rikkahub.data.ai.mcp.McpResourceListing
import me.rerere.rikkahub.data.ai.mcp.McpManager
import java.util.Locale
import kotlin.uuid.Uuid

const val MCP_LIST_RESOURCES_TOOL_NAME = "mcp_list_resources"
const val MCP_READ_RESOURCE_TOOL_NAME = "mcp_read_resource"

private const val MAX_LIST_RESOURCES_OUTPUT_CHARS = 16 * 1024
private const val MAX_RESOURCE_SERVER_ERROR_CHARS = 512

/**
 * MCP resources 的读取工具：服务器在连接时声明了 resources 能力才提供。
 * 只读、可并发；读出来的大内容和其他工具输出一样进上下文索引。
 *
 * 服务器按名字引用，同名的按出现顺序加数字后缀（和 MCP 工具名的处理一致）。
 */
/**
 * 把资源保存进工作区（`mcp_read_resource` 的 `save_to`）：参考 mcpfs 把资源当文件用，
 * 保存后可以用 shell 的 grep / jq 或 code_execute 处理，内容不进上下文。
 */
internal class McpResourceSaveTarget(
    /** 工作区文件目录，写在参数说明里 */
    val workspaceDir: String,
    /** 按工具参数判断写入是否要审批（沿用 workspace_write_file 的规则） */
    val needsApproval: (JsonElement) -> Boolean,
    /** 读取资源并写到工作区里的绝对路径，返回给模型的结果说明 */
    val save: suspend (serverId: Uuid, uri: String, path: String) -> String,
)

internal fun createMcpResourceTools(
    servers: List<McpServerConfig>,
    listResources: suspend (serverId: Uuid) -> McpResourceListing,
    readResource: suspend (serverId: Uuid, uri: String) -> List<UIMessagePart>,
    saveTarget: McpResourceSaveTarget? = null,
): List<Tool> {
    if (servers.isEmpty()) return emptyList()
    val serverIdsByName = uniqueServerNames(servers)
    // 按名称升序输出 enum，保证顶层 tools schema 字节级稳定
    val names = serverIdsByName.keys.sorted()

    fun resolveServer(raw: String?): Pair<String, Uuid> {
        val name = raw?.trim()?.takeIf { it.isNotEmpty() }
            ?: names.singleOrNull()
            ?: error("server is required, one of: ${names.joinToString()}")
        val id = serverIdsByName[name]
            ?: serverIdsByName.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            ?: error("Unknown server \"$name\", expected one of: ${names.joinToString()}")
        return name to id
    }

    fun serverProperty(required: Boolean) = buildJsonObject {
        put("type", "string")
        putJsonArray("enum") { names.forEach { add(it) } }
        put(
            "description",
            if (required) "MCP server" else "Limit to this server; omit for all."
        )
    }

    return listOf(
        Tool(
            name = MCP_LIST_RESOURCES_TOOL_NAME,
            description = """
                List MCP resources (files, docs, records…) with URIs/templates.
                `query` filters; read with $MCP_READ_RESOURCE_TOOL_NAME.
            """.trimIndent().replace("\n", " "),
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        if (names.size > 1) put("server", serverProperty(required = false))
                        putJsonObject("query") {
                            put("type", "string")
                            put(
                                "description",
                                "Match URI/name/title/description (any keyword)."
                            )
                        }
                    },
                    required = null,
                )
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val requested = (params["server"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val query = (params["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val targets = if (requested != null) listOf(resolveServer(requested)) else serverIdsByName.toList()
                val separators = ((targets.size - 1).coerceAtLeast(0)) * 2
                val perServerBudget = ((MAX_LIST_RESOURCES_OUTPUT_CHARS - separators) / targets.size)
                    .coerceAtLeast(1)
                // map 是内联的，挂起调用要放在它里面，joinToString 的 lambda 不行
                val text = targets.map { (name, id) ->
                    val listing = runCatching { listResources(id) }
                    listing.fold(
                        onSuccess = {
                            formatResourceListing(
                                serverName = name,
                                listing = filterResourceListing(it, query),
                                maxChars = perServerBudget,
                            )
                        },
                        onFailure = { error ->
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            val reason = error.message?.takeIf { it.isNotBlank() }
                                ?.take(MAX_RESOURCE_SERVER_ERROR_CHARS)
                                ?: error.javaClass.simpleName
                            "Server \"$name\": failed to list resources: $reason"
                        },
                    )
                }.joinToString("\n\n").take(MAX_LIST_RESOURCES_OUTPUT_CHARS)
                listOf(UIMessagePart.Text(text))
            },
        ),
        Tool(
            name = MCP_READ_RESOURCE_TOOL_NAME,
            description = buildString {
                append("Read MCP resource by URI; text/images preserved.")
                if (saveTarget != null) {
                    append(
                        " `save_to` writes to workspace instead (process with shell; saves context)."
                    )
                }
            },
            // 保存到工作区会写文件，不能和其他调用并发
            concurrencySafe = { input -> saveTarget == null || input.saveToPath() == null },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        if (names.size > 1) put("server", serverProperty(required = true))
                        putJsonObject("uri") {
                            put("type", "string")
                            put(
                                "description",
                                "URI from $MCP_LIST_RESOURCES_TOOL_NAME, or a filled URI template."
                            )
                        }
                        if (saveTarget != null) {
                            putJsonObject("save_to") {
                                put("type", "string")
                                put(
                                    "description",
                                    "Absolute path (overwrites), text only; use <workspace>. " +
                                        "Multi-part saves as JSON array."
                                )
                            }
                        }
                    },
                    required = if (names.size == 1) listOf("uri") else listOf("server", "uri"),
                )
            },
            needsApproval = { input ->
                saveTarget != null && input.saveToPath() != null && saveTarget.needsApproval(saveToArgs(input))
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val (_, id) = resolveServer((params["server"] as? JsonPrimitive)?.contentOrNull)
                val uri = (params["uri"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: error("uri is required")
                val saveTo = input.saveToPath()
                if (saveTarget != null && saveTo != null) {
                    listOf(UIMessagePart.Text(saveTarget.save(id, uri, saveTo)))
                } else {
                    readResource(id, uri)
                }
            },
        ),
    )
}

private fun JsonElement.saveToPath(): String? =
    runCatching { coerceArgumentsObject(this) }.getOrNull()
        ?.let { (it["save_to"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }

/** 把 save_to 换成 path，审批规则按 workspace_write_file 的 path 参数判断 */
private fun saveToArgs(input: JsonElement): JsonElement = buildJsonObject {
    input.saveToPath()?.let { put("path", it) }
}

/** 按关键词过滤资源列表：URI、名称、标题或描述包含任一关键词（不区分大小写）即保留 */
internal fun filterResourceListing(listing: McpResourceListing, query: String): McpResourceListing {
    val terms = catalogQueryTerms(query)
    if (terms.isEmpty()) return listing
    return McpResourceListing(
        resources = listing.resources.filter { resource ->
            matchesAnyTerm(terms, resource.uri, resource.name, resource.title, resource.description)
        },
        templates = listing.templates.filter { template ->
            matchesAnyTerm(terms, template.uriTemplate, template.name, template.title, template.description)
        },
    )
}

private const val MAX_CATALOG_QUERY_TERMS = 24

/**
 * 查询拆成关键词：既保留空白分隔的原词，也复用工具输出索引的中英文分词，
 * 让"请帮我找发票识别工具"这类没有空格的查询也能拆出可召回的中文二元词。
 */
internal fun catalogQueryTerms(query: String): List<String> {
    val explicit = query.lowercase(Locale.ROOT)
        .split(Regex("\\s+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    return (explicit + extractQueryTerms(query, keepSingleCjk = false, maxTerms = MAX_CATALOG_QUERY_TERMS))
        .distinct()
        .take(MAX_CATALOG_QUERY_TERMS)
}

/** 命中的关键词个数，0 表示不匹配 */
internal fun matchedTermCount(terms: List<String>, vararg fields: String?): Int {
    val haystack = fields.filterNotNull().joinToString("\n").lowercase(Locale.ROOT)
    return terms.count { it in haystack }
}

internal fun matchesAnyTerm(terms: List<String>, vararg fields: String?): Boolean =
    matchedTermCount(terms, *fields) > 0

/** 服务器显示名去重：同名的第二个起加数字后缀 */
internal fun uniqueServerNames(servers: List<McpServerConfig>): LinkedHashMap<String, Uuid> {
    val result = LinkedHashMap<String, Uuid>()
    servers.forEach { server ->
        val raw = server.commonOptions.name.trim().ifEmpty { "server" }
        var candidate = raw
        var suffix = 2
        while (candidate in result) {
            candidate = "$raw$suffix"
            suffix++
        }
        result[candidate] = server.id
    }
    return result
}
