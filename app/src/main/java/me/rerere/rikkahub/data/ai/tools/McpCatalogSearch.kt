package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.mcp.McpResourceListing
import kotlin.uuid.Uuid

private const val MAX_EXTRA_MATCHES = 10
private const val RESOURCE_LIST_TIMEOUT_MS = 5_000L
private const val EXTRA_DESCRIPTION_MAX_CHARS = 200

/**
 * search_tools 的统一搜索（参考 mcpfs 的 `search`）：按关键词同时找 MCP 资源和 MCP 技能，
 * 结果附在工具结果后面的 `resources` / `skills` 里。资源列表走短时缓存，单个服务器超时或失败就跳过。
 */
internal class McpCatalogExtras(
    /** 声明了 resources 能力的服务器：去重后的显示名和 id */
    val resourceServers: List<Pair<String, Uuid>>,
    val listResources: suspend (serverId: Uuid) -> McpResourceListing,
    val skillSources: List<McpSkillSource>,
) {
    val isEmpty: Boolean get() = resourceServers.isEmpty() && skillSources.isEmpty()
}

private data class ExtraHit(val score: Int, val json: JsonObject)

internal suspend fun searchMcpCatalogExtras(
    extras: McpCatalogExtras,
    query: String,
    servers: List<String> = emptyList(),
): JsonObject? {
    val terms = catalogQueryTerms(query)
    if (terms.isEmpty() || extras.isEmpty) return null
    fun serverAllowed(name: String) = servers.isEmpty() || servers.any { it.equals(name, ignoreCase = true) }

    val listings = coroutineScope {
        extras.resourceServers.filter { serverAllowed(it.first) }.map { (name, id) ->
            async {
                val listing = try {
                    withTimeoutOrNull(RESOURCE_LIST_TIMEOUT_MS) { extras.listResources(id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                listing?.let { name to it }
            }
        }.awaitAll().filterNotNull()
    }

    val resourceHits = listings.flatMap { (server, listing) ->
        listing.resources.mapNotNull { resource ->
            val score = matchedTermCount(terms, resource.uri, resource.name, resource.title, resource.description)
            if (score == 0) return@mapNotNull null
            ExtraHit(score, buildJsonObject {
                put("server", server)
                put("uri", resource.uri)
                put("name", resource.title ?: resource.name)
                resource.description?.let { put("description", it.take(EXTRA_DESCRIPTION_MAX_CHARS)) }
                resource.mimeType?.let { put("mimeType", it) }
            })
        } + listing.templates.mapNotNull { template ->
            val score = matchedTermCount(
                terms, template.uriTemplate, template.name, template.title, template.description
            )
            if (score == 0) return@mapNotNull null
            ExtraHit(score, buildJsonObject {
                put("server", server)
                put("uriTemplate", template.uriTemplate)
                put("name", template.title ?: template.name)
                template.description?.let { put("description", it.take(EXTRA_DESCRIPTION_MAX_CHARS)) }
            })
        }
    }.sortedByDescending { it.score }

    val skillHits = extras.skillSources.filter { serverAllowed(it.serverName) }.flatMap { source ->
        source.skills.mapNotNull { skill ->
            val score = matchedTermCount(terms, skill.name, skill.description, skill.uri)
            if (score == 0) return@mapNotNull null
            ExtraHit(score, buildJsonObject {
                put("server", source.serverName)
                put("name", skill.name)
                put("uri", skill.uri)
                put("description", skill.description.take(EXTRA_DESCRIPTION_MAX_CHARS))
            })
        }
    }.sortedByDescending { it.score }

    if (resourceHits.isEmpty() && skillHits.isEmpty()) return null
    return buildJsonObject {
        if (resourceHits.isNotEmpty()) {
            put("resources", buildJsonArray { resourceHits.take(MAX_EXTRA_MATCHES).forEach { add(it.json) } })
            put("resourcesHint", "Read with `$MCP_READ_RESOURCE_TOOL_NAME` (fill in {placeholders} of a uriTemplate).")
        }
        if (skillHits.isNotEmpty()) {
            put("skills", buildJsonArray { skillHits.take(MAX_EXTRA_MATCHES).forEach { add(it.json) } })
            put("skillsHint", "Load with `$USE_MCP_SKILL_TOOL_NAME`.")
        }
    }
}
