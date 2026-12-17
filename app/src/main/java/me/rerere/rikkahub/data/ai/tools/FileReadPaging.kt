package me.rerere.rikkahub.data.ai.tools

/**
 * 不指定范围时一页最多返回的字符数。和默认的索引阈值（16KB）一致：大文件默认只给开头一页，
 * 不必先整份读进来再被索引或截断，模型拿到的是连续的行和下一页的 offset。
 */
internal const val READ_FILE_PAGE_MAX_CHARS = DEFAULT_CONTEXT_INDEX_THRESHOLD

/** 单独一行就超过一页时（压缩过的 JS、单行 JSON）只给这一行的开头 */
private const val LONG_LINE_MARKER = " [line truncated]"

internal data class FileReadPage(
    val text: String,
    /** 1 起的首行行号 */
    val startLine: Int,
    /** 1 起的末行行号（含）；空文件或 offset 越界时比 [startLine] 小 1 */
    val endLine: Int,
    val totalLines: Int,
    /** 还有后续行时下一页的 offset */
    val nextOffset: Int?,
    /** 整份文件原样返回，不需要附带行号信息 */
    val wholeFile: Boolean,
)

/**
 * 按行切出文件的一页。[offset] 是 1 起的行号，[limit] 是最多返回的行数，都为空时返回整份文件；
 * 无论是否指定范围，结果都不超过 [maxChars]，超出时在行边界截断并给出 [FileReadPage.nextOffset]。
 */
internal fun paginateFileText(
    text: String,
    offset: Int? = null,
    limit: Int? = null,
    maxChars: Int = READ_FILE_PAGE_MAX_CHARS,
): FileReadPage {
    val lines = splitLinesKeepingEnds(text)
    val totalLines = lines.size
    if (offset == null && limit == null && text.length <= maxChars) {
        return FileReadPage(text, 1, totalLines, totalLines, null, wholeFile = true)
    }
    val start = (offset ?: 1).coerceAtLeast(1)
    val requestedEnd = if (limit != null && limit > 0) {
        (start.toLong() + limit - 1).coerceAtMost(totalLines.toLong()).toInt()
    } else {
        totalLines
    }
    if (start > totalLines) {
        return FileReadPage("", start, start - 1, totalLines, null, wholeFile = false)
    }
    val builder = StringBuilder()
    var end = start - 1
    for (lineNumber in start..requestedEnd) {
        val line = lines[lineNumber - 1]
        if (builder.length + line.length > maxChars) {
            if (builder.isEmpty()) {
                // 一行就超过上限：至少给出这一行的开头，否则模型永远翻不过这一行
                val budget = (maxChars - LONG_LINE_MARKER.length).coerceAtLeast(0)
                builder.append(line, 0, budget.coerceAtMost(line.length)).append(LONG_LINE_MARKER)
                end = lineNumber
            }
            break
        }
        builder.append(line)
        end = lineNumber
    }
    val nextOffset = (end + 1).takeIf { it <= totalLines }
    return FileReadPage(
        text = builder.toString(),
        startLine = start,
        endLine = end,
        totalLines = totalLines,
        nextOffset = nextOffset,
        wholeFile = false,
    )
}

/** 按 \n 切行并保留换行符，拼回去和原文一致；末尾的换行不单独算一行 */
private fun splitLinesKeepingEnds(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val lines = ArrayList<String>()
    var lineStart = 0
    while (lineStart < text.length) {
        val newline = text.indexOf('\n', lineStart)
        val lineEnd = if (newline < 0) text.length else newline + 1
        lines += text.substring(lineStart, lineEnd)
        lineStart = lineEnd
    }
    return lines
}
