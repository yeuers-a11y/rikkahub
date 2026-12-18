package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListPromptsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Prompt
import io.modelcontextprotocol.kotlin.sdk.types.PromptListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

// 重连间隔随机缩短的最大比例，网络恢复时多个服务器不会在同一时刻一起重连
private const val RECONNECT_JITTER = 0.25

// 网络恢复、回到前台这类时机可能接连触发，间隔太近的只处理一次
private const val RECOVERY_THROTTLE_MS = 10_000L
private val MCP_CONNECT_TIMEOUT = 45.seconds
private val MCP_TOKEN_REFRESH_TIMEOUT = 30.seconds
private val MCP_EXTENSION_REQUEST_TIMEOUT = 30.seconds

// skills/list 分页上限，防止服务器一直返回游标
private const val MAX_SKILL_LIST_PAGES = 50

// clientInfo 标识客户端应用本身；2026-07-28 起随每个请求的 _meta 发送
internal const val MCP_CLIENT_NAME = "Work"

// 合并短时间内连续到达的 tools/list_changed，避免重复拉取工具列表
private const val TOOL_RESYNC_DEBOUNCE_MS = 500L
private const val MAX_LISTEN_FAILURES = 5
private const val STABLE_LISTEN_DURATION_MS = 60_000L

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0

    /** 接收 tools/list_changed 的订阅（新协议为 subscriptions/listen）；在 [lifecycleMutex] 内读写。 */
    var listenJob: Job? = null

    /** 收到工具列表变更后待执行的重新同步；通知回调不持锁，因此用原子引用。 */
    val toolResyncJob = AtomicReference<Job?>(null)
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]，该 Session 的连接、同步、关闭和重连通过同一把 Mutex 串行执行。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val httpClient: HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val elicitationBroker: McpElicitationBroker,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()
    private val lastRecoveryAt = AtomicLong(0L)
    private val extensionRequester = McpExtensionRequester(httpClient)

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            oauthCoordinator.forget(configId)
            elicitationBroker.cancelAll(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    appScope.launch { addClient(newConfig) }
                }
                return@forEach
            }

            val mustReconnect = !hasSameConnectionParameters(existing.config, newConfig)
            existing.config = newConfig
            if (mustReconnect) {
                appScope.launch { addClient(newConfig) }
            }
        }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult =
        withConnectedClient(serverId) { sdkClient, config ->
            Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
            val harness = settingsStore.settingsFlow.value.toolHarnessConfig
            val timeouts = McpToolTimeouts.of(harness.mcpToolIdleTimeoutSeconds, harness.mcpToolMaxTimeoutSeconds)
            try {
                // 长任务靠 notifications/progress 续命：带上 progressToken，每收到一次进度就重新计空闲时间；
                // 等用户填写 elicitation 时暂停计时。SDK 自身的超时只作为总上限
                withIdleTimeout(
                    idleTimeout = timeouts.idle,
                    isPaused = { elicitationBroker.pending.value.any { it.serverId == serverId } },
                ) { touch ->
                    sdkClient.callTool(
                        request = CallToolRequest(
                            params = CallToolRequestParams(name = toolName, arguments = args),
                        ),
                        options = RequestOptions(
                            onProgress = { progress ->
                                touch()
                                Log.d(TAG, "Progress from $toolName: ${progress.progress}/${progress.total ?: "?"}")
                            },
                            timeout = timeouts.max,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                throw IOException("MCP tool '$toolName' timed out or was cancelled: ${e.message ?: "timeout"}", e)
            }
        }

    /**
     * 拿到已连接的 SDK Client 执行一次请求：先确保 OAuth 令牌新鲜（令牌变了就重连），
     * 失败时若是授权失效，把状态标成需要授权。工具调用、读资源、取提示词都走这里。
     */
    suspend fun <T> withConnectedClient(
        serverId: Uuid,
        block: suspend (client: Client, config: McpServerConfig) -> T,
    ): T {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        val freshConfig = withTimeout(MCP_TOKEN_REFRESH_TIMEOUT) {
            oauthCoordinator.ensureFreshToken(session.config)
        }
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            session.config = freshConfig
            addClient(freshConfig)
        }

        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        val config = session.connectedConfig ?: session.config
        return try {
            block(sdkClient, config)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (oauthCoordinator.needsAuthorization(config, e)) {
                statusStore.update(config.id, McpStatus.NeedsAuthorization)
            }
            throw e
        }
    }

    suspend fun addClient(configInput: McpServerConfig) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        session.config = desiredConfig
        val result = connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
        )
        // 首次连接（或按需重连）失败也按退避重试几次：离线启动、服务器临时不可用时不至于一直停在错误状态
        if (result == ConnectResult.Failed) {
            requestReconnect(desiredConfig.id, sourceClient = null, retryAfterFailure = true)
        }
    }

    /**
     * 把没连上的服务器重新连一遍，重连次数从头算。网络恢复或切换、应用回到前台、用户手动点重连时调用。
     * 已连接、正在连接、等待授权的服务器不受影响。
     *
     * @param force 用户手动触发时为 true，不受节流限制
     */
    fun retryDisconnected(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force) {
            lastRecoveryAt.set(now)
        } else {
            val last = lastRecoveryAt.get()
            if (now - last < RECOVERY_THROTTLE_MS || !lastRecoveryAt.compareAndSet(last, now)) return
        }
        sessions.values.forEach { session ->
            val status = statusStore.status.value[session.config.id] ?: McpStatus.Idle
            if (status.needsRecovery()) {
                Log.i(TAG, "Recovering MCP server ${session.config.id} (was $status)")
                appScope.launch { addClient(session.config) }
            }
        }
    }

    /**
     * 默认网络换了之后调用。SSE 传输的结果走一条 HTTP/1.1 的 GET 长连接回来，没有 ping，
     * 连接还挂在旧网络上时状态仍是已连接，调用发出去以后结果永远回不来，要等读超时才失败；
     * 这类已连接的会话直接重连。Streamable HTTP 的结果跟着各自的请求回来，不受影响。
     */
    fun reconnectSseStreams() {
        sessions.values.forEach { session ->
            if (session.config !is McpServerConfig.SseTransportServer) return@forEach
            if (statusStore.status.value[session.config.id] != McpStatus.Connected) return@forEach
            val client = session.client ?: return@forEach
            Log.i(TAG, "Network changed, reconnecting SSE server ${session.config.id}")
            requestReconnect(session.config.id, client)
        }
    }

    /** 用户手动重连单个服务器 */
    fun reconnect(configId: Uuid) {
        val session = sessions[configId] ?: return
        appScope.launch { addClient(session.config) }
    }

    private fun McpStatus.needsRecovery(): Boolean = when (this) {
        is McpStatus.Error, is McpStatus.Reconnecting -> true
        // Idle 是会话刚建好、首次连接还没开始，交给那次连接
        McpStatus.Idle, McpStatus.Connected, McpStatus.Connecting,
        McpStatus.Authorizing, McpStatus.NeedsAuthorization,
        -> false
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = sessions.remove(config.id)
        oauthCoordinator.forget(config.id)
        elicitationBroker.cancelAll(config.id)
        if (session != null) closeSession(session)
        statusStore.remove(config.id)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
    ): ConnectResult = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (sessions[requestedConfig.id] !== session) return@withLock ConnectResult.Stale
            if (!hasSameConnectionParameters(session.config, requestedConfig)) {
                return@withLock ConnectResult.Stale
            }

            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            session.config = config
            if (!forceReconnect &&
                session.client != null &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                return@withLock ConnectResult.Success
            }

            statusStore.update(config.id, McpStatus.Connecting)
            val oldClient = session.client
            session.client = null
            session.connectedConfig = null
            stopToolListSubscription(session)
            oldClient?.let { closeClient(it, config.commonOptions.name) }

            val sdkClient = createSdkClient(session)
            val transport = createTransport(config)
            sdkClient.httpTransport = transport as? StreamableHttpClientTransport
            installTransportCallbacks(config, sdkClient, transport)
            installToolListChangedHandler(session, sdkClient)

            try {
                val syncedConfig = withTimeout(MCP_CONNECT_TIMEOUT) {
                    sdkClient.connect(transport)
                    syncTools(session, sdkClient, config)
                }
                if (sessions[config.id] !== session ||
                    !hasSameConnectionParameters(config, syncedConfig)
                ) {
                    closeClient(sdkClient, config.commonOptions.name)
                    return@withLock ConnectResult.Stale
                }

                session.config = syncedConfig
                session.connectedConfig = syncedConfig
                session.client = sdkClient
                session.reconnectAttempt = 0
                startToolListSubscription(session, sdkClient)
                statusStore.update(config.id, McpStatus.Connected)
                Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
                ConnectResult.Success
            } catch (e: CancellationException) {
                closeClient(sdkClient, config.commonOptions.name)
                if (!currentCoroutineContext().isActive) throw e
                Log.e(TAG, "Timed out connecting MCP server ${config.id}", e)
                statusStore.update(config.id, McpStatus.Error.from(IOException("MCP connection timed out", e)))
                ConnectResult.Failed
            } catch (e: Exception) {
                closeClient(sdkClient, config.commonOptions.name)
                Log.e(TAG, "Failed to connect MCP server ${config.id}", e)
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    statusStore.update(config.id, McpStatus.Error.from(e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession) {
        val config = session.config
        if (session.client == null) {
            addClient(config)
            return
        }

        var reconnectConfig: McpServerConfig? = null
        withContext(Dispatchers.IO) {
            session.lifecycleMutex.withLock {
                val sdkClient = session.client ?: return@withLock
                val connectedConfig = session.connectedConfig ?: return@withLock
                statusStore.update(config.id, McpStatus.Connecting)
                try {
                    val syncedConfig = syncTools(session, sdkClient, session.config)
                    session.config = syncedConfig
                    if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                        session.connectedConfig = syncedConfig
                        statusStore.update(config.id, McpStatus.Connected)
                    } else {
                        reconnectConfig = syncedConfig
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (oauthCoordinator.needsAuthorization(config, e)) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    } else {
                        statusStore.update(config.id, McpStatus.Error.from(e))
                    }
                }
            }
        }
        reconnectConfig?.let { addClient(it) }
    }

    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): McpServerConfig {
        val serverTools = collectAllPages { cursor ->
            val page = sdkClient.listTools(ListToolsRequest(cursor?.let { PaginatedRequestParams(cursor = it) }))
            page.tools to page.nextCursor
        }
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        val capabilities = sdkClient.serverCapabilities
        val supportsResources = capabilities?.resources != null
        // 提示词只是输入栏里的快捷项，拉取失败不影响连接，沿用上次同步的结果
        val serverPrompts = if (capabilities?.prompts != null) {
            try {
                collectAllPages { cursor ->
                    val page = sdkClient.listPrompts(
                        ListPromptsRequest(cursor?.let { PaginatedRequestParams(cursor = it) })
                    )
                    page.prompts to page.nextCursor
                }.map { it.toMcpPrompt() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to list prompts from ${connectionConfig.id}", e)
                null
            }
        } else {
            emptyList()
        }
        // 技能清单拉取失败同样不影响连接，沿用上次的结果
        val serverSkills = fetchSkills(sdkClient, connectionConfig)
        var updatedConfig = connectionConfig
        settingsStore.update { old ->
            var changed = false
            val nextServers = old.mcpServers.map { storedConfig ->
                if (storedConfig.id != connectionConfig.id) return@map storedConfig
                val tools = mergeTools(
                    storedTools = storedConfig.commonOptions.tools,
                    serverTools = serverTools,
                    allowedTools = storedConfig.commonOptions.allowedTools,
                )
                val nextOptions = storedConfig.commonOptions.copy(
                    tools = tools,
                    supportsResources = supportsResources,
                    prompts = serverPrompts ?: storedConfig.commonOptions.prompts,
                    skills = serverSkills ?: storedConfig.commonOptions.skills,
                )
                if (nextOptions == storedConfig.commonOptions) {
                    updatedConfig = storedConfig
                    return@map storedConfig
                }
                changed = true
                storedConfig.clone(commonOptions = nextOptions).also { updatedConfig = it }
            }
            if (changed) old.copy(mcpServers = nextServers) else old
        }
        session.config = updatedConfig
        return updatedConfig
    }

    /**
     * 拉取 Skills 扩展的技能清单（skills/list，取全所有分页）。
     * 服务器没声明扩展时返回空列表；拉取失败返回 null，由调用方沿用旧结果。
     */
    private suspend fun fetchSkills(sdkClient: Client, config: McpServerConfig): List<McpSkill>? {
        val client = sdkClient as? WorkMcpClient ?: return emptyList()
        if (!client.supportsExtension(MCP_SKILLS_EXTENSION) || client.httpTransport == null) return emptyList()
        return try {
            val skills = mutableListOf<McpSkill>()
            var cursor: String? = null
            var pages = 0
            do {
                val params = buildJsonObject { cursor?.let { put("cursor", it) } }
                val result = extensionRequester.request(
                    client = client,
                    url = config.serverUrl,
                    extraHeaders = config.resolvedHeaders(),
                    method = MCP_SKILLS_LIST_METHOD,
                    params = params,
                    timeout = MCP_EXTENSION_REQUEST_TIMEOUT,
                )
                val page = parseSkillsListResult(result)
                if (page.skipped.isNotEmpty()) {
                    Log.w(TAG, "Skipped invalid skills from ${config.id}: ${page.skipped.joinToString("; ")}")
                }
                skills += page.skills
                cursor = page.nextCursor
                pages++
            } while (cursor != null && pages < MAX_SKILL_LIST_PAGES)
            // 同一个 URI 只保留第一条
            skills.distinctBy { it.uri }.also {
                Log.i(TAG, "Synced ${it.size} skills from ${config.id}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list skills from ${config.id}", e)
            null
        }
    }

    /**
     * 向服务器发一个扩展方法（如 skills/get）。只支持 Streamable HTTP 连接。
     */
    suspend fun sendExtensionRequest(
        serverId: Uuid,
        method: String,
        params: JsonObject,
        timeout: kotlin.time.Duration,
    ): JsonObject = withConnectedClient(serverId) { client, config ->
        val workClient = client as? WorkMcpClient
            ?: throw McpClientUnavailableException("MCP client $serverId does not support extension requests")
        extensionRequester.request(
            client = workClient,
            url = config.serverUrl,
            extraHeaders = config.resolvedHeaders(),
            method = method,
            params = params,
            timeout = timeout,
        )
    }

    /**
     * 服务器工具列表变化时自动重新同步。
     *
     * 旧协议下通知随 GET 流推送；2026-07-28 起需通过 `subscriptions/listen` 主动订阅，
     * 两者都由 [startToolListSubscription] 里的 [Client.listen] 处理。
     */
    private fun installToolListChangedHandler(session: McpSession, sdkClient: Client) {
        sdkClient.setNotificationHandler<ToolListChangedNotification>(
            Method.Defined.NotificationsToolsListChanged,
        ) {
            scheduleToolResync(session, sdkClient)
            CompletableDeferred(Unit)
        }
        // 提示词列表和工具列表一起重新同步
        sdkClient.setNotificationHandler<PromptListChangedNotification>(
            Method.Defined.NotificationsPromptsListChanged,
        ) {
            scheduleToolResync(session, sdkClient)
            CompletableDeferred(Unit)
        }
    }

    @OptIn(ExperimentalMcpApi::class)
    private fun startToolListSubscription(session: McpSession, sdkClient: Client) {
        session.listenJob?.cancel()
        session.listenJob = null
        val capabilities = sdkClient.serverCapabilities
        val toolsListChanged = capabilities?.tools?.listChanged == true
        val promptsListChanged = capabilities?.prompts?.listChanged == true
        if (!toolsListChanged && !promptsListChanged) return
        val filter = SubscriptionFilter(
            toolsListChanged = true.takeIf { toolsListChanged },
            promptsListChanged = true.takeIf { promptsListChanged },
        )

        val serverName = session.config.commonOptions.name
        session.listenJob = appScope.launch {
            var failures = 0
            while (isActive && session.client === sdkClient) {
                val startedAt = System.currentTimeMillis()
                var honored = true
                try {
                    sdkClient.listen(filter) { acknowledged ->
                        honored = acknowledged.toolsListChanged == true || acknowledged.promptsListChanged == true
                    }
                    if (!honored) {
                        Log.i(TAG, "Server $serverName declined list_changed subscription")
                        return@launch
                    }
                    // 服务器主动结束订阅：短时间内反复结束视为异常，避免无限重连
                    val stable = System.currentTimeMillis() - startedAt >= STABLE_LISTEN_DURATION_MS
                    failures = if (stable) 1 else failures + 1
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    Log.w(TAG, "tools/list_changed subscription for $serverName failed ($failures)", e)
                }
                if (failures > MAX_LISTEN_FAILURES) {
                    Log.w(TAG, "Giving up tools/list_changed subscription for $serverName")
                    return@launch
                }
                delay(calculateBackoffDelay(failures.coerceAtLeast(1)))
                // 订阅中断期间可能错过变更，重新订阅前补一次同步
                if (session.client === sdkClient) scheduleToolResync(session, sdkClient)
            }
        }
    }

    private fun stopToolListSubscription(session: McpSession) {
        session.listenJob?.cancel()
        session.listenJob = null
        session.toolResyncJob.getAndSet(null)?.cancel()
    }

    private fun scheduleToolResync(session: McpSession, sourceClient: Client) {
        val job = appScope.launch(start = CoroutineStart.LAZY) {
            delay(TOOL_RESYNC_DEBOUNCE_MS)
            resyncTools(session, sourceClient)
        }
        session.toolResyncJob.getAndSet(job)?.cancel()
        job.start()
    }

    /** 只重新拉取工具列表，不改变连接状态；连接参数若随之变化，由配置流触发重连。 */
    private suspend fun resyncTools(session: McpSession, sourceClient: Client) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (sessions[session.config.id] !== session || session.client !== sourceClient) return@withLock
            val connectedConfig = session.connectedConfig ?: return@withLock
            try {
                Log.i(TAG, "Tool list changed on ${session.config.id}, resyncing")
                val syncedConfig = syncTools(session, sourceClient, session.config)
                if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                    session.connectedConfig = syncedConfig
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to resync tools for ${session.config.id}", e)
            }
        }
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
    ) {
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient)
        }
        transport.onError { error ->
            Log.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (!isSseStreamGiveUpError(error) && !isTransientHttpError(error)) {
                requestReconnect(config.id, sdkClient)
            }
        }
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceClient: Client?,
        retryAfterFailure: Boolean = false,
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (sourceClient != null && session.client !== sourceClient) return@withLock
                if (!retryAfterFailure && statusStore.status.value[configId] != McpStatus.Connected) {
                    return@withLock
                }
                if (session.reconnectJob?.isActive == true) return@withLock

                // 等待授权时重连没有意义，要等用户完成授权
                if (statusStore.status.value[configId] == McpStatus.NeedsAuthorization) return@withLock

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectedConfig = null
                    stopToolListSubscription(session)
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    // 最后一次连接失败的具体原因比「次数用完」更有用，有就保留；
                    // 之后网络恢复、回到前台、手动重连或下一次调用工具时还会再试
                    val current = statusStore.status.value[configId]
                    if (current !is McpStatus.Error) {
                        statusStore.update(configId, McpStatus.Error("连接断开，已达最大重连次数"))
                    }
                    return@withLock
                }

                session.reconnectAttempt = attempt
                statusStore.update(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, calculateBackoffDelay(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank()
            } ?: return
            session.config = latestConfig
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceClient = null, retryAfterFailure = true)
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectedConfig = null
            stopToolListSubscription(session)
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        runCatching { client.close() }
            .onFailure { Log.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private fun createSdkClient(session: McpSession): WorkMcpClient {
        val client = WorkMcpClient(
            clientInfo = Implementation(name = MCP_CLIENT_NAME, version = BuildConfig.VERSION_NAME),
            options = ClientOptions(capabilities = CLIENT_CAPABILITIES),
        )
        // 2026-07-28 下 elicitation 由 MRTR 的 input_required 结果携带，SDK 填好回应后自动重试原请求；
        // 旧协议则是服务器主动发来的 elicitation/create。两种情况都走这个处理器，等待用户在界面上作答。
        client.setRequestHandler<ElicitRequest>(Method.Defined.ElicitationCreate) { request, _ ->
            val config = session.config
            Log.i(TAG, "Elicitation requested by ${config.id} (${config.commonOptions.name})")
            elicitationBroker
                .request(request.toMcpElicitation(config.id, config.commonOptions.name))
                .toElicitResult()
        }
        return client
    }

    private fun createTransport(config: McpServerConfig): AbstractTransport = when (config) {
        is McpServerConfig.SseTransportServer -> SseClientTransport(
            urlString = config.url.sanitizeMcpUrl(),
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )

        is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
            url = config.url.sanitizeMcpUrl(),
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )
    }

    private fun HttpRequestBuilder.appendResolvedHeaders(config: McpServerConfig) {
        headers.appendAll(StringValues.build {
            config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
        })
    }

    private fun calculateBackoffDelay(attempt: Int): Long = mcpReconnectDelayMs(attempt, Random.nextDouble())

    /**
     * 服务端对某次请求回了 429、5xx 这类状态码：只是这次调用失败，连接和会话都还有效。
     * SDK 遇到任何非 2xx 都会先回调 onError，如果这时重连，会关掉旧连接，同一服务器上
     * 正在进行的其他调用都会以 Connection closed 失败。会话失效（404）和鉴权问题（401/403）仍然要重连。
     */
    private fun isTransientHttpError(error: Throwable): Boolean {
        val code = generateSequence(error) { it.cause }
            .filterIsInstance<StreamableHttpError>()
            .firstNotNullOfOrNull { it.code }
            ?: return false
        return code !in RECONNECT_HTTP_STATUS_CODES
    }

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

private val RECONNECT_HTTP_STATUS_CODES = setOf(401, 403, 404)

// 支持表单与链接两种 elicitation；Roots / Sampling 已在 2026-07-28 弃用，不声明
// Skills 扩展（SEP-2640）：服务器声明后用 skills/list 拉取技能清单
private val CLIENT_CAPABILITIES = ClientCapabilities(
    elicitation = ClientCapabilities.Elicitation(
        form = JsonObject(emptyMap()),
        url = JsonObject(emptyMap()),
    ),
    extensions = mapOf(MCP_SKILLS_EXTENSION to JsonObject(emptyMap())),
)

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val headers: List<Pair<String, String>>,
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    },
    serverUrl = serverUrl,
    headers = resolvedHeaders(),
)

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

private fun McpServerConfig.resolvedHeaders(): List<Pair<String, String>> {
    // 设置页“添加请求头”后未填写会留下空名称，OkHttp 会直接抛出 "name is empty"
    val base = commonOptions.headers.filter { it.first.isNotBlank() }
    val token = commonOptions.oauth?.takeIf { it.enabled }?.accessToken
    val hasAuthorization = base.any { it.first.equals("Authorization", ignoreCase = true) }
    return if (!token.isNullOrBlank() && !hasAuthorization) {
        base + ("Authorization" to "Bearer $token")
    } else {
        base
    }
}

internal fun mergeTools(
    storedTools: List<McpTool>,
    serverTools: List<Tool>,
    allowedTools: Set<String>? = null,
): List<McpTool> {
    val toolsByName = storedTools.associateBy { it.name }
    return serverTools.map { serverTool ->
        val existing = toolsByName[serverTool.name]
        val enabled = if (allowedTools != null) {
            serverTool.name in allowedTools
        } else {
            existing?.enable ?: true
        }
        val annotations = extractMcpToolAnnotations(serverTool)
        existing?.copy(
            enable = enabled,
            description = serverTool.description,
            inputSchema = serverTool.inputSchema.toSchema(),
            annotations = annotations,
        ) ?: McpTool(
            name = serverTool.name,
            description = serverTool.description,
            enable = enabled,
            inputSchema = serverTool.inputSchema.toSchema(),
            annotations = annotations,
        )
    }
}

internal fun extractMcpToolAnnotations(serverTool: Tool): McpToolAnnotations? {
    val ann = serverTool.annotations
    val meta = serverTool.meta
    val title = ann?.title?.trim()?.takeIf { it.isNotEmpty() }
        ?: serverTool.title?.trim()?.takeIf { it.isNotEmpty() }
    val metaMutating = (meta?.get("mutating") as? JsonPrimitive)?.booleanOrNull
    val readOnlyHint = ann?.readOnlyHint ?: metaMutating?.let { !it }
    val destructiveHint = ann?.destructiveHint
    val idempotentHint = ann?.idempotentHint
    val openWorldHint = ann?.openWorldHint
    val retrievalSummary = (
        (meta?.get("retrieval_summary") as? JsonPrimitive)?.contentOrNull
            ?: (meta?.get("retrievalSummary") as? JsonPrimitive)?.contentOrNull
            ?: (meta?.get("summary") as? JsonPrimitive)?.contentOrNull
        )?.trim()?.takeIf { it.isNotEmpty() }
    val tags = extractMetaStringList(meta, "tags")
    val dependencies = extractMetaStringList(meta, "dependencies")

    if (
        title == null &&
        readOnlyHint == null &&
        destructiveHint == null &&
        idempotentHint == null &&
        openWorldHint == null &&
        retrievalSummary == null &&
        tags.isEmpty() &&
        dependencies.isEmpty()
    ) {
        return null
    }
    return McpToolAnnotations(
        title = title,
        readOnlyHint = readOnlyHint,
        destructiveHint = destructiveHint,
        idempotentHint = idempotentHint,
        openWorldHint = openWorldHint,
        retrievalSummary = retrievalSummary,
        tags = tags,
        dependencies = dependencies,
    )
}

private fun extractMetaStringList(meta: JsonObject?, key: String): List<String> {
    val array = meta?.get(key) as? JsonArray ?: return emptyList()
    return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.distinct()
}

internal fun Prompt.toMcpPrompt(): McpPrompt = McpPrompt(
    name = name,
    title = title?.trim()?.takeIf { it.isNotEmpty() },
    description = description?.trim()?.takeIf { it.isNotEmpty() },
    arguments = arguments.orEmpty().map { argument ->
        McpPromptArgument(
            name = argument.name,
            title = argument.title?.trim()?.takeIf { it.isNotEmpty() },
            description = argument.description?.trim()?.takeIf { it.isNotEmpty() },
            required = argument.required == true,
        )
    },
)

/** 第 [attempt] 次重连（从 1 开始）前的等待：1s 起翻倍、上限 30s，再按 [random]（0~1）随机缩短至多 25% */
internal fun mcpReconnectDelayMs(attempt: Int, random: Double): Long {
    val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceIn(0, 10))
    val capped = exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    return (capped * (1.0 - RECONNECT_JITTER * random.coerceIn(0.0, 1.0))).toLong()
}
