package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Prompt
import io.modelcontextprotocol.kotlin.sdk.types.PromptArgument
import io.modelcontextprotocol.kotlin.sdk.types.PromptMessage
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import me.rerere.rikkahub.data.ai.tools.uniqueServerNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpResourcesTest {
    private fun server(name: String, enable: Boolean = true, prompts: List<McpPrompt> = emptyList()) =
        McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(enable = enable, name = name, prompts = prompts),
            url = "https://example.com/mcp",
        )

    @Test
    fun promptResultBecomesInputText() {
        val result = GetPromptResult(
            messages = listOf(
                PromptMessage(Role.User, TextContent("  Review this diff  ")),
                PromptMessage(Role.User, ImageContent(data = "AAAA", mimeType = "image/png")),
                PromptMessage(
                    Role.User,
                    EmbeddedResource(TextResourceContents(text = "diff --git a b", uri = "file:///a.diff")),
                ),
            ),
        )
        assertEquals("Review this diff\n\ndiff --git a b", result.toInputText())
    }

    @Test
    fun promptConversionKeepsArguments() {
        val prompt = Prompt(
            name = "review",
            title = " ",
            description = "Review code",
            arguments = listOf(PromptArgument(name = "lang", required = true), PromptArgument(name = "style")),
        ).toMcpPrompt()
        assertEquals("review", prompt.displayName)
        assertEquals(listOf(true, false), prompt.arguments.map { it.required })
    }

    @Test
    fun onlyEnabledServersOfTheAssistantOfferPrompts() {
        val prompt = McpPrompt(name = "p")
        val bound = server("a", prompts = listOf(prompt))
        val disabled = server("b", enable = false, prompts = listOf(prompt))
        val unbound = server("c", prompts = listOf(prompt))
        val available = availableMcpPrompts(listOf(bound, disabled, unbound), setOf(bound.id, disabled.id))
        assertEquals(listOf(bound.id), available.map { it.first.id })
    }

    @Test
    fun duplicateServerNamesGetSuffixes() {
        val names = uniqueServerNames(listOf(server("docs"), server("docs"), server(" ")))
        assertEquals(listOf("docs", "docs2", "server"), names.keys.toList())
    }

    @Test
    fun listingShowsUrisAndTemplates() {
        val text = formatResourceListing(
            "docs",
            McpResourceListing(
                resources = listOf(
                    McpResourceInfo(uri = "file:///readme.md", name = "README", mimeType = "text/markdown", size = 12)
                ),
                templates = listOf(McpResourceTemplateInfo(uriTemplate = "file:///{path}", name = "Any file")),
            ),
        )
        assertTrue(text, text.contains("file:///readme.md  README [text/markdown, 12B]"))
        assertTrue(text, text.contains("file:///{path}  Any file"))
        assertEquals(
            "MCP \"empty\":\n(no resources)",
            formatResourceListing("empty", McpResourceListing(emptyList(), emptyList()))
        )
    }

    @Test
    fun listingOmitsLabelsAlreadyDerivableFromUri() {
        val text = formatResourceListing(
            "docs",
            McpResourceListing(
                resources = listOf(
                    McpResourceInfo(
                        uri = "file:///docs/invoice.pdf",
                        name = "invoice.pdf",
                        mimeType = "application/pdf",
                    ),
                    McpResourceInfo(
                        uri = "db://customers?limit=10",
                        name = "customers",
                        title = "All customers",
                    ),
                ),
                templates = emptyList(),
            ),
        )

        assertTrue(text.contains("- file:///docs/invoice.pdf [application/pdf]"))
        assertFalse(text.contains("invoice.pdf  invoice.pdf"))
        assertTrue(text.contains("- db://customers?limit=10  All customers"))
    }

    @Test
    fun listingKeepsDescriptionsInlineAndBounded() {
        val description = "First line\n  second   line " + "x".repeat(220)
        val text = formatResourceListing(
            "docs",
            McpResourceListing(
                resources = listOf(
                    McpResourceInfo(uri = "file:///a.md", name = "a", description = description)
                ),
                templates = emptyList(),
            ),
        )

        val entry = text.lineSequence().single { it.startsWith("- file:///a.md") }
        assertTrue(entry.contains(" - First line second line "))
        assertTrue(entry.endsWith("…"))
        assertFalse(entry.contains("\n"))
        assertTrue(entry.length < 240)
    }

    @Test
    fun `large listing drops descriptions before omitting uris and stays within budget`() {
        val listing = McpResourceListing(
            resources = (1..300).map {
                McpResourceInfo(
                    uri = "file:///docs/report-$it.md",
                    name = "report-$it",
                    mimeType = "text/markdown",
                    description = "long description ".repeat(20),
                )
            },
            templates = listOf(McpResourceTemplateInfo(uriTemplate = "file:///docs/{name}.md", name = "doc")),
        )
        val text = formatResourceListing("docs", listing, maxChars = 4_096)

        assertTrue(text.length <= 4_096)
        assertTrue(text.startsWith("MCP \"docs\":"))
        assertTrue(text.contains("- file:///docs/report-1.md"))
        assertTrue(text.contains("more; filter with `query`."))
        assertTrue(Regex("… \\d+ more; filter with `query`\\.").containsMatchIn(text))
    }

    @Test
    fun `compact listing keeps every uri when only descriptions exceed the budget`() {
        val listing = McpResourceListing(
            resources = (1..20).map {
                McpResourceInfo(
                    uri = "file:///docs/item-$it.md",
                    name = "item-$it",
                    description = "d".repeat(200),
                )
            },
            templates = emptyList(),
        )
        val text = formatResourceListing("docs", listing, maxChars = 2_000)

        assertTrue(text.length <= 2_000)
        assertTrue(text.contains("Descriptions omitted to fit context."))
        assertTrue(text.contains("- file:///docs/item-20.md"))
        assertFalse(text.contains("more; filter"))
    }
}
