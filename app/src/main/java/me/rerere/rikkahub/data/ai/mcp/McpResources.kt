package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.io.encoding.Base64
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

internal const val DEFAULT_RESOURCE_LISTING_MAX_CHARS = 12 * 1024

/** 给模型看的资源列表；超预算时依次省略描述、元数据，最后才省略尾部条目 */
internal fun formatResourceListing(
    serverName: String,
    listing: McpResourceListing,
    maxChars: Int = DEFAULT_RESOURCE_LISTING_MAX_CHARS,
): String {
    if (maxChars <= 0) return ""
    if (listing.resources.isEmpty() && listing.templates.isEmpty()) {
        return "MCP \"$serverName\":\n(no resources)".take(maxChars)
    }

    fun render(includeDescriptions: Boolean, includeMetadata: Boolean): String = buildString {
        appendLine("MCP \"$serverName\":")
        listing.resources.forEach { resource ->
            append("- ").append(resource.uri)
            val label = resource.title ?: resource.name
            if (label != resource.uri && !label.matchesUriTail(resource.uri)) append("  ").append(label)
            if (includeMetadata) {
                val meta = listOfNotNull(resource.mimeType, resource.size?.let { "${it}B" })
                if (meta.isNotEmpty()) append(" [").append(meta.joinToString(", ")).append("]")
            }
            if (includeDescriptions) {
                resource.description?.listingText()?.let { append(" - ").append(it) }
            }
            appendLine()
        }
        if (listing.templates.isNotEmpty()) {
            appendLine("Templates (fill {placeholders}, then read):")
            listing.templates.forEach { template ->
                append("- ").append(template.uriTemplate)
                val label = template.title ?: template.name
                if (label != template.uriTemplate && !label.matchesUriTail(template.uriTemplate)) {
                    append("  ").append(label)
                }
                if (includeMetadata) template.mimeType?.let { append(" [").append(it).append("]") }
                if (includeDescriptions) {
                    template.description?.listingText()?.let { append(" - ").append(it) }
                }
                appendLine()
            }
        }
    }.trimEnd()

    fun fit(rendered: String, note: String? = null): String? {
        val candidate = if (note.isNullOrEmpty()) rendered else "$rendered\n$note"
        return candidate.takeIf { it.length <= maxChars }
    }

    fit(render(includeDescriptions = true, includeMetadata = true))?.let { return it }
    fit(
        render(includeDescriptions = false, includeMetadata = true),
        note = "Descriptions omitted to fit context.",
    )?.let { return it }
    fit(
        render(includeDescriptions = false, includeMetadata = false),
        note = "Descriptions and metadata omitted to fit context.",
    )?.let { return it }

    val header = "MCP \"$serverName\":"
    val entries = buildList {
        listing.resources.forEach { add("- ${it.uri}") }
        listing.templates.forEach { add("- ${it.uriTemplate} (template)") }
    }
    val total = entries.size
    val footer = "\n… $total more; filter with `query`."
    val contentBudget = maxChars - footer.length
    if (contentBudget <= header.length) return (header + footer).take(maxChars)

    val lines = mutableListOf<String>()
    var used = header.length
    for (entry in entries) {
        if (used + 1 + entry.length > contentBudget) break
        lines += entry
        used += 1 + entry.length
    }
    if (lines.isEmpty()) return (header + footer).take(maxChars)
    val omitted = total - lines.size
    return buildString {
        append(header)
        lines.forEach {
            append('\n')
            append(it)
        }
        append("\n… $omitted more; filter with `query`.")
    }.take(maxChars)
}

internal fun String.matchesUriTail(uri: String): Boolean {
    if (isEmpty()) return false
    val tail = uri.substringBefore('#')
        .substringBefore('?')
        .trimEnd('/')
        .substringAfterLast('/')
    return this == tail
}

private const val RESOURCE_DESCRIPTION_MAX_CHARS = 160

private val RESOURCE_INLINE_WHITESPACE = Regex("\\s+")

private fun String.listingText(): String? {
    val text = RESOURCE_INLINE_WHITESPACE.replace(trim(), " ")
    if (text.isEmpty()) return null
    return if (text.length <= RESOURCE_DESCRIPTION_MAX_CHARS) {
        text
    } else {
        text.take(RESOURCE_DESCRIPTION_MAX_CHARS - 1).trimEnd() + "…"
    }
}

/**
 * 资源内容转成写进工作区的文本（参考 mcpfs 的做法）：单段文本原样；二进制按字节解码，
 * 必须是 UTF-8 文本；多段内容拼成 JSON 数组，每段保留 uri、mimeType 和内容。
 */
internal fun resourceContentsToSavedText(uri: String, contents: List<ResourceContents>): String {
    require(contents.isNotEmpty()) { "Resource $uri is empty." }
    fun ResourceContents.asText(): String = when (this) {
        is TextResourceContents -> text
        is BlobResourceContents -> decodeUtf8OrNull(Base64.decode(blob))
            ?: throw IllegalArgumentException(
                "Resource ${this.uri} is binary (${mimeType ?: "unknown type"}), only text can be saved to the workspace."
            )

        else -> throw IllegalArgumentException("Unsupported resource content for ${this.uri}")
    }
    contents.singleOrNull()?.let { return it.asText() }
    return buildJsonArray {
        contents.forEach { content ->
            add(buildJsonObject {
                put("uri", content.uri)
                content.mimeType?.let { put("mimeType", it) }
                put("text", content.asText())
            })
        }
    }.toString()
}

/** 严格按 UTF-8 解码，不是合法 UTF-8 时返回 null */
internal fun decodeUtf8OrNull(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (_: CharacterCodingException) {
    null
}
