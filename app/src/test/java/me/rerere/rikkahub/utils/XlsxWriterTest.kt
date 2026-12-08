package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class XlsxWriterTest {

    // ------------------------------------------------------------ 列名

    @Test
    fun `column names roll over after Z`() {
        assertEquals("A", xlsxColumnName(0))
        assertEquals("Z", xlsxColumnName(25))
        assertEquals("AA", xlsxColumnName(26))
        assertEquals("AZ", xlsxColumnName(51))
        assertEquals("BA", xlsxColumnName(52))
        assertEquals("ZZ", xlsxColumnName(701))
        assertEquals("AAA", xlsxColumnName(702))
    }

    // ------------------------------------------------------------ 转义

    @Test
    fun `escape xml special characters`() {
        assertEquals("a &lt;b&gt; &amp; &quot;c&quot;", escapeXml("a <b> & \"c\""))
    }

    @Test
    fun `escape keeps tabs and newlines but drops other control characters`() {
        assertEquals("a\tb\nc\rd", escapeXml("a\tb\nc\rd"))
        assertEquals("ab", escapeXml("a\u0001\u0008b"))
        assertEquals("ab", escapeXml("a￾b￿"))
    }

    // ------------------------------------------------------------ 数字识别

    @Test
    fun `plain numbers`() {
        assertEquals(XlsxNumber("3.5", "0.0"), parseXlsxNumber("3.5"))
        assertEquals(XlsxNumber("-12", null), parseXlsxNumber("-12"))
        assertEquals(XlsxNumber("0", null), parseXlsxNumber("0"))
        assertEquals(XlsxNumber("0.5", "0.0"), parseXlsxNumber(" 0.5 "))
        // 末尾的 0 靠格式保留，不会显示成 3.5
        assertEquals(XlsxNumber("3.50", "0.00"), parseXlsxNumber("3.50"))
        assertEquals(XlsxNumber("13800138000", null), parseXlsxNumber("13800138000"))
    }

    @Test
    fun `identifiers stay text`() {
        assertNull(parseXlsxNumber("007"))
        assertNull(parseXlsxNumber("00"))
        // 12 位以上整数在 Excel 常规格式里会变成科学计数法
        assertNull(parseXlsxNumber("123456789012"))
        assertNull(parseXlsxNumber("110101199003071234"))
        assertNull(parseXlsxNumber("1.2.3"))
        assertNull(parseXlsxNumber("1e5"))
        assertNull(parseXlsxNumber("+5"))
        assertNull(parseXlsxNumber("2026-12-08"))
        assertNull(parseXlsxNumber("v1.0"))
        assertNull(parseXlsxNumber(""))
        assertNull(parseXlsxNumber("   "))
    }

    @Test
    fun `thousands separators`() {
        assertEquals(XlsxNumber("1234", "#,##0"), parseXlsxNumber("1,234"))
        assertEquals(XlsxNumber("-1234567.50", "#,##0.00"), parseXlsxNumber("-1,234,567.50"))
        // 分组不规范的不认
        assertNull(parseXlsxNumber("12,34"))
        assertNull(parseXlsxNumber("1,2345"))
        assertNull(parseXlsxNumber("0,123"))
    }

    @Test
    fun `percentages are stored as fractions`() {
        assertEquals(XlsxNumber("0.12", "0%"), parseXlsxNumber("12%"))
        assertEquals(XlsxNumber("0.125", "0.0%"), parseXlsxNumber("12.5%"))
        assertEquals(XlsxNumber("-0.03", "0%"), parseXlsxNumber("-3 %"))
        assertEquals(XlsxNumber("12.34", "0%"), parseXlsxNumber("1,234%"))
        assertNull(parseXlsxNumber("%"))
        assertNull(parseXlsxNumber("12%%"))
    }

    @Test
    fun `currency prefixes and suffix`() {
        assertEquals(XlsxNumber("3.5", "\"¥\"#,##0.0"), parseXlsxNumber("¥3.5"))
        assertEquals(XlsxNumber("1200", "\"$\"#,##0"), parseXlsxNumber("$1,200"))
        assertEquals(XlsxNumber("-3", "\"€\"#,##0"), parseXlsxNumber("€-3"))
        assertEquals(XlsxNumber("-3.00", "\"£\"#,##0.00"), parseXlsxNumber("-£3.00"))
        assertEquals(XlsxNumber("100", "#,##0\"元\""), parseXlsxNumber("100元"))
        assertEquals(XlsxNumber("5", "\"￥\"#,##0"), parseXlsxNumber("￥ 5"))
        // 两边都有负号、或符号不认识，都按文本
        assertNull(parseXlsxNumber("-¥-3"))
        assertNull(parseXlsxNumber("₿3"))
        assertNull(parseXlsxNumber("¥"))
    }

    @Test
    fun `too many digits stay text`() {
        assertNull(parseXlsxNumber("1,234,567,890,123,456"))
        assertNull(parseXlsxNumber("1.12345678901"))
    }

    // ------------------------------------------------------------ 整个文件

    @Test
    fun `generated package is well formed and complete`() {
        val parts = generate()
        assertEquals(
            setOf(
                "[Content_Types].xml",
                "_rels/.rels",
                "xl/workbook.xml",
                "xl/_rels/workbook.xml.rels",
                "xl/worksheets/sheet1.xml",
                "xl/worksheets/_rels/sheet1.xml.rels",
                "xl/styles.xml",
            ),
            parts.keys,
        )
        parts.values.forEach { parse(it) } // 每个部件都是合法 XML
    }

    @Test
    fun `cells are written with the right types`() {
        val sheet = parse(generate().getValue("xl/worksheets/sheet1.xml"))
        val cells = sheet.getElementsByTagName("c")
        val byRef = (0 until cells.length).associate { i ->
            val el = cells.item(i) as org.w3c.dom.Element
            el.getAttribute("r") to el
        }
        // 表头即使是数字也写成文本
        assertEquals("inlineStr", byRef.getValue("B1").getAttribute("t"))
        // 数值单元格没有 t 属性，值写在 <v>
        assertEquals("", byRef.getValue("B2").getAttribute("t"))
        assertEquals("0.125", byRef.getValue("B2").getElementsByTagName("v").item(0).textContent)
        // 前导零保留为文本
        assertEquals("inlineStr", byRef.getValue("C2").getAttribute("t"))
        assertEquals("007", byRef.getValue("C2").textContent)
        // 控制字符被去掉，换行保留
        assertEquals("多行\n第二行", byRef.getValue("A3").textContent)
    }

    @Test
    fun `header row is frozen and links become hyperlinks`() {
        val parts = generate()
        val sheet = parse(parts.getValue("xl/worksheets/sheet1.xml"))
        assertEquals(1, sheet.getElementsByTagName("pane").length)

        val hyperlinks = sheet.getElementsByTagName("hyperlink")
        assertEquals(1, hyperlinks.length)
        assertEquals("D2", (hyperlinks.item(0) as org.w3c.dom.Element).getAttribute("ref"))

        val rels = parse(parts.getValue("xl/worksheets/_rels/sheet1.xml.rels"))
        val rel = rels.getElementsByTagName("Relationship").item(0) as org.w3c.dom.Element
        assertEquals("https://example.com/?a=1&b=2", rel.getAttribute("Target"))
        assertEquals("External", rel.getAttribute("TargetMode"))
    }

    @Test
    fun `unsafe links are not written`() {
        val parts = generate(link = "javascript:alert(1)")
        assertFalse(parts.containsKey("xl/worksheets/_rels/sheet1.xml.rels"))
        assertEquals(0, parse(parts.getValue("xl/worksheets/sheet1.xml")).getElementsByTagName("hyperlink").length)
    }

    @Test
    fun `alignment and number formats end up in styles`() {
        val styles = String(generate().getValue("xl/styles.xml"))
        assertTrue(styles.contains("""horizontal="center""""))
        assertTrue(styles.contains("""horizontal="right""""))
        assertTrue(styles.contains("""formatCode="0.0%""""))
        assertTrue(styles.contains("""formatCode="&quot;¥&quot;#,##0""""))
    }

    @Test
    fun `empty table still produces a valid file`() {
        val parts = unzip(ByteArrayOutputStream().also { writeXlsx(emptyList(), emptyList(), it) }.toByteArray())
        parts.values.forEach { parse(it) }
    }

    // ------------------------------------------------------------ 辅助

    private fun generate(link: String = "https://example.com/?a=1&b=2"): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        writeXlsx(
            header = listOf("名称", "2024", "编号", "链接").map { XlsxCell(it) },
            rows = listOf(
                listOf(XlsxCell("苹果"), XlsxCell("12.5%"), XlsxCell("007"), XlsxCell("官网", link)),
                listOf(XlsxCell("多行\n第二行\u0001"), XlsxCell("¥3"), XlsxCell(""), XlsxCell("x")),
            ),
            out = out,
            alignments = listOf(XlsxAlign.General, XlsxAlign.Right, XlsxAlign.Center),
        )
        return unzip(out.toByteArray())
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }

    private fun parse(bytes: ByteArray): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(bytes))
}
