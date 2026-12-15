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
     * 由 `ChatService` 设置；绝不借用其他会话的工具，它们绑定的是别的工作区和记忆。
     */
    @Volatile
    var toolLoader: (suspend (Uuid) -> Unit)? = null

    /** 指定状态落盘文件并读回上次的状态；上次停在 RUNNING 的条目改为 INTERRUPTED */
    fun init(file: File) {
        stateFile = file
        val loaded = runCatching {
            if (file.exists()) {
                JsonInstant.decodeFromString<Map<String, Map<Int, StagedActionExecutionItemState>>>(file.readText())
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
                val preview = parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .trim()
                    .take(240)
                StagedActionExecutionItemState(
                    index = action.index,
                    status = StagedActionExecutionItemState.Status.SUCCEEDED,
                    outputPreview = preview.ifBlank { "执行成功" },
                )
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
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(JsonInstant.encodeToString(_executionResults.value))
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "Failed to persist staged action states", it) }
        }
    }
}

internal fun buildStagedActionNotice(
    executed: List<Pair<StagedToolAction, StagedActionExecutionItemState>>,
): UIMessagePart.Notice {
    val succeeded = executed.count { it.second.status == StagedActionExecutionItemState.Status.SUCCEEDED }
    val text = buildString {
        appendLine("<staged_actions_result>")
        appendLine("The user confirmed and ran ${executed.size} staged action(s); $succeeded succeeded.")
        executed.forEach { (action, state) ->
            val detail = when (state.status) {
                StagedActionExecutionItemState.Status.SUCCEEDED -> "succeeded" +
                    (state.outputPreview?.let { ": ${it.replace('\n', ' ')}" } ?: "")
                else -> "failed: ${state.error.orEmpty().replace('\n', ' ')}"
            }
            appendLine("- #${action.index} `${action.name}` ${action.summary.takeIf { it.isNotBlank() }?.let { "($it) " } ?: ""}$detail")
        }
        appendLine("Actions not listed were not run. Do not stage or run the succeeded ones again.")
        append("</staged_actions_result>")
    }
    return UIMessagePart.Notice(
        title = "批量操作已执行：成功 $succeeded/${executed.size}",
        text = text,
    )
}
