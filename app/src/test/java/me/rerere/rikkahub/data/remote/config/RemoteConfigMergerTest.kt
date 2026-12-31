package me.rerere.rikkahub.data.remote.config

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteConfigMergerTest {

    private fun remoteProvider(
        key: String,
        locked: Boolean = false,
        name: String = "公司网关",
        apiKey: String = "sk-remote",
    ) = RemoteProvider(
        key = key,
        locked = locked,
        type = RemoteProviderType.OPENAI,
        name = name,
        baseUrl = "https://gw.example.com/v1",
        apiKey = apiKey,
        models = listOf(
            RemoteModel(
                key = "main",
                modelId = "glm-4.6",
                displayName = "GLM 4.6",
            )
        ),
    )

    private fun remoteAssistant(
        key: String,
        locked: Boolean = false,
        providerKey: String? = "gateway",
        modelKey: String? = "main",
    ) = RemoteAssistant(
        key = key,
        locked = locked,
        name = "公司助手",
        systemPrompt = "你是公司内部助手",
        providerKey = providerKey,
        modelKey = modelKey,
        mcpServerKeys = listOf("search"),
    )

    private fun remoteMcp(
        key: String,
        locked: Boolean = false,
    ) = RemoteMcpServer(
        key = key,
        locked = locked,
        type = RemoteMcpType.STREAMABLE_HTTP,
        name = "内部搜索",
        url = "https://mcp.example.com/mcp",
        headers = listOf(RemoteHeader("Authorization", "Bearer token")),
    )

    private fun remoteWorkspace(
        key: String,
        enabled: Boolean = true,
    ) = RemoteWorkspace(
        key = key,
        name = "研发机器",
        type = RemoteWorkspaceType.SSH,
        host = "10.0.0.5",
        username = "deploy",
        remoteRoot = "/srv/rikkahub",
        remoteDir = "/srv/rikkahub/123456",
        enabled = enabled,
    )

    @Test
    fun `助手默认绑定第一个启用的下发工作区`() {
        val config = RemoteConfig(
            version = 1,
            providers = listOf(remoteProvider("gateway")),
            assistants = listOf(remoteAssistant("default")),
            workspaces = listOf(remoteWorkspace("dev-box"), remoteWorkspace("other-box")),
        )
        val result = RemoteConfigMerger.merge(Settings(), config)

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertEquals(RemoteConfigIds.of("dev-box"), assistant.workspaceId)
    }

    @Test
    fun `助手可以指定用哪个下发工作区`() {
        val config = RemoteConfig(
            version = 1,
            providers = listOf(remoteProvider("gateway")),
            assistants = listOf(remoteAssistant("default").copy(workspaceKey = "other-box")),
            workspaces = listOf(remoteWorkspace("dev-box"), remoteWorkspace("other-box")),
        )
        val result = RemoteConfigMerger.merge(Settings(), config)

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertEquals(RemoteConfigIds.of("other-box"), assistant.workspaceId)
    }

    @Test
    fun `没有下发工作区时助手不绑定工作区`() {
        val config = RemoteConfig(
            version = 1,
            providers = listOf(remoteProvider("gateway")),
            assistants = listOf(remoteAssistant("default")),
        )
        val result = RemoteConfigMerger.merge(Settings(), config)

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertNull(assistant.workspaceId)
    }

    @Test
    fun `引用了不存在的工作区时不绑定`() {
        val config = RemoteConfig(
            version = 1,
            providers = listOf(remoteProvider("gateway")),
            assistants = listOf(remoteAssistant("default").copy(workspaceKey = "不存在")),
            workspaces = listOf(remoteWorkspace("dev-box")),
        )
        val result = RemoteConfigMerger.merge(Settings(), config)

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertNull(assistant.workspaceId)
    }

    @Test
    fun `同一份配置重复合并不会产生重复条目`() {
        val config = RemoteConfig(
            version = 1,
            providers = listOf(remoteProvider("gateway")),
            assistants = listOf(remoteAssistant("default")),
            mcpServers = listOf(remoteMcp("search")),
        )
        val first = RemoteConfigMerger.merge(Settings(), config)
        val second = RemoteConfigMerger.merge(first.settings, config)

        assertEquals(1, first.settings.providers.count { it.id == RemoteConfigIds.of("gateway") })
        assertEquals(1, second.settings.providers.count { it.id == RemoteConfigIds.of("gateway") })
        assertEquals(1, second.settings.assistants.count { it.id == RemoteConfigIds.of("default") })
        assertEquals(1, second.settings.mcpServers.count { it.id == RemoteConfigIds.of("search") })
        assertEquals(0, second.addedProviders)
        assertEquals(0, second.addedAssistants)
        assertEquals(0, second.addedMcpServers)
    }

    @Test
    fun `未锁定的条目不会覆盖用户本地改过的内容`() {
        val id = RemoteConfigIds.of("gateway")
        val local = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(
                    id = id,
                    name = "我自己改的名字",
                    apiKey = "sk-mine",
                    baseUrl = "https://mine.example.com/v1",
                )
            )
        )
        val result = RemoteConfigMerger.merge(
            local,
            RemoteConfig(version = 1, providers = listOf(remoteProvider("gateway")))
        )

        val provider = result.settings.providers.first { it.id == id } as ProviderSetting.OpenAI
        assertEquals("我自己改的名字", provider.name)
        assertEquals("sk-mine", provider.apiKey)
        assertEquals(0, result.overwrittenItems)
        assertTrue(result.managedKeys.isEmpty())
    }

    @Test
    fun `锁定的条目强制覆盖本地并记录为受管`() {
        val id = RemoteConfigIds.of("gateway")
        val local = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(
                    id = id,
                    name = "我自己改的名字",
                    apiKey = "sk-mine",
                )
            )
        )
        val result = RemoteConfigMerger.merge(
            local,
            RemoteConfig(version = 1, providers = listOf(remoteProvider("gateway", locked = true)))
        )

        val provider = result.settings.providers.first { it.id == id } as ProviderSetting.OpenAI
        assertEquals("公司网关", provider.name)
        assertEquals("sk-remote", provider.apiKey)
        assertEquals(1, result.overwrittenItems)
        assertEquals(setOf("gateway"), result.managedKeys)
    }

    @Test
    fun `助手引用的模型和 MCP 服务解析成稳定 id`() {
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(
                version = 1,
                providers = listOf(remoteProvider("gateway")),
                assistants = listOf(remoteAssistant("default")),
                mcpServers = listOf(remoteMcp("search")),
            )
        )

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertEquals(RemoteConfigIds.modelOf("gateway", "main"), assistant.chatModelId)
        assertEquals(setOf(RemoteConfigIds.of("search")), assistant.mcpServers)
        // 采样参数不下发，助手用应用里的默认值
        assertNull(assistant.temperature)
        assertEquals(ReasoningLevel.AUTO, assistant.reasoningLevel)
    }

    @Test
    fun `助手引用了不存在的模型时留空而不是指向无效 id`() {
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(
                version = 1,
                providers = listOf(remoteProvider("gateway")),
                assistants = listOf(remoteAssistant("default", providerKey = "gateway", modelKey = "missing")),
            )
        )

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertNull(assistant.chatModelId)
    }

    @Test
    fun `助手没指定 MCP 时默认启用全部下发的 MCP 服务`() {
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(
                version = 1,
                mcpServers = listOf(remoteMcp("search"), remoteMcp("docs")),
                assistants = listOf(
                    RemoteAssistant(key = "default", name = "公司助手", mcpServerKeys = emptyList())
                ),
            )
        )

        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertEquals(
            setOf(RemoteConfigIds.of("search"), RemoteConfigIds.of("docs")),
            assistant.mcpServers,
        )
    }

    @Test
    fun `MCP 服务按类型映射到对应的传输方式`() {
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(
                version = 1,
                mcpServers = listOf(
                    remoteMcp("search"),
                    RemoteMcpServer(key = "sse-one", type = RemoteMcpType.SSE, url = "https://sse.example.com"),
                )
            )
        )

        val http = result.settings.mcpServers.first { it.id == RemoteConfigIds.of("search") }
            as McpServerConfig.StreamableHTTPServer
        assertEquals("https://mcp.example.com/mcp", http.url)
        assertEquals(listOf("Authorization" to "Bearer token"), http.commonOptions.headers)

        val sse = result.settings.mcpServers.first { it.id == RemoteConfigIds.of("sse-one") }
            as McpServerConfig.SseTransportServer
        assertEquals("https://sse.example.com", sse.url)
    }

    @Test
    fun `本地已有的其他条目不受影响`() {
        val local = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(id = RemoteConfigIds.of("mine"), name = "我自己的")
            ),
            assistants = listOf(
                Assistant(id = RemoteConfigIds.of("my-assistant"), name = "我的助手")
            ),
        )
        val result = RemoteConfigMerger.merge(
            local,
            RemoteConfig(version = 1, providers = listOf(remoteProvider("gateway")))
        )

        assertNotNull(result.settings.providers.firstOrNull { it.id == RemoteConfigIds.of("mine") })
        assertNotNull(result.settings.assistants.firstOrNull { it.id == RemoteConfigIds.of("my-assistant") })
        assertEquals(1, result.addedProviders)
    }

    @Test
    fun `下发的 Claude 提供商默认开启提示缓存且时长为五分钟`() {
        val provider = remoteProvider("gateway").copy(type = RemoteProviderType.CLAUDE)
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(version = 1, providers = listOf(provider))
        )

        val claude = result.settings.providers.first { it.id == RemoteConfigIds.of("gateway") }
            as ProviderSetting.Claude
        assertTrue(claude.promptCaching)
        assertEquals(ClaudePromptCacheTtl.FIVE_MINUTES, claude.promptCacheTtl)
    }

    @Test
    fun `下发的模型默认开启模型内置搜索`() {
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(version = 1, providers = listOf(remoteProvider("gateway")))
        )

        val model = result.settings.providers.flatMap { it.models }.first()
        assertTrue(BuiltInTools.Search in model.tools)
    }

    @Test
    fun `下发配置中禁用的模型不会合并进本地且不能被助手引用`() {
        val provider = remoteProvider("gateway").copy(
            models = listOf(
                RemoteModel(key = "active", modelId = "glm-4.6", enabled = true),
                RemoteModel(key = "disabled", modelId = "old-model", enabled = false),
            )
        )
        val result = RemoteConfigMerger.merge(
            Settings(),
            RemoteConfig(
                version = 1,
                providers = listOf(provider),
                assistants = listOf(
                    remoteAssistant("default", providerKey = "gateway", modelKey = "disabled")
                ),
            )
        )

        val models = result.settings.providers.first { it.id == RemoteConfigIds.of("gateway") }.models
        assertEquals(listOf("glm-4.6"), models.map { it.modelId })
        val assistant = result.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertNull(assistant.chatModelId)
    }

    @Test
    fun `下发的技能在所有助手上自动保持启用，取消下发的技能自动禁用`() {
        val existingId = RemoteConfigIds.of("default")
        val local = Settings(
            assistants = listOf(
                Assistant(
                    id = existingId,
                    name = "已有助手",
                    enabledSkills = setOf("old-remote", "builtin-keep"),
                )
            )
        )
        val result = RemoteConfigMerger.merge(
            settings = local,
            config = RemoteConfig(
                version = 2,
                // 即使助手本身是 locked=false，新增下发的技能也必须自动启用
                assistants = listOf(remoteAssistant("default", locked = false)),
            ),
            activeSkillNames = setOf("pdf", "docx"),
            removedSkillNames = setOf("old-remote"),
        )

        val assistant = result.settings.assistants.first { it.id == existingId }
        assertEquals(setOf("builtin-keep", "pdf", "docx"), assistant.enabledSkills)
    }

    @Test
    fun `MCP 下发 enabledTools 白名单时只启用名单内工具并保留已同步的工具定义`() {
        val mcpId = RemoteConfigIds.of("search")
        val existingServer = McpServerConfig.StreamableHTTPServer(
            id = mcpId,
            url = "https://mcp.example.com/mcp",
            commonOptions = McpCommonOptions(
                name = "内部搜索",
                tools = listOf(
                    McpTool(name = "tool_keep", enable = true),
                    McpTool(name = "tool_drop", enable = true),
                ),
            ),
        )
        val result = RemoteConfigMerger.merge(
            settings = Settings(mcpServers = listOf(existingServer)),
            config = RemoteConfig(
                version = 2,
                mcpServers = listOf(
                    remoteMcp("search", locked = true).copy(enabledTools = listOf("tool_keep")),
                ),
            ),
        )

        val merged = result.settings.mcpServers.first { it.id == mcpId }
        assertEquals(setOf("tool_keep"), merged.commonOptions.allowedTools)
        assertEquals(
            mapOf("tool_keep" to true, "tool_drop" to false),
            merged.commonOptions.tools.associate { it.name to it.enable },
        )

        // 关闭白名单（enabledTools = null）后自动恢复启用全部工具
        val unrestricted = RemoteConfigMerger.merge(
            settings = result.settings,
            config = RemoteConfig(
                version = 3,
                mcpServers = listOf(
                    remoteMcp("search", locked = true).copy(enabledTools = null),
                ),
            ),
        )
        val restored = unrestricted.settings.mcpServers.first { it.id == mcpId }
        assertNull(restored.commonOptions.allowedTools)
        assertEquals(
            mapOf("tool_keep" to true, "tool_drop" to true),
            restored.commonOptions.tools.associate { it.name to it.enable },
        )
    }

    @Test
    fun `toolHarness 配置默认开启，下发后按服务端值覆盖，缺省时保留本地设置`() {
        val defaults = Settings()
        assertTrue(defaults.toolHarnessConfig.onDemandTools)
        assertEquals(8, defaults.toolHarnessConfig.onDemandThreshold)
        assertTrue(defaults.toolHarnessConfig.codeMode)

        val updated = RemoteConfigMerger.merge(
            settings = defaults,
            config = RemoteConfig(
                version = 2,
                toolHarness = RemoteToolHarness(
                    onDemandTools = false,
                    onDemandThreshold = -3,
                    codeMode = true,
                ),
            ),
        )
        assertFalse(updated.settings.toolHarnessConfig.onDemandTools)
        assertEquals(0, updated.settings.toolHarnessConfig.onDemandThreshold)
        assertTrue(updated.settings.toolHarnessConfig.codeMode)

        // 老后台未返回 toolHarness 字段时保留现有设置
        val kept = RemoteConfigMerger.merge(
            settings = updated.settings,
            config = RemoteConfig(version = 3, toolHarness = null),
        )
        assertEquals(updated.settings.toolHarnessConfig, kept.settings.toolHarnessConfig)

        // 后台异常大数（超过 Int.MAX_VALUE）解码不崩溃并安全裁剪到上限，且缺省 pinnedTools/synonymMap 兼容老后台
        val hugeJson = """{"schemaVersion":1,"version":4,"toolHarness":{"onDemandTools":true,"onDemandThreshold":100000000000,"codeMode":false}}"""
        val decoded = JsonInstant.decodeFromString<RemoteConfig>(hugeJson)
        val clamped = RemoteConfigMerger.resolveToolHarness(decoded.toolHarness!!)
        assertEquals(10_000, clamped.onDemandThreshold)
        assertFalse(clamped.codeMode)
        assertTrue(clamped.pinnedTools.isEmpty())
        assertTrue(clamped.synonymMap.isEmpty())

        // 下发 pinnedTools 与 synonymMap 时去重并裁剪空白
        val enriched = RemoteConfigMerger.resolveToolHarness(
            RemoteToolHarness(
                pinnedTools = listOf(" Finance/list_books ", "Finance/list_books", "", "OCR/*"),
                synonymMap = mapOf(
                    " 报销 " to listOf(" expense ", "", "voucher"),
                    " " to listOf("ignored"),
                ),
            )
        )
        assertEquals(listOf("Finance/list_books", "OCR/*"), enriched.pinnedTools)
        assertEquals(mapOf("报销" to listOf("expense", "voucher")), enriched.synonymMap)
    }

    @Test
    fun `toolHarness 大输出索引默认开启，阈值钳制在允许范围内`() {
        val defaults = RemoteConfigMerger.resolveToolHarness(RemoteToolHarness())
        assertTrue(defaults.contextIndex)
        assertEquals(16_384, defaults.contextIndexThreshold)
        assertTrue(Settings().toolHarnessConfig.contextIndex)

        val off = RemoteConfigMerger.resolveToolHarness(RemoteToolHarness(contextIndex = false, contextIndexThreshold = 8_192L))
        assertFalse(off.contextIndex)
        assertEquals(8_192, off.contextIndexThreshold)

        assertEquals(2_048, RemoteConfigMerger.resolveToolHarness(RemoteToolHarness(contextIndexThreshold = 10L)).contextIndexThreshold)
        assertEquals(
            262_144,
            RemoteConfigMerger.resolveToolHarness(RemoteToolHarness(contextIndexThreshold = 100_000_000_000L)).contextIndexThreshold
        )
    }

    @Test
    fun `defaults fallbackChatModels 按顺序合并、去重、跳过主模型和已禁用提供商`() {
        val primaryProvider = remoteProvider("primary").copy(
            models = listOf(
                RemoteModel(key = "main", modelId = "claude-sonnet"),
                RemoteModel(key = "backup1", modelId = "gpt-5"),
            )
        )
        val backupProvider = remoteProvider("backup").copy(
            models = listOf(RemoteModel(key = "backup2", modelId = "gemini-pro"))
        )
        val disabledProvider = remoteProvider("disabled").copy(
            enabled = false,
            models = listOf(RemoteModel(key = "backup3", modelId = "offline-model")),
        )
        val config = RemoteConfig(
            version = 5,
            providers = listOf(primaryProvider, backupProvider, disabledProvider),
            defaults = RemoteDefaults(
                chatModel = RemoteModelRef("primary", "main"),
                fallbackChatModels = listOf(
                    RemoteModelRef("primary", "main"), // 与主模型重复，应自动跳过
                    RemoteModelRef("primary", "backup1"),
                    RemoteModelRef("backup", "backup2"),
                    RemoteModelRef("primary", "backup1"), // 重复项去重
                    RemoteModelRef("disabled", "backup3"),
                    RemoteModelRef("missing", "nope"), // 失效引用忽略
                ),
            ),
        )

        val merged = RemoteConfigMerger.merge(Settings(), config).settings
        val mainId = RemoteConfigIds.modelOf("primary", "main")
        val backup1Id = RemoteConfigIds.modelOf("primary", "backup1")
        val backup2Id = RemoteConfigIds.modelOf("backup", "backup2")
        val backup3Id = RemoteConfigIds.modelOf("disabled", "backup3")

        assertEquals(mainId, merged.chatModelId)
        assertEquals(listOf(backup1Id, backup2Id, backup3Id), merged.fallbackChatModelIds)

        val primaryModel = merged.providers.flatMap { it.models }.first { it.id == mainId }
        val resolved = me.rerere.rikkahub.data.ai.resolveFallbackChatModelsForSettings(merged, primaryModel)
        // 已禁用提供商的模型不进入运行时降级链
        assertEquals(listOf("gpt-5", "gemini-pro"), resolved.map { it.modelId })
    }

    @Test
    fun `后台回复完成通知默认开启`() {
        assertTrue(Settings().displaySetting.enableNotificationOnMessageGeneration)
    }
}
