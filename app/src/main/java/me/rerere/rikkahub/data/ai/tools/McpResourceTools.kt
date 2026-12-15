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
            if (required) "MCP server that owns the resource." else "Only list this MCP server. Omit to list every server."
        )
    }

    return listOf(
        Tool(
            name = MCP_LIST_RESOURCES_TOOL_NAME,
            description = """
                List the resources (files, documents, records…) that connected MCP servers expose, with their URIs and
                URI templates. Pass `query` to keep only matching entries. Read one with $MCP_READ_RESOURCE_TOOL_NAME.
            """.trimIndent().replace("\n", " "),
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("server", serverProperty(required = false))
                        putJsonObject("query") {
                            put("type", "string")
                            put(
                                "description",
                                "Optional keywords; keeps resources whose URI, name, title or description contains any of them (case-insensitive)."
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
                // map 是内联的，挂起调用要放在它里面，joinToString 的 lambda 不行
                val text = targets.map { (name, id) ->
                    val listing = runCatching { listResources(id) }
                    listing.fold(
                        onSuccess = { formatResourceListing(name, filterResourceListing(it, query)) },
                        onFailure = { error ->
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            "Server \"$name\": failed to list resources: ${error.message}"
                        },
                    )
                }.joinToString("\n\n")
                listOf(UIMessagePart.Text(text))
            },
        ),
        Tool(
            name = MCP_READ_RESOURCE_TOOL_NAME,
            description = buildString {
                append("Read an MCP resource by URI. Text is returned as is, images as images.")
                if (saveTarget != null) {
                    append(
                        " Pass `save_to` to write the resource into the workspace instead of returning it, then " +
                            "process the file with shell tools (grep, jq…) without loading it into context."
                    )
                }
            },
            // 保存到工作区会写文件，不能和其他调用并发
            concurrencySafe = { input -> saveTarget == null || input.saveToPath() == null },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("server", serverProperty(required = true))
                        putJsonObject("uri") {
                            put("type", "string")
                            put(
                                "description",
                                "Resource URI from $MCP_LIST_RESOURCES_TOOL_NAME, or a URI template with its placeholders filled in."
                            )
                        }
                        if (saveTarget != null) {
                            putJsonObject("save_to") {
                                put("type", "string")
                                put(
                                    "description",
                                    "Optional absolute path inside Rootfs to save the resource to (overwrites). " +
                                        "Use the workspace directory shown in <workspace> for the workspace files area. Text only; " +
                                        "multi-part resources are saved as a JSON array."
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

/** 查询拆成关键词：按空白切开，去掉空串，小写 */
internal fun catalogQueryTerms(query: String): List<String> =
    query.lowercase(Locale.ROOT).split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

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
