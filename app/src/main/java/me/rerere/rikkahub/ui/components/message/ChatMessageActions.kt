package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.copyMessagePlainTextToClipboard
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.toMessageTimeString
import me.rerere.ui.toast.ToastType
import java.time.Duration
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ColumnScope.ChatMessageActionButtons(
    message: UIMessage,
    node: MessageNode,
    displayFinishedAt: LocalDateTime? = null,
    onUpdate: (MessageNode) -> Unit,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onWebViewPreview: () -> Unit,
) {
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val toaster = LocalToaster.current
    var isPendingDelete by remember { mutableStateOf(false) }
    var showTranslateDialog by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(isPendingDelete) {
        if (isPendingDelete) {
            delay(3000) // 3秒后自动取消
            isPendingDelete = false
        }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        // 短按复制去 Markdown 符号的清爽纯文本（方便直接粘贴到微信/钉钉）；长按复制 Markdown 原文
        ChatMessageActionButton(
            icon = if (copied) HugeIcons.Tick01 else HugeIcons.Copy01,
            contentDescription = stringResource(R.string.copy),
            tint = if (copied) MaterialTheme.colorScheme.primary else null,
            animateIcon = true,
            onClick = {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                copied = true
                context.copyMessagePlainTextToClipboard(message)
            },
            onLongClick = {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                copied = true
                context.copyMessageToClipboard(message)
                toaster.show("已复制 Markdown 原文", type = ToastType.Success)
            },
        )

        if (message.role == MessageRole.ASSISTANT) {
            // Translation button
            if (onTranslate != null) {
                ChatMessageActionButton(
                    icon = HugeIcons.Translate,
                    contentDescription = stringResource(R.string.translate),
                    onClick = { showTranslateDialog = true },
                )
            }
        }

        if (message.parts.filterIsInstance<UIMessagePart.Text>().any { it.text.isNotBlank() }) {
            ChatMessageActionButton(
                icon = HugeIcons.WebDesign01,
                contentDescription = stringResource(R.string.render_with_webview),
                onClick = onWebViewPreview,
            )
        }

        ChatMessageBranchSelector(
            node = node,
            onUpdate = onUpdate,
        )

        val effectiveFinishedAt = if (message.role == MessageRole.ASSISTANT) {
            displayFinishedAt ?: message.finishedAt
        } else {
            null
        }
        val shownTime = if (message.role == MessageRole.ASSISTANT) {
            effectiveFinishedAt ?: message.createdAt
        } else {
            message.displayTime
        }
        val durationLabel = remember(message.role, message.createdAt, effectiveFinishedAt, message.generationTimeMs) {
            if (message.role != MessageRole.ASSISTANT) return@remember null
            val wallMs = effectiveFinishedAt?.let { end ->
                Duration.between(
                    message.createdAt.toJavaLocalDateTime(),
                    end.toJavaLocalDateTime(),
                ).toMillis()
            }?.takeIf { it > 0L }
            val durationMs = wallMs ?: message.generationTimeMs?.takeIf { it > 0L } ?: return@remember null
            formatReplyDuration(durationMs)
        }
        val metaText = buildList {
            if (settings.displaySetting.showDateTimeInMessage) {
                add(shownTime.toJavaLocalDateTime().toMessageTimeString())
            }
            if (durationLabel != null) {
                add(durationLabel)
            }
        }.joinToString(" · ")

        if (metaText.isNotEmpty()) {
            Text(
                text = metaText,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }

    // Translation dialog
    if (showTranslateDialog && onTranslate != null) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showTranslateDialog = false
                onTranslate(message, language)
            },
            onClearTranslation = {
                showTranslateDialog = false
                onClearTranslation(message)
            },
            onDismissRequest = {
                showTranslateDialog = false
            },
        )
    }

}

private val ActionIconSize = 18.dp

// 消息下方的小号图标按钮，按下时圆形收成方角
@Composable
internal fun ChatMessageActionButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color? = null,
    animateIcon: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    val resolvedColor = tint ?: MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val iconContent: @Composable () -> Unit = {
        if (animateIcon) {
            AnimatedContent(
                targetState = icon,
                transitionSpec = {
                    (fadeIn() + scaleIn(initialScale = 0.8f)) togetherWith
                        (fadeOut() + scaleOut(targetScale = 0.8f))
                },
                label = "ActionButtonIcon",
            ) { currentIcon ->
                Icon(
                    imageVector = currentIcon,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(ActionIconSize),
                    tint = if (enabled) resolvedColor else resolvedColor.copy(alpha = 0.38f),
                )
            }
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(ActionIconSize),
                tint = if (enabled) resolvedColor else resolvedColor.copy(alpha = 0.38f),
            )
        }
    }
    // 按钮排得密，不让 48dp 的最小触控尺寸把间距撑开
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        if (onLongClick != null) {
            Box(
                modifier = modifier
                    .size(IconButtonDefaults.extraSmallContainerSize())
                    .clip(CircleShape)
                    .combinedClickable(
                        enabled = enabled,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                iconContent()
            }
        } else {
            IconButton(
                onClick = onClick,
                shapes = IconButtonDefaults.shapes(),
                modifier = modifier.size(IconButtonDefaults.extraSmallContainerSize()),
                enabled = enabled,
                colors = IconButtonDefaults.iconButtonColors(
                    contentColor = resolvedColor,
                ),
            ) {
                iconContent()
            }
        }
    }
}

private fun formatReplyDuration(durationMs: Long): String {
    val seconds = durationMs / 1000.0
    return if (seconds < 10.0) {
        "耗时 ${String.format(Locale.US, "%.1f", seconds)} 秒"
    } else {
        "耗时 ${seconds.roundToInt()} 秒"
    }
}
