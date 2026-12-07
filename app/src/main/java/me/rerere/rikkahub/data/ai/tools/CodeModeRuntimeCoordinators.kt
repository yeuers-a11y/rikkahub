package me.rerere.rikkahub.data.ai.tools

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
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
    }
}

/**
 * 批量执行脚本 `stage_action` 提案的内存注册表与执行器：
 * - `ChatToolFactory` 在创建会话工具时注册当前可用工具映射；
 * - 用户在 UI 卡片点击「确认执行已选」后，按序执行勾选动作并实时更新卡片内状态，避免重复点击执行。
 */
internal object CodeModeStagedActionExecutor {
    private val toolsByConversation = ConcurrentHashMap<Uuid, Map<String, Tool>>()
    private val latestTools = ConcurrentHashMap<String, Tool>()

    private val _executionResults =
        MutableStateFlow<Map<String, Map<Int, StagedActionExecutionItemState>>>(emptyMap())
    val executionResults: StateFlow<Map<String, Map<Int, StagedActionExecutionItemState>>> =
        _executionResults.asStateFlow()

    fun registerTools(conversationId: Uuid, callableTools: Map<String, Tool>) {
        toolsByConversation[conversationId] = callableTools
        callableTools.forEach { (name, tool) -> latestTools[name] = tool }
    }

    fun releaseConversation(conversationId: Uuid) {
        toolsByConversation.remove(conversationId)
    }

    fun stateFlowFor(batchKey: String): Flow<Map<Int, StagedActionExecutionItemState>> =
        _executionResults.map { it[batchKey].orEmpty() }.distinctUntilChanged()

    suspend fun executeSelected(
        batchKey: String,
        conversationId: Uuid?,
        actions: List<StagedToolAction>,
        selectedIndices: Set<Int>,
    ) {
        val toolMap = conversationId?.let { toolsByConversation[it] } ?: latestTools
        val existing = _executionResults.value[batchKey].orEmpty()

        for (action in actions) {
            val prev = existing[action.index]
            if (prev?.status == StagedActionExecutionItemState.Status.SUCCEEDED) continue
            if (action.index !in selectedIndices) {
                updateItem(
                    batchKey,
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.SKIPPED,
                    ),
                )
                continue
            }

            updateItem(
                batchKey,
                StagedActionExecutionItemState(
                    index = action.index,
                    status = StagedActionExecutionItemState.Status.RUNNING,
                ),
            )

            val tool = CodeModeBridge.resolveAllowedTool(action.name, toolMap)
            if (tool == null) {
                updateItem(
                    batchKey,
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.FAILED,
                        error = "工具 '${action.name}' 当前不可用（请确认 MCP 服务已连接）",
                    ),
                )
                continue
            }

            try {
                val parts = tool.execute(action.arguments)
                val preview = parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .trim()
                    .take(240)
                updateItem(
                    batchKey,
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.SUCCEEDED,
                        outputPreview = preview.ifBlank { "执行成功" },
                    ),
                )
            } catch (e: Exception) {
                updateItem(
                    batchKey,
                    StagedActionExecutionItemState(
                        index = action.index,
                        status = StagedActionExecutionItemState.Status.FAILED,
                        error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
                    ),
                )
            }
        }
    }

    private fun updateItem(batchKey: String, state: StagedActionExecutionItemState) {
        _executionResults.update { all ->
            val current = all[batchKey].orEmpty()
            all + (batchKey to (current + (state.index to state)))
        }
    }
}
