package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.MODERN_PROTOCOL_VERSIONS
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Duration
import kotlin.uuid.Uuid

/**
 * SDK 的 Client 加上发送扩展方法（如 skills/list）的能力。
 *
 * SDK 只认识规范里定义的结果类型，扩展方法的响应在传输层就解析失败、被丢弃，
 * 所以扩展请求不走 SDK 的收发：在同一个 Streamable HTTP 端点上单独 POST 一次，
 * 带上和 SDK 一样的会话头、协议版本头和请求元数据（2026-07-28 的 `_meta`），自己解析响应。
 * SDK 支持 Skills 扩展后可以去掉这一层。
 */
internal class WorkMcpClient(
    clientInfo: Implementation,
    options: ClientOptions,
) : Client(clientInfo, options) {
    /** 和这个 Client 一起创建的传输；只有 Streamable HTTP 能单独发扩展请求 */
    @Volatile
    var httpTransport: StreamableHttpClientTransport? = null

    /** 按当前协商的协议补上请求元数据（新协议每个请求都要带 `_meta`） */
    fun withRequestMetadata(request: JSONRPCRequest): JSONRPCRequest = prepareOutgoingRequest(request)

    /** 服务器是否声明了某个扩展（2026-07-28 的 server/discover，或旧协议 initialize 的 capabilities） */
    fun supportsExtension(name: String): Boolean = serverCapabilities?.extensions?.containsKey(name) == true
}

private const val MCP_SESSION_ID_HEADER = "mcp-session-id"
private const val MCP_PROTOCOL_VERSION_HEADER = "mcp-protocol-version"
private const val MCP_METHOD_HEADER = "Mcp-Method"
private const val MCP_NAME_HEADER = "Mcp-Name"

internal class McpExtensionRequester(private val httpClient: HttpClient) {
    /**
     * 发送一个扩展请求，返回 result 对象。JSON-RPC 错误抛 [McpExtensionRequestException]，
     * HTTP 错误抛 [java.io.IOException]。
     */
    suspend fun request(
        client: WorkMcpClient,
        url: String,
        extraHeaders: List<Pair<String, String>>,
        method: String,
        params: JsonObject,
        timeout: Duration,
    ): JsonObject {
        val transport = client.httpTransport
            ?: throw UnsupportedOperationException("$method needs a Streamable HTTP connection")
        val id = "work-ext-${Uuid.random().toHexString()}"
        val prepared = client.withRequestMetadata(
            JSONRPCRequest(id = RequestId.StringId(id), method = method, params = params)
        )
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            prepared.params?.let { put("params", it) }
        }.toString()
        // 和 SDK 一样：Mcp-Method / Mcp-Name 只在 2026-07-28 起的协议里发，有的旧服务器会拒绝
        val requestScoped = transport.protocolVersion in MODERN_PROTOCOL_VERSIONS

        return withTimeout(timeout) {
            httpClient.preparePost(url) {
                headers {
                    extraHeaders.forEach { (name, value) -> append(name, value) }
                    transport.sessionId?.let { append(MCP_SESSION_ID_HEADER, it) }
                    transport.protocolVersion?.let { append(MCP_PROTOCOL_VERSION_HEADER, it) }
                    if (requestScoped) {
                        append(MCP_METHOD_HEADER, method)
                        (params["uri"] as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { value -> value.all { it.code in 0x20..0x7e } }
                            ?.let { append(MCP_NAME_HEADER, it) }
                    }
                    append("Accept", "application/json, text/event-stream")
                }
                contentType(ContentType.Application.Json)
                setBody(body)
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val text = runCatching { response.bodyAsText() }.getOrDefault("").take(500)
                    throw java.io.IOException("$method failed: HTTP ${response.status.value} $text".trim())
                }
                val contentType = response.headers["Content-Type"].orEmpty().lowercase()
                val stream = response.bodyAsChannel().toInputStream()
                runInterruptible(Dispatchers.IO) {
                    stream.bufferedReader().use { reader ->
                        val lines = reader.lineSequence()
                        val messages: Sequence<JsonElement> = if (contentType.startsWith("text/event-stream")) {
                            sseDataEvents(lines).mapNotNull { runCatching { JsonInstant.parseToJsonElement(it) }.getOrNull() }
                        } else {
                            sequenceOf(JsonInstant.parseToJsonElement(lines.joinToString("\n")))
                        }
                        findJsonRpcResult(messages, id)
                    }
                } ?: throw java.io.IOException("$method: the server closed the response without a result")
            }
        }
    }
}
