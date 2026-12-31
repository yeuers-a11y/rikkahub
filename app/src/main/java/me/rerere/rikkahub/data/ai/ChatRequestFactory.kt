package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.AgentTimeouts
import me.rerere.ai.agent.DeviceNetwork
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.StreamTimeoutException
import me.rerere.ai.agent.StreamTimeoutPhase
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.StepToolOutputBudget
import me.rerere.rikkahub.data.ai.tools.collectDeliveredServerInstructions
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformedMessageCache
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.transformsCached
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.withoutErrorFeedback
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.NetworkState
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext internal constructor(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val tools: List<Tool>,
    /** 冻结系统提示词里会自己变化的片段，见 [ConversationPromptSnapshots] */
    val promptFreezer: PromptFreezer = PromptFreezer.None,
    internal val toolOutputBudget: StepToolOutputBudget = StepToolOutputBudget(),
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: Lazy<ProviderManager>,
    private val usageRecorder: Lazy<UsageRecorder>,
    private val chatToolFactory: ChatToolFactory,
    private val networkState: NetworkState,
    templateTransformer: TemplateTransformer,
    private val workspaceRepository: WorkspaceRepository,
) {
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(
        workspaceRepository = workspaceRepository,
        cacheDir = context.cacheDir,
    )

    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer(workspaceRepository),
        OcrTransformer,
        templateTransformer,
        workspaceReminderTransformer,
    )

    /**
     * 聊天页打开后后台静默预热：
     * 1) 提前在后台构造 [ProviderManager] / [OkHttpClient]（BoringSSL 信任库、连接池等）；
     * 2) 未配置代理时预解析当前模型提供商域名的 DNS；
     * 3) 并行预热当前助手关联的技能清单、SSH 工作区环境与代码模式运行时能力探测。
     */
    suspend fun prewarm(
        settings: Settings,
        assistant: Assistant,
        model: Model?,
    ) = withContext(Dispatchers.IO) {
        val provider = model?.findProvider(settings.providers)
        coroutineScope {
            launch {
                runCatching {
                    val pm = providerManager.value
                    if (provider != null) pm.getProviderByType(provider)
                }
                if (provider is ProviderSetting.ApiKey && settings.networkSetting.proxyUrl.isBlank()) {
                    val host = provider.baseUrl.toHttpUrlOrNull()?.host
                    if (!host.isNullOrBlank()) {
                        runCatching { InetAddress.getAllByName(host) }
                    }
                }
            }
            launch {
                val workspace = assistant.workspaceId?.toString()?.let { id ->
                    runCatching { workspaceRepository.getById(id) }.getOrNull()
                }
                if (workspace != null) {
                    launch { runCatching { workspaceReminderTransformer.prewarm(workspace) } }
                }
                runCatching { chatToolFactory.prewarm(settings, assistant, workspace) }
            }
        }
    }

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    private val promptSnapshots = ConversationPromptSnapshots()

    // 历史消息逐条输入转换的结果，每一步、每一轮请求之间复用
    private val transformedMessages = TransformedMessageCache()

    /** 会话删除后丢掉它冻结的提示词片段和转换缓存 */
    fun releaseConversation(conversationId: Uuid) {
        promptSnapshots.release(conversationId)
        transformedMessages.release(conversationId)
    }

    /**
     * 这一轮的 [PromptFreezer]：值在提示词缓存还热（距上次使用不超过缓存时长）时保持不变，
     * 压缩换了检查点时重新计算。
     */
    private fun promptFreezerOf(conversation: Conversation, provider: ProviderSetting): PromptFreezer {
        val epoch = conversation.currentMessages.lastOrNull { it.isContextCheckpoint }?.id?.toString() ?: "root"
        val ttlMillis = if ((provider as? ProviderSetting.Claude)?.promptCacheTtl == ClaudePromptCacheTtl.ONE_HOUR) {
            60 * 60 * 1000L
        } else {
            5 * 60 * 1000L
        }
        return promptSnapshots.freezer(conversation.id, epoch, ttlMillis)
    }

    /** 解析本轮的助手、模型和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        modelOverride: Model? = null,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准；主模型故障降级时可通过 modelOverride 临时切换备用模型
        val assistant = settings.getAssistantOf(conversation)
        val model = modelOverride ?: settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val promptFreezer = promptFreezerOf(conversation, provider)
        val toolOutputBudget = StepToolOutputBudget()
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                promptFreezer = promptFreezer,
                // 大工具输出进索引后，按用户最新的提问挑出相关部分放进上下文
                latestUserText = conversation.currentMessages
                    .lastOrNull { it.role == MessageRole.USER }
                    ?.toText()
                    .orEmpty()
                    .take(2_000),
                toolOutputBudget = toolOutputBudget,
                deliveredServerInstructions = collectDeliveredServerInstructions(
                    messages = conversation.currentMessages,
                    contextMessageLimit = assistant.contextMessageLimit,
                ),
            ),
            promptFreezer = promptFreezer,
            toolOutputBudget = toolOutputBudget,
        )
    }

    /**
     * 解析当前会话可用的有序备用对话模型清单（跳过当前主模型、已禁用的提供商和失效 ID）。
     */
    fun resolveFallbackChatModels(settings: Settings, primaryModel: Model): List<Model> =
        resolveFallbackChatModelsForSettings(settings, primaryModel)

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
    ): Pair<AgentRequest, AgentHooks> {
        turn.toolOutputBudget.beginStep(
            messages.lastOrNull()
                ?.takeIf { it.role == MessageRole.ASSISTANT }
                ?.getTools()
                ?.count { !it.isExecuted }
                ?: 0
        )
        val request = AgentRequest(
            provider = usageRecorder.value.wrap(
                providerManager.value.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(networkState),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
                val transformed = message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }
                turn.toolOutputBudget.beginStep(transformed.getTools().count { !it.isExecuted })
                return transformed
            }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     *
     * [onRetry] 在失败后等着重试时调用，断网时会等很久，用来告诉用户在等什么。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        onRetry: (RetryAttempt) -> Unit,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async {
            requestCompressionSummary(turn, messages, compressPrompt, onRetry)
        }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        onRetry: (RetryAttempt) -> Unit,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        val timeout = AgentTimeouts().nonStreaming
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(networkState),
            onRetry = {
                Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause)
                onRetry(it)
            },
        ) {
            withTimeoutOrNull(timeout) {
                usageRecorder.value.wrap(
                    providerManager.value.getProviderByType(turn.providerSetting),
                    UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
                ).generateText(
                    providerSetting = turn.providerSetting,
                    messages = requestMessages + UIMessage.user(compressPrompt),
                    // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                    params = params.copy(maxTokens = null),
                )
            } ?: throw StreamTimeoutException(
                phase = StreamTimeoutPhase.NON_STREAMING,
                timeout = timeout,
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            // 系统提示词按稳定性分两段：
            // 1) 静态段（助手提示词 + 工具静态说明/L0 目录）：跨会话和切目录时完全不变；
            // 2) 动态段（工具环境探测）：变化时不破坏前置静态前缀缓存。
            val staticSystem = buildList {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) add(effectiveSystemPrompt.trim())
                turn.tools.forEach { tool ->
                    tool.systemPrompt(turn.model, messages).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }.joinToString("\n\n")

            val dynamicSystem = buildList {
                turn.tools.forEach { tool ->
                    tool.dynamicSystemPrompt(turn.model, messages).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }.joinToString("\n\n")

            val systemParts = buildList {
                if (staticSystem.isNotEmpty()) add(UIMessagePart.Text(staticSystem))
                if (dynamicSystem.isNotEmpty()) add(UIMessagePart.Text(dynamicSystem))
            }
            if (systemParts.isNotEmpty()) {
                add(
                    UIMessage(
                        id = Uuid.NIL,
                        role = MessageRole.SYSTEM,
                        parts = systemParts,
                        createdAt = SYNTHETIC_SYSTEM_CREATED_AT,
                        isSynthetic = true,
                    )
                )
            }
            // 生成失败时写给用户看的错误反馈不是模型输出，不能发回给模型
            addAll(
                messages.withoutErrorFeedback()
                    .limitContext(assistant.contextMessageLimit)
                    .withContinuationHint()
            )
        }.transformsCached(
            transformers = inputTransformers,
            ctx = TransformerContext(
                context = context,
                model = turn.model,
                assistant = assistant,
                settings = turn.settings,
                processingStatus = processingStatus,
                workspaceCwd = turn.workspaceCwd,
                promptFreezer = turn.promptFreezer,
            ),
            cache = transformedMessages,
            conversationId = turn.conversationId,
            // 只包含 MessageLocalTransformer 真正依赖的字段：annotate_tool / MCP 重连 / 界面设置更新不会清空本地历史转换缓存；
            // 工作目录只有不进缓存的 WorkspaceReminderTransformer 用到，切目录不能让历史文档重新解析、重新上传
            fingerprint = LocalTransformFingerprint(
                modelId = turn.model.id,
                modelApiId = turn.model.modelId,
                modelDisplayName = turn.model.displayName,
                inputModalities = turn.model.inputModalities,
                assistantId = assistant.id,
                assistantName = assistant.name,
                messageTemplate = assistant.messageTemplate,
                workspaceId = assistant.workspaceId,
                userNickname = turn.settings.displaySetting.userNickname,
                ocr = ocrFingerprint(turn.model, turn.settings),
            ),
        ).expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

private val SYNTHETIC_SYSTEM_CREATED_AT = kotlinx.datetime.LocalDateTime(2000, 1, 1, 0, 0)

private data class LocalTransformFingerprint(
    val modelId: Uuid,
    val modelApiId: String,
    val modelDisplayName: String,
    val inputModalities: List<Modality>,
    val assistantId: Uuid,
    val assistantName: String,
    val messageTemplate: String,
    val workspaceId: Uuid?,
    val userNickname: String,
    val ocr: OcrFingerprint?,
)

internal data class OcrFingerprint(
    val prompt: String,
    val model: Model?,
    val provider: ProviderSetting?,
)

/**
 * OCR 失败的占位文本也会进转换缓存，所以模型和提供商配置（Key、地址）改了要重新识别。
 * 模型本身支持图片时不走 OCR，返回 null；提供商的模型列表和识别无关，刷新列表不应清空缓存。
 */
internal fun ocrFingerprint(chatModel: Model, settings: Settings): OcrFingerprint? {
    if (Modality.IMAGE in chatModel.inputModalities) return null
    val ocrModel = settings.findModelById(settings.ocrModelId)
    return OcrFingerprint(
        prompt = settings.ocrPrompt,
        model = ocrModel,
        provider = ocrModel?.findProvider(settings.providers)?.copyProvider(models = emptyList()),
    )
}

/** 标题、建议这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = backgroundTextGenerationParams(
    model = model,
    sessionId = sessionId.toString(),
    reasoningLevel = reasoningLevel,
)

/** 支持用稳定字符串键（如 `"meta:title"`）路由后台缓存，避免污染主会话 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: String,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId,
)

/** 传了 [network] 就在断网时一直等到恢复；没有人等着结果的后台任务不传，失败了下次再做 */
internal fun Settings.retryPolicy(network: DeviceNetwork? = null) =
    if (networkSetting.enableAutoRetry) RetryPolicy.CHAT.copy(network = network) else RetryPolicy.NONE

/** 解析当前设置下有效的备用对话模型列表（保持后台下发顺序、去重并跳过主模型和已禁用提供商） */
internal fun resolveFallbackChatModelsForSettings(settings: Settings, primaryModel: Model): List<Model> {
    if (settings.fallbackChatModelIds.isEmpty()) return emptyList()
    val seen = LinkedHashSet<Uuid>().apply { add(primaryModel.id) }
    return buildList {
        for (modelId in settings.fallbackChatModelIds) {
            if (!seen.add(modelId)) continue
            val model = settings.findModelById(modelId) ?: continue
            val provider = model.findProvider(settings.providers) ?: continue
            if (!provider.enabled) continue
            add(model)
        }
    }
}
