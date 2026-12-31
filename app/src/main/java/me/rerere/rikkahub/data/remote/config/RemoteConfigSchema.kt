package me.rerere.rikkahub.data.remote.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 后台配置地址。
 *
 * 写死在应用里：用户不用自己填地址，也就没有填错、填到别人家后台的可能。
 * 换地址改这里就行。
 */
const val REMOTE_CONFIG_ENDPOINT = "https://setup.xins.live/rikkahub.json"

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
    // 下发的远程工作区，客户端落地成本地 SSH 工作区
    val workspaces: List<RemoteWorkspace> = emptyList(),
    // 下发的技能清单，客户端按 sha256 增量下载技能包并自动启用
    val skills: List<RemoteSkill> = emptyList(),
    // 设置页「默认模型和提示词」里那几个槽位默认用哪个模型
    val defaults: RemoteDefaults = RemoteDefaults(),
    // 工具调度策略（按需加载工具 & 工作区代码模式），老后台不返回时为 null，客户端保留现有配置
    val toolHarness: RemoteToolHarness? = null,
    // 用户识别码的到期时间（ISO-8601）。老后台不返回这个字段，就是 null
    val codeExpiresAt: String? = null,
)

/** 后台下发的工具调度策略 */
@Serializable
data class RemoteToolHarness(
    val onDemandTools: Boolean = true,
    // 使用 Long 接收，避免后台异常大数触发 Int 溢出导致整份 RemoteConfig 解码失败
    val onDemandThreshold: Long = 8L,
    val codeMode: Boolean = true,
    val pinnedTools: List<String> = emptyList(),
    val synonymMap: Map<String, List<String>> = emptyMap(),
    val contextIndex: Boolean = true,
    // 同 onDemandThreshold，用 Long 接收防止异常大数让整份配置解码失败
    val contextIndexThreshold: Long = 16_384L,
    // MCP 工具调用的空闲超时和总上限（秒），同样用 Long 接收
    val mcpToolIdleTimeoutSeconds: Long = 120L,
    val mcpToolMaxTimeoutSeconds: Long = 1_800L,
)

/**
 * 下发的技能清单项。
 *
 * 技能文件包体积较大，不内联在 JSON 里：客户端对比本地记录的 [sha256]，
 * 仅在本地缺失或摘要变化时通过 [downloadPath] 拉取 .zip 原子落盘，并在助手上保持启用。
 */
@Serializable
data class RemoteSkill(
    val name: String,
    val locked: Boolean = true,
    val enabled: Boolean = true,
    val sha256: String = "",
    val size: Long = 0,
    val downloadPath: String = "",
)

/** 默认模型槽位，不填就保留用户原来的选择 */
@Serializable
data class RemoteDefaults(
    val chatModel: RemoteModelRef? = null,
    // 主对话模型在重试耗尽后仍不可用时的有序备用模型列表（静默降级）
    val fallbackChatModels: List<RemoteModelRef> = emptyList(),
    val fastModel: RemoteModelRef? = null,
    val translateModel: RemoteModelRef? = null,
    val ocrModel: RemoteModelRef? = null,
)

/** 指向某个提供商下的某个模型 */
@Serializable
data class RemoteModelRef(
    val providerKey: String,
    val modelKey: String,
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

/**
 * 模型。
 *
 * 上下文长度和输入模态不下发：统一按应用默认值处理（200k 上下文、支持图片输入），
 * 后台少配一项，也不会因为某个模型写错数字导致长对话被截断。
 */
@Serializable
data class RemoteModel(
    val key: String,
    val modelId: String,
    val displayName: String = "",
    val enabled: Boolean = true,
    val abilities: List<RemoteModelAbility> = emptyList(),
    // 模型内置搜索（联网搜索里的「模型搜索」），默认开启
    val builtInSearch: Boolean = true,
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

/** 工作区类型，目前只有 SSH 远程工作区 */
@Serializable
enum class RemoteWorkspaceType {
    @SerialName("ssh")
    SSH,
}

/** SSH 认证方式 */
@Serializable
enum class RemoteSshAuthType {
    @SerialName("password")
    PASSWORD,

    @SerialName("private_key")
    PRIVATE_KEY,
}

/** 服务器主机公钥，下发后客户端直接信任，不用再让人手动确认指纹 */
@Serializable
data class RemoteSshHostKey(
    /** 算法名，如 ssh-ed25519 */
    val type: String,
    /** Base64 编码的公钥 blob */
    val key: String,
)

/** 跳板机，只负责转发 TCP */
@Serializable
data class RemoteSshJumpHost(
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authType: RemoteSshAuthType = RemoteSshAuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val hostKey: RemoteSshHostKey? = null,
)

/**
 * 下发的远程工作区。
 *
 * 远程目录只由后台配一个根目录 [remoteRoot]，具体目录由服务端按用户分好放在 [remoteDir] 里，
 * 客户端不再自己拼——拼的规则只有服务端知道。
 */
@Serializable
data class RemoteWorkspace(
    val key: String,
    val locked: Boolean = false,
    val enabled: Boolean = true,
    val name: String = "",
    val type: RemoteWorkspaceType = RemoteWorkspaceType.SSH,
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authType: RemoteSshAuthType = RemoteSshAuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val hostKey: RemoteSshHostKey? = null,
    val jumpHost: RemoteSshJumpHost? = null,
    /** 根目录，后台只配这一个 */
    val remoteRoot: String = "",
    /** 服务端算好的最终目录 */
    val remoteDir: String = "",
    /** 可选：同机共享的只读技能目录（绝对路径），用于 SSH 工作区直接读取并执行技能脚本 */
    val remoteSkillsDir: String = "",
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
    // 非 null 时作为工具白名单：仅启用列表中的工具；null 表示不限制（默认全部启用）
    val enabledTools: List<String>? = null,
)

@Serializable
enum class RemoteMcpType {
    @SerialName("sse")
    SSE,

    @SerialName("streamable_http")
    STREAMABLE_HTTP,
}

/**
 * 助手配置。
 *
 * 温度、Top P、最大 token、推理等级、上下文消息条数这些参数不在协议里：它们属于用户的个人偏好，
 * 下发只会把每个人手调过的值冲掉，统一用应用里的默认值。
 */
@Serializable
data class RemoteAssistant(
    val key: String,
    val locked: Boolean = false,
    val name: String = "",
    val systemPrompt: String = "",
    // 网络搜索，默认开启
    val enableWebSearch: Boolean = true,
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
    // 引用的工作区的 key；不填时默认用第一个启用的下发工作区
    val workspaceKey: String? = null,
)
