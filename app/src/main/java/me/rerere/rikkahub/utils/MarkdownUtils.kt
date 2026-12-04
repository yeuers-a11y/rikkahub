package me.rerere.rikkahub.utils

import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown

/**
 * 移除字符串中的 Markdown 格式，得到用于朗读的纯文本
 *
 * 复用渲染用的 [parseMarkdown]，哪些内容算 HTML 标签、链接或代码都和界面上显示的一致，
 * 不会把 `x<y && y>0` 这种正文当成标签删掉。代码、公式和图片不朗读。
 * 输出是已解码的纯文本，不要再对结果调用一次，否则 `&lt;tag&gt;` 解码出的文字会被当成标签。
 * @return 移除Markdown格式后的纯文本
 */
fun String.stripMarkdown(): String {
    return buildString { appendBlocks(parseMarkdown(this@stripMarkdown).blocks) }
        // 去掉代码等内容后会留下空行和连续空格
        .replace(Regex("[ \t]*\n\\s*"), "\n")
        .replace(Regex("[ \t]{2,}"), " ")
        .trim()
}

private fun StringBuilder.appendBlocks(blocks: List<MarkdownBlock>) {
    for (block in blocks) {
        when (block) {
            is MarkdownBlock.Paragraph -> appendInlines(block.content)
            is MarkdownBlock.Heading -> appendInlines(block.content)
            is MarkdownBlock.Quote -> appendBlocks(block.children)
            is MarkdownBlock.ListBlock -> block.items.forEach { appendBlocks(it.children) }
            is MarkdownBlock.Table -> (listOf(block.header) + block.rows).forEach { row ->
                row.forEach { cell ->
                    appendInlines(cell.content)
                    append(' ')
                }
                append('\n')
            }

            is MarkdownBlock.Details -> {
                appendInlines(block.summary)
                append('\n')
                appendBlocks(block.children)
            }

            is MarkdownBlock.Container -> appendBlocks(block.children)
            is MarkdownBlock.CodeBlock, MarkdownBlock.Divider -> Unit
        }
        append('\n')
    }
}

private fun StringBuilder.appendInlines(nodes: List<MarkdownInline>) {
    for (node in nodes) {
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Styled -> appendInlines(node.children)
            is MarkdownInline.Link -> appendInlines(node.children)
            is MarkdownInline.Code, is MarkdownInline.Image, is MarkdownInline.Math -> Unit
        }
    }
}

fun String.extractThinkingTitle(): String? {
    // 按行分割文本
    val lines = this.lines()

    // 从后往前查找最后一个符合条件的加粗文本行
    for (i in lines.indices.reversed()) {
        val line = lines[i].trim()

        // 检查是否为加粗格式且独占一整行
        val boldPattern = Regex("^\\*\\*(.+?)\\*\\*$")
        val match = boldPattern.find(line)

        if (match != null) {
            // 返回加粗标记内的文本内容
            return match.groupValues[1].trim().takeUnless { it.isBlank() }
        }
    }

    return null
}

/**
 * 转义数字之间的单个波浪线（如 `3~4k`、`2024~2025`），避免被 GFM 当成删除线。
 *
 * GFM 允许单个 `~` 作为删除线定界符，`3~4k ... 3~5` 这样的区间会被渲染成删除线。
 * 代码块、行内代码、公式和 HTML 标签里保持原样，避免反斜杠显示出来或改变链接地址；
 * `~文字~` 这种正常的删除线也不受影响。
 */
internal fun String.escapeRangeTildes(): String {
    if ('~' !in this) return this

    val out = StringBuilder(length + 8)
    var index = 0
    while (index < length) {
        // 行首可能缩进 0~3 个空格后跟代码围栏
        if ((index == 0 || this[index - 1] == '\n') && fenceAt(index) != null) {
            index = copyFence(index, out)
            continue
        }
        val char = this[index]
        val tagEnd = if (char == '<') tagEnd(index) else null
        when {
            char == '\n' -> {
                out.append(char)
                index++
            }

            char == '`' -> index = copyCodeSpan(index, out)
            char == '$' -> index = copyMath(index, out)
            char == '\\' && index + 1 < length && (this[index + 1] == '(' || this[index + 1] == '[') ->
                index = copyLatexMath(index, out)

            tagEnd != null -> {
                out.append(this, index, tagEnd)
                index = tagEnd
            }

            char == '~' && isDigitAt(index - 1) && isDigitAt(index + 1) && !isEscaped(index) -> {
                out.append("\\~")
                index++
            }

            else -> {
                out.append(char)
                index++
            }
        }
    }
    return out.toString()
}

private fun CharSequence.isDigitAt(index: Int): Boolean = index in indices && this[index].isDigit()

private fun CharSequence.isEscaped(index: Int): Boolean {
    var backslashes = 0
    var cursor = index - 1
    while (cursor >= 0 && this[cursor] == '\\') {
        backslashes++
        cursor--
    }
    return backslashes % 2 == 1
}

private class Fence(val marker: Char, val length: Int, val contentStart: Int)

/** 当前行是否是代码围栏的开头（最多 3 个前导空格 + 至少 3 个 ` 或 ~）。 */
private fun CharSequence.fenceAt(start: Int): Fence? {
    if (start > 0 && this[start - 1] != '\n') return null
    var cursor = start
    var spaces = 0
    while (cursor < length && this[cursor] == ' ' && spaces < 4) {
        cursor++
        spaces++
    }
    if (spaces > 3 || cursor >= length) return null
    val marker = this[cursor]
    if (marker != '`' && marker != '~') return null
    var runEnd = cursor
    while (runEnd < length && this[runEnd] == marker) runEnd++
    if (runEnd - cursor < 3) return null
    return Fence(marker, runEnd - cursor, runEnd)
}

private fun CharSequence.copyFence(start: Int, out: StringBuilder): Int {
    val fence = fenceAt(start) ?: return start
    var lineStart = indexOf('\n', fence.contentStart).let { if (it == -1) length else it + 1 }
    while (lineStart < length) {
        var cursor = lineStart
        var spaces = 0
        while (cursor < length && this[cursor] == ' ' && spaces < 4) {
            cursor++
            spaces++
        }
        var runEnd = cursor
        while (runEnd < length && this[runEnd] == fence.marker) runEnd++
        var rest = runEnd
        while (rest < length && (this[rest] == ' ' || this[rest] == '\t')) rest++
        val lineEnd = if (rest >= length) length else rest + 1
        if (spaces <= 3 && runEnd - cursor >= fence.length && (rest >= length || this[rest] == '\n')) {
            out.append(this, start, lineEnd)
            return lineEnd
        }
        lineStart = lineEnd
    }
    out.append(this, start, length)
    return length
}

private fun CharSequence.copyCodeSpan(start: Int, out: StringBuilder): Int {
    var openEnd = start
    while (openEnd < length && this[openEnd] == '`') openEnd++
    val ticks = openEnd - start
    var cursor = openEnd
    while (cursor < length) {
        if (this[cursor] != '`') {
            cursor++
            continue
        }
        var runEnd = cursor
        while (runEnd < length && this[runEnd] == '`') runEnd++
        if (runEnd - cursor == ticks) {
            out.append(this, start, runEnd)
            return runEnd
        }
        cursor = runEnd
    }
    // 没闭合时反引号就是普通字符，只复制开头，后面继续按普通文本处理
    out.append(this, start, openEnd)
    return openEnd
}

private fun CharSequence.copyMath(start: Int, out: StringBuilder): Int {
    if (isEscaped(start)) {
        out.append('$')
        return start + 1
    }
    val marker = if (start + 1 < length && this[start + 1] == '$') "$$" else "$"
    val from = start + marker.length
    val close = indexOf(marker, from)
    val end = if (close == -1) from else close + marker.length
    out.append(this, start, end)
    return end
}

private fun CharSequence.copyLatexMath(start: Int, out: StringBuilder): Int {
    val closer = if (this[start + 1] == '(') "\\)" else "\\]"
    val close = indexOf(closer, start + 2)
    val end = if (close == -1) start + 2 else close + closer.length
    out.append(this, start, end)
    return end
}

private fun CharSequence.tagEnd(start: Int): Int? {
    val next = getOrNull(start + 1) ?: return null
    if (!next.isLetter() && next != '/' && next != '!' && next != '?') return null
    val end = indexOf('>', start + 1)
    return if (end == -1) null else end + 1
}
