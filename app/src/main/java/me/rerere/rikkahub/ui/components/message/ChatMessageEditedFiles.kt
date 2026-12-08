package me.rerere.rikkahub.ui.components.message

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.CODE_EXECUTE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.WORKSPACE_SEND_FILE_TOOL_NAME
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.richtext.ChatReplyImage
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject
import java.io.File
import java.net.URLDecoder

private const val DEFAULT_VISIBLE_COUNT = 3
private val WORKSPACE_FILE_TOOL_NAMES = setOf("workspace_write_file", "workspace_edit_file")
private val RASTER_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif")

private val FALLBACK_MIME_TYPES = mapOf(
    "pdf" to "application/pdf",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "csv" to "text/csv",
    "tsv" to "text/tab-separated-values",
    "md" to "text/markdown",
    "markdown" to "text/markdown",
    "txt" to "text/plain",
    "json" to "application/json",
    "xml" to "application/xml",
    "yaml" to "text/yaml",
    "yml" to "text/yaml",
    "html" to "text/html",
    "htm" to "text/html",
    "zip" to "application/zip",
    "gz" to "application/gzip",
    "tar" to "application/x-tar",
    "7z" to "application/x-7z-compressed",
    "rar" to "application/vnd.rar",
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "webp" to "image/webp",
    "gif" to "image/gif",
    "svg" to "image/svg+xml",
    "mp3" to "audio/mpeg",
    "wav" to "audio/wav",
    "mp4" to "video/mp4",
)

internal data class DeliveredWorkspaceFile(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long?,
    val localUri: String?,
    val workspacePath: String?,
)

internal fun extractDeliveredWorkspaceFile(tool: UIMessagePart.Tool): DeliveredWorkspaceFile {
    val doc = tool.output.filterIsInstance<UIMessagePart.Document>().firstOrNull()
    val outputJson = runCatching {
        val text = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        JsonInstant.parseToJsonElement(text) as? JsonObject
    }.getOrNull()
    val inputJson = tool.inputAsJson() as? JsonObject

    val workspacePath = outputJson?.get("path")?.jsonPrimitive?.contentOrNull
        ?: inputJson?.get("path")?.jsonPrimitive?.contentOrNull
    val fileName = doc?.fileName?.takeIf { it.isNotBlank() }
        ?: outputJson?.get("fileName")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: inputJson?.get("filename")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: workspacePath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: "file"
    val rawMime = doc?.mime?.takeIf { it.isNotBlank() }
        ?: outputJson?.get("mimeType")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    val mimeType = resolveMimeType(fileName, rawMime)
    val sizeBytes = outputJson?.get("sizeBytes")?.jsonPrimitive?.longOrNull
    return DeliveredWorkspaceFile(
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        localUri = doc?.url?.takeIf { it.isNotBlank() },
        workspacePath = workspacePath,
    )
}

internal fun resolveMimeType(fileName: String, declaredMime: String? = null): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    if (!declaredMime.isNullOrBlank() && declaredMime != "application/octet-stream" && declaredMime != "*/*") {
        return declaredMime
    }
    if (ext.isNotEmpty()) {
        FALLBACK_MIME_TYPES[ext]?.let { return it }
        runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
    }
    return declaredMime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
}

internal fun isRasterImageFile(fileName: String, mimeType: String?): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    if (ext in RASTER_IMAGE_EXTENSIONS) return true
    val mime = mimeType?.lowercase().orEmpty()
    return mime.startsWith("image/") && mime != "image/svg+xml"
}

/**
 * 汇总需要以底部胶囊展示的工作区文件（兜底机制）：
 * 1. workspace_write_file / workspace_edit_file 写入过的文件
 * 2. 助手正文中直接提到的工作区文件路径（兼容模型忘记调用 workspace_send_file 或历史消息）
 * 已通过 workspace_send_file 内联展示过的文件会自动去重，避免重复显示。
 */
internal fun collectFallbackWorkspaceFilePaths(
    parts: List<UIMessagePart>,
    workspaceDir: String?,
): List<String> {
    val deliveredPaths = buildSet {
        parts.filterIsInstance<UIMessagePart.Tool>()
            .filter { it.toolName == WORKSPACE_SEND_FILE_TOOL_NAME && it.isExecuted }
            .mapNotNull { tool -> extractDeliveredWorkspaceFile(tool).workspacePath?.normalizeSlashes() }
            .forEach { add(it) }

        parts.filterIsInstance<UIMessagePart.Tool>()
            .filter { it.toolName == CODE_EXECUTE_TOOL_NAME && it.isExecuted }
            .forEach { tool ->
                val text = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                val root = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull()
                val emitted = root?.get("emittedFiles") as? JsonArray
                emitted?.forEach { elem ->
                    (elem as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull?.normalizeSlashes()?.let { add(it) }
                }
            }
    }

    val result = LinkedHashSet<String>()

    parts.filterIsInstance<UIMessagePart.Tool>()
        .filter { it.toolName in WORKSPACE_FILE_TOOL_NAMES && it.isExecuted }
        .mapNotNull { tool ->
            (tool.inputAsJson() as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull?.normalizeSlashes()
        }
        .forEach { path ->
            if (path !in deliveredPaths) result.add(path)
        }

    if (!workspaceDir.isNullOrBlank()) {
        parts.filterIsInstance<UIMessagePart.Text>()
            .forEach { textPart ->
                extractWorkspaceFilePathsFromText(textPart.text, workspaceDir).forEach { path ->
                    if (path !in deliveredPaths) result.add(path)
                }
            }
    }

    return result.toList()
}

private val MARKDOWN_LINK_REGEX = Regex("""\[[^\]]*]\(([^)\n]+)\)""")
private val BACKTICK_SPAN_REGEX = Regex("""`([^`\n]+)`""")
private val TRAILING_PATH_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '*', '_', '~', ')', ']', '}', '>', '"', '\'')

/**
 * 从助手回复文本中提取位于 [workspaceDir] 下的工作区文件路径。
 * 排除目录本身、根路径 `/` 以及用户自己上传的 `uploads/` 子目录，尽量减少误判。
 */
internal fun extractWorkspaceFilePathsFromText(text: String, workspaceDir: String): List<String> {
    val root = workspaceDir.replace('\\', '/').trim().trimEnd('/')
    // 根目录 "/" 范围过大，不做正文提取，避免把 URL 或普通斜杠误判为文件
    if (root.isEmpty() || !root.startsWith("/")) return emptyList()

    val prefix = "$root/"
    val found = LinkedHashSet<String>()

    fun tryAdd(raw: String) {
        val cleaned = cleanCandidateWorkspacePath(raw, prefix) ?: return
        found.add(cleaned)
    }

    // 1. Markdown 链接里的路径，支持 URL 编码的空格与中文；匹配后抹除，避免后续正则重复切分
    val afterLinks = MARKDOWN_LINK_REGEX.replace(text) { match ->
        val rawDest = match.groupValues[1].trim().removePrefix("<").removeSuffix(">")
        val withoutScheme = rawDest.removePrefix("file://")
        val decoded = runCatching { URLDecoder.decode(withoutScheme, Charsets.UTF_8.name()) }
            .getOrDefault(withoutScheme)
        if (decoded.startsWith(prefix)) {
            tryAdd(decoded)
            " "
        } else {
            match.value
        }
    }

    // 2. 行内代码反引号里的路径（支持文件名含空格）；匹配后抹除，避免被空白符截断
    val afterBackticks = BACKTICK_SPAN_REGEX.replace(afterLinks) { match ->
        val content = match.groupValues[1].trim()
        if (content.startsWith(prefix)) {
            tryAdd(content)
            " "
        } else {
            match.value
        }
    }

    // 3. 普通正文里的工作区路径
    val plainRegex = Regex(
        Regex.escape(root) + """/[^\s`"'<>()\[\]{}（）【】「」《》，。；：！？、]+"""
    )
    plainRegex.findAll(afterBackticks).forEach { match ->
        tryAdd(match.value)
    }

    return found.toList()
}

private fun cleanCandidateWorkspacePath(raw: String, requiredPrefix: String): String? {
    var path = raw.replace('\\', '/').trim()
    path = path.substringBefore('?').substringBefore('#')
    while (path.isNotEmpty() && path.last() in TRAILING_PATH_PUNCTUATION) {
        path = path.dropLast(1)
    }
    path = path.normalizeSlashes()
    if (!path.startsWith(requiredPrefix)) return null
    if (path.endsWith("/")) return null
    // 跳过 SSH 同步上去的用户原始上传目录
    if (path.startsWith("${requiredPrefix}uploads/")) return null

    val name = path.substringAfterLast('/')
    if (name.isBlank() || name == "." || name == "..") return null
    val ext = name.substringAfterLast('.', "")
    // 要求带合法扩展名，过滤掉目录路径（如 /srv/rikkahub/892355/output）
    if (ext.isEmpty() || ext == name || ext.length !in 1..12 || !ext.all { it.isLetterOrDigit() }) {
        return null
    }
    return path
}

private fun String.normalizeSlashes(): String = replace(Regex("/+"), "/")

/**
 * 助手通过 `workspace_send_file` 主动交付的文件卡片，直接内联渲染在消息正文中。
 * 图片展示内联缩略图预览，其余文件展示带打开/保存/分享操作的 Expressive 卡片。
 */
@Composable
internal fun DeliveredWorkspaceFileCard(
    tool: UIMessagePart.Tool,
    workspaceId: String?,
    modifier: Modifier = Modifier,
) {
    val fileInfo = remember(tool) { extractDeliveredWorkspaceFile(tool) }
    DeliveredWorkspaceFileCard(
        fileInfo = fileInfo,
        workspaceId = workspaceId,
        modifier = modifier,
    )
}

@Composable
internal fun DeliveredWorkspaceFileCard(
    fileInfo: DeliveredWorkspaceFile,
    workspaceId: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val workspaceRepository: WorkspaceRepository = koinInject()

    var busy by remember { mutableStateOf(false) }
    var previewImagePath by remember { mutableStateOf<String?>(null) }

    val localFile = remember(fileInfo.localUri) {
        fileInfo.localUri?.takeIf { it.startsWith("file:") }?.let { uri ->
            runCatching { uri.toUri().toFile() }.getOrNull()?.takeIf { it.isFile }
        }
    }
    val displaySize = fileInfo.sizeBytes ?: localFile?.length()
    val isImage = remember(fileInfo.fileName, fileInfo.mimeType) {
        isRasterImageFile(fileInfo.fileName, fileInfo.mimeType)
    }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            runCatching {
                exportWorkspaceFileToUri(
                    context = context,
                    targetUri = uri,
                    workspaceRepository = workspaceRepository,
                    workspaceId = workspaceId,
                    localUri = fileInfo.localUri,
                    workspacePath = fileInfo.workspacePath,
                )
            }.onSuccess {
                toaster.show("已保存 ${fileInfo.fileName}", type = ToastType.Success)
            }.onFailure { error ->
                toaster.show("保存失败: ${error.message ?: "无法读取文件"}", type = ToastType.Error)
            }
            busy = false
        }
    }

    fun openFile() {
        if (busy) return
        scope.launch {
            busy = true
            runCatching {
                if (isImage) {
                    val imageFile = localFile ?: materializeWorkspaceFile(
                        context = context,
                        workspaceRepository = workspaceRepository,
                        workspaceId = workspaceId,
                        fileName = fileInfo.fileName,
                        localUri = fileInfo.localUri,
                        workspacePath = fileInfo.workspacePath,
                    )
                    previewImagePath = imageFile.absolutePath
                } else {
                    val staged = materializeWorkspaceFile(
                        context = context,
                        workspaceRepository = workspaceRepository,
                        workspaceId = workspaceId,
                        fileName = fileInfo.fileName,
                        localUri = fileInfo.localUri,
                        workspacePath = fileInfo.workspacePath,
                    )
                    context.openStagedFile(staged, fileInfo.mimeType)
                }
            }.onFailure { error ->
                val message = if (error is ActivityNotFoundException) {
                    "未找到可打开此文件的应用，可先保存或分享"
                } else {
                    "打开失败: ${error.message ?: "无法获取文件"}"
                }
                toaster.show(message, type = ToastType.Error)
            }
            busy = false
        }
    }

    fun shareFile() {
        if (busy) return
        scope.launch {
            busy = true
            runCatching {
                val staged = materializeWorkspaceFile(
                    context = context,
                    workspaceRepository = workspaceRepository,
                    workspaceId = workspaceId,
                    fileName = fileInfo.fileName,
                    localUri = fileInfo.localUri,
                    workspacePath = fileInfo.workspacePath,
                )
                context.shareStagedFile(staged, fileInfo.fileName, fileInfo.mimeType)
            }.onFailure { error ->
                toaster.show("分享失败: ${error.message ?: "无法获取文件"}", type = ToastType.Error)
            }
            busy = false
        }
    }

    val extLabel = remember(fileInfo.fileName) {
        fileInfo.fileName.substringAfterLast('.', "").uppercase().takeIf { it.isNotBlank() && it != fileInfo.fileName.uppercase() }
    }
    val subtitle = remember(displaySize, extLabel) {
        listOfNotNull(
            displaySize?.fileSizeToString(),
            extLabel,
        ).joinToString(" · ")
    }

    // 图片文件不包在卡片内，直接圆角占满聊天回复宽度展示（点击仍可进入全屏预览与保存），并接入 1 秒等高加载铺垫
    if (isImage && localFile != null) {
        ChatReplyImage(
            model = localFile.absolutePath,
            contentDescription = fileInfo.fileName,
            revealKey = "ws-img:${localFile.absolutePath}",
            modifier = modifier,
        )
        return
    }

    Surface(
        onClick = { openFile() },
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 360.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    } else {
                        WorkspaceFileTypeIcon(
                            fileName = fileInfo.fileName,
                            mimeType = fileInfo.mimeType,
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = fileInfo.fileName,
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (isImage && localFile != null) {
                    IconButton(
                        onClick = { saveLauncher.launch(fileInfo.fileName) },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Download04,
                            contentDescription = "保存",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { shareFile() },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Share08,
                            contentDescription = stringResource(R.string.common_share),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            if (!isImage || localFile == null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FilledTonalButton(
                        onClick = { openFile() },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.FileView,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("打开", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { saveLauncher.launch(fileInfo.fileName) },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Download04,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("保存", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { shareFile() },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Share08,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.common_share), maxLines = 1)
                    }
                }
            }
        }
    }

    previewImagePath?.let { path ->
        ImagePreviewDialog(
            images = listOf(path),
            onDismissRequest = { previewImagePath = null },
        )
    }
}

@Composable
private fun WorkspaceFileTypeIcon(
    fileName: String,
    mimeType: String,
) {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    when {
        mimeType == "application/pdf" || ext == "pdf" -> {
            Icon(
                painter = painterResource(R.drawable.pdf),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }

        mimeType == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
            ext == "docx" || ext == "doc" -> {
            Icon(
                painter = painterResource(R.drawable.docx),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }

        isRasterImageFile(fileName, mimeType) -> {
            Icon(
                imageVector = HugeIcons.Image02,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }

        else -> {
            Icon(
                imageVector = HugeIcons.File02,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditedFilesList(
    parts: List<UIMessagePart>,
    assistant: Assistant?,
    loading: Boolean = false,
) {
    val workspaceId = assistant?.workspaceId?.toString() ?: return
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaceDir by produceState(initialValue = MessageRenderCache.workspaceDirs[workspaceId], workspaceId) {
        val dir = runCatching { workspaceRepository.layout(workspaceId)?.workspaceDir }.getOrNull()
        if (dir != null) MessageRenderCache.workspaceDirs[workspaceId] = dir
        value = dir
    }
    // 要解析工具输出 JSON、扫描正文，滑回屏幕时复用；生成中 parts 每个分片都会变，不缓存
    val candidateFiles = remember(parts, workspaceDir, loading) {
        if (loading) {
            collectFallbackWorkspaceFilePaths(parts, workspaceDir)
        } else {
            MessageRenderCache.fallbackWorkspaceFiles.getOrPut(parts, workspaceDir) {
                collectFallbackWorkspaceFilePaths(parts, workspaceDir)
            }
        }
    }
    if (candidateFiles.isEmpty()) return

    var selectedPath by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val visibleFiles = if (expanded) candidateFiles else candidateFiles.take(DEFAULT_VISIBLE_COUNT)
    val hasMore = candidateFiles.size > DEFAULT_VISIBLE_COUNT

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        visibleFiles.forEach { path ->
            val fileName = remember(path) { path.substringAfterLast('/') }
            ChatMessageFileChip(
                text = fileName,
                onClick = { selectedPath = path },
                icon = {
                    Icon(
                        imageVector = HugeIcons.File02,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        if (hasMore && !expanded) {
            ChatMessageFileChip(
                text = "+${candidateFiles.size - DEFAULT_VISIBLE_COUNT}",
                onClick = { expanded = true },
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }

    selectedPath?.let { path ->
        WorkspaceFileActionSheet(
            workspaceId = workspaceId,
            workspacePath = path,
            onDismissRequest = { selectedPath = null },
        )
    }
}

/**
 * 工作区文件的通用操作弹窗：支持直接打开/预览、保存到本地、分享给其他应用。
 * 供底部回退文件胶囊和 Markdown 工作区路径链接共用。
 */
@Composable
internal fun WorkspaceFileActionSheet(
    workspaceId: String,
    workspacePath: String,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val workspaceRepository: WorkspaceRepository = koinInject()

    val fileName = remember(workspacePath) {
        workspacePath.substringAfterLast('/').ifBlank { "file" }
    }
    val mimeType = remember(fileName) { resolveMimeType(fileName) }
    val isImage = remember(fileName, mimeType) { isRasterImageFile(fileName, mimeType) }

    var busy by remember { mutableStateOf(false) }
    var previewImagePath by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            runCatching {
                exportWorkspaceFileToUri(
                    context = context,
                    targetUri = uri,
                    workspaceRepository = workspaceRepository,
                    workspaceId = workspaceId,
                    localUri = null,
                    workspacePath = workspacePath,
                )
            }.onSuccess {
                toaster.show("已保存 $fileName", type = ToastType.Success)
                onDismissRequest()
            }.onFailure { error ->
                toaster.show("保存失败: ${error.message ?: "无法读取文件"}", type = ToastType.Error)
            }
            busy = false
        }
    }

    if (previewImagePath != null) {
        ImagePreviewDialog(
            images = listOf(previewImagePath!!),
            onDismissRequest = {
                previewImagePath = null
                onDismissRequest()
            },
        )
        return
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismissRequest() },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = workspacePath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            Card(
                onClick = {
                    if (busy) return@Card
                    scope.launch {
                        busy = true
                        runCatching {
                            val staged = materializeWorkspaceFile(
                                context = context,
                                workspaceRepository = workspaceRepository,
                                workspaceId = workspaceId,
                                fileName = fileName,
                                localUri = null,
                                workspacePath = workspacePath,
                            )
                            if (isImage) {
                                previewImagePath = staged.absolutePath
                            } else {
                                context.openStagedFile(staged, mimeType)
                                onDismissRequest()
                            }
                        }.onFailure { error ->
                            val message = if (error is ActivityNotFoundException) {
                                "未找到可打开此文件的应用，可先保存或分享"
                            } else {
                                "打开失败: ${error.message ?: "无法获取文件"}"
                            }
                            toaster.show(message, type = ToastType.Error)
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.FileView,
                        contentDescription = null,
                        modifier = Modifier.padding(4.dp),
                    )
                    Text(
                        text = if (isImage) "预览图片" else "打开文件",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            Card(
                onClick = {
                    if (!busy) exportLauncher.launch(fileName)
                },
                enabled = !busy,
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Download04,
                        contentDescription = null,
                        modifier = Modifier.padding(4.dp),
                    )
                    Text(
                        text = "保存到本地",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            Card(
                onClick = {
                    if (busy) return@Card
                    scope.launch {
                        busy = true
                        runCatching {
                            val staged = materializeWorkspaceFile(
                                context = context,
                                workspaceRepository = workspaceRepository,
                                workspaceId = workspaceId,
                                fileName = fileName,
                                localUri = null,
                                workspacePath = workspacePath,
                            )
                            context.shareStagedFile(staged, fileName, mimeType)
                            onDismissRequest()
                        }.onFailure { error ->
                            toaster.show("分享失败: ${error.message ?: "无法获取文件"}", type = ToastType.Error)
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Share08,
                        contentDescription = null,
                        modifier = Modifier.padding(4.dp),
                    )
                    Text(
                        text = stringResource(R.string.common_share),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}

private suspend fun materializeWorkspaceFile(
    context: Context,
    workspaceRepository: WorkspaceRepository,
    workspaceId: String?,
    fileName: String,
    localUri: String?,
    workspacePath: String?,
): File = withContext(Dispatchers.IO) {
    val safeName = fileName.replace('\\', '/').substringAfterLast('/')
        .filterNot { it.isISOControl() }
        .trim()
        .ifBlank { "file" }
    val key = "${localUri.orEmpty()}|${workspaceId.orEmpty()}|${workspacePath.orEmpty()}"
    val bucket = key.hashCode().toUInt().toString(16)
    val dir = File(context.cacheDir, "workspace_share/$bucket").apply { mkdirs() }
    val staged = File(dir, safeName)

    val existingLocal = localUri?.takeIf { it.startsWith("file:") }?.let { uri ->
        runCatching { uri.toUri().toFile() }.getOrNull()?.takeIf { it.isFile }
    }
    if (existingLocal != null) {
        if (!staged.isFile || staged.length() != existingLocal.length() || staged.lastModified() < existingLocal.lastModified()) {
            existingLocal.copyTo(staged, overwrite = true)
        }
        return@withContext staged
    }

    require(!workspaceId.isNullOrBlank() && !workspacePath.isNullOrBlank()) {
        "文件已不存在"
    }
    val tmp = File(dir, "$safeName.tmp")
    try {
        tmp.outputStream().use { output ->
            workspaceRepository.exportAbsoluteFile(workspaceId, workspacePath, output)
        }
        if (staged.exists()) staged.delete()
        if (!tmp.renameTo(staged)) {
            tmp.copyTo(staged, overwrite = true)
            tmp.delete()
        }
    } catch (e: Throwable) {
        runCatching { tmp.delete() }
        throw e
    }
    staged
}

private suspend fun exportWorkspaceFileToUri(
    context: Context,
    targetUri: Uri,
    workspaceRepository: WorkspaceRepository,
    workspaceId: String?,
    localUri: String?,
    workspacePath: String?,
) = withContext(Dispatchers.IO) {
    val outputStream = context.contentResolver.openOutputStream(targetUri)
        ?: error("无法打开目标位置")
    val existingLocal = localUri?.takeIf { it.startsWith("file:") }?.let { uri ->
        runCatching { uri.toUri().toFile() }.getOrNull()?.takeIf { it.isFile }
    }
    outputStream.use { output ->
        if (existingLocal != null) {
            existingLocal.inputStream().use { input -> input.copyTo(output) }
        } else {
            require(!workspaceId.isNullOrBlank() && !workspacePath.isNullOrBlank()) {
                "文件已不存在"
            }
            workspaceRepository.exportAbsoluteFile(workspaceId, workspacePath, output)
        }
    }
}

private fun Context.openStagedFile(file: File, mimeType: String) {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(intent, null))
}

private fun Context.shareStagedFile(file: File, fileName: String, mimeType: String) {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, fileName)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(intent, null))
}
