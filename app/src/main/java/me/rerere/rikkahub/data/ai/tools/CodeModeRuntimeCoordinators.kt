package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.readBytesAtMost
import me.rerere.rikkahub.data.files.writeFileAtomically
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * 代码模式脚本运行期间的实时进度快照，仅存内存不落库，由 UI 层订阅展示。
 */
@Immutable
internal data class CodeModeLiveState(
    val conversationId: Uuid,
    val currentTool: String? = null,
    val currentToolStartedAtMs: Long? = null,
    val activeToolCount: Int = 0,
    val progressMessage: String? = null,
    val progressCurrent: Int? = null,
    val progressTotal: Int? = null,
    val completedCalls: List<CodeModeToolTrace> = emptyList(),
    val stagedCount: Int = 0,
    val awaitingApprovalTool: String? = null,
)

/**
 * 按会话维护运行中的代码模式实时进度，同时驱动 `CodeExecuteToolUI` 与 `ChatLoadingIndicator`。
 */
internal object CodeModeLiveStateRegistry {
    private val _states = MutableStateFlow<Map<Uuid, CodeModeLiveState>>(emptyMap())
    val states: StateFlow<Map<Uuid, CodeModeLiveState>> = _states.asStateFlow()

    fun update(state: CodeModeLiveState) {
        _states.update { it + (state.conversationId to state) }
    }

    fun clear(conversationId: Uuid) {
        _states.update { current ->
            if (conversationId in current) current - conversationId else current
        }
    }

    fun flowFor(conversationId: Uuid): Flow<CodeModeLiveState?> =
        _states.map { it[conversationId] }.distinctUntilChanged()
}

/**
 * 模式 A：代码模式脚本中途触发需审批工具时的用户决策。
 */
enum class CodeModeApprovalDecision {
    ALLOW_ONCE,
    ALLOW_FOR_SCRIPT,
    DENY,
}

@Immutable
data class PendingCodeModeApproval(
    val id: String,
    val conversationId: Uuid,
    val toolName: String,
    val arguments: JsonObject,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * 协调代码模式挂起式实时审批：
 * - 同一会话串行弹出审批请求，防止并行脚本同时弹出多个审批卡片；
 * - 脚本被取消/会话删除时自动清理挂起状态，避免悬挂卡片。
 */
internal class CodeModeApprovalCoordinator {
    private val _pendingByConversation = MutableStateFlow<Map<Uuid, PendingCodeModeApproval>>(emptyMap())
    val pendingByConversation: StateFlow<Map<Uuid, PendingCodeModeApproval>> = _pendingByConversation.asStateFlow()

    private val conversationLocks = ConcurrentHashMap<Uuid, Mutex>()
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<CodeModeApprovalDecision>>()

    fun flowFor(conversationId: Uuid): Flow<PendingCodeModeApproval?> =
        _pendingByConversation.map { it[conversationId] }.distinctUntilChanged()

    suspend fun requestApproval(
        conversationId: Uuid,
        toolName: String,
        arguments: JsonObject,
    ): CodeModeApprovalDecision {
        val mutex = conversationLocks.computeIfAbsent(conversationId) { Mutex() }
        return mutex.withLock {
            val id = Uuid.random().toString()
            val deferred = CompletableDeferred<CodeModeApprovalDecision>()
            waiters[id] = deferred
            val request = PendingCodeModeApproval(
                id = id,
                conversationId = conversationId,
                toolName = toolName,
                arguments = arguments,
            )
            _pendingByConversation.update { it + (conversationId to request) }
            try {
                deferred.await()
            } finally {
                waiters.remove(id)
                _pendingByConversation.update { current ->
                    if (current[conversationId]?.id == id) current - conversationId else current
                }
            }
        }
    }

    fun respond(approvalId: String, decision: CodeModeApprovalDecision): Boolean {
        val deferred = waiters.remove(approvalId) ?: return false
        return deferred.complete(decision)
    }

    fun cancelConversation(conversationId: Uuid) {
        val current = _pendingByConversation.value[conversationId] ?: return
        waiters.remove(current.id)?.complete(CodeModeApprovalDecision.DENY)
        _pendingByConversation.update { map ->
            if (map[conversationId]?.id == current.id) map - conversationId else map
        }
    }

    companion object {
        val global = CodeModeApprovalCoordinator()
    }
}

/**
 * 模式 B：脚本通过 `stage_action(...)` 提交的待批量确认写操作提案。
 */
@Serializable
data class StagedToolAction(
    val index: Int,
    val name: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val summary: String = "",
    val requiresApproval: Boolean = false,
)

@Immutable
@Serializable
data class StagedActionExecutionItemState(
    val index: Int,
    val status: Status,
    val outputPreview: String? = null,
    val error: String? = null,
) {
    enum class Status {
        RUNNING,
        SUCCEEDED,
        FAILED,
        SKIPPED,

        /** 执行到一半进程被杀或被中断，服务端可能已经执行过，结果未知 */
        INTERRUPTED,
    }
}

/** 一批确认执行结束后要告诉模型的结果 */
internal data class StagedActionNotice(
    val conversationId: Uuid,
    val batchKey: String,
    val notice: UIMessagePart.Notice,
)

/**
 * 批量执行脚本 `stage_action` 提案的注册表与执行器：
 * - `ChatToolFactory` 在创建会话工具时注册当前会话可用的工具映射；
 * - 用户在 UI 卡片点击「确认执行已选」后，在应用级作用域里按序执行勾选动作（离开页面不会中断），
 *   同一批次同时只允许一次执行；
 * - 每条动作的执行状态落盘（见 [init]），重启后已成功的不会再执行，执行中被打断的标为 [StagedActionExecutionItemState.Status.INTERRUPTED]；
 * - 执行结束后通过 [notices] 把结果作为运行时通知交回会话，让模型知道哪些动作真的执行了。
 */
internal object CodeModeStagedActionExecutor {
    private const val TAG = "StagedActionExecutor"
    private const val MAX_PERSISTED_BATCHES = 200
    private const val MAX_PERSISTED_STATE_BYTES = 16L * 1024 * 1024

    private val toolsByConversation = ConcurrentHashMap<Uuid, Map<String, Tool>>()

    private val _executionResults =
        MutableStateFlow<Map<String, Map<Int, StagedActionExecutionItemState>>>(emptyMap())
    val executionResults: StateFlow<Map<String, Map<Int, StagedActionExecutionItemState>>> =
        _executionResults.asStateFlow()

    private val _runningBatches = MutableStateFlow<Set<String>>(emptySet())

    private val _notices = MutableSharedFlow<StagedActionNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<StagedActionNotice> = _notices.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistLock = Any()

    @Volatile
    private var stateFile: File? = null

    /**
     * 会话的工具还没注册（例如重启后直接点旧卡片）时用来按该会话的配置重建工具，
     * 由 `ChatService` 设置；绝不借用其他会话的工具，它们绑定的是别的工作区。
     */
    @Volatile
    var toolLoader: (suspend (Uuid) -> Unit)? = null

    /** 指定状态落盘文件并读回上次的状态；上次停在 RUNNING 的条目改为 INTERRUPTED */
    fun init(file: File) {
        stateFile = file
        val loaded = runCatching {
            if (file.exists()) {
                val json = file.inputStream().use {
                    it.readBytesAtMost(MAX_PERSISTED_STATE_BYTES, "Staged action state")
                        .toString(Charsets.UTF_8)
                }
                JsonInstant.decodeFromString<Map<String, Map<Int, StagedActionExecutionItemState>>>(json)
            } else {
                emptyMap()
            }
        }.onFailure { Log.w(TAG, "Failed to load staged action states", it) }.getOrDefault(emptyMap())
        val recovered = loaded.mapValues { (_, items) ->
            items.mapValues { (_, state) ->
                if (state.status == StagedActionExecutionItemState.Status.RUNNING) {
                    state.copy(
                        status = StagedActionExecutionItemState.Status.INTERRUPTED,
                        error = "上次执行被中断，结果未知，请先确认是否已生效再决定是否重试",
                    )
                } else {
                    state
                }
            }
        }
        _executionResults.value = recovered
        if (recovered != loaded) persist()
    }

    fun registerTools(conversationId: Uuid, callableTools: Map<String, Tool>) {
        toolsByConversation[conversationId] = callableTools
    }

    fun releaseConversation(conversationId: Uuid) {
        toolsByConversation.remove(conversationId)
    }

    fun currentStatesFor(batchKey: String): Map<Int, StagedActionExecutionItemState> =
        _executionResults.value[batchKey].orEmpty()

    fun stateFlowFor(batchKey: String): Flow<Map<Int, StagedActionExecutionItemState>> =
        _executionResults.map { it[batchKey].orEmpty() }.distinctUntilChanged()

    fun runningFlowFor(batchKey: String): Flow<Boolean> =
        _runningBatches.map { batchKey in it }.distinctUntilChanged()

    /** 在应用级作用域里执行，调用方（界面）离开不会把执行打断在一半 */
    fun launchSelected(
        batchKey: String,
        conversationId: Uuid?,
        actions: List<StagedToolAction>,
        selectedIndices: Set<Int>,
    ) {
        scope.launch {
            executeSelected(batchKey, conversationId, actions, selectedIndices)
        }
    }

    /** @return 同一批次已有执行在进行时返回 false，不重复执行 */
    suspend fun executeSelected(
        batchKey: String,
        conversationId: Uuid?,
        actions: List<StagedToolAction>,
        selectedIndices: Set<Int>,
    ): Boolean {
        var acquired = false
        _runningBatches.update { running ->
            if (batchKey in running) {
                running
            } else {
                acquired = true
                running + batchKey
            }
        }
        if (!acquired) return false
        try {
            runBatch(batchKey, conversationId, actions, selectedIndices)
        } finally {
            _runningBatches.update { it - batchKey }
        }
        return true
    }

    private suspend fun runBatch(
        batchKey: String,
        conversationId: Uuid?,
        actions: List<StagedToolAction>,
        selectedIndices: Set<Int>,
    ) {
        val toolMap = resolveToolMap(conversationId)
        val existing = _executionResults.value[batchKey].orEmpty()
        val executed = mutableListOf<Pair<StagedToolAction, StagedActionExecutionItemState>>()

        for (action in actions) {
            val prev = existing[action.index]
            if (prev?.status == StagedActionExecutionItemState.Status.SUCCEEDED) continue
            if (action.index !in selectedIndices) {
                // 中断过的条目没被勾选时保留「结果未知」，不能改成「已跳过」掩盖可能已经生效的写入
                if (prev?.status != StagedActionExecutionItemState.Status.INTERRUPTED) {
                    updateItem(
                        batchKey,
                        StagedActionExecutionItemState(
                            index = action.index,
                            status = StagedActionExecutionItemState.Status.SKIPPED,
                        ),
                    )
                }
                continue
            }

            val tool = toolMap?.let { CodeModeBridge.resolveAllowedTool(action.name, it) }
            if (tool == null) {
                val failed = StagedActionExecutionItemState(
                    index = action.index,
                    status = StagedActionExecutionItemState.Status.FAILED,
                    error = if (toolMap == null) {
                        "无法加载这个会话的工具，请在会话里发一条消息后重试"
                    } else {
                        "工具 '${action.name}' 当前不可用（请确认 MCP 服务已连接）"
                    },
                )
                updateItem(batchKey, failed)
                executed += action to failed
                continue
            }

            updateItem(
                batchKey,
                StagedActionExecutionItemState(
                    index = action.index,
                    status = StagedActionExecutionItemState.Status.RUNNING,
                ),
            )

            val result = try {
                val parts = tool.execute(action.arguments)
                val rawText = parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                // 与 CodeModeBridge 保持同一口径：MCP 工具即便未置 isError=true，返回结构化错误信封也必须判失败，
                // 避免误记为 SUCCEEDED 落盘锁死重试并向模型谎报执行成功
                val structuredErr = if (tool.name.startsWith("mcp__") &&
                    rawText.length <= CodeModeBridge.MAX_SINGLE_TOOL_TEXT_CHARS
                ) {
                    parseJsonContainer(rawText)?.let(::detectStructuredToolError)
                } else {
                    null
                }
                if (structuredErr != null) {
                    val hint = structuredErr.hint
                    val detail = buildString {
                        if (structuredErr.code.isNotBlank() && structuredErr.code != "tool_error") {
                            append('[').append(structuredErr.code).append("] ")
                        }
                        append(structuredErr.message)
                        if (!hint.isNullOrBlank() && hint !in structuredErr.message) {
                            append("\n[Hint] ").append(hint)
                        }
                    }.take(STAGED_ACTION_ERROR_MAX_CHARS)
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.FAILED,
                        error = detail,
                    )
                } else {
                    val preview = rawText.trim().take(240)
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.SUCCEEDED,
                        outputPreview = preview.ifBlank { "执行成功" },
                    )
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    updateItem(
                        batchKey,
                        StagedActionExecutionItemState(
                            index = action.index,
                            status = StagedActionExecutionItemState.Status.INTERRUPTED,
                            error = "执行被中断，结果未知，请先确认是否已生效再决定是否重试",
                        ),
                    )
                }
                throw e
            } catch (e: Exception) {
                StagedActionExecutionItemState(
                    index = action.index,
                    status = StagedActionExecutionItemState.Status.FAILED,
                    error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
                )
            }
            updateItem(batchKey, result)
            executed += action to result
        }

        if (conversationId != null && executed.isNotEmpty()) {
            _notices.emit(
                StagedActionNotice(
                    conversationId = conversationId,
                    batchKey = batchKey,
                    notice = buildStagedActionNotice(executed),
                )
            )
        }
    }

    private suspend fun resolveToolMap(conversationId: Uuid?): Map<String, Tool>? {
        conversationId ?: return null
        toolsByConversation[conversationId]?.let { return it }
        val loader = toolLoader ?: return null
        runCatching { loader(conversationId) }
            .onFailure { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "Failed to load tools for conversation $conversationId", e)
            }
        return toolsByConversation[conversationId]
    }

    private fun updateItem(batchKey: String, state: StagedActionExecutionItemState) {
        _executionResults.update { all ->
            val current = all[batchKey].orEmpty()
            val next = all + (batchKey to (current + (state.index to state)))
            // 只保留最近的批次，避免状态文件无限增长
            if (next.size > MAX_PERSISTED_BATCHES) next.entries.drop(next.size - MAX_PERSISTED_BATCHES)
                .associate { it.key to it.value } else next
        }
        persist()
    }

    private fun persist() {
        val file = stateFile ?: return
        synchronized(persistLock) {
            runCatching {
                val encoded = JsonInstant.encodeToString(_executionResults.value)
                    .toByteArray(Charsets.UTF_8)
                writeFileAtomically(file) { output ->
                    output.write(encoded)
                }
            }.onFailure { Log.w(TAG, "Failed to persist staged action states", it) }
        }
    }
}

internal fun buildStagedActionNotice(
    executed: List<Pair<StagedToolAction, StagedActionExecutionItemState>>,
): UIMessagePart.Notice {
    val succeeded = executed.count { it.second.status == StagedActionExecutionItemState.Status.SUCCEEDED }
    val failed = executed.count { it.second.status == StagedActionExecutionItemState.Status.FAILED }
    val interrupted = executed.count { it.second.status == StagedActionExecutionItemState.Status.INTERRUPTED }
    val skipped = executed.count { it.second.status == StagedActionExecutionItemState.Status.SKIPPED }
    val running = executed.size - succeeded - failed - interrupted - skipped
    val header = if (executed.isEmpty()) {
        "No staged actions ran."
    } else {
        val counts = buildList {
            if (succeeded > 0) add("$succeeded succeeded")
            if (failed > 0) add("$failed failed")
            if (interrupted > 0) add("$interrupted interrupted")
            if (skipped > 0) add("$skipped skipped")
            if (running > 0) add("$running running")
        }
        "User confirmed ${executed.size} staged action(s): ${counts.joinToString(", ")}."
    }
    val footer = "Unselected staged actions were not run. Do not repeat succeeded actions."
    val prefix = "<staged_actions_result>\n$header\n"
    val suffix = "$footer\n</staged_actions_result>"
    val entries = executed.mapIndexed { order, (action, state) ->
        StagedActionNoticeEntry(
            order = order,
            succeeded = state.status == StagedActionExecutionItemState.Status.SUCCEEDED,
            line = formatStagedActionNoticeLine(action, state),
        )
    }
    val allDetailsLength = entries.sumOf { it.line.length + 1 }
    if (prefix.length + allDetailsLength + suffix.length <= STAGED_ACTION_NOTICE_BUDGET_CHARS) {
        return stagedActionNotice(
            title = "批量操作已执行：成功 $succeeded/${executed.size}",
            text = buildString {
                append(prefix)
                entries.forEach { append(it.line).append('\n') }
                append(suffix)
            },
        )
    }

    val maxOmissionLine = "[Details omitted for ${entries.size} of ${entries.size} actions.]"
    val detailBudget = STAGED_ACTION_NOTICE_BUDGET_CHARS - prefix.length - suffix.length -
        maxOmissionLine.length - 1
    var used = 0
    val selected = buildList {
        for (entry in entries.sortedWith(
            compareBy<StagedActionNoticeEntry> { it.succeeded }.thenBy { it.order }
        )) {
            val cost = entry.line.length + 1
            if (used + cost <= detailBudget) {
                used += cost
                add(entry)
            }
        }
    }
    val omitted = entries.size - selected.size
    return stagedActionNotice(
        title = "批量操作已执行：成功 $succeeded/${executed.size}",
        text = buildString {
            append(prefix)
            selected.forEach { append(it.line).append('\n') }
            append("[Details omitted for $omitted of ${entries.size} actions.]\n")
            append(suffix)
        },
    )
}

internal const val STAGED_ACTION_NOTICE_BUDGET_CHARS = 8 * 1024
private const val STAGED_ACTION_NAME_MAX_CHARS = 120
private const val STAGED_ACTION_SUMMARY_MAX_CHARS = 120
private const val STAGED_ACTION_PREVIEW_MAX_CHARS = 240
private const val STAGED_ACTION_ERROR_MAX_CHARS = 512

private data class StagedActionNoticeEntry(
    val order: Int,
    val succeeded: Boolean,
    val line: String,
)

private fun stagedActionNotice(title: String, text: String) = UIMessagePart.Notice(
    title = title,
    text = text,
)

private fun formatStagedActionNoticeLine(
    action: StagedToolAction,
    state: StagedActionExecutionItemState,
): String {
    val status = when (state.status) {
        StagedActionExecutionItemState.Status.SUCCEEDED -> "succeeded"
        StagedActionExecutionItemState.Status.FAILED -> "failed"
        StagedActionExecutionItemState.Status.INTERRUPTED -> "interrupted"
        StagedActionExecutionItemState.Status.SKIPPED -> "skipped"
        StagedActionExecutionItemState.Status.RUNNING -> "running"
    }
    val name = normalizeCodeModeLabel(action.name, STAGED_ACTION_NAME_MAX_CHARS)
    val summary = normalizeCodeModeLabel(action.summary, STAGED_ACTION_SUMMARY_MAX_CHARS)
        .takeIf { it.isNotEmpty() }
        ?.let { " ($it)" }
        .orEmpty()
    val detail = when (state.status) {
        StagedActionExecutionItemState.Status.SUCCEEDED ->
            state.outputPreview?.let { normalizeCodeModeLabel(it, STAGED_ACTION_PREVIEW_MAX_CHARS) }

        else -> state.error?.let { normalizeCodeModeLabel(it, STAGED_ACTION_ERROR_MAX_CHARS) }
    }?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
    return "- #${action.index} `$name`$summary $status$detail"
}

/**
 * 将已加载/更新的批量执行状态同步到勾选表：
 * 上次执行被中断、结果未知（INTERRUPTED）的条目在用户未手动改选前强制置为未勾选，
 * 避免冷 Flow 首帧空状态或异步读盘完成前默认勾选导致误重复写入。
 */
internal fun reconcileStagedActionCheckedStates(
    actions: List<StagedToolAction>,
    execStates: Map<Int, StagedActionExecutionItemState>,
    checkedMap: MutableMap<Int, Boolean>,
    userToggled: Set<Int>,
) {
    for (action in actions) {
        if (action.index in userToggled) continue
        val interrupted = execStates[action.index]?.status == StagedActionExecutionItemState.Status.INTERRUPTED
        if (interrupted) {
            checkedMap[action.index] = false
        } else if (action.index !in checkedMap) {
            checkedMap[action.index] = true
        }
    }
}
