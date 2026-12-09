package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.WORKSPACE_SEND_FILE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceFilePath
import me.rerere.rikkahub.data.ai.tools.sanitizeDeliveredFileName
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageWorkspaceFilesTest {

    @Test
    fun `groupMessageParts lifts successful workspace_send_file into FileBlock`() {
        val deliveredTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = WORKSPACE_SEND_FILE_TOOL_NAME,
            input = """{"path":"/srv/rikkahub/892355/report.xlsx"}""",
            output = listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("success", true)
                        put("path", "/srv/rikkahub/892355/report.xlsx")
                        put("fileName", "report.xlsx")
                        put("sizeBytes", 2048)
                    }.toString()
                ),
                UIMessagePart.Document(
                    url = "file:///data/user/0/app/files/upload/123.xlsx",
                    fileName = "report.xlsx",
                    mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                ),
            ),
        )
        val failedTool = UIMessagePart.Tool(
            toolCallId = "call-2",
            toolName = WORKSPACE_SEND_FILE_TOOL_NAME,
            input = """{"path":"/srv/rikkahub/892355/missing.xlsx"}""",
            output = listOf(UIMessagePart.Text("Error: No such file")),
        )

        val blocks = listOf(
            UIMessagePart.Text("已生成报表："),
            deliveredTool,
            failedTool,
        ).groupMessageParts()

        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is MessagePartBlock.ContentBlock)
        assertTrue(blocks[1] is MessagePartBlock.FileBlock)
        assertEquals(deliveredTool, (blocks[1] as MessagePartBlock.FileBlock).tool)
        assertTrue(blocks[2] is MessagePartBlock.ThinkingBlock)
    }

    @Test
    fun `extractDeliveredWorkspaceFile reads document metadata and falls back cleanly`() {
        val tool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = WORKSPACE_SEND_FILE_TOOL_NAME,
            input = """{"path":"/srv/rikkahub/892355/季度汇总.xlsx"}""",
            output = listOf(
                UIMessagePart.Text(
                    """{"success":true,"path":"/srv/rikkahub/892355/季度汇总.xlsx","fileName":"季度汇总.xlsx","sizeBytes":4096}"""
                ),
                UIMessagePart.Document(
                    url = "file:///tmp/abc.xlsx",
                    fileName = "季度汇总.xlsx",
                    mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                ),
            ),
        )

        val info = extractDeliveredWorkspaceFile(tool)
        assertEquals("季度汇总.xlsx", info.fileName)
        assertEquals("/srv/rikkahub/892355/季度汇总.xlsx", info.workspacePath)
        assertEquals("file:///tmp/abc.xlsx", info.localUri)
        assertEquals(4096L, info.sizeBytes)
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", info.mimeType)
    }

    @Test
    fun `extractWorkspaceFilePathsFromText finds plain, backtick, and markdown workspace files`() {
        val text = """
            文件已生成：
            1. 表格：`/srv/rikkahub/892355/2026年 Q1 报表.xlsx`。
            2. 报告：[点击查看](/srv/rikkahub/892355/reports/summary%20v2.pdf)
            3. 纯文本路径 /srv/rikkahub/892355/notes.txt，以及目录 /srv/rikkahub/892355/scripts 不应被当成文件。
            4. 你上传的原始文件 /srv/rikkahub/892355/uploads/origin.pdf 也不应重复列出。
        """.trimIndent()

        val extracted = extractWorkspaceFilePathsFromText(text, "/srv/rikkahub/892355")
        assertEquals(
            listOf(
                "/srv/rikkahub/892355/reports/summary v2.pdf",
                "/srv/rikkahub/892355/2026年 Q1 报表.xlsx",
                "/srv/rikkahub/892355/notes.txt",
            ),
            extracted,
        )
    }

    @Test
    fun `extractWorkspaceFilePathsFromText returns empty for root workspaceDir`() {
        val extracted = extractWorkspaceFilePathsFromText("请查看 /etc/hosts 或 /tmp/a.txt", "/")
        assertTrue(extracted.isEmpty())
    }

    @Test
    fun `collectFallbackWorkspaceFilePaths deduplicates files already delivered by workspace_send_file`() {
        val sendTool = UIMessagePart.Tool(
            toolCallId = "send-1",
            toolName = WORKSPACE_SEND_FILE_TOOL_NAME,
            input = """{"path":"/srv/rikkahub/892355/report.xlsx"}""",
            output = listOf(
                UIMessagePart.Text("""{"success":true,"path":"/srv/rikkahub/892355/report.xlsx"}"""),
                UIMessagePart.Document(url = "file:///tmp/1.xlsx", fileName = "report.xlsx"),
            ),
        )
        val writeTool = UIMessagePart.Tool(
            toolCallId = "write-1",
            toolName = "workspace_write_file",
            input = """{"path":"/srv/rikkahub/892355/script.py"}""",
            output = listOf(UIMessagePart.Text("""{"path":"/srv/rikkahub/892355/script.py"}""")),
        )
        val parts = listOf(
            writeTool,
            sendTool,
            UIMessagePart.Text("已生成 `/srv/rikkahub/892355/report.xlsx` 和 `/srv/rikkahub/892355/chart.png`"),
        )

        val fallback = collectFallbackWorkspaceFilePaths(parts, "/srv/rikkahub/892355")
        assertEquals(
            listOf("/srv/rikkahub/892355/script.py", "/srv/rikkahub/892355/chart.png"),
            fallback,
        )
    }

    @Test
    fun `resolveWorkspaceFilePath handles absolute and relative paths`() {
        val layout = WorkspaceLayout(
            workspaceDir = "/srv/rikkahub/892355",
            writableRoots = listOf("/srv/rikkahub/892355"),
        )
        assertEquals(
            "/srv/rikkahub/892355/out.xlsx",
            resolveWorkspaceFilePath("/srv/rikkahub/892355/out.xlsx", layout, null),
        )
        assertEquals(
            "/srv/rikkahub/892355/out.xlsx",
            resolveWorkspaceFilePath("./out.xlsx", layout, null),
        )
        assertEquals(
            "/srv/rikkahub/892355/sub/out.xlsx",
            resolveWorkspaceFilePath("out.xlsx", layout, "sub"),
        )
    }

    @Test
    fun `sanitizeDeliveredFileName cleans path traversal and control characters`() {
        assertEquals("report.xlsx", sanitizeDeliveredFileName(null, "/srv/rikkahub/892355/report.xlsx"))
        assertEquals("季度报表.xlsx", sanitizeDeliveredFileName("../foo/季度报表.xlsx", "/a/b.xlsx"))
        assertEquals("file", sanitizeDeliveredFileName("..", "/a/"))
    }

    @Test
    fun `resolveMimeType and isRasterImageFile classify common types`() {
        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            resolveMimeType("report.xlsx", "application/octet-stream"),
        )
        assertTrue(isRasterImageFile("chart.png", null))
        assertFalse(isRasterImageFile("vector.svg", "image/svg+xml"))
        assertFalse(isRasterImageFile("report.xlsx", null))
    }
}
