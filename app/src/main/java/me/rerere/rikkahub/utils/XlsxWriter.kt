package me.rerere.rikkahub.utils

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val XLSX_MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

/**
 * 不依赖 POI 的最小 XLSX 生成器：单工作表、首行加粗并冻结、按内容估算列宽。
 * 纯数字（无前导零、整数部分不超过 11 位）写成数值单元格，其余一律写成内联字符串，
 * 这样手机号、编号之类的前导零不会被 Excel 吃掉。
 */
fun writeXlsx(
    header: List<String>,
    rows: List<List<String>>,
    out: OutputStream,
    sheetName: String = "Sheet1",
) {
    val allRows = listOf(header) + rows
    val columnCount = allRows.maxOfOrNull { it.size } ?: 0

    ZipOutputStream(out).use { zip ->
        fun entry(name: String, content: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }

        entry("[Content_Types].xml", CONTENT_TYPES)
        entry("_rels/.rels", ROOT_RELS)
        entry("xl/workbook.xml", workbookXml(sheetName))
        entry("xl/_rels/workbook.xml.rels", WORKBOOK_RELS)
        entry("xl/styles.xml", STYLES)
        entry("xl/worksheets/sheet1.xml", sheetXml(allRows, columnCount, hasHeader = header.isNotEmpty()))
    }
}

private fun sheetXml(rows: List<List<String>>, columnCount: Int, hasHeader: Boolean): String = buildString {
    append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
    append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
    if (rows.isNotEmpty() && columnCount > 0) {
        append("""<dimension ref="A1:${columnName(columnCount - 1)}${rows.size}"/>""")
    }
    if (hasHeader && rows.size > 1) {
        append("""<sheetViews><sheetView workbookViewId="0">""")
        append("""<pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/>""")
        append("""</sheetView></sheetViews>""")
    }
    if (columnCount > 0) {
        append("<cols>")
        for (col in 0 until columnCount) {
            val width = rows.maxOf { row -> row.getOrNull(col)?.let(::displayWidth) ?: 0 }
                .coerceIn(6, 60) + 2
            append("""<col min="${col + 1}" max="${col + 1}" width="$width" customWidth="1"/>""")
        }
        append("</cols>")
    }
    append("<sheetData>")
    rows.forEachIndexed { rowIndex, row ->
        val rowNumber = rowIndex + 1
        append("""<row r="$rowNumber">""")
        row.forEachIndexed { col, raw ->
            val ref = "${columnName(col)}$rowNumber"
            val style = if (hasHeader && rowIndex == 0) 1 else 0
            val value = raw.trim()
            when {
                value.isEmpty() -> append("""<c r="$ref" s="$style"/>""")
                style == 0 && NUMBER_REGEX.matches(value) ->
                    append("""<c r="$ref" s="$style"><v>$value</v></c>""")

                else -> {
                    append("""<c r="$ref" s="$style" t="inlineStr"><is><t xml:space="preserve">""")
                    append(escapeXml(raw.take(MAX_CELL_LENGTH)))
                    append("</t></is></c>")
                }
            }
        }
        append("</row>")
    }
    append("</sheetData>")
    append("</worksheet>")
}

// 0 开头的整数（如 007）保留为文本，小数 0.5 可以；整数部分超过 11 位时
// Excel 常规格式会显示成科学计数法（身份证号、订单号），也保留为文本
private val NUMBER_REGEX = Regex("""-?(0|[1-9]\d{0,10})(\.\d{1,10})?""")

// Excel 单元格上限 32767 字符
private const val MAX_CELL_LENGTH = 32767

private fun columnName(index: Int): String {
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

private fun escapeXml(text: String): String = buildString(text.length) {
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

// xf 0：普通单元格；xf 1：表头加粗。都顶部对齐并自动换行
private const val STYLES =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
        """<fonts count="2"><font><sz val="11"/><name val="Calibri"/></font>""" +
        """<font><b/><sz val="11"/><name val="Calibri"/></font></fonts>""" +
        """<fills count="2"><fill><patternFill patternType="none"/></fill>""" +
        """<fill><patternFill patternType="gray125"/></fill></fills>""" +
        """<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""" +
        """<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""" +
        """<cellXfs count="2">""" +
        """<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1">""" +
        """<alignment vertical="top" wrapText="1"/></xf>""" +
        """<xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1">""" +
        """<alignment vertical="top" wrapText="1"/></xf>""" +
        """</cellXfs>""" +
        """<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>""" +
        """</styleSheet>"""
