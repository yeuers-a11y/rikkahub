package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.search.ScrapedResult
import me.rerere.search.SearchResult
import me.rerere.search.SearchService
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val SEARCH_TOOL_TIMEOUT = 45.seconds

// 工具结果只带实际存在的字段，别把 null / 默认空数组也序列化进上下文。
private val SearchToolResultJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
}

internal fun encodeSearchResultForTool(result: SearchResult): JsonObject =
    SearchToolResultJson.encodeToJsonElement(result).jsonObject

internal fun encodeScrapedResultForTool(result: ScrapedResult): JsonObject =
    SearchToolResultJson.encodeToJsonElement(result).jsonObject

internal fun prepareSearchResultForTool(
    result: SearchResult,
    idFactory: () -> String = { Uuid.random().toString().take(6) },
): JsonObject = encodeSearchResultForTool(result).let { json ->
    val map = json.toMutableMap()
    map["items"] = JsonArray(
        map["items"]!!.jsonArray.map { item ->
            JsonObject(
                item.jsonObject.toMutableMap().apply {
                    put("id", JsonPrimitive(idFactory()))
                }
            )
        }
    )
    dedupeSearchHighlights(JsonObject(map))
}

fun createSearchTools(
    settings: Settings,
    currentDate: () -> String = { LocalDate.now().toLocalString(true) },
): Set<Tool> {
    // 没有配置搜索服务就不提供内置搜索工具：搜索改由 MCP 提供
    val options = settings.searchServices.getOrNull(settings.searchServiceSelected) ?: return emptySet()
    val service = SearchService.getService(options)
    return buildSet {
        add(
            Tool(
                name = "search_web",
                // 只读，同一批里可以和其他只读调用并发执行
                concurrencySafe = { true },
                description = """
                    Search current/niche/verifiable info with focused keywords and multiple searches.
                    Order is not freshness: inspect title, URL, publishedDate, content; if dates/primary sources are missing or conflict, search again or use scrape_web.
                    Response: retrievedAt (retrieval time, not publication), items[] (id, title, url, optional publishedDate/highlights/text), images[] if present.
                    Cite used results inline as `[citation,domain](id)`; omit uncited claims. If useful, embed 2-4 images[] URLs as `![](url)` near top; keep URLs exact.

                    Example: The capital of France is Paris. [citation,example.com](abc123)
                """.trimIndent(),
                dynamicSystemPrompt = { _, _ -> "Today is ${currentDate()}." },
                parameters = {
                    service.parameters(options)
                },
                execute = {
                    val result = withRetry(RetryPolicy.TOOL) {
                        withTimeout(SEARCH_TOOL_TIMEOUT) {
                            service.search(
                                params = it.jsonObject,
                                commonOptions = settings.searchCommonOptions,
                                serviceOptions = options,
                            ).getOrThrow()
                        }
                    }.copy(retrievedAt = Clock.System.now().toString())
                    val results = prepareSearchResultForTool(result)
                    listOf(UIMessagePart.Text(results.toString()))
                }
            )
        )

        if (service.scrapingParameters(options) != null) {
            add(Tool(
                name = "scrape_web",
                // 只读，同一批里可以和其他只读调用并发执行
                concurrencySafe = { true },
                description = """
                    Fetch page content when snippets are insufficient, the user asks for that page, or a current claim needs source verification.
                    Avoid for general questions unless asked.
                """.trimIndent(),
                parameters = {
                    service.scrapingParameters(options)
                },
                execute = {
                    val result = withRetry(RetryPolicy.TOOL) {
                        withTimeout(SEARCH_TOOL_TIMEOUT) {
                            service.scrape(
                                params = it.jsonObject,
                                commonOptions = settings.searchCommonOptions,
                                serviceOptions = options,
                            ).getOrThrow()
                        }
                    }.copy(retrievedAt = Clock.System.now().toString())
                    val payload = encodeScrapedResultForTool(result)
                    listOf(UIMessagePart.Text(payload.toString()))
                }
            ))
        }
    }
}
