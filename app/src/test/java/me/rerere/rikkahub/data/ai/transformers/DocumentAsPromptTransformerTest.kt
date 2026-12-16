package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentAsPromptTransformerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ssh workspace syncs document and image and injects remote absolute paths`() = runTest {
        val uploadDir = tempFolder.newFolder("upload")
        val xlsxFile = uploadDir.resolve("abc123.xlsx").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01))
        }
        val imgFile = uploadDir.resolve("def456.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        }

        val synced = mutableListOf<String>()
        val transformer = DocumentAsPromptTransformer(
            isSshWorkspace = { true },
            syncFileToSsh = { _, file ->
                synced += file.name
                "/srv/rikkahub/892355/uploads/${file.name}"
            },
        )

        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(
                    url = xlsxFile.toURI().toString(),
                    fileName = "财务报表.xlsx",
                    mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                ),
                UIMessagePart.Image(url = imgFile.toURI().toString()),
                UIMessagePart.Text("帮我识别这张发票并整理表格"),
            ),
        )

        val result = transformer.transformMessages("ws-ssh", listOf(message)).single()
        assertEquals(listOf("abc123.xlsx", "def456.jpg"), synced)

        val texts = result.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        val docPrompt = texts.first { it.contains("<UploadFile") }
        assertTrue(docPrompt.contains("""name="财务报表.xlsx""""))
        assertTrue(docPrompt.contains("""path="/srv/rikkahub/892355/uploads/abc123.xlsx""""))
        assertTrue(docPrompt.contains("二进制文件"))
        assertFalse(docPrompt.contains("PK"))

        assertTrue(texts.any { it.contains("""<UploadImage path="/srv/rikkahub/892355/uploads/def456.jpg" />""") })
        // 原始图片 part 保留，多模态模型仍可直接看到图片
        assertEquals(1, result.parts.filterIsInstance<UIMessagePart.Image>().size)
    }

    @Test
    fun `local workspace keeps proot upload path without ssh sync`() = runTest {
        val uploadDir = tempFolder.newFolder("upload")
        val txtFile = uploadDir.resolve("note.txt").apply {
            writeText("hello workspace")
        }

        var syncCalled = false
        val transformer = DocumentAsPromptTransformer(
            isSshWorkspace = { false },
            syncFileToSsh = { _, _ ->
                syncCalled = true
                null
            },
        )

        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(
                    url = txtFile.toURI().toString(),
                    fileName = "note.txt",
                    mime = "text/plain",
                ),
            ),
        )

        val result = transformer.transformMessages("ws-local", listOf(message)).single()
        assertFalse(syncCalled)
        val docPrompt = result.parts.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(docPrompt.contains("""path="/upload/note.txt""""))
        assertTrue(docPrompt.contains("hello workspace"))
    }

    @Test
    fun `large extracted document is bounded and keeps the workspace path for on-demand reading`() = runTest {
        val uploadDir = tempFolder.newFolder("upload")
        val original = buildString {
            append("START_OF_DOCUMENT\n")
            append("a".repeat(50_000))
            append("\nMIDDLE_SENTINEL\n")
            append("b".repeat(50_000))
            append("\nEND_OF_DOCUMENT")
        }
        val txtFile = uploadDir.resolve("large.txt").apply { writeText(original) }
        val transformer = DocumentAsPromptTransformer(isSshWorkspace = { false })
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(
                    url = txtFile.toURI().toString(),
                    fileName = "large.txt",
                    mime = "text/plain",
                ),
            ),
        )

        val docPrompt = transformer.transformMessages("ws-local", listOf(message))
            .single()
            .parts
            .filterIsInstance<UIMessagePart.Text>()
            .single()
            .text

        assertTrue(docPrompt.contains("START_OF_DOCUMENT"))
        assertTrue(docPrompt.contains("END_OF_DOCUMENT"))
        assertFalse(docPrompt.contains("MIDDLE_SENTINEL"))
        assertTrue(docPrompt.contains("Extracted text truncated: ${original.length} chars total"))
        assertTrue(docPrompt.contains("Full original: /upload/large.txt"))
        assertTrue(docPrompt.length < MAX_INLINE_DOCUMENT_CHARS + 1_000)
    }

    @Test
    fun `without a workspace the document is not cut at the workspace limit and claims no path`() = runTest {
        val uploadDir = tempFolder.newFolder("upload")
        val original = buildString {
            append("START_OF_DOCUMENT\n")
            append("a".repeat(50_000))
            append("\nMIDDLE_SENTINEL\n")
            append("b".repeat(50_000))
            append("\nEND_OF_DOCUMENT")
        }
        val txtFile = uploadDir.resolve("large.txt").apply { writeText(original) }
        val transformer = DocumentAsPromptTransformer(isSshWorkspace = { false })
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(
                    url = txtFile.toURI().toString(),
                    fileName = "large.txt",
                    mime = "text/plain",
                ),
            ),
        )

        val docPrompt = transformer.transformMessages(null, listOf(message))
            .single()
            .parts
            .filterIsInstance<UIMessagePart.Text>()
            .single()
            .text

        assertTrue(docPrompt.contains("MIDDLE_SENTINEL"))
        assertFalse(docPrompt.contains("path="))
        assertFalse(docPrompt.contains("Extracted text truncated"))
    }

    @Test
    fun `without a workspace extreme documents are still bounded`() {
        val content = "x".repeat(MAX_INLINE_DOCUMENT_CHARS_WITHOUT_WORKSPACE + 10_000)
        val bounded = boundDocumentExtraction(
            content = content,
            workspacePath = null,
            maxChars = MAX_INLINE_DOCUMENT_CHARS_WITHOUT_WORKSPACE,
        )
        assertTrue(bounded.contains("Full original is not available"))
        assertTrue(bounded.length < MAX_INLINE_DOCUMENT_CHARS_WITHOUT_WORKSPACE + 1_000)
    }
}
