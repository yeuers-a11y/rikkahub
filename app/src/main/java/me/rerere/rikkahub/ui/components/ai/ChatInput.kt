package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Zap
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpPrompt
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.availableMcpPrompts
import me.rerere.ui.toast.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getQuickMessagesOfAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionContext
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private val ComposerCornerRadius = 28.dp
private val ComposerActionSize = 38.dp

@Composable
fun ChatInput(
    state: ChatInputState,
    loading: Boolean,
    settings: Settings,
    // 会话视角下的助手：会话开始后以会话上固定的配置为准
    assistant: Assistant,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    completionProviders: List<ChatCompletionProvider> = emptyList(),
    onMoreClick: () -> Unit,
    onCancelClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
    messageQueue: InboxState = InboxState(),
    onRemoveQueuedMessage: (Uuid) -> Unit = {},
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage? = { null },
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>?) -> Unit = { _, _ -> },
    onResumeMessageQueue: () -> Unit = {},
    runningBackgroundTasks: Int = 0,
    onShowBackgroundTasks: () -> Unit = {},
) {
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    val containerShape = RoundedCornerShape(ComposerCornerRadius)

    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    fun sendMessage() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onCancelClick() else onSendClick()
    }

    fun sendMessageWithoutAnswer() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onCancelClick() else onLongSendClick()
    }

    val quickMessages = remember(settings.quickMessages, assistant.quickMessageIds) {
        settings.getQuickMessagesOfAssistant(assistant)
    }
    val mcpPrompts = remember(settings.mcpServers, assistant.mcpServers) {
        availableMcpPrompts(settings.mcpServers, assistant.mcpServers)
    }

    var isFocused by remember { mutableStateOf(false) }
    var isFullScreen by remember { mutableStateOf(false) }
    var isEditingReasoning by remember { mutableStateOf(false) }
    var completionList by remember { mutableStateOf<ChatCompletionList?>(null) }

    val receiveContentListener = remember(
        settings.displaySetting.pasteLongTextAsFile,
        settings.displaySetting.pasteLongTextThreshold,
    ) {
        ReceiveContentListener { transferableContent ->
            when {
                transferableContent.hasMediaType(MediaType.Image) -> {
                    transferableContent.consume { item ->
                        val uri = item.uri
                        if (uri != null) {
                            state.addImages(
                                filesManager.createChatFilesByContents(
                                    listOf(uri)
                                )
                            )
                        }
                        uri != null
                    }
                }

                settings.displaySetting.pasteLongTextAsFile && transferableContent.hasMediaType(MediaType.Text) -> {
                    transferableContent.consume { item ->
                        val text = item.text?.toString()
                        if (text != null && text.length > settings.displaySetting.pasteLongTextThreshold) {
                            val document = filesManager.createChatTextFile(text)
                            state.addFiles(listOf(document))
                            true
                        } else {
                            false
                        }
                    }
                }

                else -> transferableContent
            }
        }
    }

    LaunchedEffect(completionProviders, isFocused) {
        if (!isFocused || completionProviders.isEmpty()) {
            completionList = null
            return@LaunchedEffect
        }

        snapshotFlow {
            ChatCompletionContext(
                text = state.textContent.text.toString(),
                selection = state.textContent.selection,
            )
        }.collectLatest { context ->
            val lists = completionProviders.mapNotNull { provider ->
                try {
                    provider.complete(context)
                        ?.takeIf { it.items.isNotEmpty() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            val primary = lists.firstOrNull()
            completionList = primary?.let { list ->
                val mergedItems = lists
                    .filter { it.replacementRange == list.replacementRange }
                    .flatMap { it.items }
                    .distinctBy { it.label to it.insertText }
                    .sortedWith(
                        compareByDescending<ChatCompletionItem> { it.sortScore }
                            .thenBy { it.label.length }
                            .thenBy { it.label.lowercase() }
                    )
                    .take(8)
                list.copy(items = mergedItems)
            }
        }
    }

    if (loading) {
        KeepScreenOn()
    }

    // 底部渐变遮罩：从输入区顶部一直过渡到屏幕底部（键盘弹出时到键盘上沿），避免消息透到系统导航栏
    val scrimColor = MaterialTheme.colorScheme.background
    val imeInsets = WindowInsets.ime
    Surface(
        color = Color.Transparent,
        modifier = Modifier.drawWithCache {
            val brush = Brush.verticalGradient(
                colors = listOf(scrimColor.copy(alpha = 0f), scrimColor),
                startY = 0f,
                endY = (size.height - imeInsets.getBottom(this)).coerceAtLeast(1f),
            )
            onDrawBehind { drawRect(brush) }
        },
    ) {
        Column(
            modifier = modifier
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp)
                .padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MessageQueuePanel(
                state = messageQueue,
                onRemove = onRemoveQueuedMessage,
                onBeginEdit = onBeginEditQueuedMessage,
                onFinishEdit = onFinishEditQueuedMessage,
                onResume = onResumeMessageQueue,
            )

            completionList?.takeIf { it.items.isNotEmpty() }?.let { list ->
                CompletionPopup(
                    completionList = list,
                    onItemClick = { item ->
                        state.applyCompletion(list.replacementRange, item)
                        completionList = null
                    },
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(containerShape)
                    .chatInputHaze(
                        hazeState = hazeState,
                        displaySetting = settings.displaySetting,
                        containerColor = containerColor,
                        shape = containerShape,
                    ),
                shape = containerShape,
                tonalElevation = 0.dp,
                border = BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                ),
                color = if (settings.displaySetting.enableBlurEffect) Color.Transparent else containerColor,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (state.isEditing()) {
                        EditingBanner(
                            hasReasoning = state.editingReasoning != null,
                            onEditReasoning = { isEditingReasoning = true },
                            onCancelEdit = { state.clearInput() },
                        )
                    }

                    if (state.messageContent.isNotEmpty()) {
                        MediaFileInputRow(state = state)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // 附件与更多工具入口放在左侧，输入栏单行收紧更利落
                        ActionIconButton(
                            onClick = onMoreClick,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Icon(
                                imageVector = HugeIcons.Add01,
                                contentDescription = stringResource(R.string.more_options),
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        if (quickMessages.isNotEmpty() || mcpPrompts.isNotEmpty()) {
                            QuickMessageButton(
                                quickMessages = quickMessages,
                                mcpPrompts = mcpPrompts,
                                state = state,
                            )
                        }

                        if (runningBackgroundTasks > 0) {
                            BackgroundTasksButton(
                                running = runningBackgroundTasks,
                                onClick = onShowBackgroundTasks,
                            )
                        }

                        BasicTextField(
                            state = state.textContent,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ComposerActionSize)
                                .testTag("chat_input")
                                .contentReceiver(receiveContentListener)
                                .onFocusChanged { isFocused = it.isFocused },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = if (settings.displaySetting.sendOnEnter) ImeAction.Send else ImeAction.Default,
                            ),
                            onKeyboardAction = {
                                if (settings.displaySetting.sendOnEnter && !state.isEmpty()) {
                                    sendMessage()
                                }
                            },
                            decorator = { innerTextField ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 6.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (state.textContent.text.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.chat_input_placeholder),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                        )

                        val showFullscreen = isFocused &&
                            (state.textContent.text.length >= 24 || state.textContent.text.contains('\n'))
                        AnimatedVisibility(
                            visible = showFullscreen,
                            enter = fadeIn() + scaleIn(),
                            exit = fadeOut() + scaleOut(),
                        ) {
                            ActionIconButton(
                                onClick = { isFullScreen = true },
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Fullscreen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        SendButton(
                            loading = loading,
                            empty = state.isEmpty(),
                            onClick = { sendMessage() },
                            onLongClick = { sendMessageWithoutAnswer() },
                        )
                    }
                }
            }
        }
    }

    if (isFullScreen) {
        FullScreenEditor(
            textState = state.textContent,
            placeholder = stringResource(R.string.chat_input_placeholder),
        ) {
            isFullScreen = false
        }
    }
    val reasoningState = state.editingReasoning
    if (isEditingReasoning && reasoningState != null) {
        FullScreenEditor(
            textState = reasoningState,
            placeholder = stringResource(R.string.chat_input_reasoning_placeholder),
        ) {
            isEditingReasoning = false
        }
    }
}

@Composable
private fun EditingBanner(
    hasReasoning: Boolean,
    onEditReasoning: () -> Unit,
    onCancelEdit: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Edit01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.editing),
                style = MaterialTheme.typography.labelLarge,
            )
            Spacer(Modifier.weight(1f))
            if (hasReasoning) {
                TextButton(onClick = onEditReasoning) {
                    Text(stringResource(R.string.chat_input_edit_reasoning))
                }
            }
            IconButton(
                onClick = onCancelEdit,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.cancel_edit),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun SendButton(
    loading: Boolean,
    empty: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showStop = loading && empty
    val motionScheme = MaterialTheme.motionScheme
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val targetContainerColor = when {
        showStop -> MaterialTheme.colorScheme.errorContainer
        empty -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.primary
    }
    val targetContentColor = when {
        showStop -> MaterialTheme.colorScheme.onErrorContainer
        empty -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        else -> MaterialTheme.colorScheme.onPrimary
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        animationSpec = motionScheme.defaultEffectsSpec(),
        label = "send_button_container",
    )
    val contentColor by animateColorAsState(
        targetValue = targetContentColor,
        animationSpec = motionScheme.defaultEffectsSpec(),
        label = "send_button_content",
    )
    // 停止态收成圆角方块，和发送态的圆形一眼能区分；按下时再收一点，给出按压反馈
    val cornerPercent by animateIntAsState(
        targetValue = when {
            pressed -> 26
            showStop -> 32
            else -> 50
        },
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "send_button_corner",
    )
    val shape = RoundedCornerShape(percent = cornerPercent)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(ComposerActionSize)
            .testTag("chat_send_button")
            .clip(shape)
            .background(containerColor)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = showStop || !empty,
                onClick = {
                    haptic.performHapticFeedback(
                        if (showStop) HapticFeedbackType.ContextClick else HapticFeedbackType.Confirm
                    )
                    onClick()
                },
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
            ),
    ) {
        AnimatedContent(
            targetState = showStop,
            transitionSpec = {
                (fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastSpatialSpec(), initialScale = 0.5f))
                    .togetherWith(fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastSpatialSpec(), targetScale = 0.5f))
            },
            label = "send_button_icon",
        ) { stop ->
            Icon(
                imageVector = if (stop) HugeIcons.Stop else HugeIcons.ArrowUp02,
                contentDescription = stringResource(if (stop) R.string.stop else R.string.send),
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun BackgroundTasksButton(
    running: Int,
    onClick: () -> Unit,
) {
    BadgedBox(
        modifier = Modifier.padding(horizontal = 2.dp),
        badge = {
            Badge(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) { Text(running.toString()) }
        },
    ) {
        ActionIconButton(
            onClick = onClick,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Icon(
                imageVector = HugeIcons.ComputerTerminal01,
                contentDescription = stringResource(R.string.background_tasks_running, running),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ActionIconButton(
    onClick: () -> Unit,
    containerColor: Color = Color.Transparent,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(ComposerActionSize),
        shape = CircleShape,
        tonalElevation = 0.dp,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

@Composable
private fun CompletionPopup(
    completionList: ChatCompletionList,
    onItemClick: (ChatCompletionItem) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp),
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        ) {
            items(
                items = completionList.items,
                key = { item -> "${item.label}:${item.insertText}" },
            ) { item ->
                Surface(
                    onClick = { onItemClick(item) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item.icon?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            item.detail?.let { detail ->
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ChatInputState.applyCompletion(
    replacementRange: TextRange,
    item: ChatCompletionItem,
) {
    val textLength = textContent.text.length
    val start = replacementRange.min.coerceIn(0, textLength)
    val end = replacementRange.max.coerceIn(start, textLength)
    textContent.edit {
        replace(start, end, item.insertText)
        selection = TextRange(start + item.insertText.length)
    }
}

@Composable
private fun QuickMessageButton(
    quickMessages: List<QuickMessage>,
    mcpPrompts: List<Pair<McpServerConfig, McpPrompt>>,
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    val hapticFeedback = LocalHapticFeedback.current
    val toaster = LocalToaster.current
    val mcpManager: McpManager = koinInject()
    val scope = rememberCoroutineScope()
    // 正在填写参数的提示词；没有参数的提示词直接展开
    var promptWithArguments by remember { mutableStateOf<Pair<McpServerConfig, McpPrompt>?>(null) }
    var loadingPrompt by remember { mutableStateOf(false) }

    // 短按追加到输入框末尾，长按替换输入框内容（和快捷消息一致）
    fun expandPrompt(server: McpServerConfig, prompt: McpPrompt, arguments: Map<String, String>, replace: Boolean) {
        if (loadingPrompt) return
        loadingPrompt = true
        scope.launch {
            try {
                val text = mcpManager.getPrompt(server.id, prompt.name, arguments)
                if (text.isBlank()) {
                    toaster.show("「${prompt.displayName}」没有可以放进输入框的文字", type = ToastType.Warning)
                } else if (replace) {
                    state.setMessageText(text)
                } else {
                    state.appendText(text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toaster.show("获取提示词失败：${e.message ?: e.javaClass.simpleName}", type = ToastType.Error)
            } finally {
                loadingPrompt = false
            }
        }
    }

    Box {
        ActionIconButton(
            onClick = { expanded = !expanded },
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Icon(
                imageVector = HugeIcons.Zap,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
        DropdownMenuPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            val groupCount = listOf(quickMessages, mcpPrompts).count { it.isNotEmpty() }
            var groupIndex = 0
            if (quickMessages.isNotEmpty()) {
                DropdownMenuGroup(
                    shapes = MenuDefaults.groupShape(index = groupIndex++, count = groupCount),
                    modifier = Modifier.widthIn(min = 200.dp, max = 360.dp),
                ) {
                    quickMessages.forEachIndexed { index, quickMessage ->
                        QuickMenuItem(
                            title = quickMessage.title,
                            subtitle = quickMessage.content,
                            shape = MenuDefaults.itemShape(index = index, count = quickMessages.size).shape,
                            onClick = {
                                state.appendText(quickMessage.content)
                                expanded = false
                            },
                            onLongClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                state.setMessageText(quickMessage.content)
                                expanded = false
                            },
                        )
                    }
                }
            }
            if (mcpPrompts.isNotEmpty()) {
                if (groupIndex > 0) Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                DropdownMenuGroup(
                    shapes = MenuDefaults.groupShape(index = groupIndex, count = groupCount),
                    modifier = Modifier.widthIn(min = 200.dp, max = 360.dp),
                ) {
                    mcpPrompts.forEachIndexed { index, (server, prompt) ->
                        QuickMenuItem(
                            title = prompt.displayName,
                            subtitle = listOfNotNull(server.commonOptions.name, prompt.description)
                                .joinToString(" · "),
                            shape = MenuDefaults.itemShape(index = index, count = mcpPrompts.size).shape,
                            onClick = {
                                expanded = false
                                if (prompt.arguments.isEmpty()) {
                                    expandPrompt(server, prompt, emptyMap(), replace = false)
                                } else {
                                    promptWithArguments = server to prompt
                                }
                            },
                            onLongClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                expanded = false
                                if (prompt.arguments.isEmpty()) {
                                    expandPrompt(server, prompt, emptyMap(), replace = true)
                                } else {
                                    promptWithArguments = server to prompt
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    promptWithArguments?.let { (server, prompt) ->
        McpPromptArgumentsDialog(
            prompt = prompt,
            serverName = server.commonOptions.name,
            onDismiss = { promptWithArguments = null },
            onConfirm = { arguments ->
                promptWithArguments = null
                expandPrompt(server, prompt, arguments, replace = false)
            },
        )
    }
}

@Composable
private fun QuickMenuItem(
    title: String,
    subtitle: String,
    shape: androidx.compose.ui.graphics.Shape,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmallEmphasized,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun FullScreenEditor(
    textState: TextFieldState,
    placeholder: String,
    onDone: () -> Unit,
) {
    BasicAlertDialog(
        onDismissRequest = { onDone() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding(),
            verticalArrangement = Arrangement.Bottom,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            ) {
                Column(
                    modifier = Modifier
                        .padding(12.dp)
                        .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row {
                        TextButton(onClick = { onDone() }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    TextField(
                        state = textState,
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .fillMaxSize(),
                        shape = RoundedCornerShape(24.dp),
                        placeholder = { Text(placeholder) },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                        ),
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                    )
                }
            }
        }
    }
}
