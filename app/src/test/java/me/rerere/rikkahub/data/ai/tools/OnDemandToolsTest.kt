package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.ToolHarnessConfig
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.uuid.Uuid

class OnDemandToolsTest {
    private fun sampleCatalog(): List<CatalogToolEntry> {
        val listIssues = Tool(
            name = "mcp__github__list_issues",
            description = "List GitHub repository issues with state filter",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("repo", buildJsonObject { put("type", "string") })
                        put("state", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("repo"),
                )
            },
            execute = { args ->
                val repo = args.jsonObject["repo"]?.jsonPrimitive?.content.orEmpty()
                listOf(UIMessagePart.Text("""{"repo":"$repo","count":2}"""))
            },
        )
        val deleteRepo = Tool(
            name = "mcp__github__delete_repo",
            description = "Permanently delete a repository",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("deleted")) },
        )
        val searchDocs = Tool(
            name = "mcp__feishu__search_docs",
            description = "Search Feishu knowledge base documents",
            execute = { listOf(UIMessagePart.Text("docs")) },
        )
        return listOf(
            CatalogToolEntry(listIssues, server = "github", shortName = "list_issues", deferred = true),
            CatalogToolEntry(deleteRepo, server = "github", shortName = "delete_repo", deferred = true),
            CatalogToolEntry(searchDocs, server = "feishu", shortName = "search_docs", deferred = true),
        )
    }

    @Test
    fun `shouldUseOnDemandMcp handles enabled flag and threshold boundaries`() {
        assertFalse(shouldUseOnDemandMcp(enabled = false, threshold = 0, mcpToolCount = 20))
        assertFalse(shouldUseOnDemandMcp(enabled = true, threshold = 0, mcpToolCount = 0))
        assertTrue(shouldUseOnDemandMcp(enabled = true, threshold = 0, mcpToolCount = 1))
        assertFalse(shouldUseOnDemandMcp(enabled = true, threshold = 8, mcpToolCount = 7))
        assertTrue(shouldUseOnDemandMcp(enabled = true, threshold = 8, mcpToolCount = 8))
        assertTrue(shouldUseOnDemandMcp(enabled = true, threshold = -5, mcpToolCount = 1))
    }

    @Test
    fun `deferred catalog prompt is deterministically sorted and mentions code mode when enabled`() {
        val tools = createOnDemandTools(sampleCatalog(), codeModeEnabled = true)
        assertEquals(listOf(SEARCH_TOOLS_NAME, CALL_TOOL_NAME), tools.map { it.name })

        val prompt = tools.first().systemPrompt(Model(), emptyList())
        val feishuIdx = prompt.indexOf("""<server name="feishu">search_docs</server>""")
        val githubIdx = prompt.indexOf("""<server name="github">delete_repo, list_issues</server>""")
        assertTrue("feishu server entry missing", feishuIdx > 0)
        assertTrue("github server entry missing", githubIdx > feishuIdx)
        assertTrue(prompt.contains(CODE_EXECUTE_TOOL_NAME))
    }

    @Test
    fun `search_tools supports exact names lookup and keyword search`() = runBlocking {
        val searchTool = createOnDemandTools(sampleCatalog(), codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        val byNameRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray { add(JsonPrimitive("mcp__github__list_issues")) })
            }
        ).single() as UIMessagePart.Text
        val byNameJson = JsonInstant.parseToJsonElement(byNameRaw.text).jsonObject
        val matchedByName = byNameJson["tools"]!!.jsonArray
        assertEquals(1, matchedByName.size)
        assertEquals("mcp__github__list_issues", matchedByName[0].jsonObject["name"]?.jsonPrimitive?.content)
        assertTrue(
            matchedByName[0].jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject.containsKey("repo")
        )

        val byQueryRaw = searchTool.execute(
            buildJsonObject {
                put("query", "feishu knowledge")
            }
        ).single() as UIMessagePart.Text
        val matchedByQuery = JsonInstant.parseToJsonElement(byQueryRaw.text).jsonObject["tools"]!!.jsonArray
        assertEquals(1, matchedByQuery.size)
        assertEquals("mcp__feishu__search_docs", matchedByQuery[0].jsonObject["name"]?.jsonPrimitive?.content)

        val noMatchRaw = searchTool.execute(
            buildJsonObject {
                put("query", "nonexistent_capability_xyz")
            }
        ).single() as UIMessagePart.Text
        val matchedNone = JsonInstant.parseToJsonElement(noMatchRaw.text).jsonObject["tools"]!!.jsonArray
        assertEquals(0, matchedNone.size)
    }

    @Test
    fun `call_tool needsApproval tolerates malformed inputs and fails closed on predicate error`() {
        val throwingApprovalTool = Tool(
            name = "mcp__sec__sensitive",
            description = "Throws in needsApproval",
            needsApproval = { error("predicate crashed") },
            execute = { listOf(UIMessagePart.Text("ok")) },
        )
        val catalog = sampleCatalog() + CatalogToolEntry(
            tool = throwingApprovalTool,
            server = "sec",
            shortName = "sensitive",
            deferred = true,
        )
        val callTool = createOnDemandTools(catalog, codeModeEnabled = false)
            .first { it.name == CALL_TOOL_NAME }

        // 畸形入参不得抛异常打断 AgentLoop，交给 execute 阶段返回错误
        assertFalse(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", "mcp__github__delete_repo")
                    put("arguments", buildJsonArray { add(JsonPrimitive("not-an-object")) })
                }
            )
        )
        assertFalse(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", "mcp__github__delete_repo")
                    put("arguments", "{broken json")
                }
            )
        )
        assertFalse(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", buildJsonObject { put("nested", "bad") })
                }
            )
        )

        // 目标工具的 needsApproval 抛异常时 fail-closed 返回 true
        assertTrue(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", "mcp__sec__sensitive")
                    put("arguments", buildJsonObject {})
                }
            )
        )
    }

    @Test
    fun `disambiguateMcpServerNames prevents collisions and assembleChatTools wires harness modes`() = runBlocking {
        val id1 = Uuid.random()
        val id2 = Uuid.random()
        val rawMcp = listOf(
            Triple(id1, "github", McpTool(name = "list_issues", description = "Server 1")),
            Triple(id2, "github", McpTool(name = "list_issues", description = "Server 2")),
        )
        val unique = disambiguateMcpServerNames(rawMcp)
        assertEquals(listOf("github", "github2"), unique.map { it.second })

        val askUser = Tool(name = "ask_user", description = "Interactive", execute = { emptyList() })
        val timeTool = Tool(name = "get_time_info", description = "Time", execute = { emptyList() })

        // 低于阈值时直接暴露 MCP 工具，不注入元工具
        val directTools = assembleChatTools(
            baseTools = listOf(askUser, timeTool),
            mcpTools = unique,
            harness = ToolHarnessConfig(onDemandTools = true, onDemandThreshold = 8, codeMode = false),
            callMcpTool = { _, _, _ -> emptyList() },
            codeModeBuilder = null,
        )
        assertEquals(
            setOf("ask_user", "get_time_info", "mcp__github__list_issues", "mcp__github2__list_issues"),
            directTools.mapTo(HashSet()) { it.name },
        )

        // 达到阈值且工作区就绪时：延迟加载 MCP + 注入 code_execute，且排除 ask_user
        var capturedCallable: Set<String> = emptySet()
        val harnessTools = assembleChatTools(
            baseTools = listOf(askUser, timeTool),
            mcpTools = unique,
            harness = ToolHarnessConfig(onDemandTools = true, onDemandThreshold = 2, codeMode = true),
            callMcpTool = { _, _, _ -> emptyList() },
            codeModeBuilder = { callable ->
                capturedCallable = callable.keys
                Tool(name = CODE_EXECUTE_TOOL_NAME, description = "code", execute = { emptyList() })
            },
        )
        assertEquals(
            setOf("ask_user", "get_time_info", SEARCH_TOOLS_NAME, CALL_TOOL_NAME, CODE_EXECUTE_TOOL_NAME),
            harnessTools.mapTo(HashSet()) { it.name },
        )
        assertEquals(
            setOf("get_time_info", "mcp__github__list_issues", "mcp__github2__list_issues"),
            capturedCallable,
        )
    }

    @Test
    fun `call_tool executes target tool, parses stringified arguments, and delegates needsApproval`() = runBlocking {
        val callTool = createOnDemandTools(sampleCatalog(), codeModeEnabled = false)
            .first { it.name == CALL_TOOL_NAME }

        // Approval delegation
        assertFalse(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", "mcp__github__list_issues")
                    put("arguments", buildJsonObject { put("repo", "rikkahub") })
                }
            )
        )
        assertTrue(
            callTool.needsApproval(
                buildJsonObject {
                    put("name", "mcp__github__delete_repo")
                    put("arguments", buildJsonObject {})
                }
            )
        )

        // Direct invocation with object arguments
        val output = callTool.execute(
            buildJsonObject {
                put("name", "mcp__github__list_issues")
                put("arguments", buildJsonObject { put("repo", "rikkahub") })
            }
        ).single() as UIMessagePart.Text
        assertEquals("""{"repo":"rikkahub","count":2}""", output.text)

        // Tolerant parsing when model stringifies arguments
        val outputFromString = callTool.execute(
            buildJsonObject {
                put("name", "github/list_issues")
                put("arguments", """{"repo":"demo"}""")
            }
        ).single() as UIMessagePart.Text
        assertEquals("""{"repo":"demo","count":2}""", outputFromString.text)

        // Helpful error on unknown tool
        try {
            callTool.execute(buildJsonObject { put("name", "mcp__github__list_issue") })
            fail("Expected error for unknown tool")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("mcp__github__list_issues"))
        }
    }
}
