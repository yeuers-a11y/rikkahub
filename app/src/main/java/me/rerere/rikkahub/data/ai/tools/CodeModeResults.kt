package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.CodeModeToolTraceItem
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata

internal const val CODE_MODE_ENVELOPE_BUDGET_CHARS = MAX_TOOL_OUTPUT_CHARS
private const val CODE_MODE_MIN_COMPACT_FIELD_CHARS = 4 * 1024
internal const val MAX_CODE_MODE_LABEL_CHARS = 240

// Python 回溯的异常信息在末尾，Node 的在开头，头尾都要留
private const val CODE_MODE_ERROR_HEAD_CHARS = 4 * 1024
private const val CODE_MODE_ERROR_TAIL_CHARS = 4 * 1024
private const val CODE_MODE_MAX_TRACE_ERROR_CHARS = 2 * 1024
private const val CODE_MODE_MAX_PAYLOAD_TRACE_ERROR_CHARS = 512
private const val CODE_MODE_MAX_FAILED_CALLS = 10
private val CODE_MODE_LABEL_WHITESPACE = Regex("\\s+")

internal enum class CodeModeLanguage(val id: String) {
    PYTHON("python"),
    JAVASCRIPT("javascript"),
    ;

    companion object {
        fun parse(raw: String?): CodeModeLanguage = when (raw?.trim()?.lowercase()) {
            null, "", "python", "py", "python3" -> PYTHON
            "javascript", "js", "node", "nodejs" -> JAVASCRIPT
            else -> error("Unsupported language '$raw'. Supported languages: python, javascript.")
        }
    }
}

internal data class CodeModeToolTrace(
    val name: String,
    val durationMs: Long,
    val ok: Boolean,
    val error: String? = null,
)

internal data class EmittedWorkspaceArtifact(
    val kind: String,
    val path: String,
    val fileName: String,
    val caption: String? = null,
)

internal data class CodeModeEmitOutcome(
    val part: UIMessagePart,
    val fileName: String,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
)

internal data class CodeModeExecutionResult(
    val ok: Boolean,
    val language: CodeModeLanguage,
    val stdout: String,
    val stderr: String,
    val result: JsonElement,
    val error: String? = null,
    val timedOut: Boolean = false,
    /** Worker 在返回 `done` 帧前异常退出（崩溃、OOM 或断连），供会话管理器精准清理，避免靠错误文案匹配漏判或误杀 */
    val workerExitedUnexpectedly: Boolean = false,
    val toolCalls: List<CodeModeToolTrace> = emptyList(),
    val extraParts: List<UIMessagePart> = emptyList(),
    val stagedActions: List<StagedToolAction> = emptyList(),
    val emittedFiles: List<EmittedWorkspaceArtifact> = emptyList(),
    val sessionReset: Boolean = false,
    val resetReason: String? = null,
    val reusedSession: Boolean = false,
    val variables: JsonObject? = null,
    val includeVariablesInPayload: Boolean = true,
    val variablesForPayload: JsonObject? = null,
    val removedVariables: List<String> = emptyList(),
    /** 变量摘要因信封超预算被省掉，模型这一轮没看到；会话管理器需要据此在下一轮重发完整变量 */
    val variablesOmitted: Boolean = false,
) {
    /**
     * 当 JSON 信封总长超过 [maxEnvelopeChars] 时，截短超长的 `error`，并对 `stdout` / `result` / `stderr` 做索引或落盘压缩，
     * 仍超出时去掉 `variables`。`stagedActions` 要原样执行，不能截短，总量在登记时限制（见 CodeModeBridge）。
     * 始终保持外层 JSON 信封完整，避免外层截断摧毁 `stagedActions` / `emittedFiles` / `ok` 等结构化字段。
     */
    suspend fun compactOversizedFields(
        maxEnvelopeChars: Int = CODE_MODE_ENVELOPE_BUDGET_CHARS,
        compactTextField: suspend (fieldName: String, rawText: String) -> String,
    ): CodeModeExecutionResult {
        if (toPayloadJson().toString().length <= maxEnvelopeChars) return this
        val fieldLimit = (maxEnvelopeChars / 2).coerceAtLeast(CODE_MODE_MIN_COMPACT_FIELD_CHARS)

        var nextStdout = if (stdoutMirrorsResult()) "" else stdout
        var nextResult = result
        var nextStderr = stderr

        if (nextStdout.length > fieldLimit) {
            nextStdout = compactTextField("stdout", nextStdout)
        }
        val resultEncoded = if (nextResult !is JsonNull) nextResult.toString() else ""
        if (resultEncoded.length > fieldLimit) {
            nextResult = JsonPrimitive(compactTextField("result", resultEncoded))
        }
        val nextError = error?.let { truncatePlainText(it, CODE_MODE_ERROR_HEAD_CHARS, CODE_MODE_ERROR_TAIL_CHARS) }
        var candidate = copy(stdout = nextStdout, result = nextResult, stderr = nextStderr, error = nextError)
        if (candidate.toPayloadJson().toString().length <= maxEnvelopeChars) return candidate

        // 单字段都没超一半但合计超预算时，把超过 4KB 的大字段也压一下
        if (nextStdout.length > CODE_MODE_MIN_COMPACT_FIELD_CHARS && nextStdout == stdout) {
            nextStdout = compactTextField("stdout", nextStdout)
        }
        if (resultEncoded.length > CODE_MODE_MIN_COMPACT_FIELD_CHARS && nextResult == result) {
            nextResult = JsonPrimitive(compactTextField("result", resultEncoded))
        }
        if (nextStderr.length > CODE_MODE_MIN_COMPACT_FIELD_CHARS) {
            nextStderr = compactTextField("stderr", nextStderr)
        }
        candidate = candidate.copy(stdout = nextStdout, result = nextResult, stderr = nextStderr)
        if (candidate.toPayloadJson().toString().length <= maxEnvelopeChars) return candidate
        return candidate.copy(
            variables = null,
            removedVariables = emptyList(),
            variablesOmitted = variablesOmitted || (variables != null && includeVariablesInPayload),
        )
    }

    internal fun toPayloadJson(): JsonObject = buildJsonObject {
        val topLevelError = error?.takeIf { it.isNotBlank() }
        put("ok", ok)
        if (timedOut) put("timedOut", true)
        if (sessionReset) {
            put("sessionReset", true)
            resetReason?.let { put("resetReason", it) }
        }
        if (stdout.isNotEmpty() && !stdoutMirrorsResult()) put("stdout", stdout)
        if (stderr.isNotEmpty()) put("stderr", stderr)
        if (result !is JsonNull) put("result", result)
        error?.takeIf { it.isNotBlank() }?.let { put("error", it) }
        if (variables != null && includeVariablesInPayload) {
            put("variables", variablesForPayload ?: variables)
            if (removedVariables.isNotEmpty()) {
                put("variablesRemoved", buildJsonArray {
                    removedVariables.forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        if (variablesOmitted) put("variablesOmitted", true)
        // 完整轨迹（含毫秒耗时）放进 part.metadata 给 UI 展示，发给模型的正文只留总次数与失败明细，省上下文
        if (toolCalls.isNotEmpty()) {
            put("toolCallCount", toolCalls.size)
            val failed = toolCalls.filter { !it.ok }
            if (failed.isNotEmpty()) {
                put("failedToolCalls", buildJsonArray {
                    failed.take(CODE_MODE_MAX_FAILED_CALLS).forEach { trace ->
                        add(buildJsonObject {
                            put("name", trace.name)
                            trace.error?.takeIf { it.isNotBlank() }?.let { traceError ->
                                if (topLevelError?.containsTraceError(traceError) != true) {
                                    put("error", traceError.limitPayloadTraceError())
                                }
                            }
                        })
                    }
                })
                if (failed.size > CODE_MODE_MAX_FAILED_CALLS) {
                    put("omittedFailedToolCalls", failed.size - CODE_MODE_MAX_FAILED_CALLS)
                }
            }
        }
        if (emittedFiles.isNotEmpty()) {
            put("emittedFiles", buildJsonArray {
                emittedFiles.forEach { item ->
                    add(buildJsonObject {
                        put("kind", item.kind)
                        put("path", item.path)
                        val baseName = item.path.trimEnd('/').substringAfterLast('/')
                        if (item.fileName.isNotEmpty() && item.fileName != baseName) {
                            put("fileName", item.fileName)
                        }
                        item.caption
                            ?.let(::normalizeCodeModeLabel)
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { put("caption", it) }
                    })
                }
            })
        }
        if (stagedActions.isNotEmpty()) {
            put("stagedActions", buildJsonArray {
                stagedActions.forEach { action ->
                    add(buildJsonObject {
                        put("index", action.index)
                        put("name", action.name)
                        put("arguments", action.arguments)
                        normalizeCodeModeLabel(action.summary)
                            .takeIf { it.isNotEmpty() }
                            ?.let { put("summary", it) }
                        if (action.requiresApproval) put("requiresApproval", true)
                    })
                }
            })
        }
    }

    fun toMessageParts(): List<UIMessagePart> {
        val payload = toPayloadJson()
        val metadata = if (toolCalls.isNotEmpty() || variables != null || reusedSession) {
            CodeModeMetadata(
                toolCalls = toolCalls.takeIf { it.isNotEmpty() }?.map { trace ->
                    CodeModeToolTraceItem(
                        name = trace.name,
                        durationMs = trace.durationMs,
                        ok = trace.ok,
                        error = trace.error?.limitTraceError(),
                    )
                },
                variables = variables?.takeIf { it.isNotEmpty() },
                reusedSession = reusedSession.takeIf { it },
            ).toMetadata()
        } else {
            null
        }
        return listOf(UIMessagePart.Text(text = payload.toString(), metadata = metadata)) + extraParts
    }

    private fun stdoutMirrorsResult(): Boolean {
        if (result is JsonNull) return false
        val printed = stdout.trim()
        if (printed.isEmpty()) return false
        val resultText = when (result) {
            is JsonPrimitive -> if (result.isString) result.content else result.toString()
            else -> result.toString()
        }
        if (printed == resultText) return true
        if (result is JsonPrimitive) return false
        return parseJsonContainer(printed) == result
    }
}

private fun String.containsTraceError(traceError: String): Boolean {
    val normalized = traceError.trim()
    if (normalized.isEmpty()) return false
    if (contains(normalized)) return true
    val withoutCode = if (normalized.startsWith('[')) {
        normalized.substringAfter("] ", missingDelimiterValue = normalized)
    } else {
        normalized
    }
    return withoutCode != normalized && withoutCode.isNotEmpty() && contains(withoutCode)
}

internal fun normalizeCodeModeLabel(
    raw: String,
    maxChars: Int = MAX_CODE_MODE_LABEL_CHARS,
): String {
    val normalized = raw.trim().replace(CODE_MODE_LABEL_WHITESPACE, " ")
    if (normalized.length <= maxChars) return normalized
    return normalized.take((maxChars - 1).coerceAtLeast(0)).trimEnd() + "…"
}

internal fun formatUnexpectedExitError(stderr: String, exitCode: Int?): String = buildString {
    if (stderr.isBlank()) {
        append("Process exited unexpectedly without returning a result")
    } else {
        append("Code execution exited without returning a result")
    }
    if (exitCode != null && exitCode != 0) {
        append(" (exitCode=$exitCode)")
    }
}

private fun String.limitTraceError(): String =
    if (length <= CODE_MODE_MAX_TRACE_ERROR_CHARS) {
        this
    } else {
        take(CODE_MODE_MAX_TRACE_ERROR_CHARS) + "... [$length chars]"
    }

private fun String.limitPayloadTraceError(): String =
    if (length <= CODE_MODE_MAX_PAYLOAD_TRACE_ERROR_CHARS) {
        this
    } else {
        take(CODE_MODE_MAX_PAYLOAD_TRACE_ERROR_CHARS).trimEnd() + "…"
    }
