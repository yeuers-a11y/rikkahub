package me.rerere.rikkahub.ui

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.SmoothStreamingState
import me.rerere.rikkahub.ui.components.richtext.StreamingFadeSpan
import me.rerere.rikkahub.ui.components.richtext.StreamingMarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.rememberSmoothStreamingText
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// 临时探针：测量流式渲染与最终渲染的高度差，定位段落间距问题，不会合并
@RunWith(AndroidJUnit4::class)
class StreamingSpacingProbeTest {
    @get:Rule
    val rule = createComposeRule()

    private val p1 = "第一段内容，这里是一些用来测试排版的中文文字，长度足够换行显示两到三行，看看间距是否一致。"
    private val p2 = "第二段内容正在生成，这里同样是中文文字，用来观察生成中和生成后的段落间距差异。"

    @Test
    fun staticHeights() {
        val cases = listOf(
            "final" to "$p1\n\n$p2",
            "finalTrailingNl" to "$p1\n\n$p2\n",
        )
        var hFinal = 0
        var hStreamFull = 0
        var hSplit = 0
        var hSplitNl = 0
        var hRefNl = 0
        val text = "$p1\n\n$p2"
        val fade = listOf(StreamingFadeSpan(text.length - 3, text.length, 0.5f))
        rule.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme {
                    Surface {
                        Column {
                            Box(Modifier.width(360.dp).onSizeChanged { hFinal = it.height }) {
                                MarkdownBlock(content = text)
                            }
                            Box(Modifier.width(360.dp).onSizeChanged { hStreamFull = it.height }) {
                                MarkdownBlock(content = text, streaming = true)
                            }
                            Box(Modifier.width(360.dp).onSizeChanged { hSplit = it.height }) {
                                StreamingMarkdownBlock(
                                    state = SmoothStreamingState(text = text, isAnimating = true, fadeSpans = fade),
                                    onClickCitation = {},
                                )
                            }
                            Box(Modifier.width(360.dp).onSizeChanged { hSplitNl = it.height }) {
                                StreamingMarkdownBlock(
                                    state = SmoothStreamingState(text = text + "\n", isAnimating = true, fadeSpans = fade),
                                    onClickCitation = {},
                                )
                            }
                            Box(Modifier.width(360.dp).onSizeChanged { hRefNl = it.height }) {
                                MarkdownBlock(content = text + "\n")
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        Log.i(TAG, "STATIC final=$hFinal streamFull=$hStreamFull split=$hSplit splitNl=$hSplitNl refNl=$hRefNl density=${rule.density.density} cases=${cases.size}")
    }

    @Test
    fun dynamicHeights() {
        val full = "$p1\n\n$p2\n\n第三段，再来一段用来确认第二段完成以后的情况，也是中文文字。"
        var content by mutableStateOf("")
        var streaming by mutableStateOf(true)
        var hStream = 0
        var hRef = 0
        var shownText = ""
        var fadeCount = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme {
                    Surface {
                        Column {
                            val state = rememberSmoothStreamingText(content = content, streaming = streaming)
                            shownText = state.text
                            fadeCount = state.fadeSpans.size
                            Box(Modifier.width(360.dp).onSizeChanged { hStream = it.height }) {
                                StreamingMarkdownBlock(state = state, onClickCitation = {})
                            }
                            Box(Modifier.width(360.dp).onSizeChanged { hRef = it.height }) {
                                key(state.text) { MarkdownBlock(content = state.text.trimEnd('\n')) }
                            }
                        }
                    }
                }
            }
        }
        var i = 0
        var frame = 0
        while (frame < 1200) {
            if (i < full.length) {
                i = minOf(full.length, i + 3)
                content = full.substring(0, i)
            } else {
                streaming = false
            }
            rule.mainClock.advanceTimeBy(32)
            rule.waitForIdle()
            val tail = shownText.takeLast(6).replace("\n", "\\n")
            Log.i(TAG, "DYN f=$frame len=${shownText.length} fades=$fadeCount stream=$hStream ref=$hRef diff=${hStream - hRef} tail=$tail")
            frame++
            if (!streaming && shownText.length == full.length && fadeCount == 0) {
                rule.mainClock.advanceTimeBy(500)
                rule.waitForIdle()
                Log.i(TAG, "DYN end stream=$hStream ref=$hRef")
                break
            }
        }
    }

    private companion object {
        const val TAG = "SpacingProbe"
    }
}
