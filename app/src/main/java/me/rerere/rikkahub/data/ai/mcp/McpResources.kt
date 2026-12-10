package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlin.uuid.Uuid

/** 一台服务器的资源列表（resources/list + resources/templates/list） */
data class McpResourceListing(
    val resources: List<McpResourceInfo>,
    val templates: List<McpResourceTemplateInfo>,
)

data class McpResourceInfo(
    val uri: String,
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val size: Long? = null,
)

data class McpResourceTemplateInfo(
    val uriTemplate: String,
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
)

/** 助手启用的服务器提供的提示词模板，按服务器顺序排列 */
fun availableMcpPrompts(
    servers: List<McpServerConfig>,
    enabledServerIds: Set<Uuid>,
): List<Pair<McpServerConfig, McpPrompt>> = servers
    .filter { it.commonOptions.enable && it.id in enabledServerIds }
    .flatMap { server -> server.commonOptions.prompts.map { server to it } }

internal fun String?.toPaginatedParams(): PaginatedRequestParams? = this?.let { PaginatedRequestParams(cursor = it) }

internal fun Resource.toMcpResourceInfo() = McpResourceInfo(
    uri = uri,
    name = name,
    title = title?.trim()?.takeIf { it.isNotEmpty() },
    description = description?.trim()?.takeIf { it.isNotEmpty() },
    mimeType = mimeType,
    size = size,
)

internal fun ResourceTemplate.toMcpResourceTemplateInfo() = McpResourceTemplateInfo(
    uriTemplate = uriTemplate,
    name = name,
    title = title?.trim()?.takeIf { it.isNotEmpty() },
    description = description?.trim()?.takeIf { it.isNotEmpty() },
    mimeType = mimeType,
)

/** 多段内容拼在一起时每段前面的标题行 */
internal fun resourceHeader(content: ResourceContents): String =
    "--- ${content.uri}${content.mimeType?.let { " ($it)" }.orEmpty()} ---"

/**
 * 把 prompts/get 的结果拼成放进输入框的文本：按顺序取每条消息里的文字
 * （文本、内嵌的文本资源、资源链接的地址），图片和音频这类放不进输入框的内容跳过。
 */
internal fun GetPromptResult.toInputText(): String = messages
    .mapNotNull { message ->
        when (val content = message.content) {
            is TextContent -> content.text
            is EmbeddedResource -> (content.resource as? TextResourceContents)?.text
            is ResourceLink -> content.uri
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
    }
    .joinToString("\n\n")

/** 给模型看的资源列表 */
internal fun formatResourceListing(serverName: String, listing: McpResourceListing): String = buildString {
    appendLine("Server \"$serverName\":")
    if (listing.resources.isEmpty() && listing.templates.isEmpty()) {
        appendLine("  (no resources)")
        return@buildString
    }
    listing.resources.forEach { resource ->
        append("- ").append(resource.uri)
        val label = resource.title ?: resource.name
        if (label != resource.uri) append("  ").append(label)
        val meta = listOfNotNull(resource.mimeType, resource.size?.let { "$it bytes" })
        if (meta.isNotEmpty()) append(" [").append(meta.joinToString(", ")).append("]")
        appendLine()
        resource.description?.let { appendLine("  ${it.take(RESOURCE_DESCRIPTION_MAX_CHARS)}") }
    }
    if (listing.templates.isNotEmpty()) {
        appendLine("URI templates (fill in the {placeholders}, then read):")
        listing.templates.forEach { template ->
            append("- ").append(template.uriTemplate).append("  ").append(template.title ?: template.name)
            template.mimeType?.let { append(" [").append(it).append("]") }
            appendLine()
            template.description?.let { appendLine("  ${it.take(RESOURCE_DESCRIPTION_MAX_CHARS)}") }
        }
    }
}.trimEnd()

private const val RESOURCE_DESCRIPTION_MAX_CHARS = 200
