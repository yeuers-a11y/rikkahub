package me.rerere.rikkahub.data.remote.config

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 示例配置要能直接被客户端解析。
 *
 * 这个文件和 tools/config-server 里后台维护的 JSON 是同一套协议，
 * 改了协议而忘了改示例，测试就会挂。
 */
class RemoteConfigSchemaTest {

    private val example: RemoteConfig = run {
        val file = File("../docs/remote-config.example.json")
        assertTrue("示例配置不存在：${file.absolutePath}", file.exists())
        JsonInstant.decodeFromString(RemoteConfig.serializer(), file.readText())
    }

    @Test
    fun `示例配置能解析成协议对象`() {
        assertEquals(REMOTE_CONFIG_SCHEMA_VERSION, example.schemaVersion)
        assertEquals(1, example.version)
    }

    @Test
    fun `示例配置包含提供商和模型`() {
        val provider = example.providers.single()
        assertEquals("company-gateway", provider.key)
        assertEquals(RemoteProviderType.OPENAI, provider.type)
        assertTrue(provider.locked)
        val model = provider.models.single()
        assertEquals("glm-4.6", model.modelId)
        assertTrue(RemoteModelAbility.TOOL in model.abilities)
        assertTrue(RemoteModelAbility.REASONING in model.abilities)
    }

    @Test
    fun `示例配置包含 MCP 服务`() {
        val mcp = example.mcpServers.single()
        assertEquals("internal-search", mcp.key)
        assertEquals(RemoteMcpType.STREAMABLE_HTTP, mcp.type)
    }

    @Test
    fun `示例助手引用了存在的提供商和模型`() {
        val assistant = example.assistants.single()
        assertEquals("company-default", assistant.key)
        assertEquals("company-gateway", assistant.providerKey)
        // 引用的是模型的 key（不是 modelId），key 里用的是连字符
        assertEquals("glm-4-6", assistant.modelKey)
        assertEquals(listOf("internal-search"), assistant.mcpServerKeys)
    }
}
