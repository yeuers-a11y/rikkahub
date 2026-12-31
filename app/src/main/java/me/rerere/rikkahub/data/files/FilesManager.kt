package me.rerere.rikkahub.data.files

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

data class ImportedChatFile(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
)

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
) {
    companion object {
        private const val TAG = "FilesManager"
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException("Cannot open input stream for $uri")
        input.use { source ->
            writeFileAtomically(target) { output ->
                source.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        writeFileAtomically(target) { it.write(bytes) }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    /**
     * 通过流式写入回调保存受管文件，避免大文件整块读入内存；写入失败时清理残留文件。
     */
    suspend fun saveManagedByWriter(
        folder: String,
        displayName: String,
        mimeType: String? = null,
        writer: suspend (OutputStream) -> Unit,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        writeFileAtomicallySuspending(target) { output ->
            writer(output)
        }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(target, displayName)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        writeFileAtomically(target) { it.write(text.toByteArray(Charsets.UTF_8)) }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    /**
     * 导入外部或本地附件到聊天上传目录，返回包含原始文件名与真实 MIME 的结果。
     * 若传入的已是 `filesDir/upload` 下的本地 `file://` URI（例如分享页预导入完成），则直接复用并还原元数据，避免重复写盘。
     */
    suspend fun importChatFiles(uris: List<Uri>): List<ImportedChatFile> = withContext(Dispatchers.IO) {
        val result = mutableListOf<ImportedChatFile>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val uploadDirCanonical = runCatching { dir.canonicalFile }.getOrDefault(dir)
        uris.forEach { uri ->
            runCatching {
                val existingLocal = if (uri.scheme == "file") {
                    runCatching { uri.toFile() }.getOrNull()?.takeIf { candidate ->
                        candidate.isFile && runCatching {
                            candidate.canonicalFile.path.startsWith("${uploadDirCanonical.path}${File.separator}")
                        }.getOrDefault(false)
                    }
                } else {
                    null
                }
                if (existingLocal != null) {
                    val relativePath = FileUtils.getRelativePathInFilesDir(context.filesDir, existingLocal)
                    val managed = relativePath?.let { repository.getByPath(it) }
                    val displayName = managed?.displayName?.takeIf { it.isNotBlank() } ?: existingLocal.name
                    val mimeType = managed?.mimeType?.takeIf { it.isNotBlank() }
                        ?: guessMimeType(existingLocal, displayName)
                    result.add(
                        ImportedChatFile(
                            uri = existingLocal.toUri(),
                            displayName = displayName,
                            mimeType = mimeType,
                        )
                    )
                    return@runCatching
                }

                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                val file = dir.resolve(fileName)
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                inputStream.use { input ->
                    writeFileAtomically(file) { output ->
                        input.copyTo(output)
                    }
                }
                val guessedMime = sourceMime?.takeIf {
                    it.isNotBlank() && it != "application/octet-stream"
                } ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                result.add(
                    ImportedChatFile(
                        uri = file.toUri(),
                        displayName = sourceName,
                        mimeType = guessedMime,
                    )
                )
            }.onFailure {
                it.printStackTrace()
                Log.e(TAG, "importChatFiles: Failed to import file from $uri", it)
                Logging.log(
                    TAG,
                    "importChatFiles: Failed to import file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        result
    }

    suspend fun createChatFilesByContents(uris: List<Uri>): List<Uri> =
        importChatFiles(uris).map { it.uri }

    suspend fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> = withContext(Dispatchers.IO) {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            val newUri = file.toUri()
            writeFileAtomically(file) { it.write(byteArray) }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            newUris.add(newUri)
        }
        newUris
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = createChatFilesByByteArrays(listOf(byteArray))
                                val savedUrls = urls.joinToString(", ")
                                Log.i(TAG, "convertBase64ImagePartToLocalFile: convert base64 img to $savedUrls")
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    fun deleteChatFiles(uris: List<Uri>) {
        appScope.launch(Dispatchers.IO) {
            deleteChatFilesOnIo(uris)
        }
    }

    /** 需要确认文件已经删除的调用方使用；UI 回调可继续使用非阻塞的 [deleteChatFiles]。 */
    suspend fun deleteChatFilesNow(uris: List<Uri>) = withContext(Dispatchers.IO) {
        deleteChatFilesOnIo(uris)
    }

    private suspend fun deleteChatFilesOnIo(uris: List<Uri>) {
        val files = uris.filter { it.toString().startsWith("file:") }.map { uri ->
            uri.toFile()
        }
        if (files.isEmpty()) return
        val relativePaths = files.mapNotNull(::getRelativePathInFilesDir).toSet()
        files.forEach { file ->
            runCatching { if (file.exists()) file.delete() }
                .onFailure { Log.w(TAG, "Failed to delete chat file: ${file.path}", it) }
        }
        if (relativePaths.isNotEmpty()) {
            runCatching { repository.deleteByPaths(relativePaths.toList()) }
                .onFailure { Log.w(TAG, "Failed to delete chat file records", it) }
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".l2s.") }
            ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    suspend fun createChatTextFile(text: String): UIMessagePart.Document = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        writeFileAtomically(file) { it.write(text.toByteArray(Charsets.UTF_8)) }
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve("images")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun createImageFileFromBase64(base64Data: String, filePath: String): File =
        withContext(Dispatchers.IO) {
            val data = if (base64Data.startsWith("data:image")) {
                base64Data.substringAfter("base64,")
            } else {
                base64Data
            }

            val byteArray = Base64.decode(data.toByteArray())
            val file = File(filePath)
            writeFileAtomically(file) { it.write(byteArray) }
            file
        }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                val byteArray = Base64.decode(image.substringAfter("base64,").toByteArray())
                val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                activityContext.exportImage(activity, bitmap)
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                runCatching {
                    val url = URL(image)
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connect()

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        val bitmap = BitmapFactory.decodeStream(connection.inputStream)
                        activityContext.exportImage(activity, bitmap)
                    } else {
                        Log.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${connection.responseCode}"
                        )
                    }
                }.getOrNull()
            }

            else -> error("Invalid image format")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun shareMessageImage(activityContext: Context, image: String) {
        val (stagedFile, mimeType) = withContext(Dispatchers.IO) {
            val dir = File(activityContext.cacheDir, "shared_images").apply { mkdirs() }
            val key = image.hashCode().toUInt().toString(16)
            when {
                image.startsWith("data:image") -> {
                    val mime = image.substringAfter("data:").substringBefore(";").ifBlank { "image/png" }
                    val ext = mime.substringAfter("/", "png").substringBefore("+").ifBlank { "png" }
                    val bytes = Base64.decode(image.substringAfter("base64,").toByteArray())
                    val target = File(dir, "share_$key.$ext")
                    writeFileAtomically(target) { it.write(bytes) }
                    target to mime
                }

                image.startsWith("file:") -> {
                    val source = image.toUri().toFile()
                    val ext = source.extension.lowercase().ifBlank { "png" }
                    val target = File(dir, "share_$key.$ext")
                    writeFileAtomically(target) { output ->
                        source.inputStream().use { it.copyTo(output) }
                    }
                    target to imageMimeForExt(ext)
                }

                image.startsWith("/") -> {
                    val source = File(image)
                    val ext = source.extension.lowercase().ifBlank { "png" }
                    val target = File(dir, "share_$key.$ext")
                    writeFileAtomically(target) { output ->
                        source.inputStream().use { it.copyTo(output) }
                    }
                    target to imageMimeForExt(ext)
                }

                image.startsWith("content:") -> {
                    val uri = image.toUri()
                    val mime =
                        activityContext.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/png"
                    val ext = mime.substringAfter("/", "png").substringBefore("+").ifBlank { "png" }
                    val target = File(dir, "share_$key.$ext")
                    val input = activityContext.contentResolver.openInputStream(uri) ?: error("无法读取图片")
                    input.use { src ->
                        writeFileAtomically(target) { dst -> src.copyTo(dst) }
                    }
                    target to mime
                }

                image.startsWith("http") -> {
                    val connection = URL(image).openConnection() as HttpURLConnection
                    connection.connect()
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        error("图片下载失败 (${connection.responseCode})")
                    }
                    val mime = connection.contentType?.substringBefore(";")?.trim()
                        ?.takeIf { it.startsWith("image/") } ?: "image/png"
                    val ext = mime.substringAfter("/", "png").substringBefore("+").ifBlank { "png" }
                    val target = File(dir, "share_$key.$ext")
                    connection.inputStream.use { src ->
                        writeFileAtomically(target) { dst -> src.copyTo(dst) }
                    }
                    target to mime
                }

                else -> error("Invalid image format")
            }
        }
        withContext(Dispatchers.Main) {
            val uri = FileProvider.getUriForFile(
                activityContext,
                "${activityContext.packageName}.fileprovider",
                stagedFile,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activityContext.startActivity(Intent.createChooser(intent, null))
        }
    }

    private fun imageMimeForExt(ext: String): String = when (ext.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        else -> "image/png"
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val existing = repository.listByFolderSnapshot(folder)
        val existingByPath = existing.associateBy { it.relativePath }
        val diskRelativePaths = HashSet<String>()
        val pendingInserts = ArrayList<ManagedFileEntity>()

        if (dir.exists()) {
            try {
                Files.newDirectoryStream(dir.toPath()).use { entries ->
                    for (path in entries) {
                        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
                        val file = path.toFile()
                        if (file.name.startsWith(".l2s.")) continue
                        val relativePath = "$folder/${file.name}"
                        diskRelativePaths.add(relativePath)
                        if (relativePath in existingByPath) continue

                        val now = System.currentTimeMillis()
                        val displayName = file.name
                        pendingInserts += ManagedFileEntity(
                            folder = folder,
                            relativePath = relativePath,
                            displayName = displayName,
                            mimeType = guessMimeType(file, displayName),
                            sizeBytes = file.length(),
                            createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                            updatedAt = now,
                        )
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "syncFolder: Failed to enumerate $folder", e)
                return@withContext SyncResult(inserted = 0, removed = 0)
            }
        }

        // 磁盘 -> 数据库：一次取完索引，新文件批量写入，避免 N 次查询和 N 次事务。
        repository.insertAll(pendingInserts)

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        val orphanPaths = existing.asSequence()
            .filter { entity ->
                entity.relativePath !in diskRelativePaths && !getFile(entity).isFile
            }
            .map { it.relativePath }
            .toList()
        val removed = repository.deleteByPaths(orphanPaths)

        SyncResult(inserted = pendingInserts.size, removed = removed)
    }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            runCatching { getFile(entity).delete() }
        }
        repository.deleteById(id) > 0
    }

    suspend fun deleteAll(folder: String = FileFolders.UPLOAD): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val entries = dir.listFiles()
        if (dir.exists() && entries == null) {
            return@withContext false
        }

        var allDeletedFromDisk = true
        entries.orEmpty().forEach { entry ->
            if (!runCatching { entry.deleteRecursively() }.getOrDefault(false)) {
                allDeletedFromDisk = false
            }
        }

        if (allDeletedFromDisk) {
            repository.deleteByFolder(folder)
            return@withContext true
        }

        val orphanIds = repository.listByFolder(folder).first().filter { entity ->
            !getFile(entity).exists()
        }.map { it.id }
        repository.deleteByIds(orphanIds)
        false
    }

    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        var allDeleted = true
        val deletedIds = mutableListOf<Long>()
        repository.listByFolder(folder).first()
            .filter { it.createdAt < cutoffMillis }
            .forEach { entity ->
                val file = getFile(entity)
                val deletedFromDisk = !file.exists() || runCatching {
                    file.deleteRecursively()
                }.getOrDefault(false)

                if (deletedFromDisk) {
                    deletedIds += entity.id
                } else {
                    allDeleted = false
                }
            }
        if (repository.deleteByIds(deletedIds) != deletedIds.size) {
            allDeleted = false
        }
        allDeleted
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

object FileFolders {
    const val UPLOAD = "upload"
    const val SKILLS = "skills"
    const val BUILTIN_SKILLS = "builtin_skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val CHAT_DRAFTS = "chat_drafts"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
