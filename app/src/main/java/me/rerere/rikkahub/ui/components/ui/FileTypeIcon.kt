package me.rerere.rikkahub.ui.components.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Csv01
import me.rerere.hugeicons.stroke.Doc01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileAudio
import me.rerere.hugeicons.stroke.FileCode
import me.rerere.hugeicons.stroke.FileImage
import me.rerere.hugeicons.stroke.FileVideo
import me.rerere.hugeicons.stroke.HtmlFile01
import me.rerere.hugeicons.stroke.Pdf01
import me.rerere.hugeicons.stroke.Ppt01
import me.rerere.hugeicons.stroke.Txt01
import me.rerere.hugeicons.stroke.Xls01
import me.rerere.hugeicons.stroke.Zip01

/** 按扩展名和 MIME 粗分的文件类别，决定附件、工作区文件卡片上的图标和底色 */
enum class FileKind {
    Pdf,
    Document,
    Spreadsheet,
    Presentation,
    Image,
    Audio,
    Video,
    Archive,
    Code,
    Web,
    Text,
    Other,
}

fun fileKindOf(fileName: String, mimeType: String? = null): FileKind {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val mime = mimeType.orEmpty().lowercase()
    return when {
        ext == "pdf" || mime == "application/pdf" -> FileKind.Pdf
        ext in SPREADSHEET_EXTENSIONS || mime.contains("spreadsheet") || mime == "text/csv" -> FileKind.Spreadsheet
        ext in PRESENTATION_EXTENSIONS || mime.contains("presentation") -> FileKind.Presentation
        ext in DOCUMENT_EXTENSIONS || mime.contains("wordprocessing") || mime == "application/msword" -> FileKind.Document
        ext in IMAGE_EXTENSIONS || mime.startsWith("image/") -> FileKind.Image
        ext in AUDIO_EXTENSIONS || mime.startsWith("audio/") -> FileKind.Audio
        ext in VIDEO_EXTENSIONS || mime.startsWith("video/") -> FileKind.Video
        ext in ARCHIVE_EXTENSIONS || mime.contains("zip") || mime.contains("compressed") -> FileKind.Archive
        ext in WEB_EXTENSIONS || mime == "text/html" -> FileKind.Web
        ext in CODE_EXTENSIONS -> FileKind.Code
        ext in TEXT_EXTENSIONS || mime.startsWith("text/") -> FileKind.Text
        else -> FileKind.Other
    }
}

fun FileKind.icon(fileName: String = ""): ImageVector = when (this) {
    FileKind.Pdf -> HugeIcons.Pdf01
    FileKind.Document -> HugeIcons.Doc01
    // CSV 单独用带 CSV 字样的图标，一眼能和 Excel 区分
    FileKind.Spreadsheet -> if (fileName.endsWith(".csv", ignoreCase = true)) HugeIcons.Csv01 else HugeIcons.Xls01
    FileKind.Presentation -> HugeIcons.Ppt01
    FileKind.Image -> HugeIcons.FileImage
    FileKind.Audio -> HugeIcons.FileAudio
    FileKind.Video -> HugeIcons.FileVideo
    FileKind.Archive -> HugeIcons.Zip01
    FileKind.Code -> HugeIcons.FileCode
    FileKind.Web -> HugeIcons.HtmlFile01
    FileKind.Text -> HugeIcons.Txt01
    FileKind.Other -> HugeIcons.File02
}

/** 图标底色和前景色：只取主题色，换主题时跟着变；同类文件颜色固定，列表里好认 */
fun FileKind.tileColors(colors: ColorScheme): Pair<Color, Color> = when (this) {
    FileKind.Pdf, FileKind.Presentation -> colors.errorContainer to colors.onErrorContainer
    FileKind.Spreadsheet, FileKind.Archive -> colors.tertiaryContainer to colors.onTertiaryContainer
    FileKind.Document, FileKind.Text, FileKind.Web -> colors.primaryContainer to colors.onPrimaryContainer
    FileKind.Image, FileKind.Audio, FileKind.Video, FileKind.Code -> colors.secondaryContainer to colors.onSecondaryContainer
    FileKind.Other -> colors.surfaceContainerHighest to colors.onSurfaceVariant
}

private val SPREADSHEET_EXTENSIONS = setOf("xls", "xlsx", "xlsm", "csv", "tsv", "ods", "numbers")
private val PRESENTATION_EXTENSIONS = setOf("ppt", "pptx", "odp", "key")
private val DOCUMENT_EXTENSIONS = setOf("doc", "docx", "odt", "rtf", "pages", "epub")
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "svg", "ico", "tif", "tiff")
private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus", "amr")
private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "webm", "avi", "m4v", "3gp")
private val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "apk")
private val WEB_EXTENSIONS = setOf("html", "htm", "xhtml")
private val CODE_EXTENSIONS = setOf(
    "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "go", "rs", "c", "h", "cpp", "hpp",
    "cs", "swift", "rb", "php", "sh", "bash", "zsh", "sql", "json", "yaml", "yml", "toml", "xml", "css",
    "scss", "gradle", "ipynb", "lua", "r", "dart", "vue",
)
private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "log", "ini", "conf", "cfg", "env")
