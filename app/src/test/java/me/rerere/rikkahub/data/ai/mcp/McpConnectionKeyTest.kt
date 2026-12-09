package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid
import io.modelcontextprotocol.kotlin.sdk.types.Tool as SdkTool

class McpConnectionKeyTest {
    private val base = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = "demo"),
        url = "https://example.com/mcp",
    )

    @Test
    fun `tool metadata does not affect connection key`() {
        val withTools = base.copy(
            commonOptions = base.commonOptions.copy(
                tools = listOf(McpTool(name = "search", enable = false))
            )
        )

        assertEquals(base.connectionKey(), withTools.connectionKey())
    }

    @Test
    fun `renaming the server does not affect connection key`() {
        // clientInfo 固定标识客户端应用，与用户给服务器起的名字无关，改名不必重连
        val renamed = base.copy(commonOptions = base.commonOptions.copy(name = "renamed"))

        assertEquals(base.connectionKey(), renamed.connectionKey())
    }

    @Test
    fun `url transport and headers affect connection key`() {
        assertNotEquals(base.connectionKey(), base.copy(url = "https://example.com/other").connectionKey())
        assertNotEquals(
            base.connectionKey(),
            McpServerConfig.SseTransportServer(
                id = base.id,
                commonOptions = base.commonOptions,
                url = base.url,
            ).connectionKey()
        )
        assertNotEquals(
            base.connectionKey(),
            base.copy(
                commonOptions = base.commonOptions.copy(headers = listOf("X-API-Key" to "secret"))
            ).connectionKey()
        )
    }

    @Test
    fun `url keeps only meaningful characters and drops pasted whitespace`() {
        // 从聊天窗口粘贴的地址常带空格和换行，这些空白会被编码成 %20，
        // ?key=xxx 这类参数直接失效（服务端表现为「连接正常但一个工具都没有」）
        assertEquals(
            "https://mcp.amap.com/mcp?key=189d03b5",
            "https://mcp.amap.com/mcp?key= 189d03b5".sanitizeMcpUrl(),
        )
        assertEquals(
            "https://example.com/mcp",
            "  https://example.com/mcp \n".sanitizeMcpUrl(),
        )
        assertEquals(
            "https://mcp.amap.com/mcp?key=189d03b5",
            McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "amap"),
                url = "https://mcp.amap.com/mcp?key= 189d03b5",
            ).serverUrl,
        )
    }

    @Test
    fun `oauth token affects connection key unless manual authorization header wins`() {
        val oauth = McpOAuthState(enabled = true, accessToken = "oauth-token")
        val withOAuth = base.copy(commonOptions = base.commonOptions.copy(oauth = oauth))
        assertNotEquals(base.connectionKey(), withOAuth.connectionKey())

        val manualAuth = base.copy(
            commonOptions = base.commonOptions.copy(
                headers = listOf("Authorization" to "Bearer manual"),
                oauth = oauth,
            )
        )
        val manualAuthWithoutOAuth = manualAuth.copy(
            commonOptions = manualAuth.commonOptions.copy(oauth = null)
        )
        assertEquals(manualAuthWithoutOAuth.connectionKey(), manualAuth.connectionKey())
    }

    @Test
    fun `mergeTools preserves localMetadata while syncing server annotations and meta`() {
        val localMeta = McpToolLocalMetadata(
            tags = listOf("扫描件", "发票"),
            summary = "识别扫描件和表格",
            note = "优先传高清 PDF",
            dependencies = listOf("upload_file"),
        )
        val stored = listOf(
            McpTool(
                name = "paddleocr_vl",
                enable = true,
                needsApproval = false,
                localMetadata = localMeta,
            )
        )
        val serverTool = SdkTool(
            name = "paddleocr_vl",
            description = "OCR model for image and table parsing",
            inputSchema = ToolSchema(),
            annotations = ToolAnnotations(
                title = "PaddleOCR VL",
                readOnlyHint = true,
                destructiveHint = false,
            ),
            meta = buildJsonObject {
                put("retrieval_summary", "解析图片与表格")
                put("tags", buildJsonArray { add(JsonPrimitive("ocr")) })
                put("dependencies", buildJsonArray { add(JsonPrimitive("prepare_image")) })
            },
        )

        val merged = mergeTools(storedTools = stored, serverTools = listOf(serverTool))
        assertEquals(1, merged.size)
        val tool = merged.single()
        assertEquals(localMeta, tool.localMetadata)
        assertEquals(true, tool.annotations?.readOnlyHint)
        assertEquals(false, tool.annotations?.destructiveHint)
        assertEquals("PaddleOCR VL", tool.annotations?.title)
        assertEquals("解析图片与表格", tool.annotations?.retrievalSummary)
        assertEquals(listOf("ocr"), tool.annotations?.tags)
        assertEquals(listOf("prepare_image"), tool.annotations?.dependencies)
    }

    @Test
    fun `applyToolMetadataUpdate reports true only when target server and tool exist`() {
        val server = base.copy(
            commonOptions = base.commonOptions.copy(
                tools = listOf(McpTool(name = "paddleocr_vl", enable = true))
            )
        )
        val meta = McpToolLocalMetadata(tags = listOf("发票", "扫描件"), summary = "OCR 识别")

        val (updated, matched) = applyToolMetadataUpdate(
            servers = listOf(server),
            serverId = server.id,
            toolName = "paddleocr_vl",
            metadata = meta,
        )
        assertTrue(matched)
        assertEquals(meta, updated.single().commonOptions.tools.single().localMetadata)

        // 空元数据归一化为 null
        val (cleared, clearedMatched) = applyToolMetadataUpdate(
            servers = updated,
            serverId = server.id,
            toolName = "paddleocr_vl",
            metadata = McpToolLocalMetadata(),
        )
        assertTrue(clearedMatched)
        assertNull(cleared.single().commonOptions.tools.single().localMetadata)

        // 工具不存在时返回 false
        val (_, missingToolMatched) = applyToolMetadataUpdate(
            servers = listOf(server),
            serverId = server.id,
            toolName = "nonexistent_tool",
            metadata = meta,
        )
        assertFalse(missingToolMatched)

        // 服务器不存在时返回 false
        val (_, missingServerMatched) = applyToolMetadataUpdate(
            servers = listOf(server),
            serverId = Uuid.random(),
            toolName = "paddleocr_vl",
            metadata = meta,
        )
        assertFalse(missingServerMatched)
    }
}
