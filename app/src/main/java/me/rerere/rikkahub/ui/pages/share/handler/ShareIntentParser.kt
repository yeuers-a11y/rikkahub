package me.rerere.rikkahub.ui.pages.share.handler

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import me.rerere.rikkahub.utils.isAllowedFileType

/**
 * 从系统分享 /「用其他应用打开」Intent 中解析出的内容。
 */
data class IncomingShareContent(
    val text: String = "",
    val uris: List<Uri> = emptyList(),
)

/**
 * 外部传入附件在聊天输入框中对应的部件分类。
 */
enum class IncomingAttachmentKind {
    IMAGE,
    VIDEO,
    AUDIO,
    DOCUMENT,
    UNSUPPORTED,
}

/**
 * 统一解析 `ACTION_SEND`、`ACTION_SEND_MULTIPLE`、`ACTION_PROCESS_TEXT` 以及面向本地/内容文件的 `ACTION_VIEW`。
 *
 * 注意：Android 规范中 `Intent.EXTRA_STREAM` 是 `Parcelable`（`Uri`）而非 `String`，
 * 旧代码用 `getStringExtra` 在真实微信/相册/文件管理器分享场景下始终拿到 null；
 * 这里优先读 `Parcelable`，同时兜底 `clipData` 和字符串 extra 以兼容测试或旧调用方。
 */
fun extractIncomingShare(intent: Intent): IncomingShareContent? = when (intent.action) {
    Intent.ACTION_SEND -> {
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: ""
        val uris = buildList {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::add)
            if (isEmpty()) {
                intent.getStringExtra(Intent.EXTRA_STREAM)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { add(it.toUri()) }
            }
            if (isEmpty()) {
                addAll(extractClipDataUris(intent))
            }
        }.distinct()
        IncomingShareContent(text = text, uris = uris)
            .takeIf { it.text.isNotBlank() || it.uris.isNotEmpty() }
    }

    Intent.ACTION_SEND_MULTIPLE -> {
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getStringArrayListExtra(Intent.EXTRA_TEXT)
                ?.filter { it.isNotBlank() }
                ?.joinToString("\n")
            ?: ""
        val uris = buildList {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.let(::addAll)
            if (isEmpty()) {
                addAll(extractClipDataUris(intent))
            }
        }.distinct()
        IncomingShareContent(text = text, uris = uris)
            .takeIf { it.text.isNotBlank() || it.uris.isNotEmpty() }
    }

    Intent.ACTION_VIEW -> {
        val uri = intent.data
        // 仅承接 content:// 和 file:// 本地/内容文件，不拦截 http/https 网页链接
        if (uri != null && (uri.scheme == "content" || uri.scheme == "file")) {
            IncomingShareContent(uris = listOf(uri))
        } else {
            null
        }
    }

    Intent.ACTION_PROCESS_TEXT -> {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
        IncomingShareContent(text = text).takeIf { it.text.isNotBlank() }
    }

    else -> null
}

private fun extractClipDataUris(intent: Intent): List<Uri> {
    val clipData = intent.clipData ?: return emptyList()
    return buildList {
        for (i in 0 until clipData.itemCount) {
            clipData.getItemAt(i).uri?.let(::add)
        }
    }
}

/**
 * 依据文件名与 MIME 判定外部传入附件应该以图片、音视频还是文档芯片载入输入框。
 */
fun classifyIncomingAttachment(
    fileName: String,
    mimeType: String?,
): IncomingAttachmentKind {
    val normalizedMime = mimeType
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase()
        .orEmpty()
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when {
        normalizedMime.startsWith("image/") || ext in IMAGE_EXTENSIONS -> IncomingAttachmentKind.IMAGE
        normalizedMime.startsWith("video/") -> IncomingAttachmentKind.VIDEO
        normalizedMime.startsWith("audio/") -> IncomingAttachmentKind.AUDIO
        isAllowedFileType(fileName, normalizedMime.ifEmpty { "application/octet-stream" }) ->
            IncomingAttachmentKind.DOCUMENT

        else -> IncomingAttachmentKind.UNSUPPORTED
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif",
)
