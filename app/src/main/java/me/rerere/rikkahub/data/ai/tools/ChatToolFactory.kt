package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.core.toErrorMessageParts
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.ToolHarnessConfig
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web")

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val backgroundShellManager: BackgroundShellManager,
) {
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        workspaceCwd: String? = null,
    ): List<Tool> {
        val readyWorkspace = resolveReadyWorkspace(assistant.workspaceId?.toString())
        val workspaceTools = if (readyWorkspace != null) {
            createWorkspaceTools(
                workspaceId = readyWorkspace.entity.id,
                workspaceRepository = workspaceRepository,
                cwd = workspaceCwd,
                conversationId = conversationId,
                backgroundShellManager = backgroundShellManager,
            )
        } else {
            emptyList()
        }

        val baseTools = buildList {
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (shouldUseExternalWebSearch(assistant, model)) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(assistant.localTools))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            addAll(workspaceTools)
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = skillManager.listSkills(),
                    )
                )
            }
        }

        val mcpTools = mcpManager.getAllAvailableTools(assistant)
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }

        val uniqueMcpTools = disambiguateMcpServerNames(mcpTools)
        val tools = assembleChatTools(
            baseTools = baseTools,
            mcpTools = uniqueMcpTools,
            harness = settings.toolHarnessConfig,
            callMcpTool = { serverId, toolName, args -> mcpManager.callTool(serverId, toolName, args) },
            onUpdateToolMetadata = { serverId, toolName, metadata ->
                mcpManager.updateToolMetadata(serverId, toolName, metadata)
            },
            codeModeBuilder = if (readyWorkspace != null && workspaceTools.isNotEmpty()) {
                { callableTools ->
                    val approvalOverrides = readyWorkspace.entity.toolApprovalOverrides()
                    val defaultCwd = workspaceCwd?.let(readyWorkspace.layout::relativeToWorkspace)
                    createCodeModeTool(
                        workspaceId = readyWorkspace.entity.id,
                        layout = readyWorkspace.layout,
                        defaultCwd = defaultCwd,
                        needsShellApproval = { resolveWorkspaceToolApproval("workspace_shell", approvalOverrides) },
                        workspaceRepository = workspaceRepository,
                        callableTools = callableTools,
                    )
                }
            } else {
                null
            },
        )

        // 过长的输出存成文件让模型用 shell 按需读取；没有 shell 时模型读不到文件，只能原样返回。
        // 文件放在本机, 只有本地 Rootfs 挂载了 /tool_outputs, 远程工作区同样读不到
        val canReadToolOutputs = workspaceTools.isNotEmpty() &&
            readyWorkspace?.entity?.capabilities()?.rootfs == true
        return if (canReadToolOutputs) tools.map(::withOutputTruncation) else tools
    }

    private fun withOutputTruncation(tool: Tool): Tool {
        if (tool.name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { input ->
            val output = try {
                execute(input)
            } catch (e: ToolExecutionException) {
                // MCP/工具主动上报的错误同样纳入 32KB 落盘截断，防止超大错误体绕过保护撑爆上下文与数据库
                e.toErrorMessageParts()
            }
            truncateOutput(output)
        })
    }

    private fun truncateOutput(output: List<UIMessagePart>): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fileName = "${Uuid.random()}.txt"
        Log.i(TAG, "truncateOutput: saving $totalChars chars to $fileName")
        val fullText = textParts.joinToString("\n") { it.text }
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(fullText)

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("Full output saved to: /tool_outputs/$fileName")
                    appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                    appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
                    appendLine()
                    append(fullText.take(TOOL_OUTPUT_PREVIEW_CHARS))
                }
            )
        ) + output.filter { it !is UIMessagePart.Text }
    }

    private data class ReadyWorkspace(
        val entity: WorkspaceEntity,
        val layout: WorkspaceLayout,
    )

    private suspend fun resolveReadyWorkspace(workspaceId: String?): ReadyWorkspace? {
        if (workspaceId.isNullOrBlank()) return null
        val workspace = workspaceRepository.getById(workspaceId) ?: return null
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "resolveReadyWorkspace: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return null
        }
        val layout = workspaceRepository.layout(workspaceId) ?: return null
        return ReadyWorkspace(entity = workspace, layout = layout)
    }
}

internal fun shouldUseOnDemandMcp(
    enabled: Boolean,
    threshold: Int,
    mcpToolCount: Int,
): Boolean = enabled && mcpToolCount > 0 && mcpToolCount >= threshold.coerceAtLeast(0)

/**
 * 若启用了多个同名的 MCP 服务器，按出现顺序为后续服务器附加数字后缀（如 `github2`），
 * 防止工具名 `mcp__<server>__<tool>` 冲突导致另一台服务器的工具被静默覆盖。
 */
internal fun disambiguateMcpServerNames(
    mcpTools: List<Triple<Uuid, String, McpTool>>,
): List<Triple<Uuid, String, McpTool>> {
    val assignedById = LinkedHashMap<Uuid, String>()
    val usedNames = HashSet<String>()
    for ((serverId, rawName, _) in mcpTools) {
        if (serverId in assignedById) continue
        var candidate = rawName
        var suffix = 2
        while (candidate in usedNames) {
            candidate = "$rawName$suffix"
            suffix++
        }
        assignedById[serverId] = candidate
        usedNames += candidate
    }
    return mcpTools.map { (serverId, _, tool) ->
        Triple(serverId, assignedById.getValue(serverId), tool)
    }
}

internal fun assembleChatTools(
    baseTools: List<Tool>,
    mcpTools: List<Triple<Uuid, String, McpTool>>,
    harness: ToolHarnessConfig,
    callMcpTool: suspend (
        serverId: Uuid,
        toolName: String,
        args: kotlinx.serialization.json.JsonObject
    ) -> List<UIMessagePart>,
    codeModeBuilder: ((callableTools: Map<String, Tool>) -> Tool)?,
    onUpdateToolMetadata: (
        suspend (
            serverId: Uuid,
            toolName: String,
            metadata: McpToolLocalMetadata?
        ) -> Boolean
    )? = null,
): List<Tool> {
    val shouldDeferMcp = shouldUseOnDemandMcp(
        enabled = harness.onDemandTools,
        threshold = harness.onDemandThreshold,
        mcpToolCount = mcpTools.size,
    )
    val shouldEnableCodeMode = harness.codeMode && codeModeBuilder != null

    val mcpCatalogEntries = mcpTools.map { (serverId, serverName, tool) ->
        CatalogToolEntry(
            tool = Tool(
                name = "mcp__${serverName}__${tool.name}",
                description = tool.description ?: "",
                parameters = { tool.inputSchema },
                needsApproval = { tool.needsApproval },
                execute = { callMcpTool(serverId, tool.name, it.jsonObject) },
            ),
            server = serverName,
            serverId = serverId,
            shortName = tool.name,
            deferred = shouldDeferMcp,
            annotations = tool.annotations,
            initialMetadata = tool.localMetadata,
        )
    }

    return buildList {
        addAll(baseTools)

        if (shouldDeferMcp) {
            // 延迟加载模式：MCP 工具不直接进入顶层 tools 数组，改由固定元工具 search_tools / call_tool / annotate_tool 代理以保持 Prompt Cache
            val catalog = mcpCatalogEntries + baseTools
                .filter(::isCallableInCodeMode)
                .map { tool ->
                    CatalogToolEntry(
                        tool = tool,
                        server = null,
                        shortName = tool.name,
                        deferred = false,
                    )
                }
            addAll(
                createOnDemandTools(
                    catalog = catalog,
                    codeModeEnabled = shouldEnableCodeMode,
                    onUpdateToolMetadata = onUpdateToolMetadata,
                )
            )
        } else {
            addAll(mcpCatalogEntries.map { it.tool })
        }

        if (shouldEnableCodeMode) {
            val callableTools = (mcpCatalogEntries.map { it.tool } + baseTools)
                .filter(::isCallableInCodeMode)
                .associateBy { it.name }
            add(codeModeBuilder(callableTools))
        }
    }
}
