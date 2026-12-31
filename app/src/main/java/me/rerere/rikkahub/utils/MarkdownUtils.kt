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
    return buildString { appendBlocks(parseMarkdown(this@stripMarkdown.preprocessMarkdown()).blocks) }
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

/**
 * 将 Markdown 回复整理为适合直接粘贴到微信、钉钉等聊天窗口的清爽纯文本：
 * - 去掉 `**`、`###`、`> `、`|---|`、` ``` ` 等排版符号；
 * - 保留行内代码、代码块正文、公式文本、网址链接、列表层级和表格行列结构（与朗读用的 [stripMarkdown] 区分）。
 */
fun String.toPlainTextForClipboard(): String {
    val blocks = parseMarkdown(this.preprocessMarkdown()).blocks
    if (blocks.isEmpty()) return this.trim()
    val raw = buildString { appendClipboardBlocks(blocks, listIndent = 0) }
    return raw
        .lines()
        .joinToString("\n") { it.trimEnd() }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

private fun StringBuilder.appendClipboardBlocks(
    blocks: List<MarkdownBlock>,
    listIndent: Int,
) {
    blocks.forEachIndexed { index, block ->
        when (block) {
            is MarkdownBlock.Paragraph -> {
                appendClipboardInlines(block.content)
                append('\n')
            }

            is MarkdownBlock.Heading -> {
                appendClipboardInlines(block.content)
                append('\n')
            }

            is MarkdownBlock.Quote -> {
                appendClipboardBlocks(block.children, listIndent)
            }

            is MarkdownBlock.ListBlock -> {
                val prefixIndent = "  ".repeat(listIndent)
                block.items.forEachIndexed { itemIdx, item ->
                    val bullet = if (block.ordered) "${block.start + itemIdx}. " else "• "
                    val itemText = buildString {
                        appendClipboardBlocks(item.children, listIndent + 1)
                    }.trim()
                    if (itemText.isNotEmpty()) {
                        val lines = itemText.lines()
                        append(prefixIndent).append(bullet).append(lines.first()).append('\n')
                        for (lineIndex in 1 until lines.size) {
                            append(prefixIndent).append("  ").append(lines[lineIndex]).append('\n')
                        }
                    }
                }
            }

            is MarkdownBlock.Table -> {
                val allRows = listOf(block.header) + block.rows
                allRows.forEach { row ->
                    val cells = row.map { cell ->
                        buildString { appendClipboardInlines(cell.content) }
                            .replace(Regex("\\s+"), " ")
                            .trim()
                    }
                    if (cells.any { it.isNotEmpty() }) {
                        append(cells.joinToString(" | "))
                        append('\n')
                    }
                }
            }

            is MarkdownBlock.CodeBlock -> {
                val code = block.code.trimEnd()
                if (code.isNotEmpty()) {
                    append(code)
                    append('\n')
                }
            }

            is MarkdownBlock.Details -> {
                appendClipboardInlines(block.summary)
                append('\n')
                appendClipboardBlocks(block.children, listIndent)
            }

            is MarkdownBlock.Container -> {
                appendClipboardBlocks(block.children, listIndent)
            }

            MarkdownBlock.Divider -> {
                append('\n')
            }
        }
        if (index < blocks.lastIndex && listIndent == 0) {
            append('\n')
        }
    }
}

private fun StringBuilder.appendClipboardInlines(nodes: List<MarkdownInline>) {
    for (node in nodes) {
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Styled -> appendClipboardInlines(node.children)
            is MarkdownInline.Code -> append(node.code)
            is MarkdownInline.Math -> append(node.formula)
            is MarkdownInline.Image -> {
                node.alt?.takeIf { it.isNotBlank() }?.let(::append)
            }

            is MarkdownInline.Link -> {
                val label = buildString { appendClipboardInlines(node.children) }.trim()
                // 跳过内部搜索引用角标 `[citation,域名](id)`，避免把内部占位串粘进剪贴板
                if (label.startsWith("citation,")) continue
                val dest = node.destination.trim()
                val isHttpUrl = dest.startsWith("http://") || dest.startsWith("https://")
                when {
                    label.isNotEmpty() && isHttpUrl && dest !in label -> {
                        append(label).append(" (").append(dest).append(')')
                    }

                    label.isNotEmpty() -> append(label)
                    dest.isNotEmpty() -> append(dest)
                }
            }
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

/**
 * 渲染前的预处理：先转义数字区间里的波浪线，再把扩展的行内写法转成 HTML 标签。
 * 界面渲染和朗读用的纯文本都走这里，两边看到的格式一致。
 */
internal fun String.preprocessMarkdown(): String = escapeRangeTildes().convertExtendedInlineSyntax()

/**
 * 把 GFM 不认识、但模型常写的行内扩展写法转成 HTML 标签，交给渲染器按 HTML 显示：
 * - `x^2^` → `x<sup>2</sup>` 上标
 * - `H~2~O` → `H<sub>2</sub>O` 下标（`~~删除线~~` 不受影响）
 * - `==重点==` → `<mark>重点</mark>` 高亮
 *
 * 为了不误伤普通文字，规则比 Pandoc 更严：
 * - 上下标里不能有空白，最长 [MAX_SCRIPT_LENGTH] 个字符，不能有中文标点；
 *   开头的 `^`/`~` 前面必须紧挨着字母、数字或右括号（不能是汉字），这样 `好的^_^`、`周一~周五、周六~周日` 保持原样；
 *   结尾的 `^`/`~` 后面不能紧跟数字，这样 `2^10+3^5` 不会被当成上标。
 * - 高亮的 `==` 前后不能紧挨英文字母或数字，内容首尾不能是空白，避免 `x==1 and y==2` 被误判。
 * 代码块、行内代码、公式、HTML 标签、链接地址和裸网址里保持原样；反斜杠转义的符号也保持原样。
 */
internal fun String.convertExtendedInlineSyntax(): String {
    if ('^' !in this && '~' !in this && "==" !in this) return this

    val out = StringBuilder(length + 16)
    var index = 0
    // 上一个转换出的标签在源码里结束的位置；紧跟在后面的上下标（如 `x~i~^2^`）也算有底字
    var spanEnd = -1
    while (index < length) {
        if ((index == 0 || this[index - 1] == '\n') && fenceAt(index) != null) {
            index = copyFence(index, out)
            continue
        }
        val char = this[index]
        val tagEnd = if (char == '<') tagEnd(index) else null
        when {
            char == '\\' && index + 1 < length && (this[index + 1] == '(' || this[index + 1] == '[') ->
                index = copyLatexMath(index, out)

            // 转义的字符原样保留，`\^`、`\~`、`\=` 不参与匹配
            char == '\\' && index + 1 < length -> {
                out.append(this, index, index + 2)
                index += 2
            }

            char == '`' -> index = copyCodeSpan(index, out)
            char == '$' -> index = copyMath(index, out)

            tagEnd != null -> {
                out.append(this, index, tagEnd)
                index = tagEnd
            }

            char == ']' && index + 1 < length && this[index + 1] == '(' -> index = copyLinkDestination(index, out)
            char == 'h' && isUrlStart(index) -> index = copyUrl(index, out)

            else -> {
                val span = when (char) {
                    '^' -> scriptAt(index, '^', "sup", afterSpan = index == spanEnd)
                    '~' -> scriptAt(index, '~', "sub", afterSpan = index == spanEnd)
                    '=' -> markAt(index)
                    else -> null
                }
                if (span != null) {
                    out.append('<').append(span.tag).append('>')
                        .append(this, span.contentStart, span.contentEnd)
                        .append("</").append(span.tag).append('>')
                    index = span.end
                    spanEnd = index
                } else {
                    out.append(char)
                    index++
                }
            }
        }
    }
    return out.toString()
}

private const val MAX_SCRIPT_LENGTH = 32
private const val MAX_MARK_LENGTH = 200

private class InlineSpan(val tag: String, val contentStart: Int, val contentEnd: Int, val end: Int)

/** 匹配 `^上标^` 或 `~下标~`，[start] 是开头定界符的位置。 */
private fun CharSequence.scriptAt(start: Int, delimiter: Char, tag: String, afterSpan: Boolean): InlineSpan? {
    if (!afterSpan && (start == 0 || !isScriptBase(this[start - 1]))) return null
    if (getOrNull(start + 1) == delimiter) return null
    var cursor = start + 1
    while (cursor < length) {
        val c = this[cursor]
        if (c == '\\' && cursor + 1 < length) {
            cursor += 2
            continue
        }
        if (c == delimiter) break
        if (c.isWhitespace() || c in "`$<[]" || isCjkPunctuation(c)) return null
        cursor++
    }
    if (cursor >= length) return null
    val contentLength = cursor - start - 1
    if (contentLength == 0 || contentLength > MAX_SCRIPT_LENGTH) return null
    val after = getOrNull(cursor + 1)
    if (after == delimiter || (after != null && after in '0'..'9')) return null
    if ((start + 1 until cursor).none { this[it].isLetterOrDigit() }) return null
    return InlineSpan(tag, start + 1, cursor, cursor + 1)
}

/** 匹配 `==高亮==`，[start] 是第一个 `=` 的位置。 */
private fun CharSequence.markAt(start: Int): InlineSpan? {
    if (getOrNull(start + 1) != '=') return null
    val before = getOrNull(start - 1)
    if (before != null && (before == '=' || before.isAsciiLetterOrDigit())) return null
    val first = getOrNull(start + 2) ?: return null
    if (first == '=' || first.isWhitespace()) return null
    var cursor = start + 2
    while (cursor + 1 < length) {
        val c = this[cursor]
        if (c == '\\') {
            cursor += 2
            continue
        }
        if (c == '\n' || c == '`' || c == '$' || c == '<') return null
        if (c == '=' && this[cursor + 1] == '=') break
        cursor++
    }
    if (cursor + 1 >= length) return null
    val contentLength = cursor - start - 2
    if (contentLength > MAX_MARK_LENGTH || this[cursor - 1].isWhitespace()) return null
    val after = getOrNull(cursor + 2)
    if (after != null && (after == '=' || after.isAsciiLetterOrDigit())) return null
    return InlineSpan("mark", start + 2, cursor, cursor + 2)
}

private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/** 上下标前面的字符：字母、数字（不含汉字、假名、谚文）或右括号 */
private fun isScriptBase(c: Char): Boolean = c in ")]}" || (c.isLetterOrDigit() && !isCjkLetter(c))

private fun isCjkLetter(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL,
    -> true

    else -> false
}

/** 中文标点和全角符号（、，。；：！？（）等） */
private fun isCjkPunctuation(c: Char): Boolean = c in '　'..'〿' || c in '＀'..'￯'

/** `](地址)`：链接地址原样复制，地址里允许成对的括号 */
private fun CharSequence.copyLinkDestination(start: Int, out: StringBuilder): Int {
    var depth = 0
    var cursor = start + 1
    while (cursor < length) {
        val c = this[cursor]
        if (c == '\n') break
        if (c == '(') depth++
        if (c == ')') {
            depth--
            if (depth == 0) {
                out.append(this, start, cursor + 1)
                return cursor + 1
            }
        }
        cursor++
    }
    out.append(']')
    return start + 1
}

private fun CharSequence.isUrlStart(index: Int): Boolean {
    if (index > 0 && this[index - 1].isLetterOrDigit()) return false
    return startsWith("http://", index) || startsWith("https://", index)
}

private fun CharSequence.copyUrl(start: Int, out: StringBuilder): Int {
    var cursor = start
    while (cursor < length && !this[cursor].isWhitespace() && this[cursor] != '<') cursor++
    out.append(this, start, cursor)
    return cursor
}
