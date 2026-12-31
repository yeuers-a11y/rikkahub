package me.rerere.rikkahub.utils

import me.rerere.rikkahub.ui.pages.share.handler.IncomingAttachmentKind
import me.rerere.rikkahub.ui.pages.share.handler.classifyIncomingAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUtilTest {
    @Test
    fun `allows agc camera configs as text documents`() {
        assertTrue(isAllowedFileType("camera-config.agc", "application/octet-stream"))
        assertTrue(isAllowedFileType("CAMERA-CONFIG.AGC", "application/octet-stream"))
    }

    @Test
    fun `allows office pdf and archive files even when system reports octet-stream`() {
        val officeFiles = listOf(
            "对账表.xlsx",
            "旧报表.xls",
            "含宏表格.xlsm",
            "合同.docx",
            "发票.pdf",
            "汇报.pptx",
            "凭证打包.zip",
            "归档.7z",
        )
        officeFiles.forEach { name ->
            assertTrue("$name should be allowed with octet-stream", isAllowedFileType(name, "application/octet-stream"))
            assertEquals(
                IncomingAttachmentKind.DOCUMENT,
                classifyIncomingAttachment(name, "application/octet-stream"),
            )
        }
        assertTrue(isAllowedFileType("notes.txt", "TEXT/PLAIN; charset=utf-8"))
    }

    @Test
    fun `classifies shared images media documents and unsupported binaries`() {
        assertEquals(
            IncomingAttachmentKind.IMAGE,
            classifyIncomingAttachment("receipt.jpg", "application/octet-stream")
        )
        assertEquals(IncomingAttachmentKind.IMAGE, classifyIncomingAttachment("photo", "image/webp"))
        assertEquals(IncomingAttachmentKind.VIDEO, classifyIncomingAttachment("clip.mp4", "video/mp4"))
        assertEquals(IncomingAttachmentKind.AUDIO, classifyIncomingAttachment("voice.m4a", "audio/mp4"))
        assertEquals(
            IncomingAttachmentKind.UNSUPPORTED,
            classifyIncomingAttachment("installer.apk", "application/octet-stream")
        )
    }

    @Test
    fun `still rejects unknown binary file types`() {
        assertFalse(isAllowedFileType("archive.unknown", "application/octet-stream"))
    }
}
