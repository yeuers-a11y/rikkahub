package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart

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
    val toolCalls: List<CodeModeToolTrace> = emptyList(),
    val extraParts: List<UIMessagePart> = emptyList(),
    val stagedActions: List<StagedToolAction> = emptyList(),
    val emittedFiles: List<EmittedWorkspaceArtifact> = emptyList(),
    val sessionReset: Boolean = false,
    val resetReason: String? = null,
    val reusedSession: Boolean = false,
    val variables: JsonObject? = null,
) {
    fun toMessageParts(): List<UIMessagePart> {
        val payload = buildJsonObject {
            put("ok", ok)
            put("language", language.id)
            if (timedOut) put("timedOut", true)
            if (reusedSession) put("reusedSession", true)
            if (sessionReset) {
                put("sessionReset", true)
                resetReason?.let { put("resetReason", it) }
            }
            if (stdout.isNotEmpty()) put("stdout", stdout)
            if (stderr.isNotEmpty()) put("stderr", stderr)
            if (result !is JsonNull) put("result", result)
            error?.takeIf { it.isNotBlank() }?.let { put("error", it) }
            if (variables != null && variables.isNotEmpty()) {
                put("variables", variables)
            }
            if (toolCalls.isNotEmpty()) {
                put("toolCalls", buildJsonArray {
                    toolCalls.forEach { trace ->
                        add(buildJsonObject {
                            put("name", trace.name)
                            put("durationMs", trace.durationMs)
                            put("ok", trace.ok)
                            trace.error?.let { put("error", it) }
                        })
                    }
                })
            }
            if (emittedFiles.isNotEmpty()) {
                put("emittedFiles", buildJsonArray {
                    emittedFiles.forEach { item ->
                        add(buildJsonObject {
                            put("kind", item.kind)
                            put("path", item.path)
                            put("fileName", item.fileName)
                            item.caption?.takeIf { it.isNotBlank() }?.let { put("caption", it) }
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
                            if (action.summary.isNotBlank()) put("summary", action.summary)
                            if (action.requiresApproval) put("requiresApproval", true)
                        })
                    }
                })
            }
        }
        return listOf(UIMessagePart.Text(payload.toString())) + extraParts
    }
}
