package me.rerere.rikkahub.data.remote.config

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * 远程配置合并的结果。
 *
 * @param settings 合并后的本地设置
 * @param managedKeys 被后台锁定（强制覆盖）的条目 key，界面据此提示「公司配置管理」
 */
data class RemoteMergeResult(
    val settings: Settings,
    val managedKeys: Set<String>,
    val addedProviders: Int = 0,
    val addedAssistants: Int = 0,
    val addedMcpServers: Int = 0,
    val overwrittenItems: Int = 0,
)

/**
 * 把远程配置合并进本地设置。
 *
 * 合并规则按条目粒度生效：
 * - 本地没有该条目：直接新增
 * - 本地有、远程标了 locked：强制覆盖本地，标记为公司配置管理
 * - 本地有、远程没标 locked：保留本地，用户自己改过的内容不会被冲掉
 *
 * 纯函数，不碰存储，方便单测。
 */
object RemoteConfigMerger {

    fun merge(settings: Settings, config: RemoteConfig): RemoteMergeResult {
        var addedProviders = 0
        var addedAssistants = 0
        var addedMcpServers = 0
        var overwritten = 0
        val managedKeys = mutableSetOf<String>()

        // ---- 提供商 ----
        val providers = config.providers.fold(settings.providers) { acc, remote ->
            val id = RemoteConfigIds.of(remote.key)
            val local = acc.firstOrNull { it.id == id }
            when {
                local == null -> {
                    addedProviders++
                    if (remote.locked) managedKeys += remote.key
                    acc + remote.toProviderSetting()
                }

                remote.locked -> {
                    overwritten++
                    managedKeys += remote.key
                    acc.map { if (it.id == id) remote.toProviderSetting() else it }
                }

                else -> acc
            }
        }

        // ---- MCP 服务 ----
        val mcpServers = config.mcpServers.fold(settings.mcpServers) { acc, remote ->
            val id = RemoteConfigIds.of(remote.key)
            val local = acc.firstOrNull { it.id == id }
            when {
                local == null -> {
                    addedMcpServers++
                    if (remote.locked) managedKeys += remote.key
                    acc + remote.toMcpServerConfig()
                }

                remote.locked -> {
                    overwritten++
                    managedKeys += remote.key
                    acc.map { if (it.id == id) remote.toMcpServerConfig() else it }
                }

                else -> acc
            }
        }

        // ---- 助手 ----
        // 助手引用的提供商/模型/MCP 只能来自远程配置声明的那几项，本地自己加的不算
        val assistants = config.assistants.fold(settings.assistants) { acc, remote ->
            val id = RemoteConfigIds.of(remote.key)
            val local = acc.firstOrNull { it.id == id }
            when {
                local == null -> {
                    addedAssistants++
                    if (remote.locked) managedKeys += remote.key
                    acc + remote.toAssistant(config)
                }

                remote.locked -> {
                    overwritten++
                    managedKeys += remote.key
                    acc.map { if (it.id == id) remote.toAssistant(config) else it }
                }

                else -> acc
            }
        }

        return RemoteMergeResult(
            settings = settings.copy(
                providers = providers,
                mcpServers = mcpServers,
                assistants = assistants,
            ),
            managedKeys = managedKeys,
            addedProviders = addedProviders,
            addedAssistants = addedAssistants,
            addedMcpServers = addedMcpServers,
            overwrittenItems = overwritten,
        )
    }

    private fun RemoteProvider.toProviderSetting(): ProviderSetting {
        val id = RemoteConfigIds.of(key)
        val headerList = customHeaders.map { CustomHeader(it.name, it.value) }
        val modelList = models.map { it.toModel(key) }
        return when (type) {
            RemoteProviderType.OPENAI -> ProviderSetting.OpenAI(
                id = id,
                enabled = enabled,
                name = name,
                models = modelList,
                customHeaders = headerList,
                apiKey = apiKey,
                baseUrl = baseUrl,
            )

            RemoteProviderType.GOOGLE -> ProviderSetting.Google(
                id = id,
                enabled = enabled,
                name = name,
                models = modelList,
                customHeaders = headerList,
                apiKey = apiKey,
                baseUrl = baseUrl,
            )

            RemoteProviderType.CLAUDE -> ProviderSetting.Claude(
                id = id,
                enabled = enabled,
                name = name,
                models = modelList,
                customHeaders = headerList,
                apiKey = apiKey,
                baseUrl = baseUrl,
            )
        }
    }

    private fun RemoteModel.toModel(providerKey: String): Model = Model(
        id = RemoteConfigIds.modelOf(providerKey, key),
        modelId = modelId,
        displayName = displayName.ifBlank { modelId },
        abilities = abilities.map {
            when (it) {
                RemoteModelAbility.TOOL -> ModelAbility.TOOL
                RemoteModelAbility.REASONING -> ModelAbility.REASONING
            }
        },
    )

    private fun RemoteMcpServer.toMcpServerConfig(): McpServerConfig {
        val id = RemoteConfigIds.of(key)
        val commonOptions = McpCommonOptions(
            enable = enabled,
            name = name,
            headers = headers.map { it.name to it.value },
        )
        return when (type) {
            RemoteMcpType.SSE -> McpServerConfig.SseTransportServer(
                id = id,
                commonOptions = commonOptions,
                url = url,
            )

            RemoteMcpType.STREAMABLE_HTTP -> McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = commonOptions,
                url = url,
            )
        }
    }

    private fun RemoteAssistant.toAssistant(
        config: RemoteConfig,
    ): Assistant {
        val chatModelId = resolveModelId(providerKey, modelKey, config)
        // 没指定用哪些 MCP 服务时默认全启用，和本地新建助手的默认行为保持一致
        val mcpServerIds = if (mcpServerKeys.isEmpty()) {
            config.mcpServers.mapTo(HashSet()) { RemoteConfigIds.of(it.key) }
        } else {
            mcpServerKeys.mapTo(HashSet()) { RemoteConfigIds.of(it) }
        }
        return Assistant(
            id = RemoteConfigIds.of(key),
            name = name,
            systemPrompt = systemPrompt,
            temperature = temperature,
            topP = topP,
            maxTokens = maxTokens,
            reasoningLevel = reasoningLevel?.toReasoningLevel() ?: ReasoningLevel.AUTO,
            enableWebSearch = enableWebSearch,
            contextMessageLimit = contextMessageLimit,
            messageTemplate = messageTemplate,
            streamOutput = streamOutput,
            background = background,
            backgroundOpacity = backgroundOpacity,
            useGradientBackground = useGradientBackground,
            allowConversationSystemPrompt = allowConversationSystemPrompt,
            chatModelId = chatModelId,
            mcpServers = mcpServerIds,
        )
    }

    /**
     * 解析助手引用的模型 id。
     *
     * 只认远程配置里声明过的提供商和模型：引用了不存在的条目就留空，让助手退回全局默认模型，
     * 而不是指向一个本地不存在的 id（那会让聊天页拿不到模型）。
     */
    private fun resolveModelId(
        providerKey: String?,
        modelKey: String?,
        config: RemoteConfig,
    ): Uuid? {
        if (providerKey == null || modelKey == null) return null
        val provider = config.providers.firstOrNull { it.key == providerKey } ?: return null
        if (provider.models.none { it.key == modelKey }) return null
        return RemoteConfigIds.modelOf(providerKey, modelKey)
    }

    private fun RemoteReasoningLevel.toReasoningLevel(): ReasoningLevel = when (this) {
        RemoteReasoningLevel.AUTO -> ReasoningLevel.AUTO
        RemoteReasoningLevel.OFF -> ReasoningLevel.OFF
        RemoteReasoningLevel.LOW -> ReasoningLevel.LOW
        RemoteReasoningLevel.MEDIUM -> ReasoningLevel.MEDIUM
        RemoteReasoningLevel.HIGH -> ReasoningLevel.HIGH
        RemoteReasoningLevel.XHIGH -> ReasoningLevel.XHIGH
        RemoteReasoningLevel.MAX -> ReasoningLevel.MAX
    }
}
