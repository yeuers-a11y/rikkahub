package me.rerere.rikkahub.utils

import java.io.OutputStream
import java.io.Writer
import java.math.BigDecimal
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val XLSX_MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

/** 一个单元格：显示文本，外加可选的超链接地址。 */
data class XlsxCell(val text: String, val link: String? = null)

/** 列的水平对齐；[General] 即 Excel 默认（文本靠左、数字靠右）。 */
enum class XlsxAlign { General, Left, Center, Right }

/**
 * 不依赖 POI 的最小 XLSX 生成器：单工作表、首行加粗并冻结、按内容估算列宽、
 * 按列设置对齐，http/https/mailto 链接写成可点击的超链接。
 *
 * 数字识别见 [parseXlsxNumber]：能确定是数值的写成数值单元格并配上对应显示格式
 * （千分位、百分比、货币），其余一律写成内联字符串。工作表 XML 直接流式写进 zip，
 * 不在内存里拼整份文档。
 */
fun writeXlsx(
    header: List<XlsxCell>,
    rows: List<List<XlsxCell>>,
    out: OutputStream,
    alignments: List<XlsxAlign> = emptyList(),
    sheetName: String = "Sheet1",
) {
    val allRows = if (header.isEmpty()) rows else listOf(header) + rows
    val hasHeader = header.isNotEmpty()
    val styles = StyleRegistry()
    val links = mutableListOf<Pair<String, String>>() // 单元格引用 to 地址

    ZipOutputStream(out).use { zip ->
        fun entry(name: String, block: (Writer) -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            // 不能 close 这个 writer，否则会把底层 zip 一起关掉
            val writer = zip.writer(Charsets.UTF_8).buffered()
            block(writer)
            writer.flush()
            zip.closeEntry()
        }

        entry("[Content_Types].xml") { it.write(CONTENT_TYPES) }
        entry("_rels/.rels") { it.write(ROOT_RELS) }
        entry("xl/workbook.xml") { it.write(workbookXml(sheetName)) }
        entry("xl/_rels/workbook.xml.rels") { it.write(WORKBOOK_RELS) }
        // 先写工作表：写的过程中登记用到的样式和链接，再据此写 styles.xml 和工作表的 rels
        entry("xl/worksheets/sheet1.xml") { w ->
            writeSheet(w, allRows, hasHeader, alignments, styles, links)
        }
        if (links.isNotEmpty()) {
            entry("xl/worksheets/_rels/sheet1.xml.rels") { w -> writeSheetRels(w, links) }
        }
        entry("xl/styles.xml") { w -> styles.write(w) }
    }
}

private fun writeSheet(
    w: Writer,
    rows: List<List<XlsxCell>>,
    hasHeader: Boolean,
    alignments: List<XlsxAlign>,
    styles: StyleRegistry,
    links: MutableList<Pair<String, String>>,
) {
    val columnCount = rows.maxOfOrNull { it.size } ?: 0
    w.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
    w.write("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" """)
    w.write("""xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")
    if (rows.isNotEmpty() && columnCount > 0) {
        w.write("""<dimension ref="A1:${xlsxColumnName(columnCount - 1)}${rows.size}"/>""")
    }
    if (hasHeader && rows.size > 1) {
        w.write("""<sheetViews><sheetView workbookViewId="0">""")
        w.write("""<pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/>""")
        w.write("""</sheetView></sheetViews>""")
    }
    if (columnCount > 0) {
        w.write("<cols>")
        for (col in 0 until columnCount) {
            val width = rows.maxOf { row -> row.getOrNull(col)?.text?.let(::displayWidth) ?: 0 }
                .coerceIn(6, 60) + 2
            w.write("""<col min="${col + 1}" max="${col + 1}" width="$width" customWidth="1"/>""")
        }
        w.write("</cols>")
    }
    w.write("<sheetData>")
    rows.forEachIndexed { rowIndex, row ->
        val rowNumber = rowIndex + 1
        val isHeader = hasHeader && rowIndex == 0
        w.write("""<row r="$rowNumber">""")
        row.forEachIndexed { col, cell ->
            val ref = "${xlsxColumnName(col)}$rowNumber"
            val align = alignments.getOrNull(col) ?: XlsxAlign.General
            val link = cell.link?.takeIf(::isSafeLink)
            if (link != null) links += ref to link
            val number = if (isHeader) null else parseXlsxNumber(cell.text)
            val font = when {
                isHeader -> FONT_BOLD
                link != null -> FONT_LINK
                else -> FONT_NORMAL
            }
            val style = styles.indexOf(font, align, number?.format)
            when {
                cell.text.isBlank() -> w.write("""<c r="$ref" s="$style"/>""")
                number != null -> w.write("""<c r="$ref" s="$style"><v>${number.value}</v></c>""")
                else -> {
                    w.write("""<c r="$ref" s="$style" t="inlineStr"><is><t xml:space="preserve">""")
                    w.write(escapeXml(cell.text.take(MAX_CELL_LENGTH)))
                    w.write("</t></is></c>")
                }
            }
        }
        w.write("</row>")
    }
    w.write("</sheetData>")
    if (links.isNotEmpty()) {
        w.write("<hyperlinks>")
        links.forEachIndexed { i, (ref, _) ->
            w.write("""<hyperlink ref="$ref" r:id="rId${i + 1}"/>""")
        }
        w.write("</hyperlinks>")
    }
    w.write("</worksheet>")
}

private fun writeSheetRels(w: Writer, links: List<Pair<String, String>>) {
    w.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
    w.write("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
    links.forEachIndexed { i, (_, url) ->
        w.write("""<Relationship Id="rId${i + 1}" """)
        w.write("""Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" """)
        w.write("""Target="${escapeXml(url)}" TargetMode="External"/>""")
    }
    w.write("</Relationships>")
}

// 只接受这几种协议，避免把 javascript: 之类的地址写进可点击链接；Excel 链接地址上限约 2079 字符
private fun isSafeLink(url: String): Boolean =
    url.length <= 2000 && LINK_SCHEME_REGEX.containsMatchIn(url) && url.none { it.isWhitespace() }

private val LINK_SCHEME_REGEX = Regex("""^(https?://|mailto:)""", RegexOption.IGNORE_CASE)

// ---------------------------------------------------------------- 数字识别

/** 解析出的数值：[value] 写进 `<v>`，[format] 为 null 时用 Excel 常规格式。 */
internal data class XlsxNumber(val value: String, val format: String?)

private const val NUM = """(?:0|[1-9]\d*)(?:\.(\d+))?"""
private const val GROUPED = """[1-9]\d{0,2}(?:,\d{3})+(?:\.(\d+))?"""

// 纯数字：0 开头的整数（如 007）保留为文本；整数部分超过 11 位时 Excel 常规格式会显示成
// 科学计数法（身份证号、订单号），也保留为文本
private val PLAIN_REGEX = Regex("""-?(?:0|[1-9]\d{0,10})(?:\.(\d+))?""")
private val GROUPED_REGEX = Regex("""-?$GROUPED""")
private val PERCENT_REGEX = Regex("""(-?)($NUM|$GROUPED)\s?%""")
private val CURRENCY_PREFIX_REGEX = Regex("""(-?)\s?([¥￥$€£])\s?(-?)($NUM|$GROUPED)""")
private val CURRENCY_SUFFIX_REGEX = Regex("""(-?)($NUM|$GROUPED)\s?元""")

// 双精度只能精确表示约 15 位有效数字，更长的数字转成数值会丢精度
private const val MAX_DIGITS = 15
private const val MAX_DECIMALS = 10

/**
 * 判断一段文本能否安全地当成数值写入，能的话返回数值与显示格式：
 * - `3.5`、`-12`：常规格式，小数位保持原样（`3.50` 用 `0.00` 格式，不会变成 3.5）
 * - `1,234`、`1,234.50`：千分位格式
 * - `12%`、`12.5%`：存为 0.12 / 0.125，百分比格式
 * - `¥3.5`、`$1,200`、`€-3`、`100元`：货币格式
 */
internal fun parseXlsxNumber(raw: String): XlsxNumber? {
    val text = raw.trim()
    if (text.isEmpty() || text.length > 40) return null

    PLAIN_REGEX.matchEntire(text)?.let { m ->
        val decimals = m.groupValues[1].length
        return numberOf(text, decimals) { d -> if (d == 0) null else "0." + "0".repeat(d) }
    }
    GROUPED_REGEX.matchEntire(text)?.let { m ->
        return numberOf(text.replace(",", ""), m.groupValues[1].length) { d -> groupedFormat(d) }
    }
    PERCENT_REGEX.matchEntire(text)?.let { m ->
        val digits = m.groupValues[2].replace(",", "")
        val decimals = (m.groupValues[3].ifEmpty { m.groupValues[4] }).length
        val value = runCatching { BigDecimal(m.groupValues[1] + digits).movePointLeft(2) }.getOrNull()
            ?: return null
        return numberOf(value.toPlainString(), decimals) { d ->
            (if (d == 0) "0" else "0." + "0".repeat(d)) + "%"
        }
    }
    CURRENCY_PREFIX_REGEX.matchEntire(text)?.let { m ->
        // 负号在符号前后都算，但两边都有就不认
        if (m.groupValues[1].isNotEmpty() && m.groupValues[3].isNotEmpty()) return null
        val sign = m.groupValues[1] + m.groupValues[3]
        val symbol = m.groupValues[2]
        val decimals = (m.groupValues[5].ifEmpty { m.groupValues[6] }).length
        return numberOf(sign + m.groupValues[4].replace(",", ""), decimals) { d ->
            "\"$symbol\"" + groupedFormat(d)
        }
    }
    CURRENCY_SUFFIX_REGEX.matchEntire(text)?.let { m ->
        val decimals = (m.groupValues[3].ifEmpty { m.groupValues[4] }).length
        return numberOf(m.groupValues[1] + m.groupValues[2].replace(",", ""), decimals) { d ->
            groupedFormat(d) + "\"元\""
        }
    }
    return null
}

private inline fun numberOf(value: String, decimals: Int, format: (Int) -> String?): XlsxNumber? {
    if (decimals > MAX_DECIMALS) return null
    if (value.count { it.isDigit() } > MAX_DIGITS) return null
    // 规范化成 Excel 认得的写法（去掉多余的前导符号、保证是合法十进制）
    val normalized = runCatching { BigDecimal(value).toPlainString() }.getOrNull() ?: return null
    return XlsxNumber(normalized, format(decimals))
}

private fun groupedFormat(decimals: Int): String =
    if (decimals == 0) "#,##0" else "#,##0." + "0".repeat(decimals)

// ---------------------------------------------------------------- 样式

private const val FONT_NORMAL = 0
private const val FONT_BOLD = 1
private const val FONT_LINK = 2

// 自定义数字格式 ID 从 164 开始，之前的是内置格式
private const val CUSTOM_NUM_FMT_START = 164

/** 按 (字体, 对齐, 数字格式) 去重登记单元格样式，最后统一写出 styles.xml。 */
private class StyleRegistry {
    private data class Key(val font: Int, val align: XlsxAlign, val numFmtId: Int)

    private val numFmts = LinkedHashMap<String, Int>()
    private val xfs = LinkedHashMap<Key, Int>()

    init {
        indexOf(FONT_NORMAL, XlsxAlign.General, null) // 默认样式必须是 0 号
    }

    fun indexOf(font: Int, align: XlsxAlign, format: String?): Int {
        val numFmtId = when (format) {
            null -> 0
            else -> numFmts.getOrPut(format) { CUSTOM_NUM_FMT_START + numFmts.size }
        }
        return xfs.getOrPut(Key(font, align, numFmtId)) { xfs.size }
    }

    fun write(w: Writer) {
        w.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        w.write("""<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        if (numFmts.isNotEmpty()) {
            w.write("""<numFmts count="${numFmts.size}">""")
            numFmts.forEach { (code, id) ->
                w.write("""<numFmt numFmtId="$id" formatCode="${escapeXml(code)}"/>""")
            }
            w.write("</numFmts>")
        }
        w.write("""<fonts count="3">""")
        w.write("""<font><sz val="11"/><name val="Calibri"/></font>""")
        w.write("""<font><b/><sz val="11"/><name val="Calibri"/></font>""")
        w.write("""<font><u/><sz val="11"/><color rgb="FF0563C1"/><name val="Calibri"/></font>""")
        w.write("</fonts>")
        w.write("""<fills count="2"><fill><patternFill patternType="none"/></fill>""")
        w.write("""<fill><patternFill patternType="gray125"/></fill></fills>""")
        w.write("""<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""")
        w.write("""<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""")
        w.write("""<cellXfs count="${xfs.size}">""")
        xfs.keys.forEach { key ->
            w.write("""<xf numFmtId="${key.numFmtId}" fontId="${key.font}" fillId="0" borderId="0" xfId="0"""")
            if (key.numFmtId != 0) w.write(""" applyNumberFormat="1"""")
            if (key.font != FONT_NORMAL) w.write(""" applyFont="1"""")
            w.write(""" applyAlignment="1"><alignment""")
            when (key.align) {
                XlsxAlign.General -> {}
                XlsxAlign.Left -> w.write(""" horizontal="left"""")
                XlsxAlign.Center -> w.write(""" horizontal="center"""")
                XlsxAlign.Right -> w.write(""" horizontal="right"""")
            }
            w.write(""" vertical="top" wrapText="1"/></xf>""")
        }
        w.write("</cellXfs>")
        w.write("""<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>""")
        w.write("</styleSheet>")
    }
}

// ---------------------------------------------------------------- 工具

// Excel 单元格上限 32767 字符
private const val MAX_CELL_LENGTH = 32767

internal fun xlsxColumnName(index: Int): String {
    var n = index + 1
    val sb = StringBuilder()
    while (n > 0) {
        val rem = (n - 1) % 26
        sb.append('A' + rem)
        n = (n - 1) / 26
    }
    return sb.reverse().toString()
}

// 估算显示宽度：CJK 等全角字符按 2 计，多行取最长一行
private fun displayWidth(text: String): Int = text.lineSequence().maxOfOrNull { line ->
    line.sumOf { ch -> if (ch.code >= 0x2E80) 2L else 1L }.toInt()
} ?: 0

internal fun escapeXml(text: String): String = buildString(text.length) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\t', '\n', '\r' -> append(ch)
            // XML 1.0 不允许的控制字符直接丢掉，否则 Excel 会报文件损坏
            else -> if (ch >= ' ' && ch != '￾' && ch != '￿') append(ch)
        }
    }
}

private fun workbookXml(sheetName: String): String {
    // 工作表名不能含 []:*?/\ 且最长 31 字符
    val safeName = sheetName.replace(Regex("""[\[\]:*?/\\]"""), "_").take(31).ifBlank { "Sheet1" }
    return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" """ +
        """xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""" +
        """<sheets><sheet name="${escapeXml(safeName)}" sheetId="1" r:id="rId1"/></sheets>""" +
        """</workbook>"""
}

private const val CONTENT_TYPES =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
        """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
        """<Default Extension="xml" ContentType="application/xml"/>""" +
        """<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""" +
        """<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" +
        """<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""" +
        """</Types>"""

private const val ROOT_RELS =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
        """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>""" +
        """</Relationships>"""

private const val WORKBOOK_RELS =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
        """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>""" +
        """<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""" +
        """</Relationships>"""
