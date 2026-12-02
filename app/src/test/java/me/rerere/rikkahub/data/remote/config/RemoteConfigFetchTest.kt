package me.rerere.rikkahub.data.remote.config

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * 远程配置的拉取和解析。
 *
 * 起一个真实的本地 HTTP 服务，用真实的 OkHttp 拉一次，验证后台的 JSON 能被正确解析，
 * 以及协议里的枚举、别名、引用都能对上。
 */
class RemoteConfigFetchTest {

    private lateinit var server: HttpServer
    private var responseBody: String = ""
    private var responseCode: Int = 200
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rikkahub.json") { exchange ->
            val bytes = responseBody.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(responseCode, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun url() = "http://127.0.0.1:${server.address.port}/rikkahub.json"

    @Test
    fun `拉取并解析后台下发的完整配置`() = runBlocking {
        responseBody = """
            {
              "schemaVersion": 1,
              "version": 7,
              "providers": [
                {
                  "key": "gateway",
                  "locked": true,
                  "type": "openai",
                  "name": "公司网关",
                  "baseUrl": "https://gw.example.com/v1",
                  "apiKey": "sk-test",
                  "models": [
                    {"key": "m1", "modelId": "glm-4.6", "displayName": "GLM 4.6", "abilities": ["tool", "reasoning"]}
                  ]
                }
              ],
              "mcpServers": [
                {
                  "key": "search",
                  "locked": true,
                  "type": "streamable_http",
                  "name": "内部搜索",
                  "url": "https://mcp.example.com/mcp",
                  "headers": [{"name": "Authorization", "value": "Bearer x"}]
                }
              ],
              "assistants": [
                {
                  "key": "default",
                  "name": "公司助手",
                  "systemPrompt": "你是公司助手",
                  "reasoningLevel": "high",
                  "providerKey": "gateway",
                  "modelKey": "m1",
                  "mcpServerKeys": ["search"]
                }
              ]
            }
        """.trimIndent()

        val config = fetchRemoteConfig(OkHttpClient(), json, url())
        assertNotNull(config)
        assertEquals(7, config!!.version)
        assertEquals(1, config.providers.size)
        assertEquals(RemoteProviderType.OPENAI, config.providers.first().type)
        assertEquals(RemoteReasoningLevel.HIGH, config.assistants.first().reasoningLevel)
        assertEquals(RemoteMcpType.STREAMABLE_HTTP, config.mcpServers.first().type)

        // 解析出来的配置合并进空设置后，助手能拿到模型和 MCP
        val merged = RemoteConfigMerger.merge(Settings(), config)
        val assistant = merged.settings.assistants.first { it.id == RemoteConfigIds.of("default") }
        assertEquals(RemoteConfigIds.modelOf("gateway", "m1"), assistant.chatModelId)
        assertEquals(setOf(RemoteConfigIds.of("search")), assistant.mcpServers)
        assertTrue(merged.managedKeys.contains("gateway"))
        assertTrue(merged.managedKeys.contains("search"))
    }

    @Test
    fun `后台返回错误状态码时拉取失败而不是拿到空配置`() = runBlocking {
        responseCode = 500
        responseBody = "boom"

        assertNull(fetchRemoteConfig(OkHttpClient(), json, url()))
    }

    @Test
    fun `地址不可达时拉取失败`() = runBlocking {
        val unreachable = "http://127.0.0.1:1/rikkahub.json"
        assertNull(fetchRemoteConfig(OkHttpClient(), json, unreachable))
    }

    @Test
    fun `未知字段不会让解析失败`() = runBlocking {
        responseBody = """
            {
              "schemaVersion": 1,
              "version": 1,
              "someFutureField": {"a": 1},
              "providers": []
            }
        """.trimIndent()

        val config = fetchRemoteConfig(OkHttpClient(), json, url())
        assertNotNull(config)
        assertEquals(1, config!!.version)
    }
}
