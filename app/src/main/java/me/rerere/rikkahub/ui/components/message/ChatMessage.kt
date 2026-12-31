package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.hasErrorFeedback
import me.rerere.rikkahub.data.model.resumedAfterError
import me.rerere.rikkahub.data.model.replaceRegexes
import androidx.compose.foundation.border
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.message.tools.CodeModeDeliverablesSection
import me.rerere.rikkahub.ui.components.richtext.SelectableContent
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.ChatReplyImage
import me.rerere.rikkahub.ui.components.richtext.ExactHeightRevealBox
import me.rerere.rikkahub.ui.components.richtext.LocalMessageRevealCoordinator
import me.rerere.rikkahub.ui.components.richtext.MessageRevealCoordinator
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.richtext.PendingRichBlockType
import me.rerere.rikkahub.ui.components.richtext.RichBlockLoadingCard
import me.rerere.rikkahub.ui.components.richtext.StreamingMarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.rememberSmoothStreamingText
import me.rerere.rikkahub.ui.components.richtext.smoothContentSize
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.ui.FaviconRow
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.LocalWorkspaceId
import me.rerere.ui.toast.ToastType
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.urlDecode
import me.rerere.ui.charts.ChartCard
import me.rerere.ui.charts.ChartSpec
import me.rerere.ui.webview.WebViewContentCache
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onRegenerate: () -> Unit,
    onContinueAfterError: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onStreamingAnimatingChange: ((Boolean) -> Unit)? = null,
    conversationId: Uuid? = null,
) {
    val message = node.messages[node.selectIndex]
    if (message.isContextCheckpoint) {
        ChatMessageContextCheckpoint(
            message = message,
            onEdit = onEdit,
            onDelete = onDelete,
            modifier = modifier,
        )
        return
    }
    // 助手消息在第一个 token 之前也可能只有 Notice，那时要走下面的流程才有加载状态和操作栏
    if (message.role == MessageRole.USER && message.isNoticeOnly) {
        ChatMessageNotices(
            message = message,
            // 回复失败时这是最后一个节点，没有助手消息可以点重新生成
            onRetry = onRegenerate.takeIf { lastMessage && !loading },
            onDelete = onDelete,
            modifier = modifier,
        )
        return
    }
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    var isStreamingTextAnimating by remember(message.id) { mutableStateOf(false) }
    val revealCoordinator = remember(message.id) {
        MessageRevealCoordinator(initiallyStreaming = loading && message.role == MessageRole.ASSISTANT)
    }
    if (loading && message.role == MessageRole.ASSISTANT) {
        revealCoordinator.markLive()
    }
    val isAnyRevealAnimating = isStreamingTextAnimating || revealCoordinator.isAnimating
    var observedStreaming by remember(message.id) { mutableStateOf(loading) }
    var streamDisplayFinishedAt by remember(message.id) { mutableStateOf<LocalDateTime?>(null) }
    LaunchedEffect(message.id, loading, isAnyRevealAnimating) {
        onStreamingAnimatingChange?.invoke(isAnyRevealAnimating)
        if (loading || isAnyRevealAnimating) {
            observedStreaming = true
            streamDisplayFinishedAt = null
        } else if (observedStreaming && streamDisplayFinishedAt == null) {
            streamDisplayFinishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        }
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (!message.parts.isEmptyUIMessage()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        CompositionLocalProvider(
            LocalTextStyle provides textStyle,
            LocalWorkspaceId provides assistant?.workspaceId?.toString(),
            LocalMessageRevealCoordinator provides revealCoordinator.takeIf { message.role == MessageRole.ASSISTANT },
        ) {
            MessagePartsBlock(
                assistant = assistant,
                role = message.role,
                parts = message.parts,
                annotations = message.annotations,
                loading = loading,
                model = model,
                conversationId = conversationId,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                onStreamingAnimatingChange = { isStreamingTextAnimating = it },
            )

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {}
                )
            }
        }

        // 回复失败（自动重试也没救回来）时给出明确的下一步：从断点继续，或整条重新生成
        if (lastMessage && !loading && message.hasErrorFeedback()) {
            val canContinue = remember(message.parts) { message.resumedAfterError() != null }
            ChatMessageErrorActions(
                onContinue = onContinueAfterError?.takeIf { canContinue },
                onRegenerate = onRegenerate,
            )
        }

        val showActions = if (lastMessage) {
            !loading && !isAnyRevealAnimating
        } else {
            message.parts.isEmptyUIMessage().not()
        }

        val motionScheme = MaterialTheme.motionScheme
        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically(motionScheme.defaultSpatialSpec()) { it / 2 } +
                fadeIn(motionScheme.defaultEffectsSpec()),
            exit = slideOutVertically(motionScheme.fastSpatialSpec()) { it / 2 } +
                fadeOut(motionScheme.fastEffectsSpec())
        ) {
            Column(
                modifier = Modifier.animateContentSize()
            ) {
                ChatMessageActionButtons(
                    message = message,
                    node = node,
                    displayFinishedAt = streamDisplayFinishedAt,
                    onUpdate = onUpdate,
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    onWebViewPreview = {
                        val textContent = message.parts
                            .filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n\n") { it.text }
                            .trim()
                        if (textContent.isNotBlank()) {
                            val htmlContent = buildMarkdownPreviewHtml(
                                context = context,
                                markdown = textContent,
                                colorScheme = colorScheme
                            )
                            val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                            navController.navigate(Screen.WebView(contentId = contentId))
                        }
                    },
                )
            }
        }

        if (message.role == MessageRole.ASSISTANT) {
            EditedFilesList(
                parts = message.parts,
                assistant = assistant,
                loading = loading,
            )
        }

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(message = message)
        }

    }
}

/**
 * 失败回复下面的操作：「继续」从最后一个执行完的工具接着跑，已经完成的步骤不重做；
 * 第一步就失败、没有可以接着的地方时只显示「重新生成」。
 */
@Composable
private fun ChatMessageErrorActions(
    onContinue: (() -> Unit)?,
    onRegenerate: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onContinue != null) {
            FilledTonalButton(onClick = onContinue) {
                Text(stringResource(R.string.chat_message_continue_after_error))
            }
            OutlinedButton(onClick = onRegenerate) {
                Text(stringResource(R.string.chat_message_regenerate))
            }
        } else {
            FilledTonalButton(onClick = onRegenerate) {
                Text(stringResource(R.string.chat_message_regenerate))
            }
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    conversationId: Uuid? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    onStreamingAnimatingChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought)
    // 生成中 parts 每个分片都会变，只缓存已完成的消息
    val groupedParts = remember(parts, loading) {
        if (loading) {
            parts.groupMessageParts()
        } else {
            MessageRenderCache.groupedParts.getOrPut(parts) { parts.groupMessageParts() }
        }
    }

    groupedParts.fastForEach { block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                // 只保留必须用户操作的步骤：等待审批的工具、询问用户和提示通知。
                // 思考时间、思考内容和普通工具调用都不展示，聊天页更清爽
                val visibleSteps = remember(block.steps) {
                    block.steps.filter { step ->
                        when (step) {
                            is ThinkingStep.ToolStep ->
                                step.tool.isPending || step.tool.toolName == ASK_USER_TOOL_NAME

                            is ThinkingStep.NoticeStep -> true
                            else -> false
                        }
                    }
                }
                // 审批与询问各自成卡，通知仍用轻量时间线样式
                visibleSteps.fastForEach { step ->
                    when (step) {
                        is ThinkingStep.ToolStep -> key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                            if (step.tool.toolName == ASK_USER_TOOL_NAME) {
                                AskUserCard(
                                    tool = step.tool,
                                    loading = loading && !step.tool.isExecuted,
                                    onToolAnswer = onToolAnswer,
                                )
                            } else {
                                ToolApprovalCard(
                                    tool = step.tool,
                                    assistant = assistant,
                                    conversationId = conversationId,
                                    onToolApproval = onToolApproval,
                                )
                            }
                        }

                        is ThinkingStep.NoticeStep -> ChainOfThought(
                            modifier = Modifier.animateContentSize(),
                            steps = listOf(step),
                            collapsedVisibleCount = 1,
                            collapsedAdaptiveWidth = false,
                            cardColors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                            ),
                        ) { notice ->
                            ChatMessageNoticeStep(notice = notice.notice)
                        }

                        else -> Unit
                    }
                }
            }

            is MessagePartBlock.ChartBlock -> key(block.index) {
                val spec = remember(block.tool.input) { ChartSpec.fromJson(block.tool.inputAsJson()) }
                val coordinator = LocalMessageRevealCoordinator.current
                if (spec != null) {
                    val revealKey = "chart:${block.index}"
                    remember(coordinator, revealKey) {
                        coordinator?.register(revealKey)
                        Unit
                    }
                    val isVisible = coordinator?.isVisible(revealKey) ?: true
                    val isRevealed = coordinator?.isRevealed(revealKey) ?: true
                    if (isVisible) {
                        LaunchedEffect(revealKey, isRevealed) {
                            if (!isRevealed && coordinator != null) {
                                delay(1000L)
                                coordinator.markRevealed(revealKey)
                            }
                        }
                        ExactHeightRevealBox(
                            revealed = isRevealed,
                            loadingContent = {
                                RichBlockLoadingCard(
                                    type = PendingRichBlockType.DIAGRAM,
                                    fillHeight = true,
                                    modifier = Modifier.matchParentSize(),
                                )
                            },
                            content = {
                                ChartCard(spec = spec)
                            },
                        )
                    }
                }
            }

            is MessagePartBlock.FileBlock -> key(block.index) {
                DeliveredWorkspaceFileCard(
                    tool = block.tool,
                    workspaceId = assistant?.workspaceId?.toString(),
                )
            }

            is MessagePartBlock.CodeModeDeliverablesBlock -> key(block.index) {
                CodeModeDeliverablesSection(
                    tool = block.tool,
                    workspaceId = assistant?.workspaceId?.toString(),
                    conversationId = conversationId,
                )
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        // 只有正在生成的最后一段文字可能停在没写完的语法上
                        val streamingText = loading && block.index == parts.lastIndex
                        val textContent = @Composable {
                            if (role == MessageRole.USER) {
                                ChatMessageBubble(
                                    role = role,
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = settings.displaySetting.bubbleOpacity),
                                    onClick = { onUserMessageClick?.invoke() },
                                    // 用户气泡不占满整行，和助手的回复错开
                                    modifier = Modifier
                                        .padding(start = 24.dp)
                                        .smoothContentSize(),
                                ) {
                                    val userContent = remember(part.text, assistant) {
                                        part.text.replaceRegexes(
                                            assistant = assistant,
                                            scope = AssistantAffectScope.USER,
                                            visual = true,
                                        )
                                    }
                                    MarkdownBlock(
                                        content = userContent,
                                        onClickCitation = handleClickCitation
                                    )
                                }
                            } else {
                                val rawContent = remember(part.text, assistant) {
                                    part.text.replaceRegexes(
                                        assistant = assistant,
                                        scope = AssistantAffectScope.ASSISTANT,
                                        visual = true,
                                    )
                                }
                                val smoothState = rememberSmoothStreamingText(
                                    content = rawContent,
                                    streaming = streamingText,
                                )
                                if (block.index == parts.lastIndex) {
                                    LaunchedEffect(smoothState.isAnimating) {
                                        onStreamingAnimatingChange(smoothState.isAnimating)
                                    }
                                    DisposableEffect(Unit) {
                                        onDispose { onStreamingAnimatingChange(false) }
                                    }
                                }
                                if (settings.displaySetting.showAssistantBubble) {
                                    val content = smoothState.text
                                    val splitByParagraph = settings.displaySetting.splitAssistantBubbleByParagraph
                                    // 拆成多个气泡只影响显示，消息本身还是一条
                                    val paragraphs = remember(content, splitByParagraph) {
                                        if (splitByParagraph) {
                                            splitMarkdownParagraphs(content).ifEmpty { listOf(content) }
                                        } else {
                                            listOf(content)
                                        }
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        paragraphs.fastForEachIndexed { index, paragraph ->
                                            key(index) {
                                                val isParagraphStreaming = smoothState.isAnimating && index == paragraphs.lastIndex
                                                ChatMessageBubble(
                                                    role = role,
                                                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                                                    modifier = if (isParagraphStreaming) Modifier else Modifier.smoothContentSize(),
                                                ) {
                                                    MarkdownBlock(
                                                        content = paragraph,
                                                        streaming = isParagraphStreaming,
                                                        onClickCitation = handleClickCitation,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    StreamingMarkdownBlock(
                                        state = smoothState,
                                        onClickCitation = handleClickCitation,
                                    )
                                }
                            }
                        }

                        // Markdown 由 BetterText 渲染，要用它自己的选择容器；生成中也可以选择
                        SelectableContent {
                            textContent()
                        }
                    }

                    is UIMessagePart.Video -> {
                        ChatMessageMediaTile(
                            icon = HugeIcons.Video01,
                            onClick = {
                                context.openLocalFile(part.url, mimeType = "video/*").onFailure { error ->
                                    toaster.show(error.message ?: "无法打开视频", type = ToastType.Error)
                                }
                            },
                        )
                    }

                    is UIMessagePart.Audio -> {
                        ChatMessageMediaTile(
                            icon = HugeIcons.MusicNote03,
                            onClick = {
                                context.openLocalFile(part.url, mimeType = "audio/*").onFailure { error ->
                                    toaster.show(error.message ?: "无法打开音频", type = ToastType.Error)
                                }
                            },
                        )
                    }

                    is UIMessagePart.Image -> {
                        // 只有很短的 data URL 才可能是空的 base64，大图不必整段跑正则
                        val isImageLoading = part.url.isBlank() || (part.url.length < 256 && part.url.matches(EmptyBase64ImageRegex))
                        if (role == MessageRole.ASSISTANT) {
                            // 助手回复里的图片不套卡片，直接圆角占满聊天回复宽度展示，并接入 1 秒等高加载铺垫
                            ChatReplyImage(
                                model = part.url.takeUnless { isImageLoading },
                                contentDescription = null,
                                revealKey = "part-img:${block.index}",
                                isSourcePending = isImageLoading,
                            )
                        } else if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.large)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.large)
                                    .height(72.dp)
                            )
                        }
                    }

                    is UIMessagePart.Document -> {
                        ChatMessageFileChip(
                            text = part.fileName,
                            onClick = {
                                context.openLocalFile(
                                    url = part.url,
                                    fileName = part.fileName,
                                    mimeType = part.mime,
                                ).onFailure { error ->
                                    toaster.show(error.message ?: "无法打开文件", type = ToastType.Error)
                                }
                            },
                            icon = {
                                when (part.mime) {
                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                        Icon(
                                            painter = painterResource(R.drawable.docx),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    "application/pdf" -> {
                                        Icon(
                                            painter = painterResource(R.drawable.pdf),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    else -> {
                                        Icon(
                                            imageVector = HugeIcons.File02,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            },
                        )
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        ChatMessageCitations(annotations = annotations)
    }
}

private val EmptyBase64ImageRegex = Regex("^data:image/[^;]*;base64,\\s*$")

private val BubbleCorner = 24.dp
private val BubbleTailCorner = 6.dp
private val BubblePressedCorner = 12.dp

/**
 * 消息气泡：大圆角，靠头像一侧的顶角收紧；可点击时按下其余圆角也跟着收紧
 */
@Composable
private fun ChatMessageBubble(
    role: MessageRole,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressProgress by animatePressProgress(interactionSource)
    val corner = lerp(BubbleCorner, BubblePressedCorner, pressProgress)
    val shape = if (role == MessageRole.USER) {
        RoundedCornerShape(topStart = corner, topEnd = BubbleTailCorner, bottomEnd = corner, bottomStart = corner)
    } else {
        RoundedCornerShape(topStart = BubbleTailCorner, topEnd = corner, bottomEnd = corner, bottomStart = corner)
    }
    val contentColor = contentColorFor(color)
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    Box(
        modifier = modifier
            .clipDrawing(shape)
            .background(color)
            .then(
                if (role == MessageRole.ASSISTANT) {
                    Modifier.border(1.dp, borderColor, shape)
                } else {
                    Modifier
                },
            )
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = interactionSource, indication = ripple(), onClick = onClick)
                } else {
                    Modifier
                },
            )
            // MarkdownBlock 自带 4dp 的水平内边距
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) { content() }
    }
}

/**
 * 只裁剪绘制内容，不像 [clip] 那样把形状设成图层轮廓。
 *
 * 四个角半径不同时图层轮廓是 Path，Compose 判断触摸点是否落在轮廓内时用 Path 求交，
 * 坐标超过 8192px 后 float 精度不够，求交结果为空，长消息下半部分（例如展开的长代码块）就收不到触摸了。
 */
private fun Modifier.clipDrawing(shape: Shape): Modifier = drawWithCache {
    val path = Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
    onDrawWithContent {
        clipPath(path) { this@onDrawWithContent.drawContent() }
    }
}

@Composable
private fun ChatMessageCitations(annotations: List<UIMessageAnnotation>) {
    var expand by remember { mutableStateOf(false) }
    val urls = remember(annotations) {
        annotations.map { annotation ->
            when (annotation) {
                is UIMessageAnnotation.UrlCitation -> annotation.url
            }
        }
    }
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ChatMessageFileChip(
            text = stringResource(R.string.citations_count, annotations.size),
            onClick = { expand = !expand },
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = { FaviconRow(urls = urls, size = 18.dp) },
        )
        val motionScheme = MaterialTheme.motionScheme
        AnimatedVisibility(
            visible = expand,
            enter = expandVertically(motionScheme.defaultSpatialSpec(), expandFrom = Alignment.Top) +
                fadeIn(motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(motionScheme.fastSpatialSpec(), shrinkTowards = Alignment.Top) +
                fadeOut(motionScheme.fastEffectsSpec()),
        ) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
