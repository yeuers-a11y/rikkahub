package me.rerere.rikkahub.data.remote.config

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpToolTimeouts
import me.rerere.rikkahub.data.ai.tools.MAX_CONTEXT_INDEX_THRESHOLD
import me.rerere.rikkahub.data.ai.tools.MIN_CONTEXT_INDEX_THRESHOLD
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.ToolHarnessConfig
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
/** 下发的模型统一按这个上下文长度处理 */
private const val REMOTE_MODEL_CONTEXT_LENGTH = 200_000
private const val MAX_ON_DEMAND_THRESHOLD = 10_000L

object RemoteConfigMerger {

    fun resolveToolHarness(remote: RemoteToolHarness): ToolHarnessConfig = ToolHarnessConfig(
        onDemandTools = remote.onDemandTools,
        onDemandThreshold = remote.onDemandThreshold.coerceIn(0L, MAX_ON_DEMAND_THRESHOLD).toInt(),
        codeMode = remote.codeMode,
        pinnedTools = remote.pinnedTools
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .distinct(),
        synonymMap = buildMap {
            remote.synonymMap.forEach { (rawKey, rawValues) ->
                val key = rawKey.trim()
                if (key.isEmpty()) return@forEach
                val cleanValues = rawValues.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
                if (cleanValues.isNotEmpty()) put(key, cleanValues)
            }
        },
        contextIndex = remote.contextIndex,
        contextIndexThreshold = remote.contextIndexThreshold
            .coerceIn(MIN_CONTEXT_INDEX_THRESHOLD.toLong(), MAX_CONTEXT_INDEX_THRESHOLD.toLong())
            .toInt(),
    ).let { base ->
        // 先夹到 Int 范围再交给 McpToolTimeouts 收拢，总上限不小于空闲超时
        val timeouts = McpToolTimeouts.of(
            idleSeconds = remote.mcpToolIdleTimeoutSeconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            maxSeconds = remote.mcpToolMaxTimeoutSeconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        )
        base.copy(
            mcpToolIdleTimeoutSeconds = timeouts.idle.inWholeSeconds.toInt(),
            mcpToolMaxTimeoutSeconds = timeouts.max.inWholeSeconds.toInt(),
        )
    }

    fun merge(
        settings: Settings,
        config: RemoteConfig,
        activeSkillNames: Set<String> = emptySet(),
        removedSkillNames: Set<String> = emptySet(),
    ): RemoteMergeResult {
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
                    acc.map { if (it.id == id) remote.toMcpServerConfig(existing = local) else it }
                }

                else -> acc
            }
        }

        // ---- 助手 ----
        // 助手引用的提供商/模型/MCP 只能来自远程配置声明的那几项，本地自己加的不算。
        // 下发了助手就把内置的默认助手去掉：自维护版本只用公司下发的那套，留着内置的只会多出几个空助手
        val baseAssistants = if (config.assistants.isNotEmpty()) {
            val builtInIds = DEFAULT_ASSISTANTS.mapTo(HashSet()) { it.id }
            settings.assistants.filterNot { it.id in builtInIds }
        } else {
            settings.assistants
        }
        val assistants = config.assistants.fold(baseAssistants) { acc, remote ->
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

        // 所有下发并落盘成功的技能在助手上保持启用，取消下发的技能从助手上移除
        val assistantsWithSkills = applySkillsToAssistants(
            assistants = assistants,
            activeSkillNames = activeSkillNames,
            removedSkillNames = removedSkillNames,
        )

        // 默认模型槽位：只认配置里声明过的提供商和模型，解析不出来就保留本地原来的
        fun resolveModel(ref: RemoteModelRef?): Uuid? =
            ref?.let { resolveModelId(it.providerKey, it.modelKey, config) }

        val resolvedChatModelId = resolveModel(config.defaults.chatModel) ?: settings.chatModelId
        val resolvedFallbackChatModelIds = config.defaults.fallbackChatModels
            .mapNotNull(::resolveModel)
            .filter { it != resolvedChatModelId }
            .distinct()

        return RemoteMergeResult(
            settings = settings.copy(
                providers = providers,
                mcpServers = mcpServers,
                assistants = assistantsWithSkills,
                chatModelId = resolvedChatModelId,
                fallbackChatModelIds = resolvedFallbackChatModelIds,
                fastModelId = resolveModel(config.defaults.fastModel) ?: settings.fastModelId,
                translateModeId = resolveModel(config.defaults.translateModel) ?: settings.translateModeId,
                ocrModelId = resolveModel(config.defaults.ocrModel) ?: settings.ocrModelId,
                toolHarnessConfig = config.toolHarness?.let(::resolveToolHarness) ?: settings.toolHarnessConfig,
            ),
            managedKeys = managedKeys,
            addedProviders = addedProviders,
            addedAssistants = addedAssistants,
            addedMcpServers = addedMcpServers,
            overwrittenItems = overwritten,
        )
    }

    /**
     * 把下发技能的启停状态同步到所有助手：
     * - [activeSkillNames]：后台勾选下发且已落盘的技能，全部保持启用
     * - [removedSkillNames]：后台取消下发的受管技能，全部移除禁用
     */
    fun applySkillsToAssistants(
        assistants: List<Assistant>,
        activeSkillNames: Set<String>,
        removedSkillNames: Set<String>,
    ): List<Assistant> {
        if (activeSkillNames.isEmpty() && removedSkillNames.isEmpty()) return assistants
        return assistants.map { assistant ->
            val updated = (assistant.enabledSkills - removedSkillNames) + activeSkillNames
            if (updated == assistant.enabledSkills) assistant else assistant.copy(enabledSkills = updated)
        }
    }

    private fun RemoteProvider.toProviderSetting(): ProviderSetting {
        val id = RemoteConfigIds.of(key)
        val headerList = customHeaders.map { CustomHeader(it.name, it.value) }
        val modelList = models.filter { it.enabled }.map { it.toModel(key) }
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
                // 下发的 Claude 提供商默认开启提示缓存，时长 5 分钟
                promptCaching = true,
                promptCacheTtl = ClaudePromptCacheTtl.FIVE_MINUTES,
            )
        }
    }

    private fun RemoteModel.toModel(providerKey: String): Model = Model(
        id = RemoteConfigIds.modelOf(providerKey, key),
        modelId = modelId,
        displayName = displayName.ifBlank { modelId },
        // 下发的模型统一按 200k 上下文、支持图片输入处理
        contextLength = REMOTE_MODEL_CONTEXT_LENGTH,
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        abilities = abilities.map {
            when (it) {
                RemoteModelAbility.TOOL -> ModelAbility.TOOL
                RemoteModelAbility.REASONING -> ModelAbility.REASONING
            }
        },
        // 默认开启模型内置搜索，联网搜索里默认落在「模型搜索」这一档
        tools = if (builtInSearch) setOf(BuiltInTools.Search) else emptySet(),
    )

    private fun RemoteMcpServer.toMcpServerConfig(existing: McpServerConfig? = null): McpServerConfig {
        val id = RemoteConfigIds.of(key)
        val allowedTools = enabledTools
            ?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            ?.toSet()
        // 保留已同步到本地的工具定义并立即应用最新白名单，避免改完白名单还要等重连才生效
        val existingTools = existing?.commonOptions?.tools.orEmpty()
        val updatedTools = when {
            allowedTools != null -> existingTools.map { it.copy(enable = it.name in allowedTools) }
            existing?.commonOptions?.allowedTools != null -> existingTools.map { it.copy(enable = true) }
            else -> existingTools
        }
        val commonOptions = McpCommonOptions(
            enable = enabled,
            name = name,
            headers = headers.map { it.name to it.value },
            tools = updatedTools,
            allowedTools = allowedTools,
            // 服务器能力和提示词来自连接时的同步，和工具定义一样保留
            supportsResources = existing?.commonOptions?.supportsResources ?: false,
            prompts = existing?.commonOptions?.prompts.orEmpty(),
            skills = existing?.commonOptions?.skills.orEmpty(),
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
            // 采样参数不下发，统一用应用里的默认值
            enableWebSearch = enableWebSearch,
            messageTemplate = messageTemplate,
            streamOutput = streamOutput,
            background = background,
            backgroundOpacity = backgroundOpacity,
            useGradientBackground = useGradientBackground,
            allowConversationSystemPrompt = allowConversationSystemPrompt,
            chatModelId = chatModelId,
            mcpServers = mcpServerIds,
            workspaceId = resolveWorkspaceId(this, config),
        )
    }

    /**
     * 解析助手绑定的远程工作区。
     *
 * 助手指定了 [RemoteAssistant.workspaceKey] 就用它，没指定就默认用第一个启用的下发工作区——
     * 下发工作区多半就是给这个助手用的，让用户自己再去工作区里选一遍没意义。
     *
     * 引用了不存在或禁用的工作区时留空：助手退回没有工作区的状态，
     * 也不要指向一个本地不存在的 id（那会让聊天页拿不到工作区工具）。
     */
    private fun resolveWorkspaceId(
        assistant: RemoteAssistant,
        config: RemoteConfig,
    ): Uuid? {
        val key = assistant.workspaceKey?.takeIf { it.isNotBlank() }
            ?: config.workspaces.firstOrNull { it.enabled }?.key
            ?: return null
        if (config.workspaces.none { it.key == key && it.enabled }) return null
        return RemoteConfigIds.of(key)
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
        if (provider.models.none { it.key == modelKey && it.enabled }) return null
        return RemoteConfigIds.modelOf(providerKey, modelKey)
    }
}
