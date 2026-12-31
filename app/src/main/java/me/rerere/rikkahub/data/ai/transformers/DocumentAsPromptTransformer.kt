package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "DocumentAsPromptTransformer"

/** SSH 工作区单连接通道上限为 6，预留余量后将多附件并发上传限制为 4 路 */
private const val MAX_CONCURRENT_SSH_UPLOADS = 4

internal const val MAX_INLINE_DOCUMENT_CHARS = 32 * 1024

/**
 * 没有可读的工作区路径时，模型拿不到原文件，被截掉的中间部分就彻底丢了，
 * 所以放宽到更大的上限，只挡住极端大的抽取结果
 */
internal const val MAX_INLINE_DOCUMENT_CHARS_WITHOUT_WORKSPACE = 256 * 1024
private const val INLINE_DOCUMENT_HEAD_RATIO = 3

/**
 * 大文档只把首尾摘录放进上下文，避免一次上传把上下文直接撑满。
 * 完整原文仍在工作区上传目录里，需要时由模型用工作区工具或 OCR 按需读取。
 */
internal fun boundDocumentExtraction(
    content: String,
    workspacePath: String?,
    maxChars: Int = MAX_INLINE_DOCUMENT_CHARS,
): String {
    if (content.length <= maxChars) return content
    val headChars = maxChars * INLINE_DOCUMENT_HEAD_RATIO / 4
    val tailChars = maxChars - headChars
    val omitted = content.length - maxChars
    val readHint = workspacePath
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { "Full original: $it (read with workspace tools or OCR)." }
        ?: "Full original is not available in the workspace."
    val marker = "\n\n[Extracted text truncated: ${content.length} chars total, $omitted omitted. $readHint]\n\n"
    return buildString {
        append(content, 0, headChars)
        append(marker)
        append(content, content.length - tailChars, content.length)
    }
}

/**
 * 处理用户上传的文档与图片附件：
 * - 本地 PRoot 工作区：`filesDir/upload` 已挂载到 `/upload`，直接注入 `/upload/<文件名>` 路径
 * - SSH 远程工作区：通过 SFTP 幂等上传到 `<remoteDir>/uploads/<文件名>`，注入真实远程绝对路径，
 *   让模型可以直接把路径传给工作区脚本或同机部署的 MCP 工具（如 PaddleOCR）
 */
class DocumentAsPromptTransformer(
    private val isSshWorkspace: suspend (workspaceId: String) -> Boolean = { false },
    private val syncFileToSsh: suspend (workspaceId: String, file: File) -> String? = { _, _ -> null },
) : MessageLocalTransformer {

    constructor(workspaceRepository: WorkspaceRepository) : this(
        isSshWorkspace = { id -> workspaceRepository.getById(id)?.isSsh() == true },
        syncFileToSsh = { id, file -> workspaceRepository.syncChatUploadToSsh(id, file) },
    )

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = transformMessages(
        workspaceId = ctx.assistant.workspaceId?.toString(),
        messages = messages,
        processingStatus = ctx.processingStatus,
    )

    internal suspend fun transformMessages(
        workspaceId: String?,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            val sshWorkspace = workspaceId != null && runCatching { isSshWorkspace(workspaceId) }.getOrDefault(false)
            // 先收集并去重所有待同步到 SSH 的本地文件，受控并发上传并展示实时进度，避免多图/多文档串行等待拉长首字延迟
            val sshRemotePaths: Map<String, String> = if (sshWorkspace && workspaceId != null) {
                val uniqueFiles = LinkedHashMap<String, File>()
                for (message in messages) {
                    for (part in message.parts) {
                        val url = when (part) {
                            is UIMessagePart.Document -> part.url
                            is UIMessagePart.Image -> part.url.takeIf { it.startsWith("file:") }
                            else -> null
                        } ?: continue
                        val localFile = resolveLocalFile(url)?.takeIf { it.isFile } ?: continue
                        uniqueFiles.putIfAbsent(localFile.absolutePath, localFile)
                    }
                }
                if (uniqueFiles.isNotEmpty()) {
                    uploadFilesToSshConcurrently(
                        workspaceId = workspaceId,
                        files = uniqueFiles.values.toList(),
                        processingStatus = processingStatus,
                    )
                } else {
                    emptyMap()
                }
            } else {
                emptyMap()
            }

            messages.map { message ->
                val documents = message.parts.filterIsInstance<UIMessagePart.Document>()
                val localImages = if (sshWorkspace) {
                    message.parts.filterIsInstance<UIMessagePart.Image>()
                        .filter { it.url.startsWith("file:") }
                } else {
                    emptyList()
                }
                if (documents.isEmpty() && localImages.isEmpty()) {
                    return@map message
                }

                val updatedParts = message.parts.toMutableList()

                if (documents.isNotEmpty()) {
                    documents.forEach { document ->
                        val localFile = resolveLocalFile(document.url)
                        // 没挂工作区时 /upload 不可读，不能把它当成能按需读取的原文路径
                        val path = if (workspaceId == null) {
                            null
                        } else {
                            resolveWorkspacePath(
                                sshWorkspace = sshWorkspace,
                                localFile = localFile,
                                sshRemotePaths = sshRemotePaths,
                            )
                        }
                        val content = readDocumentContent(document, localFile, path)
                        val boundedContent = boundDocumentExtraction(
                            content = content,
                            workspacePath = path,
                            maxChars = if (path.isNullOrBlank()) {
                                MAX_INLINE_DOCUMENT_CHARS_WITHOUT_WORKSPACE
                            } else {
                                MAX_INLINE_DOCUMENT_CHARS
                            },
                        )
                        val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                        val prompt = """
                            <UploadFile name="${document.fileName}"$pathAttr>
                            ```
                            $boundedContent
                            ```
                            </UploadFile>
                        """.trimIndent()
                        updatedParts.add(0, UIMessagePart.Text(prompt))
                    }
                }

                // SSH 工作区：把用户上传的图片也同步到远程 uploads/，附上绝对路径便于 OCR MCP 或脚本读取
                if (localImages.isNotEmpty() && workspaceId != null) {
                    val imageHints = buildList {
                        for (image in localImages) {
                            val localFile = resolveLocalFile(image.url) ?: continue
                            val remotePath = sshRemotePaths[localFile.absolutePath] ?: continue
                            add("<UploadImage path=\"$remotePath\" />")
                        }
                    }
                    if (imageHints.isNotEmpty()) {
                        updatedParts.add(UIMessagePart.Text(imageHints.joinToString("\n")))
                    }
                }

                message.copy(parts = updatedParts)
            }
        }
    }

    private suspend fun uploadFilesToSshConcurrently(
        workspaceId: String,
        files: List<File>,
        processingStatus: MutableStateFlow<String?>,
    ): Map<String, String> {
        val total = files.size
        val completed = AtomicInteger(0)
        fun updateProgress(done: Int) {
            processingStatus.value = if (total == 1) {
                "正在上传文件到工作区..."
            } else {
                "正在上传文件到工作区 ($done/$total)..."
            }
        }
        updateProgress(0)
        return try {
            val semaphore = Semaphore(MAX_CONCURRENT_SSH_UPLOADS)
            coroutineScope {
                files.map { file ->
                    async {
                        semaphore.withPermit {
                            val remotePath = runCatching { syncFileToSsh(workspaceId, file) }
                                .onFailure {
                                    runCatching {
                                        Log.w(TAG, "Failed to sync ${file.name} to SSH workspace", it)
                                    }
                                }
                                .getOrNull()
                            updateProgress(completed.incrementAndGet())
                            remotePath?.let { file.absolutePath to it }
                        }
                    }
                }.awaitAll().filterNotNull().toMap()
            }
        } finally {
            processingStatus.value = null
        }
    }

    private fun resolveWorkspacePath(
        sshWorkspace: Boolean,
        localFile: File?,
        sshRemotePaths: Map<String, String>,
    ): String? {
        if (localFile == null || !localFile.isFile) return null
        if (sshWorkspace) {
            return sshRemotePaths[localFile.absolutePath]
        }
        // 本地 PRoot 工作区：上传文件保存在 filesDir/upload 下，挂载到工作区的 /upload
        if (localFile.parentFile?.name != "upload") return null
        return "/upload/${localFile.name}"
    }

    private fun resolveLocalFile(url: String): File? {
        if (!url.startsWith("file:")) return null
        return runCatching { File(URI(url)) }.getOrNull()
    }

    private fun parsePdfAsText(file: File): String = PdfParser.parserPdf(file)

    private fun parseDocxAsText(file: File): String = DocxParser.parse(file)

    private fun parsePptxAsText(file: File): String = PptxParser.parse(file)

    private fun parseEpubAsText(file: File): String = EpubParser.parse(file)

    private fun readDocumentContent(
        document: UIMessagePart.Document,
        file: File?,
        workspacePath: String?,
    ): String {
        if (file == null) return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) return "[ERROR, file not found: ${document.fileName}]"
        return runCatching {
            when (document.mime) {
                "application/pdf" -> {
                    val extracted = parsePdfAsText(file)
                    if (extracted.isBlank() && workspacePath != null) {
                        "[未提取到内嵌文字（可能是扫描件/图片型 PDF）。原始文件已同步至工作区 $workspacePath，请使用 OCR MCP 或工作区工具读取。]"
                    } else {
                        extracted
                    }
                }

                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> {
                    if (isLikelyBinary(document, file)) {
                        if (workspacePath != null) {
                            "[二进制文件（${document.mime}，${file.length()} 字节），原始文件已同步至工作区 $workspacePath，请使用工作区工具或 MCP 工具读取。]"
                        } else {
                            "[二进制文件（${document.mime}，${file.length()} 字节），不支持直接作为纯文本展开。]"
                        }
                    } else {
                        file.readText()
                    }
                }
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }

    private fun isLikelyBinary(document: UIMessagePart.Document, file: File): Boolean {
        val mime = document.mime.lowercase()
        if (mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/")) return true
        val ext = document.fileName.substringAfterLast('.', "").lowercase()
        if (ext in BINARY_EXTENSIONS) return true
        // 抽样前 4KB，含 NUL 字节基本可判定为二进制文件，避免把乱码塞进提示词
        val sample = ByteArray(4096)
        val read = file.inputStream().use { it.read(sample) }
        for (i in 0 until read) {
            if (sample[i].toInt() == 0) return true
        }
        return false
    }

    private companion object {
        val BINARY_EXTENSIONS = setOf(
            "xlsx", "xls", "xlsm", "xlsb", "doc", "ppt", "zip", "gz", "tar", "rar", "7z",
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "ico",
            "mp3", "wav", "m4a", "mp4", "mov", "avi", "apk", "exe", "bin", "sqlite", "db",
        )
    }
}
