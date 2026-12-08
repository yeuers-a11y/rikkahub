package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDemandAmbiguityTest {
    private fun entry(
        server: String,
        shortName: String,
        deps: List<String> = emptyList(),
        promptDeps: List<String>? = null
    ) =
        CatalogToolEntry(
            tool = Tool(
                name = "mcp__${server}__$shortName",
                description = "$shortName tool",
                execute = { emptyList() }
            ),
            server = server,
            shortName = shortName,
            deferred = true,
            initialMetadata = McpToolLocalMetadata(dependencies = deps),
            promptDependencies = promptDeps,
        )

    private val catalog =
        listOf(entry("github", "list_issues"), entry("gitlab", "list_issues"), entry("github", "get_repo"))

    @Test
    fun `colliding short name is not guessed`() {
        assertNull(resolveEntryWithCaseInsensitive("list_issues", catalog.associateBy { it.tool.name }, catalog))
        assertNull(resolveEntryWithCaseInsensitive("LIST_ISSUES", catalog.associateBy { it.tool.name }, catalog))
        assertEquals(
            "mcp__github__get_repo",
            resolveEntryWithCaseInsensitive("GET_REPO", catalog.associateBy { it.tool.name }, catalog)?.tool?.name,
        )
    }

    @Test
    fun `search by colliding name reports ambiguous candidates`() {
        val result = searchCatalog(catalog = catalog, query = "", names = listOf("list_issues"), limit = 10)
        assertTrue(result.entries.isEmpty())
        val reason = result.unmatchedNames.single().reason
        assertTrue(reason, reason.startsWith("ambiguous"))
        assertTrue(reason.contains("mcp__github__list_issues") && reason.contains("mcp__gitlab__list_issues"))
    }

    @Test
    fun `server filter disambiguates`() {
        val result = searchCatalog(
            catalog = catalog,
            query = "",
            names = listOf("list_issues"),
            limit = 10,
            servers = listOf("gitlab"),
        )
        assertEquals(listOf("mcp__gitlab__list_issues"), result.entries.map { it.tool.name })
    }

    @Test
    fun `catalog prompt uses frozen dependencies instead of current metadata`() {
        val frozen = entry("github", "create_issue", deps = listOf("new_dep"), promptDeps = listOf("old_dep"))
        val prompt = buildDeferredCatalogPrompt(listOf(frozen), codeModeEnabled = false)
        assertTrue(prompt, prompt.contains("old_dep"))
        assertTrue(prompt, !prompt.contains("new_dep"))
    }
}
