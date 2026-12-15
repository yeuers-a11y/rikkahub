package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.core.toErrorMessageParts
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.PromptFreezer
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.ToolHarnessConfig
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"

// search_web 结果列表 UI 与引用跳转依赖完整 JSON；
// code_execute 在 JSON 信封内部按字段压缩（见 compactOversizedFields），不走外层文本截断，避免摧毁信封与 stagedActions
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web", CODE_EXECUTE_TOOL_NAME)
private const val CODE_MODE_COMPACT_FIELD_FALLBACK_CHARS = 12 * 1024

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
    private val filesManager: FilesManager,
    internal val codeModeSessionManager: CodeModeSessionManager,
    private val toolOutputStore: ToolOutputStore,
    private val remoteToolOutputCleaner: RemoteToolOutputCleaner,
    private val httpClient: OkHttpClient,
) {
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        workspaceCwd: String? = null,
        promptFreezer: PromptFreezer = PromptFreezer.None,
        latestUserText: String = "",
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

        val mcpServerKey = assistant.mcpServers.map { it.toString() }.sorted().joinToString(",")
        // 资源工具的定义只用到服务器名，重连写回的其他字段不影响提示词，不需要冻结；
        // 新服务器同步完成、用户停用或改名后要马上反映出来
        val resourceServers = mcpManager.getResourceServers(assistant)
        // use_mcp_skill 拉取详情会写回 settingsStore，缓存还热时沿用原来的描述，避免改写 <available_mcp_skills>；
        // 服务器启停、改名或技能增减时重新计算
        val skillServers = mcpManager.getSkillServers(assistant)
        val skillSources = promptFreezer.freeze("mcp_skills:${mcpSkillSetKey(skillServers)}") {
            mcpSkillSources(skillServers)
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
            addAll(
                createMcpResourceTools(
                    servers = resourceServers,
                    listResources = mcpManager::listResources,
                    readResource = mcpManager::readResource,
                    saveTarget = readyWorkspace?.takeIf { workspaceTools.isNotEmpty() }?.let { workspace ->
                        val approvalOverrides = workspace.entity.toolApprovalOverrides()
                        McpResourceSaveTarget(
                            workspaceDir = workspace.layout.workspaceDir,
                            needsApproval = { args ->
                                resolveWorkspaceToolApproval("workspace_write_file", approvalOverrides) ||
                                    args.pathOutsideWritableRoots(workspace.layout, "path")
                            },
                            save = { serverId, uri, path ->
                                val target = buildJsonObject { put("save_to", path) }.absolutePath("save_to")
                                val text = mcpManager.readResourceForSaving(serverId, uri)
                                workspaceRepository.writeAbsoluteText(
                                    id = workspace.entity.id,
                                    path = target,
                                    text = text,
                                    overwrite = true,
                                )
                                buildJsonObject {
                                    put("uri", uri)
                                    put("savedTo", target)
                                    put("bytes", text.toByteArray(Charsets.UTF_8).size)
                                }.toString()
                            },
                        )
                    },
                )
            )
            addAll(
                createMcpSkillTools(
                    sources = skillSources,
                    readSkillFile = mcpManager::readSkillFile,
                )
            )
            if (settings.toolHarnessConfig.contextIndex) {
                addAll(createContextTools(toolOutputStore, conversationId))
                val indexableWorkspace = readyWorkspace?.takeIf { workspaceTools.isNotEmpty() }
                add(
                    createContextIndexTool(
                        store = toolOutputStore,
                        conversationId = conversationId,
                        fetchUrl = { url -> fetchUrlText(httpClient, url) },
                        readWorkspaceFile = indexableWorkspace?.let { workspace ->
                            { path -> workspaceRepository.readTextInRootfs(workspace.entity.id, path) }
                        },
                        workspaceFileNeedsApproval = {
                            indexableWorkspace != null && resolveWorkspaceToolApproval(
                                "workspace_read_file",
                                indexableWorkspace.entity.toolApprovalOverrides(),
                            )
                        },
                        synonyms = settings.toolHarnessConfig.synonymMap,
                    )
                )
            }
            if (assistant.enabledSkills.isNotEmpty()) {
                val enabledSkillKey = assistant.enabledSkills.sorted().joinToString(",")
                val localSkills = promptFreezer.freeze("local_skills:$enabledSkillKey") {
                    skillManager.listSkills()
                }
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = localSkills,
                    )
                )
            }
        }

        val liveMcpTools = mcpManager.getAllAvailableTools(assistant)
        val enabledMcpToolKey = liveMcpTools
            .map { (serverId, _, tool) -> "$serverId:${tool.name}" }
            .sorted()
            .joinToString(",")
        // 只要启用的工具集合没变，缓存还热时沿用同一份 MCP 工具定义快照，防止后台重连时服务端微调顺序或描述打破缓存；
        // 审批开关、服务器名和本地标注由用户或助手主动修改，始终取最新值
        val mcpTools = promptFreezer.freeze("mcp_tools:$mcpServerKey:$enabledMcpToolKey") {
            liveMcpTools
        }.withLiveMcpState(liveMcpTools)
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }

        val uniqueMcpTools = disambiguateMcpServerNames(mcpTools)
        val harness = settings.toolHarnessConfig
        val shouldBuildCodeMode = harness.codeMode &&
            readyWorkspace != null &&
            workspaceTools.isNotEmpty()
        // 运行时探测结果写在代码模式提示词里：缓存还热时沿用，装包或探测抖动不会让系统提示词中途变化
        val runtimeCapabilities = if (shouldBuildCodeMode) {
            promptFreezer.freeze("runtime_capabilities:${readyWorkspace.entity.id}") {
                workspaceRepository.probeRuntimeCapabilities(readyWorkspace.entity.id)
            }
        } else {
            null
        }
        // 工具数在阈值附近（例如调整工具白名单）时不让整个会话在直出和按需加载之间来回切换；
        // 开关、阈值或助手启用的 MCP 服务器变了（工具定义本来就要变）才立即重新判断
        val onDemandKey = "on_demand_mcp:${harness.onDemandTools}:${harness.onDemandThreshold}:$mcpServerKey"
        val deferMcp = promptFreezer.freeze(onDemandKey) {
            shouldUseOnDemandMcp(harness.onDemandTools, harness.onDemandThreshold, uniqueMcpTools.size)
        }
        // L0 目录里展示的本地标注依赖：annotate_tool 写入后缓存还热时不改目录，避免改写系统提示词
        val promptLocalDependencies = promptFreezer.freeze("catalog_local_dependencies") {
            uniqueMcpTools.associate { (_, serverName, tool) ->
                "mcp__${serverName}__${tool.name}" to tool.localMetadata?.dependencies.orEmpty()
            }
        }
        val codeModeActive = shouldBuildCodeMode
        val outputTruncationMode = when {
            readyWorkspace != null && workspaceTools.isNotEmpty() && readyWorkspace.entity.capabilities().rootfs ->
                OutputTruncationMode.LocalRootfs(codeModeEnabled = codeModeActive)
            readyWorkspace != null && workspaceTools.isNotEmpty() ->
                OutputTruncationMode.RemoteSsh(
                    workspaceId = readyWorkspace.entity.id,
                    workspaceDir = readyWorkspace.layout.workspaceDir,
                    codeModeEnabled = codeModeActive,
                )
            else -> OutputTruncationMode.NoWorkspace
        }
        val outputIndexing = if (harness.contextIndex) {
            OutputIndexing(
                conversationId = conversationId.toString(),
                userText = latestUserText,
                threshold = harness.contextIndexThreshold
                    .coerceIn(MIN_CONTEXT_INDEX_THRESHOLD, MAX_CONTEXT_INDEX_THRESHOLD),
                // 和按需加载工具共用下发的同义词词典，业务专有词也能对上
                synonyms = harness.synonymMap,
            )
        } else {
            null
        }
        val tools = assembleChatTools(
            baseTools = baseTools,
            mcpTools = uniqueMcpTools,
            harness = harness,
            deferMcpOverride = deferMcp,
            promptLocalDependencies = promptLocalDependencies,
            catalogExtras = McpCatalogExtras(
                resourceServers = uniqueServerNames(resourceServers).toList(),
                listResources = mcpManager::cachedResourceListing,
                skillSources = skillSources,
            ),
            callMcpTool = { serverId, toolName, args -> mcpManager.callTool(serverId, toolName, args) },
            onUpdateToolMetadata = { serverId, toolName, metadata ->
                mcpManager.updateToolMetadata(serverId, toolName, metadata)
            },
            codeModeBuilder = if (shouldBuildCodeMode) {
                { callableTools, catalogState ->
                    CodeModeStagedActionExecutor.registerTools(conversationId, callableTools)
                    val approvalOverrides = readyWorkspace.entity.toolApprovalOverrides()
                    val defaultCwd = workspaceCwd?.let(readyWorkspace.layout::relativeToWorkspace)
                    createCodeModeTool(
                        workspaceId = readyWorkspace.entity.id,
                        conversationId = conversationId,
                        layout = readyWorkspace.layout,
                        defaultCwd = defaultCwd,
                        needsShellApproval = { resolveWorkspaceToolApproval("workspace_shell", approvalOverrides) },
                        workspaceRepository = workspaceRepository,
                        callableTools = callableTools,
                        catalogState = catalogState,
                        runtimeCapabilities = runtimeCapabilities,
                        sessionManager = codeModeSessionManager,
                        filesManager = filesManager,
                        approvalCoordinator = CodeModeApprovalCoordinator.global,
                        writeLargePayload = { rawText ->
                            writeCodeModeRpcSpillPayload(rawText, outputTruncationMode)
                        },
                        compactOutputField = { fieldName, rawText ->
                            compactCodeModeField(fieldName, rawText, outputTruncationMode, outputIndexing)
                        },
                    )
                }
            } else {
                null
            },
        )
        return tools.map { withOutputTruncation(it, outputTruncationMode, outputIndexing) }
    }

    private sealed interface OutputTruncationMode {
        data class LocalRootfs(val codeModeEnabled: Boolean) : OutputTruncationMode
        data class RemoteSsh(
            val workspaceId: String,
            val workspaceDir: String,
            val codeModeEnabled: Boolean,
        ) : OutputTruncationMode
        data object NoWorkspace : OutputTruncationMode
    }

    /** 大输出进索引所需的会话信息；[userText] 是用户最新一条消息，和调用参数一起用来挑选相关的块 */
    private data class OutputIndexing(
        val conversationId: String,
        val userText: String,
        val threshold: Int,
        val synonyms: Map<String, List<String>>,
    )

    private fun withOutputTruncation(tool: Tool, mode: OutputTruncationMode, indexing: OutputIndexing?): Tool {
        if (tool.name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { input ->
            val output = try {
                execute(input)
            } catch (e: ToolExecutionException) {
                // MCP/工具主动上报的错误同样纳入 32KB 落盘/结构化截断，防止超大错误体绕过保护撑爆上下文与数据库
                e.toErrorMessageParts()
            }
            val indexed = indexing?.let { indexOutputIfLarge(tool.name, input, output, mode, it) }
            indexed ?: truncateOutput(output, mode)
        })
    }

    /**
     * 代码模式内部单个工具输出超过 512KB 时落盘为临时文件，让引导脚本原地读取并删除，
     * 避免直接硬截断打碎合法 JSON；异常崩溃残留也会随 `/tool_outputs` 或远端清理器自动回收。
     */
    private suspend fun writeCodeModeRpcSpillPayload(
        rawText: String,
        mode: OutputTruncationMode,
    ): String? = when (mode) {
        is OutputTruncationMode.LocalRootfs -> runCatching {
            withContext(Dispatchers.IO) {
                val fileName = "rpc_payload_${Uuid.random()}.txt"
                val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
                File(outputDir, fileName).writeText(rawText)
                "/tool_outputs/$fileName"
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Log.w(TAG, "writeCodeModeRpcSpillPayload(local) failed", err)
        }.getOrNull()

        is OutputTruncationMode.RemoteSsh -> runCatching {
            val fileName = "rpc_payload_${Uuid.random()}.txt"
            val remoteDir = "${mode.workspaceDir.trimEnd('/')}/.code_mode_cache/tool_outputs"
            val remotePath = "$remoteDir/$fileName"
            workspaceRepository.writeAbsoluteText(
                id = mode.workspaceId,
                path = remotePath,
                text = rawText,
                overwrite = true,
            )
            remoteToolOutputCleaner.onSaved(mode.workspaceId, remoteDir)
            remotePath
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Log.w(TAG, "writeCodeModeRpcSpillPayload(ssh) failed", err)
        }.getOrNull()

        OutputTruncationMode.NoWorkspace -> null
    }

    /**
     * 仅对 `code_execute` JSON 信封内超长的 `stdout` / `result` / `stderr` 字段做索引或落盘摘要，
     * 保证返回体始终是合法 JSON 信封。
     */
    private suspend fun compactCodeModeField(
        fieldName: String,
        rawText: String,
        mode: OutputTruncationMode,
        indexing: OutputIndexing?,
    ): String {
        val labelToolName = "$CODE_EXECUTE_TOOL_NAME.$fieldName"
        if (indexing != null) {
            val indexed = indexTextForCompactField(labelToolName, rawText, mode, indexing)
            if (indexed != null) return indexed
        }
        val saved = saveFullOutput(rawText, mode)
        if (saved != null) {
            return buildString {
                appendLine("[$labelToolName truncated: ${rawText.length} characters total]")
                saved.hintLines.forEach { appendLine(it) }
                appendLine()
                append(rawText.take(TOOL_OUTPUT_PREVIEW_CHARS))
            }
        }
        val fallback = truncateToolOutputForNoWorkspace(
            output = listOf(UIMessagePart.Text(rawText)),
            maxChars = CODE_MODE_COMPACT_FIELD_FALLBACK_CHARS,
        )
        return fallback.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }

    private suspend fun indexTextForCompactField(
        toolName: String,
        fullText: String,
        mode: OutputTruncationMode,
        indexing: OutputIndexing,
    ): String? = runCatching {
        val totalChars = fullText.length
        val indexedText = fullText.take(CONTEXT_INDEX_MAX_CHARS)
        val chunks = chunkToolOutput(indexedText)
        if (chunks.isEmpty()) return null
        val sourceId = toolOutputStore.index(
            conversationId = indexing.conversationId,
            toolName = toolName,
            label = toolName,
            totalChars = totalChars,
            chunks = chunks,
        )
        val hint = buildHintTerms(indexing.userText, JsonObject(emptyMap()), indexing.synonyms)
        val (relevant, relevantMode) = selectRelevantChunks(chunks, hint)
        val workspaceHint = saveFullOutput(fullText, mode)?.hintLines.orEmpty()
        val formatted = formatIndexedOutput(
            sourceId = sourceId,
            totalChars = totalChars,
            indexedChars = indexedText.length,
            chunks = chunks,
            relevant = relevant,
            mode = relevantMode,
            jsonShape = jsonShapeOf(indexedText),
            workspaceHint = workspaceHint,
        )
        runCatching { toolOutputStore.recordContextChars(sourceId, formatted.length) }
            .onFailure { if (it is CancellationException) throw it }
        formatted
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w(TAG, "indexTextForCompactField failed for $toolName, falling back to preview", it)
    }.getOrNull()

    /**
     * 输出超过阈值时整份写入会话索引，并在工作区保存完整副本，返回大纲、最相关的几块和副本路径；
     * 不需要或写入失败时返回 null，走原来的截断。会话都绑定工作区，工作区未就绪（如 SSH 断开）时只有索引没有副本。
     */
    private suspend fun indexOutputIfLarge(
        toolName: String,
        input: JsonElement,
        output: List<UIMessagePart>,
        mode: OutputTruncationMode,
        indexing: OutputIndexing,
    ): List<UIMessagePart>? {
        if (toolName in CONTEXT_TOOL_NAMES) return null
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= indexing.threshold) return null

        return runCatching {
            val fullText = textParts.joinToString("\n") { it.text }
            val indexedText = fullText.take(CONTEXT_INDEX_MAX_CHARS)
            val chunks = chunkToolOutput(indexedText)
            if (chunks.isEmpty()) return null
            val sourceId = toolOutputStore.index(
                conversationId = indexing.conversationId,
                toolName = toolName,
                label = sourceLabel(toolName, input),
                totalChars = totalChars,
                chunks = chunks,
            )
            // 块都在内存里，直接打分挑选，不经过 FTS5：结果不受分词器影响，也少一次查询
            val hint = buildHintTerms(indexing.userText, input, indexing.synonyms)
            val (relevant, relevantMode) = selectRelevantChunks(chunks, hint)
            val workspaceHint = saveFullOutput(fullText, mode)?.hintLines.orEmpty()
            Log.i(
                TAG,
                "indexOutput: $toolName $totalChars chars -> ${chunks.size} chunks as $sourceId, " +
                    "userTerms=${hint.fromUser.size} argTerms=${hint.fromArguments.size} mode=$relevantMode " +
                    "picked=${relevant.map { it.index }}"
            )
            val formatted = formatIndexedOutput(
                sourceId = sourceId,
                totalChars = totalChars,
                indexedChars = indexedText.length,
                chunks = chunks,
                relevant = relevant,
                mode = relevantMode,
                jsonShape = jsonShapeOf(indexedText),
                workspaceHint = workspaceHint,
            )
            // 统计用，失败不影响这次返回
            runCatching { toolOutputStore.recordContextChars(sourceId, formatted.length) }
                .onFailure { if (it is CancellationException) throw it }
            listOf(UIMessagePart.Text(formatted)) + output.filter { it !is UIMessagePart.Text }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "indexOutput failed for $toolName, falling back to truncation", it)
        }.getOrNull()
    }

    /** 工作区里保存的完整输出副本，[hintLines] 告诉模型怎么读它 */
    private class SavedOutput(val hintLines: List<String>)

    /** 有工作区时把完整输出存一份，脚本和 shell 能直接读；没有工作区或写入失败时返回 null */
    private suspend fun saveFullOutput(fullText: String, mode: OutputTruncationMode): SavedOutput? = when (mode) {
        is OutputTruncationMode.LocalRootfs -> {
            val fileName = "${Uuid.random()}.txt"
            Log.i(TAG, "saveFullOutput(local): saving ${fullText.length} chars to /tool_outputs/$fileName")
            val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
            File(outputDir, fileName).writeText(fullText)
            SavedOutput(
                buildList {
                    add("Full output saved to: /tool_outputs/$fileName")
                    add(
                        "Use shell to read: `cat /tool_outputs/$fileName` or `grep \"pattern\" /tool_outputs/$fileName`"
                    )
                    if (mode.codeModeEnabled) {
                        add("Or in `$CODE_EXECUTE_TOOL_NAME`: `open('/tool_outputs/$fileName').read()`")
                    }
                }
            )
        }

        is OutputTruncationMode.RemoteSsh -> {
            val fileName = "${Uuid.random()}.txt"
            val remoteDir = "${mode.workspaceDir.trimEnd('/')}/.code_mode_cache/tool_outputs"
            val remotePath = "$remoteDir/$fileName"
            val saved = runCatching {
                workspaceRepository.writeAbsoluteText(
                    id = mode.workspaceId,
                    path = remotePath,
                    text = fullText,
                    overwrite = true,
                )
                true
            }.onFailure { err ->
                Log.w(TAG, "saveFullOutput(ssh): failed to write $remotePath", err)
            }.getOrDefault(false)
            if (saved) {
                Log.i(TAG, "saveFullOutput(ssh): saved ${fullText.length} chars to $remotePath")
                // 远端副本没人回收，写完顺带清理过期的
                remoteToolOutputCleaner.onSaved(mode.workspaceId, remoteDir)
                SavedOutput(
                    buildList {
                        add("Full output saved to remote workspace: $remotePath")
                        if (mode.codeModeEnabled) {
                            add(
                                "In `$CODE_EXECUTE_TOOL_NAME`, read & filter it directly: `open('$remotePath').read()` (or `json.load(open('$remotePath'))`)"
                            )
                        }
                        add("Or use shell: `head -n 80 '$remotePath'` / `grep \"pattern\" '$remotePath'`")
                    }
                )
            } else {
                null
            }
        }

        OutputTruncationMode.NoWorkspace -> null
    }

    private suspend fun truncateOutput(
        output: List<UIMessagePart>,
        mode: OutputTruncationMode,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fullText = textParts.joinToString("\n") { it.text }
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        // 没有工作区或远程写入失败时退回结构化截断
        val saved = saveFullOutput(fullText, mode) ?: return truncateToolOutputForNoWorkspace(output)
        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    saved.hintLines.forEach { appendLine(it) }
                    appendLine()
                    append(fullText.take(TOOL_OUTPUT_PREVIEW_CHARS))
                }
            )
        ) + nonTextParts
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

/** 冻结的工具定义（描述、schema、注解、顺序）配上 [live] 里最新的审批开关、服务器名和本地标注 */
internal fun List<Triple<Uuid, String, McpTool>>.withLiveMcpState(
    live: List<Triple<Uuid, String, McpTool>>,
): List<Triple<Uuid, String, McpTool>> {
    val liveByKey = live.associateBy { (serverId, _, tool) -> serverId to tool.name }
    return mapNotNull { (serverId, _, frozen) ->
        val (_, serverName, current) = liveByKey[serverId to frozen.name] ?: return@mapNotNull null
        Triple(
            serverId,
            serverName,
            frozen.copy(needsApproval = current.needsApproval, localMetadata = current.localMetadata),
        )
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
    codeModeBuilder: ((callableTools: Map<String, Tool>, catalogState: SharedToolCatalogState) -> Tool)?,
    onUpdateToolMetadata: (
        suspend (
            serverId: Uuid,
            toolName: String,
            metadata: McpToolLocalMetadata?
        ) -> Boolean
    )? = null,
    deferMcpOverride: Boolean? = null,
    promptLocalDependencies: Map<String, List<String>>? = null,
    catalogExtras: McpCatalogExtras? = null,
): List<Tool> {
    val shouldDeferMcp = deferMcpOverride ?: shouldUseOnDemandMcp(
        enabled = harness.onDemandTools,
        threshold = harness.onDemandThreshold,
        mcpToolCount = mcpTools.size,
    )
    val shouldEnableCodeMode = harness.codeMode && codeModeBuilder != null

    val mcpCatalogEntries = mcpTools.map { (serverId, serverName, tool) ->
        val fullToolName = "mcp__${serverName}__${tool.name}"
        val rawEntry = CatalogToolEntry(
            tool = Tool(
                name = fullToolName,
                description = tool.description ?: "",
                parameters = { tool.inputSchema },
                needsApproval = { tool.needsApproval },
                // 只认服务端明确声明的只读注解，不按名字猜
                concurrencySafe = {
                    tool.annotations?.readOnlyHint == true && tool.annotations.destructiveHint != true
                },
                execute = { rawInput ->
                    val rawArgs = coerceArgumentsObject(rawInput)
                    val normalized = normalizeArgumentsForSchema(tool.inputSchema, rawArgs)
                    if (normalized.coercions.isNotEmpty()) {
                        logArgumentCoercions("mcp_direct", fullToolName, normalized.coercions)
                    }
                    callMcpTool(serverId, tool.name, normalized.arguments)
                },
            ),
            server = serverName,
            serverId = serverId,
            shortName = tool.name,
            deferred = shouldDeferMcp,
            annotations = tool.annotations,
            initialMetadata = tool.localMetadata,
            promptDependencies = promptLocalDependencies?.let { frozen ->
                mergeDependencyLists(frozen[fullToolName].orEmpty(), tool.annotations?.dependencies.orEmpty())
            },
        )
        val isPinned = shouldDeferMcp && matchesPinnedToolPattern(rawEntry, harness.pinnedTools)
        if (isPinned) rawEntry.copy(deferred = false) else rawEntry
    }

    val fullCatalog = mcpCatalogEntries + baseTools
        .filter(::isCallableInCodeMode)
        .map { tool ->
            CatalogToolEntry(
                tool = tool,
                server = null,
                shortName = tool.name,
                deferred = false,
            )
        }
    val sharedCatalogState = createSharedToolCatalogState(
        catalog = fullCatalog,
        synonymMap = harness.synonymMap,
    )

    return buildList {
        addAll(baseTools)

        if (shouldDeferMcp) {
            // Pinned 高频核心工具按名称升序直出顶层 tools 数组，保证 Prompt Cache 稳定性
            val pinnedDirectTools = mcpCatalogEntries
                .filter { !it.deferred }
                .map { it.tool }
                .sortedBy { it.name }
            addAll(pinnedDirectTools)

            // 剩余延迟加载的 MCP 工具由固定元工具 search_tools / call_tool / annotate_tool 代理
            addAll(
                createOnDemandTools(
                    catalog = fullCatalog,
                    codeModeEnabled = shouldEnableCodeMode,
                    synonymMap = harness.synonymMap,
                    sharedState = sharedCatalogState,
                    catalogExtras = catalogExtras,
                    onUpdateToolMetadata = onUpdateToolMetadata,
                )
            )
        } else {
            // 直出模式同样按名称升序排列，保证跨轮和 MCP 重连后顶层 tools 数组顺序稳定
            addAll(mcpCatalogEntries.sortedBy { it.tool.name }.map { it.tool })
        }

        if (shouldEnableCodeMode) {
            val callableTools = (mcpCatalogEntries.map { it.tool } + baseTools)
                .filter(::isCallableInCodeMode)
                .associateBy { it.name }
            add(codeModeBuilder(callableTools, sharedCatalogState))
        }
    }
}
