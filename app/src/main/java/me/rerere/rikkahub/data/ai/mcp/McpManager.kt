package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ListResourceTemplatesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.detectStructuredToolError
import me.rerere.rikkahub.data.ai.tools.parseToolErrorFromText
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

private const val TAG = "McpManager"
private const val RESOURCE_LISTING_CACHE_MS = 60_000L
private const val RESOURCE_LISTING_FAILURE_BACKOFF_MS = 30_000L

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val statusStore = McpStatusStore()
    private val elicitationBroker = McpElicitationBroker()
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
        elicitationBroker = elicitationBroker,
    )

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect(sessionRegistry::reconcile)
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    /** 等待用户处理的 elicitation，按到达顺序排列。 */
    val pendingElicitations: StateFlow<List<McpElicitation>>
        get() = elicitationBroker.pending

    fun respondElicitation(id: Uuid, response: McpElicitationResponse) {
        elicitationBroker.respond(id, response)
    }

    fun getClient(config: McpServerConfig): Client? = sessionRegistry.getClient(config.id)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getAllAvailableTools(assistant: Assistant): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
            .flatMap { server ->
                val allowed = server.commonOptions.allowedTools
                server.commonOptions.tools
                    .filter { tool -> tool.enable && (allowed == null || tool.name in allowed) }
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
        val result = try {
            sessionRegistry.callTool(serverId, toolName, args)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw classifyMcpCallFailure(toolName, e)
        } catch (e: Exception) {
            throw classifyMcpCallFailure(toolName, e)
        }
        // 先判断 isError，避免错误响应里夹带的图片先落盘入库再被丢弃留下孤儿文件记录
        if (result.isError == true) {
            val rawErrorText = result.content.mapNotNull { content ->
                when (content) {
                    is TextContent -> content.text
                    is ImageContent -> null
                    else -> JsonInstant.encodeToString(content)
                }
            }.joinToString("\n")
            throw buildMcpToolErrorException(
                rawText = rawErrorText,
                structuredContent = result.structuredContent,
            )
        }
        val parts = result.content.map { content ->
            when (content) {
                is TextContent -> UIMessagePart.Text(content.text)
                is ImageContent -> saveImage(content.data, content.mimeType)
                else -> UIMessagePart.Text(JsonInstant.encodeToString(content))
            }
        }
        return if (parts.isEmpty() && result.structuredContent != null) {
            listOf(UIMessagePart.Text(result.structuredContent.toString()))
        } else {
            parts
        }
    }

    /** 助手启用的、连接时声明了 resources 能力的服务器 */
    fun getResourceServers(assistant: Assistant): List<McpServerConfig> =
        enabledServersOf(assistant).filter { it.commonOptions.supportsResources }

    private fun enabledServersOf(assistant: Assistant): List<McpServerConfig> =
        settingsStore.settingsFlow.value.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }

    /** 列出服务器的资源和资源模板（resources/list、resources/templates/list，取全所有分页） */
    suspend fun listResources(serverId: Uuid): McpResourceListing = runMcpRequest("resources/list") {
        sessionRegistry.withConnectedClient(serverId) { client, _ ->
            val options = RequestOptions(timeout = requestTimeout())
            val resources = collectAllPages { cursor ->
                val page = client.listResources(ListResourcesRequest(cursor.toPaginatedParams()), options)
                page.resources to page.nextCursor
            }
            // 模板是可选的，老服务器不支持这个方法时只列资源
            val templates = try {
                collectAllPages { cursor ->
                    val page = client.listResourceTemplates(
                        ListResourceTemplatesRequest(cursor.toPaginatedParams()),
                        options,
                    )
                    page.resourceTemplates to page.nextCursor
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "resources/templates/list failed on $serverId", e)
                emptyList()
            }
            McpResourceListing(
                resources = resources.map { it.toMcpResourceInfo() },
                templates = templates.map { it.toMcpResourceTemplateInfo() },
            )
        }
    }

    /** resources/read 的原始内容 */
    private suspend fun readResourceContents(serverId: Uuid, uri: String): List<ResourceContents> =
        sessionRegistry.withConnectedClient(serverId) { client, _ ->
            client.readResource(
                ReadResourceRequest(ReadResourceRequestParams(uri = uri)),
                RequestOptions(timeout = requestTimeout()),
            ).contents
        }

    /** 读取一个资源（resources/read）：文本原样返回，图片落盘成图片，其他二进制只给出类型和大小 */
    suspend fun readResource(serverId: Uuid, uri: String): List<UIMessagePart> = runMcpRequest("resources/read") {
        val contents = readResourceContents(serverId, uri)
        if (contents.isEmpty()) return@runMcpRequest listOf(UIMessagePart.Text("Resource $uri is empty."))
        val withHeaders = contents.size > 1
        contents.map { content ->
            when (content) {
                is TextResourceContents -> UIMessagePart.Text(
                    if (withHeaders) resourceHeader(content) + "\n" + content.text else content.text
                )

                is BlobResourceContents -> {
                    val mimeType = content.mimeType.orEmpty()
                    if (mimeType.startsWith("image/")) {
                        saveImage(content.blob, mimeType)
                    } else {
                        UIMessagePart.Text(
                            "${resourceHeader(
                                content
                            )}\n[binary content omitted, about ${content.blob.length * 3 / 4} bytes]"
                        )
                    }
                }

                else -> UIMessagePart.Text("${resourceHeader(content)}\n[unsupported resource content]")
            }
        }
    }

    /**
     * 读取资源并转成要写进工作区的文本：单段文本原样返回；二进制内容按字节解码，
     * 不是 UTF-8 文本时报错；多段内容拼成 JSON 数组，保留每一段的 URI 和类型。
     */
    suspend fun readResourceForSaving(serverId: Uuid, uri: String): String = runMcpRequest("resources/read") {
        val contents = readResourceContents(serverId, uri)
        resourceContentsToSavedText(uri, contents)
    }

    /** 助手启用的、提供了 Skills 扩展技能的服务器 */
    fun getSkillServers(assistant: Assistant): List<McpServerConfig> =
        enabledServersOf(assistant).filter { it.commonOptions.skills.isNotEmpty() }

    // 列表里没有、按 URI 直接加载的技能（skills/get 的结果），只放内存
    private val unlistedSkills = java.util.concurrent.ConcurrentHashMap<Pair<Uuid, String>, McpSkill>()

    private fun storedSkill(serverId: Uuid, uri: String): McpSkill? =
        settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId }
            ?.commonOptions?.skills?.firstOrNull { it.uri == uri }
            ?: unlistedSkills[serverId to uri]

    private suspend fun fetchSkillEntry(serverId: Uuid, uri: String): McpSkill {
        val result = sessionRegistry.sendExtensionRequest(
            serverId = serverId,
            method = MCP_SKILLS_GET_METHOD,
            params = buildJsonObject { put("uri", uri) },
            timeout = requestTimeout(),
        )
        val skill = parseSkillsGetResult(result)
        require(skill.uri == uri) { "skills/get returned ${skill.uri} for $uri" }
        // 列表里有这个技能就更新持久化的条目，否则只记在内存
        var stored = false
        settingsStore.update { settings ->
            settings.copy(
                mcpServers = settings.mcpServers.map { server ->
                    if (server.id != serverId || server.commonOptions.skills.none { it.uri == uri }) return@map server
                    stored = true
                    server.clone(
                        commonOptions = server.commonOptions.copy(
                            skills = server.commonOptions.skills.map { if (it.uri == uri) skill else it }
                        )
                    )
                }
            )
        }
        if (!stored) unlistedSkills[serverId to uri] = skill
        return skill
    }

    /**
     * 读取 MCP 技能里的一个文件并按清单校验（Skills 扩展的完整性要求）：
     * 字节数和 SHA-256 必须和清单一致，SKILL.md 的 frontmatter 必须和条目一致。
     * 校验失败时用 skills/get 刷新一次条目再读；仍然失败就拒绝使用。
     * [path] 为空时读 SKILL.md，返回去掉 frontmatter 的正文。
     */
    suspend fun readSkillFile(serverId: Uuid, skillUri: String, path: String?): McpSkillFileContent =
        runMcpRequest("resources/read") {
            var skill = storedSkill(serverId, skillUri) ?: fetchSkillEntry(serverId, skillUri)
            var lastFailure = ""
            repeat(2) { attempt ->
                if (attempt > 0) {
                    Log.w(TAG, "Skill file failed verification ($lastFailure), refreshing $skillUri")
                    skill = fetchSkillEntry(serverId, skillUri)
                }
                val fileUri = resolveSkillFileUri(skill, path).getOrElse { throw IllegalArgumentException(it.message) }
                val bytes = readResourceBytes(serverId, fileUri)
                val failure = verifySkillContent(skill, fileUri, bytes)
                    ?: return@runMcpRequest McpSkillFileContent(skill = skill, fileUri = fileUri, bytes = bytes)
                lastFailure = "$fileUri: $failure"
            }
            throw IllegalStateException("Skill file failed verification after refreshing the entry: $lastFailure")
        }

    private suspend fun readResourceBytes(serverId: Uuid, uri: String): ByteArray {
        val contents = readResourceContents(serverId, uri)
        val content = contents.firstOrNull { it.uri == uri } ?: contents.singleOrNull()
            ?: throw IllegalStateException("resources/read returned ${contents.size} parts for $uri")
        return when (content) {
            is TextResourceContents -> content.text.toByteArray(Charsets.UTF_8)
            is BlobResourceContents -> Base64.decode(content.blob)
            else -> throw IllegalStateException("Unsupported resource content for $uri")
        }
    }

    // 搜索用的资源列表缓存，避免每次 search_tools 都把所有服务器的资源列一遍
    private val resourceListingCache =
        java.util.concurrent.ConcurrentHashMap<Uuid, Pair<Long, McpResourceListing>>()

    private val resourceListingInFlight = java.util.concurrent.ConcurrentHashMap<Uuid, Deferred<McpResourceListing>>()
    private val resourceListingFailedAt = java.util.concurrent.ConcurrentHashMap<Uuid, Long>()

    /**
     * 带短时缓存的资源列表，供统一搜索使用；失败时抛异常，由调用方忽略。
     *
     * 请求在应用作用域里跑完，调用方超时只是不再等：慢服务器的结果下次搜索就能直接用，
     * 而不是每次都被取消、每次都重新请求一遍。并发的搜索共用同一个请求，失败后一段时间内不再重试。
     */
    suspend fun cachedResourceListing(serverId: Uuid): McpResourceListing {
        val now = System.currentTimeMillis()
        resourceListingCache[serverId]?.let { (at, listing) ->
            if (now - at < RESOURCE_LISTING_CACHE_MS) return listing
        }
        resourceListingFailedAt[serverId]?.let { at ->
            check(now - at >= RESOURCE_LISTING_FAILURE_BACKOFF_MS) { "resources/list failed recently on $serverId" }
        }
        val fetch = resourceListingInFlight.computeIfAbsent(serverId) {
            appScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    listResources(serverId).also {
                        resourceListingCache[serverId] = System.currentTimeMillis() to it
                        resourceListingFailedAt.remove(serverId)
                    }
                } catch (e: Throwable) {
                    if (e !is CancellationException) resourceListingFailedAt[serverId] = System.currentTimeMillis()
                    throw e
                } finally {
                    resourceListingInFlight.remove(serverId)
                }
            }
        }
        // LAZY 保证放进表之后才开始，结束时的 remove 不会早于放入
        fetch.start()
        return fetch.await()
    }

    /** 按参数展开提示词模板（prompts/get），返回放进输入框的文本 */
    suspend fun getPrompt(serverId: Uuid, name: String, arguments: Map<String, String>): String =
        runMcpRequest("prompts/get") {
            sessionRegistry.withConnectedClient(serverId) { client, _ ->
                client.getPrompt(
                    GetPromptRequest(
                        GetPromptRequestParams(name = name, arguments = arguments.takeIf { it.isNotEmpty() })
                    ),
                    RequestOptions(timeout = requestTimeout()),
                ).toInputText()
            }
        }

    private fun requestTimeout() = settingsStore.settingsFlow.value.toolHarnessConfig.let {
        McpToolTimeouts.of(it.mcpToolIdleTimeoutSeconds, it.mcpToolMaxTimeoutSeconds).idle
    }

    /** 和工具调用一样把失败统一成 ToolExecutionException，模型和界面看到的错误格式一致 */
    private suspend fun <T> runMcpRequest(method: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        throw classifyMcpCallFailure(method, e)
    } catch (e: Exception) {
        throw classifyMcpCallFailure(method, e)
    }

    suspend fun addClient(config: McpServerConfig) = sessionRegistry.addClient(config)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    /** 网络恢复、应用回到前台时把断开的服务器重新连一遍 */
    fun retryDisconnected(force: Boolean = false) = sessionRegistry.retryDisconnected(force)

    /** 默认网络换了：丢掉旧网络上的空闲连接，挂在旧网络上的 SSE 长连接重连 */
    fun onDefaultNetworkChanged() {
        runCatching { okHttpClient.connectionPool.evictAll() }
            .onFailure { Log.w(TAG, "Dropping idle MCP connections failed", it) }
        sessionRegistry.reconnectSseStreams()
    }

    /** 用户手动重连单个服务器 */
    fun reconnect(config: McpServerConfig) = sessionRegistry.reconnect(config.id)

    /**
     * 更新单个 MCP 工具的全局本地检索元数据（标签别名、短摘要、使用笔记与依赖链）。
     * 该改动仅更新 `tools` 列表中的 `localMetadata`，不会改变连接参数，也不会触发 MCP 重连。
     *
     * @return 当且仅当目标 server 与工具存在且写入成功时返回 `true`。
     */
    suspend fun updateToolMetadata(
        serverId: Uuid,
        toolName: String,
        metadata: McpToolLocalMetadata?,
    ): Boolean {
        var matched = false
        settingsStore.update { old ->
            val (updatedServers, found) = applyToolMetadataUpdate(
                servers = old.mcpServers,
                serverId = serverId,
                toolName = toolName,
                metadata = metadata,
            )
            matched = found
            if (found) old.copy(mcpServers = updatedServers) else old
        }
        return matched
    }

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun saveImage(base64Data: String, mimeType: String): UIMessagePart.Image {
        val bytes = Base64.decode(base64Data)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

internal fun applyToolMetadataUpdate(
    servers: List<McpServerConfig>,
    serverId: Uuid,
    toolName: String,
    metadata: McpToolLocalMetadata?,
): Pair<List<McpServerConfig>, Boolean> {
    val normalized = metadata?.takeUnless { it.isEmpty() }
    var matched = false
    val updatedServers = servers.map { server ->
        if (server.id != serverId) return@map server
        var toolMatched = false
        val updatedTools = server.commonOptions.tools.map { tool ->
            if (tool.name == toolName) {
                toolMatched = true
                tool.copy(localMetadata = normalized)
            } else {
                tool
            }
        }
        if (!toolMatched) return@map server
        matched = true
        server.clone(commonOptions = server.commonOptions.copy(tools = updatedTools))
    }
    return updatedServers to matched
}

internal fun buildMcpToolErrorException(
    rawText: String,
    structuredContent: JsonElement? = null,
): ToolExecutionException {
    val fromStructured = structuredContent?.let(::detectStructuredToolError)
    val parsed = fromStructured ?: parseToolErrorFromText(
        rawText.ifBlank { structuredContent?.toString().orEmpty() }
    )
    return ToolExecutionException(
        message = parsed.message,
        code = parsed.code,
        payload = parsed.data ?: structuredContent,
    )
}

internal fun classifyMcpCallFailure(toolName: String, error: Throwable): ToolExecutionException {
    if (error is ToolExecutionException) return error
    val code = when {
        error is McpClientUnavailableException -> "unavailable"
        isMcpTimeoutThrowable(error) -> "timeout"
        error is IOException -> "transport_error"
        else -> "mcp_error"
    }
    val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    return ToolExecutionException(
        message = "Failed to execute MCP tool '$toolName': $detail",
        code = code,
        cause = error,
    )
}

private fun isMcpTimeoutThrowable(error: Throwable): Boolean {
    var cursor: Throwable? = error
    var depth = 0
    while (cursor != null && depth < 8) {
        if (cursor is TimeoutCancellationException ||
            cursor is SocketTimeoutException ||
            cursor is HttpRequestTimeoutException
        ) {
            return true
        }
        val msg = cursor.message?.lowercase().orEmpty()
        if ("timed out" in msg || "timeout" in msg) {
            return true
        }
        cursor = cursor.cause
        depth++
    }
    return false
}
