package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.ScrapedResult
import me.rerere.search.ScrapedResultMetadata
import me.rerere.search.ScrapedResultUrl
import me.rerere.search.SearchResult
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsTest {
    @Test
    fun `exa search tool exposes optional evidence parameters`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("startPublishedDate"))
        assertTrue(schema.properties.containsKey("endPublishedDate"))
        assertTrue(schema.properties.containsKey("includeDomains"))
        assertTrue(schema.properties.containsKey("excludeDomains"))
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `exa scrape tool keeps url required and freshness optional`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val scrapeTool = createSearchTools(settings).single { it.name == "scrape_web" }
        val schema = scrapeTool.parameters() as InputSchema.Obj

        assertEquals(listOf("url"), schema.required)
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `current date stays out of cacheable search schema and is injected dynamically`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val firstDay = createSearchTools(settings) { "Monday, 2026-12-15" }.single { it.name == "search_web" }
        val secondDay = createSearchTools(settings) { "Tuesday, 2026-12-16" }.single { it.name == "search_web" }

        assertEquals(firstDay.description, secondDay.description)
        assertEquals(firstDay.parameters(), secondDay.parameters())
        assertFalse(firstDay.description.contains("Today is"))
        assertEquals("Today is Monday, 2026-12-15.", firstDay.dynamicSystemPrompt(Model(), emptyList()))
        assertEquals("Today is Tuesday, 2026-12-16.", secondDay.dynamicSystemPrompt(Model(), emptyList()))
    }

    @Test
    fun `search tool definition stays concise while preserving citation guidance`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val description = createSearchTools(settings).single { it.name == "search_web" }.description

        assertTrue("description length=${description.length}", description.length <= 610)
        assertTrue(description.contains("[citation,domain](id)"))
        assertTrue(description.contains("freshness"))
        assertTrue(description.contains("scrape_web"))
    }

    @Test
    fun `search result payload adds citation ids without redundant array indexes`() {
        val payload = prepareSearchResultForTool(
            result = SearchResult(
                items = listOf(
                    SearchResultItem(
                        title = "Example",
                        url = "https://example.com",
                        text = "body",
                    )
                ),
                retrievedAt = "2026-12-16T00:00:00Z",
            ),
            idFactory = { "abc123" },
        )

        val item = payload["items"]!!.jsonArray.single().jsonObject
        assertEquals("abc123", item["id"]!!.jsonPrimitive.content)
        assertFalse(item.containsKey("index"))
    }

    @Test
    fun `query parameter guidance stays concise`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val schema = createSearchTools(settings).single { it.name == "search_web" }.parameters() as InputSchema.Obj
        val description = schema.properties.getValue("query").jsonObject.getValue("description").jsonPrimitive.content

        assertTrue(description.length <= 260)
        assertTrue(description.contains("verbatim"))
    }

    @Test
    fun `search tool payload omits null and default-empty fields`() {
        val sparse = encodeSearchResultForTool(
            SearchResult(
                items = listOf(
                    SearchResultItem(
                        title = "Example",
                        url = "https://example.com",
                        text = "body",
                    )
                ),
                retrievedAt = "2026-12-16T00:00:00Z",
            )
        )

        assertFalse(sparse.containsKey("answer"))
        assertFalse(sparse.containsKey("images"))
        val sparseItem = sparse["items"]!!.jsonArray.single().jsonObject
        assertFalse(sparseItem.containsKey("publishedDate"))
        assertFalse(sparseItem.containsKey("highlights"))

        val rich = encodeSearchResultForTool(
            SearchResult(
                answer = "Answer",
                items = listOf(
                    SearchResultItem(
                        title = "Example",
                        url = "https://example.com",
                        text = "body",
                        publishedDate = "2026-12-15",
                        highlights = listOf("highlight"),
                    )
                ),
                images = listOf("https://example.com/a.png"),
            )
        )
        assertEquals("Answer", rich["answer"]!!.jsonPrimitive.content)
        assertEquals(1, rich["images"]!!.jsonArray.size)
        val richItem = rich["items"]!!.jsonArray.single().jsonObject
        assertEquals("2026-12-15", richItem["publishedDate"]!!.jsonPrimitive.content)
        assertEquals("highlight", richItem["highlights"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun `scraped payload omits missing metadata while keeping supplied fields`() {
        val payload = encodeScrapedResultForTool(
            ScrapedResult(
                urls = listOf(
                    ScrapedResultUrl(url = "https://example.com/a", content = "A"),
                    ScrapedResultUrl(
                        url = "https://example.com/b",
                        content = "B",
                        metadata = ScrapedResultMetadata(title = "Title B"),
                    ),
                ),
                retrievedAt = "2026-12-16T00:00:00Z",
            )
        )

        val urls = payload["urls"]!!.jsonArray
        assertFalse(urls[0].jsonObject.containsKey("metadata"))
        val metadata = urls[1].jsonObject["metadata"]!!.jsonObject
        assertEquals("Title B", metadata["title"]!!.jsonPrimitive.content)
        assertFalse(metadata.containsKey("description"))
        assertFalse(metadata.containsKey("publishedDate"))
    }
}
