package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.InputSchema
import kotlin.uuid.Uuid

@Serializable
data class McpCommonOptions(
    val enable: Boolean = true,
    val name: String = "",
    val headers: List<Pair<String, String>> = emptyList(),
    val tools: List<McpTool> = emptyList(),
    // 非 null 时作为后台下发的工具白名单：仅允许启用列表中的工具（含空集=全禁用）；null 表示不限制
    val allowedTools: Set<String>? = null,
    val oauth: McpOAuthState? = null,
    // 服务器连接时声明了 resources 能力：助手据此提供 mcp_list_resources / mcp_read_resource。
    // 和 tools 一样持久化，重连期间工具定义不变，不打断 Prompt Cache
    val supportsResources: Boolean = false,
    // 服务器提供的提示词模板（prompts/list），输入栏的快捷菜单里可以直接选用
    val prompts: List<McpPrompt> = emptyList(),
    // 服务器通过 Skills 扩展（SEP-2640）提供的技能清单；内容按需用 resources/read 读取并校验
    val skills: List<McpSkill> = emptyList(),
)

/** MCP 服务器提供的提示词模板（prompts/list 的一项） */
@Serializable
data class McpPrompt(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val arguments: List<McpPromptArgument> = emptyList(),
) {
    val displayName: String get() = title?.takeIf { it.isNotBlank() } ?: name
}

@Serializable
data class McpPromptArgument(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val required: Boolean = false,
) {
    val displayName: String get() = title?.takeIf { it.isNotBlank() } ?: name
}

/**
 * OAuth 2.1 授权状态，遵循 MCP 授权规范 (2026-07-28)。
 *
 * 持久化了客户端凭据、授权服务器端点以及令牌，用于对需要 OAuth 授权的
 * MCP Server 注入 `Authorization: Bearer` 请求头并支持刷新。
 *
 * 客户端凭据与签发它的授权服务器绑定（[issuer]），授权服务器变化后不得复用，须重新注册。
 */
@Serializable
data class McpOAuthState(
    val enabled: Boolean = false,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val authorizationEndpoint: String? = null,
    val tokenEndpoint: String? = null,
    val registrationEndpoint: String? = null,
    // 签发 clientId 的授权服务器 issuer；旧版本保存的状态没有该字段
    val issuer: String? = null,
    val redirectUri: String? = null,
    val scope: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAt: Long = 0L, // epoch millis, 0 表示未知/不过期
) {
    val isAuthorized: Boolean get() = !accessToken.isNullOrBlank()

    // 脱敏 toString，避免 client_secret / token 随 config 打印到日志
    override fun toString(): String =
        "McpOAuthState(enabled=$enabled, clientId=$clientId, clientSecret=${clientSecret.masked()}, " +
            "authorizationEndpoint=$authorizationEndpoint, tokenEndpoint=$tokenEndpoint, " +
            "registrationEndpoint=$registrationEndpoint, issuer=$issuer, redirectUri=$redirectUri, scope=$scope, " +
            "accessToken=${accessToken.masked()}, refreshToken=${refreshToken.masked()}, expiresAt=$expiresAt)"

    private fun String?.masked(): String = when {
        this == null -> "null"
        isBlank() -> "***"
        else -> "***($length)"
    }
}

/**
 * 从 MCP 服务端同步下来的工具注解与可选扩展元信息（如 `_meta` 中的摘要/标签/依赖）。
 */
@Serializable
data class McpToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
    val retrievalSummary: String? = null,
    val tags: List<String> = emptyList(),
    val dependencies: List<String> = emptyList(),
)

/**
 * 助手在使用过程中自主维护的全局工具检索元数据（免审批持久化，不向用户暴露管理界面）。
 */
@Serializable
data class McpToolLocalMetadata(
    val tags: List<String> = emptyList(),
    val summary: String? = null,
    val note: String? = null,
    val dependencies: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean =
        tags.isEmpty() && summary.isNullOrBlank() && note.isNullOrBlank() && dependencies.isEmpty()
}

@Serializable
data class McpTool(
    val enable: Boolean = true,
    val name: String = "",
    val description: String? = null,
    val inputSchema: InputSchema? = null,
    val needsApproval: Boolean = false,
    val annotations: McpToolAnnotations? = null,
    val localMetadata: McpToolLocalMetadata? = null,
)

@Serializable
sealed class McpServerConfig {
    abstract val id: Uuid
    abstract val commonOptions: McpCommonOptions

    abstract fun clone(
        id: Uuid = this.id,
        commonOptions: McpCommonOptions = this.commonOptions
    ): McpServerConfig

    @Serializable
    @SerialName("sse")
    data class SseTransportServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }
    }

    @Serializable
    @SerialName("streamable_http")
    data class StreamableHTTPServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }
    }
}

/** MCP Server 的连接地址（作为 OAuth 的 canonical resource 标识）。 */
val McpServerConfig.serverUrl: String
    get() = when (this) {
        is McpServerConfig.SseTransportServer -> url.sanitizeMcpUrl()
        is McpServerConfig.StreamableHTTPServer -> url.sanitizeMcpUrl()
    }

/**
 * 去掉地址里的空白字符。
 *
 * 地址通常是从聊天窗口复制粘贴的，会带上空格和换行；这些空白会被编码成 %20 发出去，
 * `?key=xxx` 这类参数直接失效，服务端表现为「连接正常但一个工具都没有」。
 */
internal fun String.sanitizeMcpUrl(): String = replace(Regex("\\s+"), "")
