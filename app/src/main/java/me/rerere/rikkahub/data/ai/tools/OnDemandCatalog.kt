package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpToolAnnotations
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal enum class ToolAccessKind {
    READ_ONLY,
    MUTATING,
    DESTRUCTIVE,
    UNKNOWN,
}

internal enum class SearchDetailMode(val wireName: String) {
    SUMMARY("summary"),
    COMPACT("compact"),
    FULL("full"),
    ;

    companion object {
        fun parse(raw: String?, hasExplicitNames: Boolean): SearchDetailMode =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "full", "schema", "detailed" -> FULL
                "compact", "signature" -> COMPACT
                "summary", "brief" -> SUMMARY
                else -> if (hasExplicitNames) COMPACT else SUMMARY
            }
    }
}

internal data class CompactSchemaView(
    val signature: String,
    val paramNotes: Map<String, String>,
)

/**
 * 供按需加载（[SEARCH_TOOLS_NAME] / [CALL_TOOL_NAME] / [ANNOTATE_TOOL_NAME]）与代码模式共用的工具目录条目。
 */
internal data class CatalogToolEntry(
    val tool: Tool,
    val server: String?,
    val shortName: String,
    val deferred: Boolean,
    val serverId: Uuid? = null,
    val annotations: McpToolAnnotations? = null,
    val initialMetadata: McpToolLocalMetadata? = null,
    /**
     * L0 目录签名里展示的依赖。为 null 时按 [initialMetadata] 与 [annotations] 现算；
     * 聊天时传入按会话冻结的值，annotate_tool 写入新依赖不会在缓存还热时改写系统提示词。
     */
    val promptDependencies: List<String>? = null,
)

internal data class CleanedCatalogDescription(
    val cleanedDescriptions: Map<String, String>,
    val serverInstructions: Map<String, String>,
)

internal data class UnmatchedToolName(
    val name: String,
    val reason: String,
)

internal data class SearchCatalogResult(
    val entries: List<CatalogToolEntry>,
    val totalMatched: Int,
    val serverInstructions: Map<String, String>,
    val unmatchedNames: List<UnmatchedToolName> = emptyList(),
    val dependencyOf: Map<String, List<String>> = emptyMap(),
    /** 已在当前对话历史中出现过的 server instructions，避免重复占用上下文 */
    val reusedServerInstructions: List<String> = emptyList(),
)

/**
 * 共享给按需加载元工具与代码模式内部只读自省的统一目录状态。
 *
 * 同一轮会话中仅构建一次 [IndexedCatalog] 与 [liveMetadata]，保证 `annotate_tool` 或零命中自动沉淀
 * 写入的新标签立刻在 `search_tools` 与 `code_execute` 内部自省中同步生效。
 */
internal class SharedToolCatalogState(
    val indexedCatalog: IndexedCatalog,
    val deferredIndexed: IndexedCatalog,
    val liveMetadata: ConcurrentHashMap<String, McpToolLocalMetadata>,
    val synonymMap: Map<String, List<String>> = emptyMap(),
)

internal fun createSharedToolCatalogState(
    catalog: List<CatalogToolEntry>,
    synonymMap: Map<String, List<String>> = emptyMap(),
): SharedToolCatalogState {
    val indexedCatalog = IndexedCatalog(catalog)
    val deferredEntries = catalog.filter { it.deferred }
    val deferredIndexed = IndexedCatalog(
        catalog = deferredEntries,
        cleanedCatalog = indexedCatalog.cleanedCatalog,
    )
    val liveMetadata = ConcurrentHashMap<String, McpToolLocalMetadata>().apply {
        catalog.forEach { entry ->
            entry.initialMetadata?.takeUnless { it.isEmpty() }?.let { put(entry.tool.name, it) }
        }
    }
    return SharedToolCatalogState(
        indexedCatalog = indexedCatalog,
        deferredIndexed = deferredIndexed,
        liveMetadata = liveMetadata,
        synonymMap = synonymMap,
    )
}

/**
 * 预计算并缓存静态检索字段与 L0 紧凑签名，避免每次 `search_tools` 或报错建议时重复计算。
 */
internal class IndexedCatalog(
    val catalog: List<CatalogToolEntry>,
    val cleanedCatalog: CleanedCatalogDescription = extractServerSharedBoilerplate(catalog),
) {
    internal data class IndexedEntry(
        val entry: CatalogToolEntry,
        val fullNameLower: String,
        val shortNameLower: String,
        val shortNameNormalized: String,
        val shortNameWords: List<String>,
        val serverLower: String,
        val cleanedDescription: String,
        val cleanedDescriptionLower: String,
        val paramSearchTextLower: String,
        val accessKind: ToolAccessKind,
        val requiresApproval: Boolean,
        val defaultSummary: String,
        val compactSignature: String,
        val compactSignatureRequiredOnly: String,
        val compactSchema: CompactSchemaView,
    )

    val byName: Map<String, CatalogToolEntry> = catalog.associateBy { it.tool.name }
    val indexedEntries: List<IndexedEntry> = catalog.map { entry ->
        val cleaned = cleanedCatalog.cleanedDescriptions[entry.tool.name] ?: entry.tool.description
        val requiresApproval = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
        val accessKind = classifyToolAccess(entry, requiresApproval)
        val schema = entry.tool.parameters()
        IndexedEntry(
            entry = entry,
            fullNameLower = entry.tool.name.lowercase(Locale.ROOT),
            shortNameLower = entry.shortName.lowercase(Locale.ROOT),
            shortNameNormalized = normalizeIdentifier(entry.shortName),
            shortNameWords = extractNameWords(entry.shortName),
            serverLower = entry.server?.lowercase(Locale.ROOT).orEmpty(),
            cleanedDescription = cleaned,
            cleanedDescriptionLower = cleaned.lowercase(Locale.ROOT),
            paramSearchTextLower = extractParameterSearchText(schema).lowercase(Locale.ROOT),
            accessKind = accessKind,
            requiresApproval = requiresApproval,
            defaultSummary = resolveStaticSummary(entry, cleaned),
            compactSignature = buildCatalogCompactSignature(
                entry = entry,
                schema = schema,
                accessKind = accessKind,
                requiresApproval = requiresApproval,
                includeOptional = true,
            ),
            compactSignatureRequiredOnly = buildCatalogCompactSignature(
                entry = entry,
                schema = schema,
                accessKind = accessKind,
                requiresApproval = requiresApproval,
                includeOptional = false,
            ),
            compactSchema = formatCompactSchema(schema),
        )
    }
    val indexedByName: Map<String, IndexedEntry> = indexedEntries.associateBy { it.entry.tool.name }
}
