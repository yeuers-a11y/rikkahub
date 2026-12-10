package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.uuid.Uuid

const val CONTEXT_INDEX_TOOL_NAME = "context_index"

/** 网页最多下载这么多字节，超出部分丢掉 */
private const val URL_MAX_BYTES = 8L * 1024 * 1024

/**
 * 主动把一个网页或工作区文件整份放进会话索引，只返回大纲和与 query 相关的几块：
 * 适合读长文档、大日志前先建索引，之后用 context_search / context_read 按需取。
 *
 * [readWorkspaceFile] 为 null 时（工作区未就绪）只能索引网页；[workspaceFileNeedsApproval] 沿用
 * workspace_read_file 的审批设置，不让这个工具绕过工作区读文件的审批。
 */
internal fun createContextIndexTool(
    store: ToolOutputStore,
    conversationId: Uuid,
    fetchUrl: suspend (url: String) -> String,
    readWorkspaceFile: (suspend (path: String) -> String)?,
    workspaceFileNeedsApproval: () -> Boolean,
    synonyms: Map<String, List<String>>,
): Tool = Tool(
    name = CONTEXT_INDEX_TOOL_NAME,
    // 定义不随工作区是否就绪变化，免得打断 Prompt Cache；工作区没就绪时读文件在执行时报错
    description = "Index a web page or a workspace file into this conversation's search index without loading it " +
        "into context. Returns its outline and the chunks matching `query`; use $CONTEXT_SEARCH_TOOL_NAME / " +
        "$CONTEXT_READ_TOOL_NAME for the rest. Use it for long documents, logs or data you only need parts of.",
    concurrencySafe = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("url") {
                    put("type", "string")
                    put("description", "http(s) URL to fetch and index.")
                }
                putJsonObject("path") {
                    put("type", "string")
                    put(
                        "description",
                        "Absolute path of a text file inside the workspace Rootfs. Give either url or path."
                    )
                }
                putJsonObject("query") {
                    put("type", "string")
                    put("description", "What you are looking for; the matching chunks are returned right away.")
                }
            },
            required = null,
        )
    },
    needsApproval = { input ->
        val path = runCatching { (coerceArgumentsObject(input)["path"] as? JsonPrimitive)?.contentOrNull }.getOrNull()
        !path.isNullOrBlank() && workspaceFileNeedsApproval()
    },
    execute = { input ->
        val params = coerceArgumentsObject(input)
        fun string(name: String) = (params[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val url = string("url")
        val path = string("path")
        val query = string("query").orEmpty()
        require((url == null) != (path == null)) { "Give exactly one of url or path" }

        val (label, text) = if (url != null) {
            require(url.startsWith("http://") || url.startsWith("https://")) { "url must start with http:// or https://" }
            "url $url" to fetchUrl(url)
        } else {
            val reader = readWorkspaceFile ?: error("The workspace is not ready, only url can be indexed")
            require(path!!.startsWith("/")) { "path must be an absolute path inside Rootfs" }
            "file $path" to reader(path)
        }
        require(text.isNotBlank()) { "Nothing to index: the ${if (url != null) "page" else "file"} has no text" }

        val indexedText = text.take(CONTEXT_INDEX_MAX_CHARS)
        val chunks = chunkToolOutput(indexedText)
        val sourceId = store.index(
            conversationId = conversationId.toString(),
            toolName = CONTEXT_INDEX_TOOL_NAME,
            label = label.take(160),
            totalChars = text.length,
            chunks = chunks,
        )
        val hint = buildHintTerms(query, null, synonyms)
        val (relevant, mode) = selectRelevantChunks(chunks, hint)
        val formatted = formatIndexedOutput(
            sourceId = sourceId,
            totalChars = text.length,
            indexedChars = indexedText.length,
            chunks = chunks,
            relevant = relevant,
            mode = mode,
            jsonShape = jsonShapeOf(indexedText),
            workspaceHint = emptyList(),
        )
        store.recordContextChars(sourceId, formatted.length)
        listOf(UIMessagePart.Text(formatted))
    },
)

/** 下载网页正文：HTML 转成保留标题层级的纯文本，其他文本类型原样返回 */
internal suspend fun fetchUrlText(client: OkHttpClient, url: String): String = withContext(Dispatchers.IO) {
    val request = Request.Builder().url(url).header("Accept", "text/html,text/plain,application/json;q=0.9,*/*;q=0.5").build()
    client.newCall(request).execute().use { response ->
        check(response.isSuccessful) { "HTTP ${response.code} from $url" }
        val body = response.body
        val contentType = body.contentType()
        val bytes = body.source().let { source ->
            source.request(URL_MAX_BYTES)
            val available = minOf(source.buffer.size, URL_MAX_BYTES)
            source.buffer.readByteArray(available)
        }
        val charset = contentType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val text = String(bytes, charset)
        val isHtml = contentType?.subtype?.contains("html", ignoreCase = true) == true ||
            (contentType == null && text.trimStart().startsWith("<"))
        if (isHtml) htmlToIndexableText(text) else text
    }
}

private val DROPPED_BLOCKS = Regex(
    "<(script|style|noscript|svg|template|head)\\b[^>]*>.*?</\\1\\s*>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val COMMENTS = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
private val HEADINGS = Regex("<h([1-6])\\b[^>]*>(.*?)</h\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val LIST_ITEMS = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
private val BLOCK_BREAKS = Regex(
    "</?(p|div|br|tr|table|section|article|header|footer|nav|ul|ol|pre|blockquote|hr|main|aside)\\b[^>]*>",
    RegexOption.IGNORE_CASE,
)
private val CELL_BREAKS = Regex("</t[dh]\\s*>", RegexOption.IGNORE_CASE)
private val TAGS = Regex("<[^>]+>")
private val NUMERIC_ENTITY = Regex("&#(x?)([0-9a-fA-F]+);")
private val SPACES = Regex("[ \\t\\u00A0]+")
private val BLANK_LINES = Regex("\\n\\s*\\n(\\s*\\n)+")

/**
 * 不引入 HTML 解析库的简易转换：去掉脚本样式，标题转成 Markdown 标题（切块按标题分节），
 * 块级元素换行，列表项加 "- "，其余标签去掉，解码常见实体。
 */
internal fun htmlToIndexableText(html: String): String {
    var text = COMMENTS.replace(html, "")
    text = DROPPED_BLOCKS.replace(text, "")
    text = HEADINGS.replace(text) { match ->
        val level = match.groupValues[1].toInt()
        val title = TAGS.replace(match.groupValues[2], "").replace(Regex("\\s+"), " ").trim()
        "\n\n" + "#".repeat(level) + " " + title + "\n\n"
    }
    text = LIST_ITEMS.replace(text, "\n- ")
    text = CELL_BREAKS.replace(text, " | ")
    text = BLOCK_BREAKS.replace(text, "\n")
    text = TAGS.replace(text, "")
    text = decodeEntities(text)
    text = text.lines().joinToString("\n") { SPACES.replace(it, " ").trim() }
    return BLANK_LINES.replace(text, "\n\n").trim()
}

private fun decodeEntities(text: String): String {
    val named = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
    val numeric = NUMERIC_ENTITY.replace(named) { match ->
        val radix = if (match.groupValues[1].isEmpty()) 10 else 16
        val code = match.groupValues[2].toIntOrNull(radix)
        if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else match.value
    }
    // &amp; 最后解码，避免 "&amp;lt;" 被解成 "<"
    return numeric.replace("&amp;", "&")
}
