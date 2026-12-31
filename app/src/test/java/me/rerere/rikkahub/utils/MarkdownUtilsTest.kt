package me.rerere.rikkahub.utils

import androidx.compose.ui.text.style.BaselineShift
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownUtilsTest {

    @Test
    fun `strip html tags but keep text`() {
        assertEquals("标题\n内容", "<details>\n<summary>标题</summary>\n\n内容\n\n</details>".stripMarkdown())
    }

    @Test
    fun `strip inline html tags with attributes`() {
        assertEquals("这是重点文字", "这是<b class=\"x\">重点</b><span style='color:red'>文字</span>".stripMarkdown())
    }

    @Test
    fun `block html tags do not join sentences`() {
        assertEquals("第一行\n第二行", "第一行<br/>第二行".stripMarkdown())
    }

    @Test
    fun `strip html comments and style blocks`() {
        assertEquals("正文", "<!-- 注释 --><style>.a{color:red}</style>正文".stripMarkdown())
    }

    @Test
    fun `decode common html entities`() {
        assertEquals("a < b & c", "a &lt; b &amp; c".stripMarkdown())
    }

    @Test
    fun `keep comparison signs that are not tags`() {
        assertEquals("1 < 2 且 3 > 2", "1 < 2 且 3 > 2".stripMarkdown())
        assertEquals("条件 x<y && y>0", "条件 x<y && y>0".stripMarkdown())
    }

    @Test
    fun `keep email autolink text`() {
        // 解析器不支持邮箱自动链接，界面上原样显示，朗读也保留原文
        assertEquals("联系 <p@example.com>", "联系 <p@example.com>".stripMarkdown())
    }

    @Test
    fun `keep bracket style tts markers`() {
        assertEquals("(开心) 你好 [笑]", "(开心) 你好 [笑]".stripMarkdown())
    }

    @Test
    fun `strip markdown syntax`() {
        assertEquals(
            "标题\n这是重点和链接\n第一项\n第二项\n引用",
            "# 标题\n\n这是**重点**和[链接](https://example.com)\n\n- 第一项\n- 第二项\n\n> 引用".stripMarkdown()
        )
    }

    @Test
    fun `skip code`() {
        assertEquals("运行 即可\n结束", "运行 `ls` 即可\n\n```kotlin\nval a = 1\n```\n\n结束".stripMarkdown())
    }

    @Test
    fun `escape tildes between digits`() {
        assertEquals(
            "单次查询白烧约 3\\~4k token，连查 3\\~5 次",
            "单次查询白烧约 3~4k token，连查 3~5 次".escapeRangeTildes()
        )
        assertEquals("2024\\~2025 年", "2024~2025 年".escapeRangeTildes())
        assertEquals("1\\~2~abc~3", "1~2~abc~3".escapeRangeTildes())
    }

    @Test
    fun `keep strikethrough tildes`() {
        assertEquals("~删除~ 和 ~~删除~~", "~删除~ 和 ~~删除~~".escapeRangeTildes())
        assertEquals("版本 3~beta~ 正常", "版本 3~beta~ 正常".escapeRangeTildes())
    }

    @Test
    fun `do not escape tildes that are already escaped`() {
        assertEquals("3\\~4k", "3\\~4k".escapeRangeTildes())
    }

    @Test
    fun `keep tildes in code and math`() {
        assertEquals("`1~2`", "`1~2`".escapeRangeTildes())
        assertEquals("```\n1~2\n```", "```\n1~2\n```".escapeRangeTildes())
        assertEquals("  ```\n1~2\n  ```", "  ```\n1~2\n  ```".escapeRangeTildes())
        assertEquals("~~~kotlin\n1~2\n~~~", "~~~kotlin\n1~2\n~~~".escapeRangeTildes())
        assertEquals("\$1~2\$", "\$1~2\$".escapeRangeTildes())
        assertEquals("\$\$1~2\$\$", "\$\$1~2\$\$".escapeRangeTildes())
        assertEquals("\\(1~2\\)", "\\(1~2\\)".escapeRangeTildes())
    }

    @Test
    fun `keep tildes in html attributes but escape content`() {
        assertEquals(
            "<a href=\"1~2\">3\\~4</a>",
            "<a href=\"1~2\">3~4</a>".escapeRangeTildes()
        )
    }

    @Test
    fun `convert superscript subscript and mark`() {
        assertEquals("E = mc<sup>2</sup>", "E = mc^2^".convertExtendedInlineSyntax())
        assertEquals("H<sub>2</sub>O 和 CO<sub>2</sub>", "H~2~O 和 CO~2~".convertExtendedInlineSyntax())
        assertEquals("x<sub>i</sub><sup>2</sup>", "x~i~^2^".convertExtendedInlineSyntax())
        assertEquals("10<sup>-3</sup> m", "10^-3^ m".convertExtendedInlineSyntax())
        assertEquals("(a+b)<sup>n</sup>", "(a+b)^n^".convertExtendedInlineSyntax())
        assertEquals("这是<mark>重点</mark>内容", "这是==重点==内容".convertExtendedInlineSyntax())
        assertEquals("这是 <mark>两个 词</mark> 内容", "这是 ==两个 词== 内容".convertExtendedInlineSyntax())
    }

    @Test
    fun `leave strikethrough and plain text alone`() {
        listOf(
            "~~删除~~",
            "好的^_^",
            "好的^o^",
            "周一~周五、周六~周日",
            "2^10+3^5",
            "a ^b c^",
            "x^ 2^",
            "x==1 and y==2",
            "a == b == c",
            "=====",
            "脚注[^1]和[^2]",
            "x^2 和 y^3",
            "~删除~ 和 ~~删除~~",
        ).forEach { assertEquals(it, it, it.convertExtendedInlineSyntax()) }
    }

    @Test
    fun `leave code math links and urls alone`() {
        listOf(
            "`x^2^`",
            "```\nH~2~O\n```",
            "\$x^2^\$",
            "\\(x^2^\\)",
            "[链接](https://a.com/x^2^)",
            "见 https://example.com/~a~b 这里",
            "<a title=\"x^2^\">t</a>",
            "x\\^2^",
        ).forEach { assertEquals(it, it, it.convertExtendedInlineSyntax()) }
    }

    @Test
    fun `preprocess escapes ranges before subscripts`() {
        assertEquals("约 3\\~4k，H<sub>2</sub>O", "约 3~4k，H~2~O".preprocessMarkdown())
        assertEquals("1\\~2", "1~2".preprocessMarkdown())
    }

    @Test
    fun `superscript and subscript render as shifted text`() {
        val paragraph = parseMarkdown("H~2~O 和 E = mc^2^ 和 ==重点==".preprocessMarkdown()).blocks.single()
        val styled = (paragraph as MarkdownBlock.Paragraph).content.filterIsInstance<MarkdownInline.Styled>()
        assertEquals(3, styled.size)
        assertEquals(BaselineShift.Subscript, styled[0].style.baselineShift)
        assertEquals("2", (styled[0].children.single() as MarkdownInline.Text).text)
        assertEquals(BaselineShift.Superscript, styled[1].style.baselineShift)
        assertTrue(styled[2].style.background.alpha > 0f)
    }

    @Test
    fun `strip markdown keeps script text`() {
        assertEquals("H2O 和 x2", "H~2~O 和 x^2^".stripMarkdown())
    }

    @Test
    fun `clipboard plain text strips markdown syntax while preserving structure code and tables`() {
        val md = """
            ### 12 月财务汇总

            这是**重点结论**，涉及 `1122 应收账款` 和 [系统入口](https://acct.xins.live)[citation,xins.live](abc123)。

            - 第一项：已核对
            - 第二项：待复核

            1. 检查凭证
            2. 导出报表

            | 科目 | 金额 |
            | --- | ---: |
            | 应收账款 | 12,500.00 |
            | 银行存款 | 88,000.00 |

            ```sql
            SELECT * FROM vouchers LIMIT 5;
            ```
        """.trimIndent()

        val plain = md.toPlainTextForClipboard()
        assertTrue(plain.contains("12 月财务汇总"))
        assertTrue(plain.contains("这是重点结论，涉及 1122 应收账款 和 系统入口 (https://acct.xins.live)。"))
        assertTrue(plain.contains("• 第一项：已核对"))
        assertTrue(plain.contains("1. 检查凭证"))
        assertTrue(plain.contains("2. 导出报表"))
        assertTrue(plain.contains("科目 | 金额"))
        assertTrue(plain.contains("应收账款 | 12,500.00"))
        assertTrue(plain.contains("SELECT * FROM vouchers LIMIT 5;"))
        // 不应残留 Markdown 排版标记或内部搜索引用角标
        assertTrue("###" !in plain)
        assertTrue("**" !in plain)
        assertTrue("---:" !in plain)
        assertTrue("```" !in plain)
        assertTrue("citation," !in plain)
    }
}
