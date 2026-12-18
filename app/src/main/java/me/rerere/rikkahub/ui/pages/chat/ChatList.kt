package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.CodeModeLiveStateRegistry
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.message.splitMarkdownParagraphs
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.Greeting
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.ui.components.ListSelectableItem
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val ScrollBottomKey = "ScrollBottomKey"
private const val NANOS_PER_60HZ_FRAME = 1_000_000_000f / 60f
private const val FOLLOW_DAMPING_PER_60HZ_FRAME = 0.24f
private const val MIN_FOLLOW_STEP_PER_60HZ_FRAME = 1.5f

/**
 * 按聊天页实际传给 Markdown 的内容预解析，最新的消息优先。
 * 在后台线程调用；每条消息之间检查取消，会话切换或消息变化时能立即停下。
 */
private suspend fun prewarmMessageMarkdown(
    nodes: List<MessageNode>,
    assistant: Assistant?,
    displaySetting: DisplaySetting,
) {
    var budget = PREWARM_CHAR_BUDGET
    for (i in nodes.indices.reversed()) {
        currentCoroutineContext().ensureActive()
        val message = nodes[i].currentMessage
        val scope = when (message.role) {
            MessageRole.USER -> AssistantAffectScope.USER
            MessageRole.ASSISTANT -> AssistantAffectScope.ASSISTANT
            else -> continue
        }
        for (part in message.parts) {
            if (part !is UIMessagePart.Text || part.text.isEmpty()) continue
            val content = part.text.replaceRegexes(assistant = assistant, scope = scope, visual = true)
            val contents = if (
                scope == AssistantAffectScope.ASSISTANT &&
                displaySetting.showAssistantBubble &&
                displaySetting.splitAssistantBubbleByParagraph
            ) {
                splitMarkdownParagraphs(content).ifEmpty { listOf(content) }
            } else {
                listOf(content)
            }
            for (text in contents) {
                budget -= text.length
                if (budget < 0) return
                runCatching { MarkdownDocumentCache.prewarm(text) }
            }
        }
    }
}

private const val PREWARM_CHAR_BUDGET = 1_500_000

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    previewListState: LazyListState,
    selectionState: ChatSelectionState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean = false,
    processingStatus: String? = null,
    previewMode: Boolean,
    onPreviewModeChange: (Boolean) -> Unit,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onContinueAfterError: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
) {
    val previewProgress = rememberPreviewSwipeProgress(previewMode)
    val scope = rememberCoroutineScope()
    val currentPreviewMode by rememberUpdatedState(previewMode)
    val currentOnPreviewModeChange by rememberUpdatedState(onPreviewModeChange)
    val currentConversation by rememberUpdatedState(conversation)
    val layoutDirection = LocalLayoutDirection.current
    val layoutDirectionSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    // 概览页只在露出来的时候组合，平时不占资源
    val showPreview by remember { derivedStateOf { previewProgress.value > 0f } }
    val showNormal by remember { derivedStateOf { previewProgress.value < 1f } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .previewSwipeGesture(
                progress = previewProgress,
                scope = scope,
                layoutDirection = layoutDirection,
                canEnterPreview = { currentConversation.messageNodes.isNotEmpty() },
                isPreviewMode = { currentPreviewMode },
                onPreviewModeChange = { currentOnPreviewModeChange(it) },
            ),
    ) {
        // 两页像翻页一样整体平移：聊天页向左滑出，概览页从右侧跟进
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = previewProgress.value
                    translationX = -p * size.width * layoutDirectionSign
                    alpha = if (showNormal) 1f - p * 0.4f else 0f
                },
        ) {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                scrollAnchor = scrollAnchor,
                loading = loading,
                compressing = compressing,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = onRegenerate,
                onContinueAfterError = onContinueAfterError,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                selectionState = selectionState,
            )
        }

        if (showPreview) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val p = previewProgress.value
                        translationX = (1f - p) * size.width * layoutDirectionSign
                        alpha = 0.4f + p * 0.6f
                    },
            ) {
                ChatListPreview(
                    innerPadding = innerPadding,
                    conversation = conversation,
                    chatListState = state,
                    listState = previewListState,
                    settings = settings,
                    hazeState = hazeState,
                    onJumpToMessage = onJumpToMessage,
                )
            }
        }
    }
}

// 顶部渐隐：消息滚到标题栏下面时逐渐透明，从状态栏一直淡出到标题栏下沿之外，保证标题可读。
// 让内容自己变透明而不是盖一层背景色，背景图和动态渐变背景才不会被盖住。
internal fun Modifier.topFadingEdge(height: Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val fadeHeight = height.toPx()
        val brush = Brush.verticalGradient(
            0f to Color.Transparent,
            0.45f to Color.Black.copy(alpha = 0.12f),
            0.78f to Color.Black.copy(alpha = 0.65f),
            1f to Color.Black,
            startY = 0f,
            endY = fadeHeight,
        )
        onDrawWithContent {
            drawContent()
            drawRect(brush, size = Size(size.width, fadeHeight), blendMode = BlendMode.DstIn)
        }
    }

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onContinueAfterError: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    selectionState: ChatSelectionState,
) {
    val scope = rememberCoroutineScope()
    val conversationUpdated by rememberUpdatedState(conversation)
    val codeModeLiveState by remember(conversation.id) {
        CodeModeLiveStateRegistry.flowFor(conversation.id)
    }.collectAsState(initial = null)
    val density = LocalDensity.current
    val activity = LocalContext.current as? me.rerere.rikkahub.RouteActivity

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (settings.displaySetting.enableVolumeKeyScroll) {
                // 列表视口包含标题栏和输入区遮住的部分，翻页时只按可见区域计算
                val coveredPx = with(density) {
                    (innerPadding.calculateTopPadding() + 32.dp + innerPadding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - coveredPx) *
                    settings.displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else {
                false
            }
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    val bottomFollowThresholdPx = with(density) { 56.dp.roundToPx() }
    var followBottomSticky by remember { mutableStateOf(true) }
    var isLastMessageAnimating by remember { mutableStateOf(false) }
    val showBottomStatus = loading || isLastMessageAnimating
    val activeFollowState by rememberUpdatedState(showBottomStatus)
    val listBottomGap by animateDpAsState(
        targetValue = if (showBottomStatus) 40.dp else 7.dp,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "ChatListBottomGap",
    )
    val currentListBottomGap by rememberUpdatedState(listBottomGap)

    fun List<LazyListItemInfo>.bottomOverflowPx(): Int? {
        val bottomItem = lastOrNull { it.key == ScrollBottomKey } ?: return null
        val bottomPaddingPx = with(density) { (currentListBottomGap + innerPadding.calculateBottomPadding()).toPx() }
        val lastPos = bottomItem.offset + bottomItem.size
        val inputPos = state.layoutInfo.viewportEndOffset - bottomPaddingPx.roundToInt()
        return lastPos - inputPos
    }

    fun List<LazyListItemInfo>.isNearBottom(): Boolean {
        val overflow = bottomOverflowPx() ?: return false
        return overflow <= bottomFollowThresholdPx
    }

    // 聊天选择
    val selectedItems = selectionState.selectedItems
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state, canScroll = scrollAnchor::allowsImeScroll)

    // 发送后用户消息置顶，最后一条消息把下面不够一屏的部分用空白补上
    val lastNodeMinHeight = scrollAnchor.rememberLastNodeMinHeight(
        listState = state,
        nodes = conversation.messageNodes,
        bottomKey = ScrollBottomKey,
    )

    val assistant = remember(
        settings.assistants,
        settings.assistantId,
        conversation.assistantId,
        conversation.config,
        conversation.modeInjectionIds,
        conversation.lorebookIds,
    ) {
        // 工作区等配置在会话开始后以会话上固定的为准；原助手被删除或首次启动远程配置替换掉默认助手时退回当前助手
        if (settings.assistants.isNotEmpty()) {
            settings.getAssistantOf(conversation)
        } else {
            null
        }
    }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val lastMessageIndex = conversation.messageNodes.lastIndex

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        // 用户主动滚动时根据是否停在底部决定是否保持自动跟随，避免向上翻看历史时被拉回
        LaunchedEffect(state) {
            snapshotFlow {
                state.isScrollInProgress to state.layoutInfo.visibleItemsInfo
            }.collect { (scrolling, visible) ->
                if (scrolling) {
                    followBottomSticky = visible.isNearBottom()
                }
            }
        }

        // 跟随回复模式下新消息到来时恢复粘性跟随
        LaunchedEffect(conversation.messageNodes.size, scrollAnchor.followReply) {
            if (scrollAnchor.followReply) {
                followBottomSticky = true
            }
        }

        // 停在底部时采用逐帧阻尼平滑跟随，消除单帧硬跳 24px 导致的上下抽搐。
        // 阻尼按真实帧间隔折算：60Hz 下每帧追 24%，90/120Hz 下每帧追得少一些，整体跟随速度和刷新率无关
        LaunchedEffect(state, showBottomStatus, scrollAnchor.nodeId, followBottomSticky) {
            if (!showBottomStatus || scrollAnchor.nodeId != null || !followBottomSticky) return@LaunchedEffect
            var lastFrameNanos = 0L
            while (activeFollowState && scrollAnchor.nodeId == null && followBottomSticky) {
                val frameNanos = withFrameNanos { it }
                val frames60 = if (lastFrameNanos == 0L) {
                    1f
                } else {
                    ((frameNanos - lastFrameNanos) / NANOS_PER_60HZ_FRAME).coerceIn(0.25f, 4f)
                }
                lastFrameNanos = frameNanos
                if (state.isScrollInProgress) continue
                val overflow = state.layoutInfo.visibleItemsInfo.bottomOverflowPx()
                when {
                    overflow == null -> {
                        state.requestScrollToItem(conversationUpdated.messageNodes.lastIndex + 10)
                    }
                    overflow > 1 -> {
                        val factor = 1f - (1f - FOLLOW_DAMPING_PER_60HZ_FRAME).pow(frames60)
                        val step = (overflow * factor)
                            .coerceAtLeast(MIN_FOLLOW_STEP_PER_60HZ_FRAME * frames60)
                            .coerceAtMost(overflow.toFloat())
                        state.scrollBy(step)
                    }
                }
            }
        }

        // 后台预解析消息的 Markdown：从最新的消息往前，滑到哪条都能直接拿到解析结果，不在主线程现解析
        LaunchedEffect(conversation.id, conversation.messageNodes.size, loading, assistant, settings.displaySetting) {
            val nodes = conversationUpdated.messageNodes
            val skipLast = loading
            val displaySetting = settings.displaySetting
            withContext(Dispatchers.Default) {
                prewarmMessageMarkdown(
                    nodes = if (skipLast) nodes.dropLast(1) else nodes,
                    assistant = assistant,
                    displaySetting = displaySetting,
                )
            }
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
            LazyColumn(
                state = state,
                // 顶部留白放进 contentPadding，让消息可以滚动到透明标题栏下面；
                // 生成期留出 40.dp 给底部固定状态栏，生成结束后平滑收回 7.dp + 1.dp = 8.dp，与操作栏上方间距对称
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp + innerPadding.calculateTopPadding(),
                    bottom = listBottomGap + innerPadding.calculateBottomPadding(),
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top,
                modifier = Modifier
                    .fillMaxSize()
                    .topFadingEdge(innerPadding.calculateTopPadding() + 24.dp)
                    .hazeSource(state = hazeState),
            ) {
                itemsIndexed(
                    items = conversation.messageNodes,
                    key = { _, item -> item.id },
                    contentType = { _, item -> item.role },
                ) { index, node ->
                    Column(
                        modifier = Modifier
                            // 新消息加入列表时柔和淡入；只做透明度，不做位移动画，避免干扰滚动锚定与吸底
                            .animateItem(
                                fadeInSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                                placementSpec = null,
                                fadeOutSpec = null,
                            )
                            .then(
                                if (index == lastMessageIndex) {
                                    Modifier.chatAnchorMinHeight(lastNodeMinHeight)
                                } else {
                                    Modifier.padding(bottom = 20.dp)
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ListSelectableItem(
                            key = node.id,
                            modifier = if (node.id == scrollAnchor.nodeId) {
                                Modifier.chatAnchorMessage(scrollAnchor)
                            } else {
                                Modifier
                            },
                            onSelectChange = {
                                if (!selectedItems.contains(node.id)) {
                                    selectedItems.add(node.id)
                                } else {
                                    selectedItems.remove(node.id)
                                }
                            },
                            selectedKeys = selectedItems,
                            enabled = selectionState.selecting,
                        ) {
                            ChatMessage(
                                node = node,
                                model = node.currentMessage.modelId?.let(modelById::get)
                                    ?: node.currentMessage.snapshotModel(),
                                assistant = assistant,
                                loading = loading && !compressing && index == lastMessageIndex,
                                onRegenerate = {
                                    onRegenerate(node.currentMessage)
                                },
                                onContinueAfterError = {
                                    onContinueAfterError(node.currentMessage)
                                },
                                onEdit = {
                                    onEdit(node.currentMessage)
                                },
                                onFork = {
                                    onForkMessage(node.currentMessage)
                                },
                                onDelete = {
                                    onDelete(node.currentMessage)
                                },
                                onShare = {
                                    // 默认选中从第一条到这一条。读最新的会话而不是捕获 conversation：
                                    // 流式输出时它每个分块都在变，捕获它会让所有消息的回调跟着变、整列表重组
                                    val nodeIds = conversationUpdated.messageNodes.map { it.id }
                                    selectionState.start(nodeIds.subList(0, nodeIds.indexOf(node.id) + 1))
                                },
                                onUpdate = {
                                    onUpdateMessage(it)
                                },
                                isFavorite = node.isFavorite,
                                onToggleFavorite = {
                                    onToggleFavorite?.invoke(node)
                                },
                                onTranslate = onTranslate,
                                onClearTranslation = onClearTranslation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onStreamingAnimatingChange = if (index == lastMessageIndex) {
                                    { isLastMessageAnimating = it }
                                } else {
                                    null
                                },
                                lastMessage = index == lastMessageIndex,
                                conversationId = conversation.id,
                            )
                        }
                    }
                }

                val showSystemPromptButton = !loading && assistant?.allowConversationSystemPrompt == true
                if (showSystemPromptButton && onConversationSystemPromptChange != null) {
                    item(key = "ConversationSystemPrompt", contentType = "ConversationSystemPrompt") {
                        Box(modifier = Modifier.padding(top = 12.dp)) {
                            ConversationSystemPromptButton(
                                customSystemPrompt = conversation.customSystemPrompt,
                                onSystemPromptChange = onConversationSystemPromptChange,
                            )
                        }
                    }
                }

                // 1.dp 底部哨兵 + 7.dp bottom contentPadding = 8.dp，与消息操作栏上方间距一致
                item(key = ScrollBottomKey, contentType = "ScrollBottomSpacer") {
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                    )
                }
            }
        }

        var overlayHeightPx by remember { mutableIntStateOf(0) }
        var statusBarHeightPx by remember { mutableIntStateOf(0) }
        val statusGapBelowMsgPx = with(density) { 8.dp.toPx() }
        val emptyTopOffsetPx = with(density) { 16.dp.toPx() }
        val isStatusDockedAtBottom by remember(state, lastMessageIndex) {
            derivedStateOf {
                if (overlayHeightPx <= 0 || statusBarHeightPx <= 0) return@derivedStateOf false
                val maxTopY = (overlayHeightPx - statusBarHeightPx).toFloat().coerceAtLeast(0f)
                val naturalTopY = if (lastMessageIndex < 0) {
                    emptyTopOffsetPx
                } else {
                    val visible = state.layoutInfo.visibleItemsInfo
                    val lastItem = visible.firstOrNull { it.index == lastMessageIndex }
                    when {
                        lastItem != null -> lastItem.offset + lastItem.size + statusGapBelowMsgPx
                        visible.isEmpty() -> emptyTopOffsetPx
                        lastMessageIndex > visible.last().index -> Float.POSITIVE_INFINITY
                        else -> 0f
                    }
                }
                naturalTopY >= maxTopY - 1f
            }
        }
        val dockScrimAlpha by animateFloatAsState(
            targetValue = if (isStatusDockedAtBottom) 1f else 0f,
            animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
            label = "DockScrimAlpha",
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .onSizeChanged { overlayHeightPx = it.height },
        ) {
            // 触底吸底的状态提示栏：
            // - 刚开始回复、内容还没铺满屏幕时，自然跟在最后一条消息下方；
            // - 内容被推到视口底部后，平滑锁死在输入框上方并浮现柔和渐隐底衬，不再上下抽搐
            val dockBg = MaterialTheme.colorScheme.background
            AnimatedVisibility(
                visible = showBottomStatus && errors.isEmpty() && !selectionState.selecting,
                enter = fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(durationMillis = 220, easing = FastOutSlowInEasing)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .zIndex(3f)
                    .onSizeChanged { statusBarHeightPx = it.height }
                    .graphicsLayer {
                        val maxTopY = (overlayHeightPx - size.height).coerceAtLeast(0f)
                        val naturalTopY = if (lastMessageIndex < 0) {
                            emptyTopOffsetPx
                        } else {
                            val visible = state.layoutInfo.visibleItemsInfo
                            val lastItem = visible.firstOrNull { it.index == lastMessageIndex }
                            when {
                                lastItem != null -> lastItem.offset + lastItem.size + statusGapBelowMsgPx
                                visible.isEmpty() -> emptyTopOffsetPx
                                lastMessageIndex > visible.last().index -> maxTopY
                                else -> 0f
                            }
                        }
                        translationY = naturalTopY.coerceIn(0f, maxTopY)
                    },
            ) {
                val lastMessage = conversation.messageNodes.lastOrNull()?.currentMessage
                val loadingActivity = remember(lastMessage, compressing, processingStatus, codeModeLiveState) {
                    deriveChatLoadingActivity(
                        message = lastMessage,
                        compressing = compressing,
                        processingStatus = processingStatus,
                        codeModeLiveState = codeModeLiveState,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                0.42f to dockBg.copy(alpha = 0.84f * dockScrimAlpha),
                                1.0f to dockBg.copy(alpha = dockScrimAlpha),
                            ),
                        )
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 6.dp),
                ) {
                    ChatLoadingIndicator(
                        activity = loadingActivity,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            // 新会话空状态欢迎页
            AnimatedVisibility(
                visible = conversation.messageNodes.isEmpty() && !loading && errors.isEmpty(),
                enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                    scaleIn(MaterialTheme.motionScheme.defaultSpatialSpec(), initialScale = 0.94f),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                modifier = Modifier.align(Alignment.Center),
            ) {
                ChatEmptyState(
                    assistant = assistant,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }

            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            ChatSelectionToolbar(
                state = selectionState,
                allIds = conversation.messageNodes.map { it.id },
                onConfirm = {
                    selectionState.selecting = false
                    if (conversation.messageNodes.any { it.id in selectedItems }) {
                        showExportSheet = true
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
            )

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = conversation.messageNodes.filter { it.id in selectedItems }
                    .map { it.currentMessage }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // 消息快速跳转；滚动状态只在它内部读取，滑动时不会带着整个列表重组
            AutoMessageJumper(
                enabled = settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state,
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Composable
private fun ChatEmptyState(
    assistant: Assistant?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 助手被删除或配置还没加载好时也要有头像，别让欢迎页空一块
        UIAvatar(
            name = assistant?.name?.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
                ?: stringResource(R.string.assistant_page_default_assistant),
            value = assistant?.avatar ?: Avatar.Builtin,
            shape = MaterialShapes.Cookie12Sided.toShape(),
            modifier = Modifier.size(72.dp),
        )
        Greeting(
            style = MaterialTheme.typography.headlineSmallEmphasized,
        )
    }
}
