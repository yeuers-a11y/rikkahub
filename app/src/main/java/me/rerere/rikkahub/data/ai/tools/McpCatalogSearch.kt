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
import me.rerere.rikkahub.data.ai.mcp.matchesUriTail
import kotlin.uuid.Uuid

private const val MAX_EXTRA_MATCHES = 10
private const val MAX_EXTRA_QUERY_TERMS = 32
private const val RESOURCE_LIST_TIMEOUT_MS = 5_000L
private const val EXTRA_DESCRIPTION_MAX_CHARS = 160
internal const val MAX_MCP_CATALOG_EXTRAS_CHARS = 6 * 1024
private val EXTRA_DESCRIPTION_WHITESPACE = Regex("\\s+")

/**
 * search_tools 的统一搜索（参考 mcpfs 的 `search`）：按关键词同时找 MCP 资源和 MCP 技能，
 * 结果附在工具结果后面的 `resources` / `skills` 里。资源列表走短时缓存，单个服务器超时或失败就跳过。
 */
internal class McpCatalogExtras(
    /** 声明了 resources 能力的服务器：去重后的显示名和 id */
    val resourceServers: List<Pair<String, Uuid>>,
    val listResources: suspend (serverId: Uuid) -> McpResourceListing,
    val skillSources: List<McpSkillSource>,
    val extraSynonyms: Map<String, List<String>> = emptyMap(),
) {
    val isEmpty: Boolean get() = resourceServers.isEmpty() && skillSources.isEmpty()
}

private data class ExtraHit(val score: Int, val json: JsonObject)

internal suspend fun searchMcpCatalogExtras(
    extras: McpCatalogExtras,
    query: String,
    servers: List<String> = emptyList(),
): JsonObject? {
    val terms = (catalogQueryTerms(query) + expandSynonyms(query, extras.extraSynonyms))
        .distinct()
        .take(MAX_EXTRA_QUERY_TERMS)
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
                val label = resource.title ?: resource.name
                if (label != resource.uri && !label.matchesUriTail(resource.uri)) {
                    put("name", label)
                }
                compactExtraDescription(
                    resource.description,
                    resource.uri,
                    resource.title,
                    resource.name,
                )?.let { put("description", it) }
                resource.mimeType?.let { put("mimeType", it) }
            })
        } + listing.templates.mapNotNull { template ->
            val score = matchedTermCount(
                terms,
                template.uriTemplate,
                template.name,
                template.title,
                template.description
            )
            if (score == 0) return@mapNotNull null
            ExtraHit(score, buildJsonObject {
                put("server", server)
                put("uriTemplate", template.uriTemplate)
                val label = template.title ?: template.name
                if (label != template.uriTemplate && !label.matchesUriTail(template.uriTemplate)) {
                    put("name", label)
                }
                compactExtraDescription(
                    template.description,
                    template.uriTemplate,
                    template.title,
                    template.name,
                )?.let {
                    put("description", it)
                }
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
                compactExtraDescription(skill.description, skill.uri, skill.name)?.let {
                    put("description", it)
                }
            })
        }
    }.sortedByDescending { it.score }

    if (resourceHits.isEmpty() && skillHits.isEmpty()) return null
    fun render(resources: List<ExtraHit>, skills: List<ExtraHit>): JsonObject = buildJsonObject {
        if (resources.isNotEmpty()) {
            put("resources", buildJsonArray { resources.forEach { add(it.json) } })
        }
        if (skills.isNotEmpty()) {
            put("skills", buildJsonArray { skills.forEach { add(it.json) } })
        }
    }

    var resources = resourceHits.take(MAX_EXTRA_MATCHES)
    var skills = skillHits.take(MAX_EXTRA_MATCHES)
    var payload = render(resources, skills)
    while (payload.toString().length > MAX_MCP_CATALOG_EXTRAS_CHARS &&
        (resources.isNotEmpty() || skills.isNotEmpty())
    ) {
        val dropResource = when {
            resources.isEmpty() -> false
            skills.isEmpty() -> true
            resources.last().score != skills.last().score -> resources.last().score < skills.last().score
            else -> resources.size >= skills.size
        }
        if (dropResource) {
            resources = resources.dropLast(1)
        } else {
            skills = skills.dropLast(1)
        }
        payload = render(resources, skills)
    }
    if (resources.isEmpty() && skills.isEmpty()) return null
    return payload
}

private fun compactExtraDescription(raw: String?, vararg redundantWith: String?): String? {
    val text = raw?.trim()?.replace(EXTRA_DESCRIPTION_WHITESPACE, " ")?.takeIf { it.isNotEmpty() } ?: return null
    val alreadyVisible = redundantWith.filterNotNull().any { field ->
        val candidate = field.trim().replace(EXTRA_DESCRIPTION_WHITESPACE, " ")
        candidate.equals(text, ignoreCase = true) ||
            (candidate.length > text.length && candidate.contains(text, ignoreCase = true))
    }
    if (alreadyVisible) return null
    return if (text.length <= EXTRA_DESCRIPTION_MAX_CHARS) {
        text
    } else {
        text.take(EXTRA_DESCRIPTION_MAX_CHARS - 1).trimEnd() + "…"
    }
}
