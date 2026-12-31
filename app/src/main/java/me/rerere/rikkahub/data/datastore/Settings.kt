package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import kotlin.uuid.Uuid

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = false,
    val themeId: String = PresetThemes[0].id,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    // 主对话模型故障（429/5xx/超时/配额耗尽等）时按顺序静默切换的备用模型 ID 列表
    val fallbackChatModelIds: List<Uuid> = emptyList(),
    val fastModelId: Uuid = Uuid.random(),
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val enableAutoTitle: Boolean = true,
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    // 翻译页的目标语言，存 BCP 47 语言标签
    val translateTargetLanguage: String = "zh-CN",
    // 聊天建议默认关闭
    val enableSuggestion: Boolean = false,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    // 回复结束后上下文占用达到聊天模型上下文窗口的 autoCompressThreshold 时自动压缩历史
    val enableAutoCompress: Boolean = true,
    val autoCompressThreshold: Float = 0.8f,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    // 内置搜索服务已移除，搜索改由 MCP 提供，默认不预置任何搜索服务
    val searchServices: List<SearchServiceOptions> = emptyList(),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    // 远程配置下发：公司内部基线配置（默认助手、提供商、MCP 服务）
    // 自维护版本默认开启，公司内部的分发就靠它
    val remoteConfigEnabled: Boolean = true,
    // 用户识别码，后台按这个码下发该用户专属的配置（不同的 MCP 密钥等）
    val remoteConfigUserCode: String = "",
    // 首次使用引导被跳过了，就不再每次启动都弹
    val remoteConfigOnboardingSkipped: Boolean = false,
    // 上次同步用的用户识别码，换了用户就要重新应用配置
    val remoteConfigLastUserCode: String = "",
    // 已应用的后台配置版本号，版本不大于它就不再应用，避免旧配置覆盖新配置
    val remoteConfigLastVersion: Int = 0,
    // 上次同步成功的时间
    val remoteConfigLastSyncAt: Long = 0,
    // 被后台锁定（强制覆盖）的条目 key，界面据此提示这些配置由后台管理
    val remoteConfigManagedKeys: Set<String> = emptySet(),
    // 已由后台下发安装的技能（技能名 -> 已落地包的 sha256），用于增量更新与取消下发时删除禁用
    val remoteConfigManagedSkills: Map<String, String> = emptyMap(),
    // 用户识别码的到期时间（毫秒），0 表示还不知道。过期后要联系管理员续期
    val remoteConfigCodeExpiresAt: Long = 0L,
    // 工具调度策略（按需加载工具 & 工作区代码模式），默认开启，可由远程配置后台覆盖
    val toolHarnessConfig: ToolHarnessConfig = ToolHarnessConfig(),
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class ToolHarnessConfig(
    /** 开启后，当可用 MCP 工具数 >= [onDemandThreshold] 时通过 search_tools / call_tool 按需加载，保持 Prompt Cache */
    val onDemandTools: Boolean = true,
    /** 触发按需加载的 MCP 工具数阈值；0 表示只要有 MCP 工具即启用 */
    val onDemandThreshold: Int = 8,
    /** 开启后，当助手绑定就绪的工作区时注入 code_execute 工具，用 Python/Node.js 编排 MCP 与内置工具 */
    val codeMode: Boolean = true,
    // 高频核心工具直出清单：命中规则的 MCP 工具直接放顶层 tools 数组，无需按需搜索；支持 "mcp__server__tool" / "server/tool" / "server/*"
    val pinnedTools: List<String> = emptyList(),
    /** 跨语言/领域检索扩展词典（如 {"发票": ["invoice", "receipt"]}），合并进内置词典 */
    val synonymMap: Map<String, List<String>> = emptyMap(),
    /** 开启后，超过 [contextIndexThreshold] 字符的工具输出完整写入会话级索引，只把相关部分放进上下文，并提供 context_search / context_read */
    val contextIndex: Boolean = true,
    /** 工具输出进索引的字符数阈值 */
    val contextIndexThreshold: Int = 16 * 1024,
    /** MCP 工具调用连续多少秒没有进度通知就判定超时；服务器每发一次 notifications/progress 重新计时 */
    val mcpToolIdleTimeoutSeconds: Int = 120,
    /** 单次 MCP 工具调用的总时长上限（秒），持续发进度也不能超过 */
    val mcpToolMaxTimeoutSeconds: Int = 1800,
)

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,

    @SerialName("serif")
    SERIF,

    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

// 发送消息后聊天列表怎么滚
@Serializable
enum class ChatScrollMode {
    // 用户消息停在顶部，回复在下方展开
    @SerialName("pin_message")
    PIN_MESSAGE,

    // 滚到底部并跟随回复输出
    @SerialName("follow_reply")
    FOLLOW_REPLY,
}

@Serializable
enum class BackgroundEffectType {
    @SerialName("blur")
    BLUR,

    @SerialName("glass")
    GLASS,
}

@Serializable
enum class ConversationSortOrder {
    @SerialName("update_time")
    UPDATE_TIME,

    @SerialName("create_time")
    CREATE_TIME,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val showUserAvatar: Boolean = false,
    val showAssistantBubble: Boolean = false,
    val splitAssistantBubbleByParagraph: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = true,
    val showTokenUsage: Boolean = false,
    val showThinkingContent: Boolean = false,
    val autoCloseThinking: Boolean = true,
    val showMessageJumper: Boolean = false,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    // 后台回复完成提醒默认开启：代码模式/MCP 任务耗时长，切去微信也能及时收到完成通知
    val enableNotificationOnMessageGeneration: Boolean = true,
    val enableLiveUpdateNotification: Boolean = false,
    val pasteLongTextAsFile: Boolean = true, // 粘贴长文本为文件，默认开启
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val chatScrollMode: ChatScrollMode = ChatScrollMode.FOLLOW_REPLY,
    val enableLatexRendering: Boolean = true,
    val enableQuoteHighlight: Boolean = false,
    val enableBlurEffect: Boolean = false,
    val backgroundEffectType: BackgroundEffectType = BackgroundEffectType.BLUR,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.MONOSPACE,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val conversationSortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    // 屏幕刷新率偏好（Hz），0 表示跟随系统
    val preferredRefreshRate: Int = 0,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)
