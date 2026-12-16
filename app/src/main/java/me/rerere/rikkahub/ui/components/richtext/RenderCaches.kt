package me.rerere.rikkahub.ui.components.richtext

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.bettertext.highlight.CodeHighlighter
import me.rerere.bettertext.highlight.HighlightTextColorPalette
import me.rerere.bettertext.highlight.LocalCodeHighlighter
import me.rerere.bettertext.highlight.MAX_HIGHLIGHTED_LENGTH
import me.rerere.bettertext.markdown.MarkdownDocument
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.rememberMarkdownDocument
import me.rerere.rikkahub.utils.preprocessMarkdown

/**
 * 解析好的 Markdown 文档缓存。
 *
 * LazyColumn 里的消息滑出屏幕后组合状态就被丢掉了，再滑回来 BetterText 会在主线程同步把整段
 * Markdown 重新解析一遍（intellij-markdown + jsoup），长消息一次就是好几帧，滑动时一顿一顿的。
 * 这里按内容缓存解析结果，并允许后台线程提前解析（见 [prewarm]），滑入屏幕时直接拿现成的。
 *
 * 文档是不可变的 AST，多处共享同一个实例没有问题。容量按源码字符数算。
 */
internal object MarkdownDocumentCache {
    private const val MAX_CHARS = 2_500_000

    private data class Key(val content: String, val softBreakAsLineBreak: Boolean)

    private val cache = object : LruCache<Key, MarkdownDocument>(MAX_CHARS) {
        override fun sizeOf(key: Key, value: MarkdownDocument): Int = key.content.length.coerceAtLeast(1)
    }

    fun peek(content: String, softBreakAsLineBreak: Boolean): MarkdownDocument? =
        cache.get(Key(content, softBreakAsLineBreak))

    /** 取缓存，没有就当场解析；可以在任意线程调用 */
    fun get(content: String, softBreakAsLineBreak: Boolean): MarkdownDocument {
        val key = Key(content, softBreakAsLineBreak)
        cache.get(key)?.let { return it }
        val document = parse(content, softBreakAsLineBreak)
        cache.put(key, document)
        return document
    }

    /** 后台预解析；已经缓存过的直接跳过。超过单条上限的内容不预解析，免得把别的都挤出去 */
    fun prewarm(content: String, softBreakAsLineBreak: Boolean = true) {
        if (content.isBlank() || content.length > MAX_CHARS / 8) return
        get(content, softBreakAsLineBreak)
    }

    /** 只读缓存、不写入；给显示期间不断变化的内容用，免得把一串中间状态塞进缓存 */
    fun peekOrParse(content: String, softBreakAsLineBreak: Boolean): MarkdownDocument =
        peek(content, softBreakAsLineBreak) ?: parse(content, softBreakAsLineBreak)

    // 和 BetterText 的 rememberMarkdownDocument 首次组合时的解析方式保持一致
    private fun parse(content: String, softBreakAsLineBreak: Boolean): MarkdownDocument =
        MarkdownStreamParser(softBreakAsLineBreak).parse(content.preprocessMarkdown(), false)
}

private class DocumentHolder {
    var document: MarkdownDocument? = null
}

/**
 * 取要渲染的 Markdown 文档：
 * - 生成中的内容交给 BetterText 的增量解析器（后台线程解析，只重解析末尾变化的块）；
 * - 刚进入组合（消息滑进屏幕）时走 [MarkdownDocumentCache]，命中缓存时零解析；
 * - 显示期间内容变了（生成刚结束、翻译流式写入、渐显动画里不断变长的前缀），先沿用上一帧的文档，
 *   后台解析完再换上，不在主线程卡一下；这些中间状态不写缓存，最终文本由聊天页的后台预解析补进去。
 */
@Composable
internal fun rememberCachedMarkdownDocument(
    content: String,
    softBreakAsLineBreak: Boolean,
    streaming: Boolean,
): MarkdownDocument {
    val holder = remember { DocumentHolder() }
    val document = if (streaming) {
        val rendered = remember(content) { content.preprocessMarkdown() }
        rememberMarkdownDocument(rendered, softBreakAsLineBreak, true)
    } else {
        val immediate = remember(content, softBreakAsLineBreak) {
            MarkdownDocumentCache.peek(content, softBreakAsLineBreak)
                ?: if (holder.document == null) MarkdownDocumentCache.get(content, softBreakAsLineBreak) else null
        }
        if (immediate != null) {
            immediate
        } else {
            val previous = holder.document!!
            produceState(initialValue = previous, content, softBreakAsLineBreak) {
                value = withContext(Dispatchers.Default) {
                    MarkdownDocumentCache.peekOrParse(content, softBreakAsLineBreak)
                }
            }.value
        }
    }
    SideEffect { holder.document = document }
    return document
}

/**
 * 代码高亮结果缓存。代码块滑出屏幕再滑回来时不必重新跑一遍词法分析。
 */
private object HighlightCache {
    private const val MAX_CHARS = 400_000

    private data class Key(
        val code: String,
        val language: String,
        val colors: HighlightTextColorPalette,
        val highlighter: CodeHighlighter,
    )

    private val cache = object : LruCache<Key, AnnotatedString>(MAX_CHARS) {
        override fun sizeOf(key: Key, value: AnnotatedString): Int = key.code.length.coerceAtLeast(1)
    }

    fun get(
        code: String,
        language: String,
        colors: HighlightTextColorPalette,
        highlighter: CodeHighlighter,
        cacheable: Boolean,
    ): AnnotatedString {
        // 和 BetterText 的 rememberHighlightedCode 一样，太长的代码不高亮
        if (code.length > MAX_HIGHLIGHTED_LENGTH) return AnnotatedString(code)
        // 生成中的代码每帧都在变，存进去只会把完整代码块的结果挤掉
        if (!cacheable) return highlighter.highlightToAnnotatedString(code, language, colors)
        val key = Key(code, language, colors, highlighter)
        cache.get(key)?.let { return it }
        val highlighted = highlighter.highlightToAnnotatedString(code, language, colors)
        cache.put(key, highlighted)
        return highlighted
    }
}

/** 带全局缓存的 [me.rerere.bettertext.highlight.rememberHighlightedCode] */
@Composable
internal fun rememberCachedHighlightedCode(
    code: String,
    language: String,
    colors: HighlightTextColorPalette,
    cacheable: Boolean = true,
): AnnotatedString {
    val highlighter = LocalCodeHighlighter.current
    return remember(code, language, colors, highlighter, cacheable) {
        HighlightCache.get(code, language, colors, highlighter, cacheable)
    }
}
