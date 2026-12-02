package me.rerere.rikkahub.data.remote.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 远程下发的配置（公司内部基线配置）。
 *
 * 后台返回一份 JSON，客户端把它合并进本地设置。协议里所有条目都用业务可读的 [key] 标识，
 * 而不是 UUID：key 由后台维护，客户端把它映射成确定性 UUID，这样重复下发不会产生重复条目，
 * 助手也能通过 key 引用对应的提供商和 MCP 服务。
 *
 * [locked] 决定合并行为：
 * - true：强制覆盖本地同名条目，并把该条目标记为「公司配置管理」
 * - false：本地没有该条目时才补上，本地已有的（用户自己改过的）一律保留
 */
@Serializable
data class RemoteConfig(
    val schemaVersion: Int = 1,
    // 单调递增的版本号，客户端只在版本变大时才应用，避免旧配置覆盖新配置
    val version: Int = 0,
    val providers: List<RemoteProvider> = emptyList(),
    val assistants: List<RemoteAssistant> = emptyList(),
    val mcpServers: List<RemoteMcpServer> = emptyList(),
)

/** 提供商类型，只支持用 API Key 鉴权的三类，OAuth 账号类没法靠下发配置获得凭据 */
@Serializable
enum class RemoteProviderType {
    @SerialName("openai")
    OPENAI,

    @SerialName("google")
    GOOGLE,

    @SerialName("claude")
    CLAUDE,
}

@Serializable
data class RemoteProvider(
    val key: String,
    val locked: Boolean = false,
    val type: RemoteProviderType = RemoteProviderType.OPENAI,
    val name: String = "",
    val enabled: Boolean = true,
    val baseUrl: String = "",
    val apiKey: String = "",
    val customHeaders: List<RemoteHeader> = emptyList(),
    val models: List<RemoteModel> = emptyList(),
)

@Serializable
data class RemoteModel(
    val key: String,
    val modelId: String,
    val displayName: String = "",
    val contextLength: Int = 1_000_000,
    val enabled: Boolean = true,
    val abilities: List<RemoteModelAbility> = emptyList(),
)

@Serializable
enum class RemoteModelAbility {
    @SerialName("tool")
    TOOL,

    @SerialName("reasoning")
    REASONING,
}

@Serializable
data class RemoteHeader(
    val name: String,
    val value: String,
)

@Serializable
data class RemoteMcpServer(
    val key: String,
    val locked: Boolean = false,
    val type: RemoteMcpType = RemoteMcpType.STREAMABLE_HTTP,
    val name: String = "",
    val enabled: Boolean = true,
    val url: String = "",
    val headers: List<RemoteHeader> = emptyList(),
)

@Serializable
enum class RemoteMcpType {
    @SerialName("sse")
    SSE,

    @SerialName("streamable_http")
    STREAMABLE_HTTP,
}

@Serializable
data class RemoteAssistant(
    val key: String,
    val locked: Boolean = false,
    val name: String = "",
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val reasoningLevel: RemoteReasoningLevel? = null,
    val enableWebSearch: Boolean = false,
    val enableMemory: Boolean = false,
    val useGlobalMemory: Boolean = false,
    val contextMessageLimit: Int = 0,
    val messageTemplate: String = "{{ message }}",
    val streamOutput: Boolean = true,
    val background: String? = null,
    val backgroundOpacity: Float = 1.0f,
    val useGradientBackground: Boolean = false,
    val allowConversationSystemPrompt: Boolean = false,
    // 引用的提供商和模型的 key
    val providerKey: String? = null,
    val modelKey: String? = null,
    // 引用的 MCP 服务的 key
    val mcpServerKeys: List<String> = emptyList(),
)

@Serializable
enum class RemoteReasoningLevel {
    @SerialName("auto")
    AUTO,

    @SerialName("off")
    OFF,

    @SerialName("low")
    LOW,

    @SerialName("medium")
    MEDIUM,

    @SerialName("high")
    HIGH,

    @SerialName("xhigh")
    XHIGH,

    @SerialName("max")
    MAX,
}

