package me.rerere.rikkahub.data.ai.tools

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
import kotlin.uuid.Uuid

const val MCP_LIST_RESOURCES_TOOL_NAME = "mcp_list_resources"
const val MCP_READ_RESOURCE_TOOL_NAME = "mcp_read_resource"

/**
 * MCP resources 的读取工具：服务器在连接时声明了 resources 能力才提供。
 * 只读、可并发；读出来的大内容和其他工具输出一样进上下文索引。
 *
 * 服务器按名字引用，同名的按出现顺序加数字后缀（和 MCP 工具名的处理一致）。
 */
internal fun createMcpResourceTools(
    servers: List<McpServerConfig>,
    listResources: suspend (serverId: Uuid) -> McpResourceListing,
    readResource: suspend (serverId: Uuid, uri: String) -> List<UIMessagePart>,
): List<Tool> {
    if (servers.isEmpty()) return emptyList()
    val serverIdsByName = uniqueServerNames(servers)
    val names = serverIdsByName.keys.toList()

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
                URI templates. Read one with $MCP_READ_RESOURCE_TOOL_NAME.
            """.trimIndent().replace("\n", " "),
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject { put("server", serverProperty(required = false)) },
                    required = null,
                )
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val requested = (params["server"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val targets = if (requested != null) listOf(resolveServer(requested)) else serverIdsByName.toList()
                // map 是内联的，挂起调用要放在它里面，joinToString 的 lambda 不行
                val text = targets.map { (name, id) ->
                    val listing = runCatching { listResources(id) }
                    listing.fold(
                        onSuccess = { formatResourceListing(name, it) },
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
            description = "Read an MCP resource by URI. Text is returned as is, images as images.",
            concurrencySafe = { true },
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
                    },
                    required = if (names.size == 1) listOf("uri") else listOf("server", "uri"),
                )
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val (_, id) = resolveServer((params["server"] as? JsonPrimitive)?.contentOrNull)
                val uri = (params["uri"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: error("uri is required")
                readResource(id, uri)
            },
        ),
    )
}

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
