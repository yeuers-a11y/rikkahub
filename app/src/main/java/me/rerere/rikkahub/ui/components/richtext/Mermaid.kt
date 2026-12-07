package me.rerere.rikkahub.ui.components.richtext

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.utils.escapeHtml
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.toCssHex
import me.rerere.ui.toast.ToastType
import me.rerere.ui.webview.WEB_VIEW_ASSET_URL
import me.rerere.ui.webview.WEB_VIEW_BASE_URL
import me.rerere.ui.webview.WebView
import me.rerere.ui.webview.WebViewContentCache
import me.rerere.ui.webview.rememberWebViewState

private val MERMAID_MIN_HEIGHT = 200.dp
private val MERMAID_MAX_HEIGHT = 420.dp
private const val MERMAID_MIN_LOADING_MS = 1000L
private const val MERMAID_FALLBACK_REVEAL_MS = 2500L

@Composable
fun Mermaid(
    code: String,
    modifier: Modifier = Modifier,
    revealKey: String = "mermaid:${code.hashCode()}",
    onRegisterActions: ((onPreview: () -> Unit, onExportPng: () -> Unit) -> Unit)? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val darkMode = LocalDarkMode.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val coordinator = LocalMessageRevealCoordinator.current
    val isLive = coordinator != null && coordinator.isLiveSession
    val isRevealed = if (isLive) coordinator.isRevealed(revealKey) else true

    var contentHeightDp by remember(code) { mutableStateOf(MERMAID_MIN_HEIGHT) }
    var mermaidRendered by remember(code) { mutableStateOf(false) }
    val startedAtMs = remember(revealKey) { SystemClock.elapsedRealtime() }

    LaunchedEffect(revealKey, mermaidRendered, isRevealed, isLive) {
        if (isLive && !isRevealed) {
            if (mermaidRendered) {
                val remaining = MERMAID_MIN_LOADING_MS - (SystemClock.elapsedRealtime() - startedAtMs)
                if (remaining > 0L) delay(remaining)
                coordinator.markRevealed(revealKey)
            } else {
                // 兜底：若 Mermaid 语法错误导致 JS 未回调，超时后仍放行，避免队列卡死
                delay(MERMAID_FALLBACK_REVEAL_MS)
                coordinator.markRevealed(revealKey)
            }
        }
    }

    val jsInterface = remember(code) {
        MermaidInterface(
            onExportImage = { base64Image ->
                runCatching {
                    activity?.let {
                        try {
                            val imageBytes = Base64.decode(base64Image, Base64.DEFAULT)
                            val bitmap =
                                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                            context.exportImage(
                                it,
                                bitmap,
                                "mermaid_${System.currentTimeMillis()}.png"
                            )
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    toaster.show(
                        context.getString(R.string.mermaid_export_success),
                        type = ToastType.Success
                    )
                }.onFailure {
                    it.printStackTrace()
                    toaster.show(
                        context.getString(R.string.mermaid_export_failed),
                        type = ToastType.Error
                    )
                }
            },
            onContentHeight = { cssHeightPx ->
                scope.launch {
                    if (cssHeightPx > 0f) {
                        contentHeightDp = cssHeightPx.dp.coerceIn(MERMAID_MIN_HEIGHT, MERMAID_MAX_HEIGHT)
                    }
                    mermaidRendered = true
                }
            },
        )
    }

    val html = remember(code, colorScheme, darkMode) {
        buildMermaidHtml(
            code = code,
            colorScheme = colorScheme,
        )
    }

    val webViewState = rememberWebViewState(
        data = html,
        baseUrl = WEB_VIEW_BASE_URL,
        mimeType = "text/html",
        encoding = "UTF-8",
        interfaces = mapOf(
            "AndroidInterface" to jsInterface
        ),
        settings = {
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
    )

    SideEffect {
        onRegisterActions?.invoke(
            {
                val contentId = WebViewContentCache.store(context.cacheDir, html)
                navController.navigate(Screen.WebView(contentId = contentId))
            },
            {
                webViewState.webView?.evaluateJavascript("exportSvgToPng();", null)
            },
        )
    }

    val contentAlpha by animateFloatAsState(
        targetValue = if (isRevealed) 1f else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "MermaidContentAlpha",
    )
    val skeletonAlpha by animateFloatAsState(
        targetValue = if (isRevealed) 0f else 1f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "MermaidSkeletonAlpha",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
            )
            .height(contentHeightDp),
    ) {
        WebView(
            state = webViewState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = contentAlpha },
        )

        if (skeletonAlpha > 0.005f) {
            MermaidLoadingBody(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = skeletonAlpha },
            )
        }
    }
}

@Composable
private fun MermaidLoadingBody(
    modifier: Modifier = Modifier,
) {
    val barColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.14f)
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .shimmer(isLoading = true),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.fillMaxWidth(0.42f).height(22.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
            Row(
                modifier = Modifier.fillMaxWidth(0.78f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
                Box(Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
            }
            Box(Modifier.fillMaxWidth(0.52f).height(20.dp).clip(RoundedCornerShape(8.dp)).background(barColor))
            Text(
                text = "正在绘制图示...",
                fontSize = 11.sp,
                lineHeight = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

private class MermaidInterface(
    private val onExportImage: (String) -> Unit,
    private val onContentHeight: (Float) -> Unit,
) {
    @JavascriptInterface
    fun exportImage(base64Image: String) {
        onExportImage(base64Image)
    }

    @JavascriptInterface
    fun reportContentHeight(heightCssPx: Float) {
        onContentHeight(heightCssPx)
    }
}

private fun buildMermaidHtml(
    code: String,
    colorScheme: ColorScheme,
): String {
    val primaryColor = colorScheme.primaryContainer.toCssHex()
    val secondaryColor = colorScheme.secondaryContainer.toCssHex()
    val tertiaryColor = colorScheme.tertiaryContainer.toCssHex()
    val background = colorScheme.surfaceContainer.toCssHex()
    val surface = colorScheme.surface.toCssHex()
    val onPrimary = colorScheme.onPrimaryContainer.toCssHex()
    val onSecondary = colorScheme.onSecondaryContainer.toCssHex()
    val onTertiary = colorScheme.onTertiaryContainer.toCssHex()
    val onBackground = colorScheme.onBackground.toCssHex()
    val errorColor = colorScheme.error.toCssHex()
    val onErrorColor = colorScheme.onError.toCssHex()

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes">
            <script src="${WEB_VIEW_ASSET_URL}/html/mermaid.min.js"></script>
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                    width: 100%;
                    height: 100%;
                    min-height: 100vh;
                    box-sizing: border-box;
                    display: flex;
                    justify-content: center;
                    align-items: center;
                    background-color: ${background};
                    overflow: hidden;
                }
                .mermaid {
                    margin: 0;
                    padding: 12px;
                    width: 100%;
                    height: 100%;
                    min-height: 100vh;
                    box-sizing: border-box;
                    display: flex;
                    justify-content: center;
                    align-items: center;
                }
                .mermaid svg {
                    display: block;
                    width: 100% !important;
                    max-width: 100% !important;
                    height: auto !important;
                    max-height: calc(100vh - 24px);
                    margin: auto;
                    background: transparent !important;
                }
            </style>
        </head>
        <body>
            <pre class="mermaid">
                ${code.escapeHtml()}
            </pre>
            <script>
              mermaid.initialize({
                    startOnLoad: false,
                    theme: 'base',
                    themeVariables: {
                        primaryColor: '${primaryColor}',
                        primaryTextColor: '${onPrimary}',
                        primaryBorderColor: '${primaryColor}',

                        secondaryColor: '${secondaryColor}',
                        secondaryTextColor: '${onSecondary}',
                        secondaryBorderColor: '${secondaryColor}',

                        tertiaryColor: '${tertiaryColor}',
                        tertiaryTextColor: '${onTertiary}',
                        tertiaryBorderColor: '${tertiaryColor}',

                        background: '${background}',
                        mainBkg: '${primaryColor}',
                        secondBkg: '${secondaryColor}',

                        lineColor: '${onBackground}',
                        textColor: '${onBackground}',

                        nodeBkg: '${surface}',
                        nodeBorder: '${primaryColor}',
                        clusterBkg: '${surface}',
                        clusterBorder: '${primaryColor}',

                        actorBorder: '${primaryColor}',
                        actorBkg: '${surface}',
                        actorTextColor: '${onBackground}',
                        actorLineColor: '${primaryColor}',

                        taskBorderColor: '${primaryColor}',
                        taskBkgColor: '${primaryColor}',
                        taskTextLightColor: '${onPrimary}',
                        taskTextDarkColor: '${onBackground}',

                        labelColor: '${onBackground}',
                        errorBkgColor: '${errorColor}',
                        errorTextColor: '${onErrorColor}'
                    }
              });

              function fitMermaidSvg() {
                const svg = document.querySelector('.mermaid svg');
                if (!svg) {
                    if (window.AndroidInterface && AndroidInterface.reportContentHeight) {
                        AndroidInterface.reportContentHeight(0);
                    }
                    return;
                }
                let vb = svg.viewBox && svg.viewBox.baseVal;
                if (!vb || vb.width <= 0 || vb.height <= 0) {
                    const rect = svg.getBoundingClientRect();
                    if (rect.width > 0 && rect.height > 0) {
                        svg.setAttribute('viewBox', '0 0 ' + rect.width + ' ' + rect.height);
                        vb = svg.viewBox.baseVal;
                    }
                }
                svg.removeAttribute('height');
                svg.setAttribute('width', '100%');
                svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');
                svg.style.width = '100%';
                svg.style.maxWidth = '100%';
                svg.style.height = 'auto';

                let scaledHeight = 0;
                if (vb && vb.width > 0 && vb.height > 0) {
                    const containerWidth = Math.max(document.documentElement.clientWidth - 24, 1);
                    scaledHeight = (vb.height / vb.width) * containerWidth + 24;
                }
                if (window.AndroidInterface && AndroidInterface.reportContentHeight) {
                    AndroidInterface.reportContentHeight(scaledHeight);
                }
              }

              mermaid.run({ querySelector: '.mermaid' }).then(function() {
                requestAnimationFrame(fitMermaidSvg);
              }).catch(function() {
                if (window.AndroidInterface && AndroidInterface.reportContentHeight) {
                    AndroidInterface.reportContentHeight(0);
                }
              });

              window.exportSvgToPng = function() {
                try {
                    const svgElement = document.querySelector('.mermaid svg');
                    if (!svgElement) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    // 使用 SVG 原始 viewBox 尺寸导出，避免受内联预览容器 max-height 限制导致竖向长图被压扁
                    let vb = svgElement.viewBox && svgElement.viewBox.baseVal;
                    let vbX = 0, vbY = 0, vbWidth = 0, vbHeight = 0;
                    if (vb && vb.width > 0 && vb.height > 0) {
                        vbX = vb.x;
                        vbY = vb.y;
                        vbWidth = vb.width;
                        vbHeight = vb.height;
                    } else {
                        const rect = svgElement.getBoundingClientRect();
                        vbWidth = rect.width;
                        vbHeight = rect.height;
                    }
                    if (vbWidth <= 0 || vbHeight <= 0) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    const cloned = svgElement.cloneNode(true);
                    cloned.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
                    cloned.setAttribute('viewBox', vbX + ' ' + vbY + ' ' + vbWidth + ' ' + vbHeight);
                    cloned.setAttribute('width', String(vbWidth));
                    cloned.setAttribute('height', String(vbHeight));
                    cloned.style.width = vbWidth + 'px';
                    cloned.style.height = vbHeight + 'px';
                    cloned.style.maxWidth = 'none';
                    cloned.style.maxHeight = 'none';

                    const pad = 24;
                    const maxDim = Math.max(vbWidth + pad * 2, vbHeight + pad * 2, 1);
                    const scaleFactor = Math.min(Math.max((window.devicePixelRatio || 2) * 2, 2), 4096 / maxDim);

                    const canvas = document.createElement('canvas');
                    const ctx = canvas.getContext('2d');
                    canvas.width = Math.round((vbWidth + pad * 2) * scaleFactor);
                    canvas.height = Math.round((vbHeight + pad * 2) * scaleFactor);

                    const svgXml = new XMLSerializer().serializeToString(cloned);
                    const svgBase64 = btoa(unescape(encodeURIComponent(svgXml)));

                    const img = new Image();
                    img.onload = function() {
                        ctx.fillStyle = '${background}';
                        ctx.fillRect(0, 0, canvas.width, canvas.height);
                        ctx.drawImage(
                            img,
                            pad * scaleFactor,
                            pad * scaleFactor,
                            vbWidth * scaleFactor,
                            vbHeight * scaleFactor
                        );

                        const pngBase64 = canvas.toDataURL('image/png').split(',')[1];
                        AndroidInterface.exportImage(pngBase64);
                    };
                    img.onerror = function() {
                        AndroidInterface.exportImage('');
                    };
                    img.src = 'data:image/svg+xml;base64,' + svgBase64;
                } catch (e) {
                    AndroidInterface.exportImage('');
                }
              };
            </script>
        </body>
        </html>
    """.trimIndent()
}
