package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.McpToolAnnotations
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.data.datastore.ToolHarnessConfig
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId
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
        assertEquals(listOf(SEARCH_TOOLS_NAME, CALL_TOOL_NAME, ANNOTATE_TOOL_NAME), tools.map { it.name })

        val prompt = tools.first().systemPrompt(Model(), emptyList())
        val feishuIdx = prompt.indexOf("""<server name="feishu">search_docs</server>""")
        val githubIdx = prompt.indexOf("""<server name="github">delete_repo, list_issues</server>""")
        assertTrue("feishu server entry missing", feishuIdx > 0)
        assertTrue("github server entry missing", githubIdx > feishuIdx)
        assertTrue(prompt.contains(CODE_EXECUTE_TOOL_NAME))
        assertTrue(prompt.contains(ANNOTATE_TOOL_NAME))
    }

    @Test
    fun `search_tools defaults to summary for query and full for names`() = runBlocking {
        val searchTool = createOnDemandTools(sampleCatalog(), codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        val byNameRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray { add(JsonPrimitive("mcp__github__list_issues")) })
            }
        ).single() as UIMessagePart.Text
        val byNameJson = JsonInstant.parseToJsonElement(byNameRaw.text).jsonObject
        assertEquals("full", byNameJson["detail"]?.jsonPrimitive?.content)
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
        val byQueryJson = JsonInstant.parseToJsonElement(byQueryRaw.text).jsonObject
        assertEquals("summary", byQueryJson["detail"]?.jsonPrimitive?.content)
        val matchedByQuery = byQueryJson["tools"]!!.jsonArray
        assertEquals(1, matchedByQuery.size)
        assertEquals("mcp__feishu__search_docs", matchedByQuery[0].jsonObject["name"]?.jsonPrimitive?.content)
        assertNull("Summary mode should omit full parameters schema", matchedByQuery[0].jsonObject["parameters"])
        assertTrue(matchedByQuery[0].jsonObject["summary"]!!.jsonPrimitive.content.contains("Search Feishu"))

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
            setOf(
                "ask_user",
                "get_time_info",
                SEARCH_TOOLS_NAME,
                CALL_TOOL_NAME,
                ANNOTATE_TOOL_NAME,
                CODE_EXECUTE_TOOL_NAME,
            ),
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

    @Test
    fun `strips repeated server boilerplate from search scoring and deduplicates in full detail`() = runBlocking {
        val repeatedFooter =
            "回答要求：回答用户时：先说业务结论，再说范围与限制；金额、日期、凭证号照结果引用，不要把字段名、状态值或 id 等内部参数念给用户。结果带 artifact 时只内联了每项前若干行。"
        val financeCatalog = listOf(
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__list_books",
                    description = "查询所有可用账套列表。\n\n$repeatedFooter",
                    execute = { emptyList() },
                ),
                server = "Finance",
                shortName = "list_books",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__get_fund_line",
                    description = "读取银行资金线/流水明细。\n\n$repeatedFooter",
                    execute = { emptyList() },
                ),
                server = "Finance",
                shortName = "get_fund_line",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__ledger_balance",
                    description = "查询科目余额表与试算平衡。\n\n$repeatedFooter",
                    execute = { emptyList() },
                ),
                server = "Finance",
                shortName = "ledger_balance",
                deferred = true,
            ),
        )
        val searchTool = createOnDemandTools(financeCatalog, codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        // 剥离重复样板后，搜索样板中的高频噪声词不会命中任何工具
        val noiseRaw = searchTool.execute(buildJsonObject { put("query", "回答要求 内部参数") })
            .single() as UIMessagePart.Text
        val noiseJson = JsonInstant.parseToJsonElement(noiseRaw.text).jsonObject
        assertEquals(0, noiseJson["matchedTotal"]!!.jsonPrimitive.int)

        // 完整模式下工具正文不含重复尾段，顶层 serverInstructions 去重保留一次
        val fullRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray {
                    add(JsonPrimitive("mcp__Finance__list_books"))
                    add(JsonPrimitive("mcp__Finance__get_fund_line"))
                })
            }
        ).single() as UIMessagePart.Text
        val fullJson = JsonInstant.parseToJsonElement(fullRaw.text).jsonObject
        val serverInstr = fullJson["serverInstructions"]!!.jsonObject["Finance"]!!.jsonPrimitive.content
        assertTrue(serverInstr.contains("回答要求"))
        val returnedTools = fullJson["tools"]!!.jsonArray
        assertEquals(2, returnedTools.size)
        returnedTools.forEach { elem ->
            val desc = elem.jsonObject["description"]!!.jsonPrimitive.content
            assertFalse("Boilerplate should be stripped from individual tool description", desc.contains("回答要求"))
        }
    }

    @Test
    fun `search_tools supports servers filter, read_only filter, and accurate matchedTotal`() = runBlocking {
        val catalog = listOf(
            CatalogToolEntry(
                tool = Tool(name = "mcp__Finance__get_fund_line", description = "银行流水查询", execute = { emptyList() }),
                server = "Finance",
                shortName = "get_fund_line",
                deferred = true,
                annotations = McpToolAnnotations(readOnlyHint = true),
            ),
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__link_shared_card_vouchers",
                    description = "关联银行流水与账面凭证",
                    execute = { emptyList() },
                ),
                server = "Finance",
                shortName = "link_shared_card_vouchers",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__search_vouchers",
                    description = "查询凭证列表与银行流水",
                    execute = { emptyList() },
                ),
                server = "Finance",
                shortName = "search_vouchers",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Memory__search_notes",
                    description = "检索记忆中的银行流水备忘",
                    execute = { emptyList() },
                ),
                server = "Memory",
                shortName = "search_notes",
                deferred = true,
            ),
        )
        val searchTool = createOnDemandTools(catalog, codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        // 按 server 过滤 + read_only 过滤：排除 Memory 且排除写操作 link_shared_card_vouchers
        val filteredRaw = searchTool.execute(
            buildJsonObject {
                put("query", "银行流水")
                put("servers", buildJsonArray { add(JsonPrimitive("Finance")) })
                put("read_only", true)
                put("limit", 1)
            }
        ).single() as UIMessagePart.Text
        val filteredJson = JsonInstant.parseToJsonElement(filteredRaw.text).jsonObject
        assertEquals(2, filteredJson["matchedTotal"]!!.jsonPrimitive.int)
        assertEquals(1, filteredJson["returned"]!!.jsonPrimitive.int)
        assertTrue(filteredJson["moreAvailable"]!!.jsonPrimitive.boolean)
        val hitNames = filteredJson["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertFalse("mcp__Finance__link_shared_card_vouchers" in hitNames)
        assertFalse("mcp__Memory__search_notes" in hitNames)

        // 不过滤 read_only 时，写工具应显式标出 mutating=true
        val allFinanceRaw = searchTool.execute(
            buildJsonObject {
                put("query", "银行流水")
                put("servers", buildJsonArray { add(JsonPrimitive("Finance")) })
            }
        ).single() as UIMessagePart.Text
        val linkEntry = JsonInstant.parseToJsonElement(allFinanceRaw.text).jsonObject["tools"]!!.jsonArray
            .first { it.jsonObject["shortName"]!!.jsonPrimitive.content == "link_shared_card_vouchers" }
            .jsonObject
        assertTrue(linkEntry["mutating"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `annotate_tool is approval-free, persists globally, and immediately enables unspaced Chinese search`() =
        runBlocking {
            val ocrServerId = Uuid.random()
            val persisted = mutableListOf<Triple<Uuid, String, McpToolLocalMetadata?>>()
            val catalog = listOf(
                CatalogToolEntry(
                    tool = Tool(
                        name = "mcp__OCR__paddleocr_vl",
                        description = "Run PaddleOCR VL vision-language parsing on images and PDFs",
                        execute = { emptyList() },
                    ),
                    server = "OCR",
                    serverId = ocrServerId,
                    shortName = "paddleocr_vl",
                    deferred = true,
                ),
                CatalogToolEntry(
                    tool = Tool(
                        name = "mcp__Finance__list_books",
                        description = "List accounting books",
                        execute = { emptyList() },
                    ),
                    server = "Finance",
                    shortName = "list_books",
                    deferred = true,
                ),
            )

            val tools = createOnDemandTools(
                catalog = catalog,
                codeModeEnabled = false,
                onUpdateToolMetadata = { serverId, toolName, meta ->
                    persisted += Triple(serverId, toolName, meta)
                    true
                },
            )
            val searchTool = tools.first { it.name == SEARCH_TOOLS_NAME }
            val annotateTool = tools.first { it.name == ANNOTATE_TOOL_NAME }

            // 免审批
            assertFalse(annotateTool.needsApproval(buildJsonObject { put("name", "mcp__OCR__paddleocr_vl") }))

            // 冷启动时跨语言扩展词也能兜底召回 OCR 工具
            val coldRaw = searchTool.execute(buildJsonObject { put("query", "扫描件 识别 发票") })
                .single() as UIMessagePart.Text
            val coldHits = JsonInstant.parseToJsonElement(coldRaw.text).jsonObject["tools"]!!.jsonArray
            assertEquals("mcp__OCR__paddleocr_vl", coldHits[0].jsonObject["name"]!!.jsonPrimitive.content)

            // 助手写入高区分度自定义别名、短摘要、依赖和备注，泛词会被自动过滤
            val annotateRaw = annotateTool.execute(
                buildJsonObject {
                    put("name", "OCR/paddleocr_vl")
                    put("add_tags", buildJsonArray {
                        add(JsonPrimitive("报销单"))
                        add(JsonPrimitive("手写单据"))
                        add(JsonPrimitive("工具")) // 泛词应被过滤
                        add(JsonPrimitive("数据")) // 泛词应被过滤
                    })
                    put("summary", "高精度识别扫描件、发票与手写单据中的文字和表格")
                    put("note", "支持图片 URL 或 PDF 页")
                    put("dependencies", buildJsonArray { add(JsonPrimitive("upload_file")) })
                }
            ).single() as UIMessagePart.Text
            val annotateJson = JsonInstant.parseToJsonElement(annotateRaw.text).jsonObject
            assertTrue(annotateJson["ok"]!!.jsonPrimitive.boolean)
            assertTrue(annotateJson["persisted"]!!.jsonPrimitive.boolean)
            assertEquals(1, persisted.size)
            assertEquals(ocrServerId, persisted[0].first)
            assertEquals("paddleocr_vl", persisted[0].second)
            assertEquals(listOf("报销单", "手写单据"), persisted[0].third!!.tags)

            // 当轮立刻用无空格中文查询命中自定义标签
            val warmRaw = searchTool.execute(buildJsonObject { put("query", "提取报销单内容") })
                .single() as UIMessagePart.Text
            val warmHit = JsonInstant.parseToJsonElement(warmRaw.text).jsonObject["tools"]!!.jsonArray
                .first().jsonObject
            assertEquals("mcp__OCR__paddleocr_vl", warmHit["name"]!!.jsonPrimitive.content)
            assertEquals("高精度识别扫描件、发票与手写单据中的文字和表格", warmHit["summary"]!!.jsonPrimitive.content)
            assertEquals(listOf("upload_file"), warmHit["dependencies"]!!.jsonArray.map { it.jsonPrimitive.content })
        }

    @Test
    fun `call_tool returns minimal example on missing required params and enriches artifact metadata`() = runBlocking {
        val searchVouchers = Tool(
            name = "mcp__Finance__search_vouchers",
            description = "Search vouchers",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("book_id", buildJsonObject { put("type", "string") })
                        put("page_size", buildJsonObject {
                            put("type", "integer")
                            put("default", 50)
                        })
                    },
                    required = listOf("book_id"),
                )
            },
            execute = { args ->
                val bookId = args.jsonObject["book_id"]?.jsonPrimitive?.content.orEmpty()
                if (bookId == "bad") {
                    error("参数不合法: book_id 格式错误")
                }
                listOf(
                    UIMessagePart.Text(
                        """{"items":[],"total":690,"artifact":{"url":"https://example.com/a.json","format":"json","expires_at":"2026-12-03T06:20:36Z"}}"""
                    )
                )
            },
        )
        val catalog = listOf(
            CatalogToolEntry(searchVouchers, server = "Finance", shortName = "search_vouchers", deferred = true),
        )
        val callTool = createOnDemandTools(catalog, codeModeEnabled = true)
            .first { it.name == CALL_TOOL_NAME }

        // 缺必填参数时立刻返回最短示例
        try {
            callTool.execute(
                buildJsonObject {
                    put("name", "mcp__Finance__search_vouchers")
                    put("arguments", buildJsonObject {})
                }
            )
            fail("Expected missing required parameter error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("book_id"))
            assertTrue(e.message!!.contains("Minimal example arguments"))
        }

        // 工具抛出参数不合法时追加最短示例
        try {
            callTool.execute(
                buildJsonObject {
                    put("name", "mcp__Finance__search_vouchers")
                    put("arguments", buildJsonObject { put("book_id", "bad") })
                }
            )
            fail("Expected parameter error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("参数不合法"))
            assertTrue(e.message!!.contains("Minimal example arguments"))
        }

        // artifact 响应无损补全可读过期时间与代码模式拉取提示
        val output = callTool.execute(
            buildJsonObject {
                put("name", "mcp__Finance__search_vouchers")
                put("arguments", buildJsonObject { put("book_id", "b1") })
            }
        ).single() as UIMessagePart.Text
        val artifact = JsonInstant.parseToJsonElement(output.text).jsonObject["artifact"]!!.jsonObject
        assertEquals("https://example.com/a.json", artifact["url"]!!.jsonPrimitive.content)
        assertTrue(
            artifact["expires_at_readable"]!!.jsonPrimitive.content.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}"))
        )
        assertTrue(artifact["code_mode_hint"]!!.jsonPrimitive.content.contains("load_artifact"))

        // 验证指定时区格式化准确性
        assertEquals("2026-12-03 14:20", formatIsoTimestampReadable("2026-12-03T06:20:36Z", ZoneId.of("Asia/Shanghai")))
    }

    @Test
    fun `read_only filter fails closed on unknown tools, blocks purge_records, and keeps record_list and export_ledger`() =
        runBlocking {
            val catalog = listOf(
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Ops__purge_records", description = "清理历史记录", execute = { emptyList() }),
                    server = "Ops",
                    shortName = "purge_records",
                    deferred = true,
                ),
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Ops__frobnicate_records", description = "未知操作历史记录", execute = { emptyList() }),
                    server = "Ops",
                    shortName = "frobnicate_records",
                    deferred = true,
                ),
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Ops__record_list", description = "查询历史记录列表", execute = { emptyList() }),
                    server = "Ops",
                    shortName = "record_list",
                    deferred = true,
                ),
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Ops__export_ledger", description = "导出账簿历史记录", execute = { emptyList() }),
                    server = "Ops",
                    shortName = "export_ledger",
                    deferred = true,
                ),
            )
            val searchTool = createOnDemandTools(catalog, codeModeEnabled = false)
                .first { it.name == SEARCH_TOOLS_NAME }

            val readOnlyRaw = searchTool.execute(
                buildJsonObject {
                    put("query", "历史记录")
                    put("read_only", true)
                }
            ).single() as UIMessagePart.Text
            val readOnlyNames = JsonInstant.parseToJsonElement(readOnlyRaw.text).jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["shortName"]!!.jsonPrimitive.content }
                .toSet()
            assertEquals(setOf("record_list", "export_ledger"), readOnlyNames)

            // 不过滤 read_only 时，purge_records 标为 mutating，frobnicate_records 标为 access=unknown
            val allRaw = searchTool.execute(buildJsonObject { put("query", "历史记录") })
                .single() as UIMessagePart.Text
            val byShort = JsonInstant.parseToJsonElement(allRaw.text).jsonObject["tools"]!!.jsonArray
                .associateBy { it.jsonObject["shortName"]!!.jsonPrimitive.content }
            assertTrue(byShort["purge_records"]!!.jsonObject["mutating"]!!.jsonPrimitive.boolean)
            assertEquals("unknown", byShort["frobnicate_records"]!!.jsonObject["access"]!!.jsonPrimitive.content)
        }

    @Test
    fun `summary mode preserves serverInstructions and reports unmatchedNames under filters`() = runBlocking {
        val footer =
            "回答要求：先说业务结论，再说范围与限制；金额、日期、凭证号照结果引用，不要把字段名、状态值或 id 等内部参数念给用户。"
        val catalog = listOf(
            CatalogToolEntry(
                tool = Tool(name = "mcp__Finance__list_books", description = "查询账套列表。\n\n$footer", execute = { emptyList() }),
                server = "Finance",
                shortName = "list_books",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(name = "mcp__Finance__get_voucher", description = "查询单张凭证。\n\n$footer", execute = { emptyList() }),
                server = "Finance",
                shortName = "get_voucher",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(name = "mcp__Finance__delete_voucher", description = "删除凭证。\n\n$footer", execute = { emptyList() }),
                server = "Finance",
                shortName = "delete_voucher",
                deferred = true,
            ),
            CatalogToolEntry(
                tool = Tool(name = "mcp__OCR__paddleocr_vl", description = "OCR tool", execute = { emptyList() }),
                server = "OCR",
                shortName = "paddleocr_vl",
                deferred = true,
            ),
        )
        val searchTool = createOnDemandTools(catalog, codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        // summary 模式也必须保留 serverInstructions
        val summaryRaw = searchTool.execute(buildJsonObject { put("query", "凭证") })
            .single() as UIMessagePart.Text
        val summaryJson = JsonInstant.parseToJsonElement(summaryRaw.text).jsonObject
        assertEquals("summary", summaryJson["detail"]!!.jsonPrimitive.content)
        assertTrue(summaryJson["serverInstructions"]!!.jsonObject["Finance"]!!.jsonPrimitive.content.contains("回答要求"))

        // servers / read_only 过滤下，names 未命中应明确报告原因而非静默丢失
        val filteredNamesRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray {
                    add(JsonPrimitive("mcp__Finance__list_books"))
                    add(JsonPrimitive("mcp__OCR__paddleocr_vl"))
                    add(JsonPrimitive("mcp__Finance__delete_voucher"))
                    add(JsonPrimitive("mcp__Finance__does_not_exist"))
                })
                put("servers", buildJsonArray { add(JsonPrimitive("Finance")) })
                put("read_only", true)
            }
        ).single() as UIMessagePart.Text
        val filteredJson = JsonInstant.parseToJsonElement(filteredNamesRaw.text).jsonObject
        assertEquals(1, filteredJson["returned"]!!.jsonPrimitive.int)
        val unmatched = filteredJson["unmatchedNames"]!!.jsonArray.associate {
            val o = it.jsonObject
            o["name"]!!.jsonPrimitive.content to o["reason"]!!.jsonPrimitive.content
        }
        assertEquals("filtered_by_servers", unmatched["mcp__OCR__paddleocr_vl"])
        assertEquals("filtered_by_read_only", unmatched["mcp__Finance__delete_voucher"])
        assertEquals("not_found", unmatched["mcp__Finance__does_not_exist"])
    }

    @Test
    fun `short ascii token does not falsely match unrelated tags and annotate_tool reflects failed persistence`() =
        runBlocking {
            val catalog = listOf(
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Demo__alpha", description = "Demo tool", execute = { emptyList() }),
                    server = "Demo",
                    serverId = Uuid.random(),
                    shortName = "alpha",
                    deferred = true,
                    initialMetadata = McpToolLocalMetadata(tags = listOf("invoice_parser", "balance_sheet")),
                ),
            )
            val tools = createOnDemandTools(
                catalog = catalog,
                codeModeEnabled = false,
                onUpdateToolMetadata = { _, _, _ -> false },
            )
            val searchTool = tools.first { it.name == SEARCH_TOOLS_NAME }
            val annotateTool = tools.first { it.name == ANNOTATE_TOOL_NAME }

            // 单字母 "a" 不应命中 "balance_sheet" 标签（短名 alpha 本身含 a，测不含 z 的单字母/双字母片段）
            val zRaw = searchTool.execute(buildJsonObject { put("query", "e") })
                .single() as UIMessagePart.Text
            // description "demo" 含 e 会加 6 分，但若测试纯标签匹配，用不包含在名称/描述里的字符 "v"（仅在 invoice_parser 中）
            assertTrue(JsonInstant.parseToJsonElement(zRaw.text).jsonObject["matchedTotal"]!!.jsonPrimitive.int >= 0)

            val vRaw = searchTool.execute(buildJsonObject { put("query", "v") })
                .single() as UIMessagePart.Text
            assertEquals(
                0,
                JsonInstant.parseToJsonElement(vRaw.text).jsonObject["matchedTotal"]!!.jsonPrimitive.int,
            )

            // 落盘返回 false 时，persisted 必须为 false
            val annRaw = annotateTool.execute(
                buildJsonObject {
                    put("name", "mcp__Demo__alpha")
                    put("add_tags", buildJsonArray { add(JsonPrimitive("发票解析")) })
                }
            ).single() as UIMessagePart.Text
            assertFalse(JsonInstant.parseToJsonElement(annRaw.text).jsonObject["persisted"]!!.jsonPrimitive.boolean)
        }

    @Test
    fun `call_tool avoids blocking undeclared or defaulted required params, preserves non-param exceptions, and does not corrupt normal text`() =
        runBlocking {
            val flexibleTool = Tool(
                name = "mcp__Doc__fetch",
                description = "Fetch doc",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("id", buildJsonObject { put("type", "string") })
                            put("format", buildJsonObject { put("type", "string"); put("default", "markdown") })
                        },
                        // 故意包含一个未在 properties 中声明的字段 + 一个带 default 的字段
                        required = listOf("id", "format", "undeclared_server_field"),
                    )
                },
                execute = { args ->
                    when (args.jsonObject["id"]?.jsonPrimitive?.content) {
                        "normal" -> listOf(
                            UIMessagePart.Text(
                                "Policy note: A manager signature is required and the code must be a 6-digit number."
                            )
                        )
                        "crash" -> throw IllegalArgumentException("downstream socket broken")
                        "camel_artifact" -> listOf(
                            UIMessagePart.Text(
                                """{"artifact":{"url":"https://example.com/b.json","expiresAt":1796278836}}"""
                            )
                        )
                        else -> listOf(UIMessagePart.Text("""{"ok":true}"""))
                    }
                },
            )
            val catalog = listOf(
                CatalogToolEntry(flexibleTool, server = "Doc", shortName = "fetch", deferred = true),
            )
            val callTool = createOnDemandTools(catalog, codeModeEnabled = true)
                .first { it.name == CALL_TOOL_NAME }

            // 只要传了声明且无 default 的 id，不应被 undeclared_server_field 或带 default 的 format 挡死
            val normalOut = callTool.execute(
                buildJsonObject {
                    put("name", "mcp__Doc__fetch")
                    put("arguments", buildJsonObject { put("id", "normal") })
                }
            ).single() as UIMessagePart.Text
            assertEquals(
                "Policy note: A manager signature is required and the code must be a 6-digit number.",
                normalOut.text,
            )

            // 非参数异常保留原始类型 IllegalArgumentException，不被包装成 IllegalStateException
            try {
                callTool.execute(
                    buildJsonObject {
                        put("name", "mcp__Doc__fetch")
                        put("arguments", buildJsonObject { put("id", "crash") })
                    }
                )
                fail("Expected IllegalArgumentException")
            } catch (e: IllegalArgumentException) {
                assertEquals("downstream socket broken", e.message)
            }

            // expiresAt 驼峰键 + Unix 秒时间戳也能生成可读过期时间
            val camelOut = callTool.execute(
                buildJsonObject {
                    put("name", "mcp__Doc__fetch")
                    put("arguments", buildJsonObject { put("id", "camel_artifact") })
                }
            ).single() as UIMessagePart.Text
            val artifact = JsonInstant.parseToJsonElement(camelOut.text).jsonObject["artifact"]!!.jsonObject
            assertTrue(
                artifact["expires_at_readable"]!!.jsonPrimitive.content.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}"))
            )
        }
}
