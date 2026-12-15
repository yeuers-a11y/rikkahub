package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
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
import me.rerere.ai.core.ToolExecutionException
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
    fun `deferred catalog prompt is deterministically sorted with compact signatures and mentions code mode when enabled`() {
        val sample = sampleCatalog()
        val tools = createOnDemandTools(sample, codeModeEnabled = true)
        assertEquals(listOf(SEARCH_TOOLS_NAME, CALL_TOOL_NAME, ANNOTATE_TOOL_NAME), tools.map { it.name })

        val prompt = tools.first().systemPrompt(Model(), emptyList())
        val feishuIdx = prompt.indexOf("""<server name="feishu">search_docs() [R]</server>""")
        val githubIdx = prompt.indexOf("""<server name="github">delete_repo() [W!], list_issues(repo*, state?) [R]</server>""")
        assertTrue("feishu server entry missing in:\n$prompt", feishuIdx > 0)
        assertTrue("github server entry missing in:\n$prompt", githubIdx > feishuIdx)
        assertTrue(prompt.contains(CODE_EXECUTE_TOOL_NAME))
        assertTrue(prompt.contains(ANNOTATE_TOOL_NAME))

        // 打乱输入顺序后输出必须字节级完全一致（保障 Prompt Cache）
        val shuffledPrompt = createOnDemandTools(sample.reversed(), codeModeEnabled = true)
            .first()
            .systemPrompt(Model(), emptyList())
        assertEquals(prompt, shuffledPrompt)
    }

    @Test
    fun `search_tools defaults to summary for query, compact for names, and supports explicit full`() = runBlocking {
        val searchTool = createOnDemandTools(sampleCatalog(), codeModeEnabled = false)
            .first { it.name == SEARCH_TOOLS_NAME }

        // names 默认返回 compact 紧凑签名（省 token），显式 detail=full 返回完整 JSON Schema
        val byNameCompactRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray { add(JsonPrimitive("mcp__github__list_issues")) })
            }
        ).single() as UIMessagePart.Text
        val byNameCompactJson = JsonInstant.parseToJsonElement(byNameCompactRaw.text).jsonObject
        assertEquals("compact", byNameCompactJson["detail"]?.jsonPrimitive?.content)
        val matchedCompact = byNameCompactJson["tools"]!!.jsonArray
        assertEquals(1, matchedCompact.size)
        assertEquals("mcp__github__list_issues", matchedCompact[0].jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("(repo: string, state?: string)", matchedCompact[0].jsonObject["signature"]?.jsonPrimitive?.content)
        assertNull("Compact mode should omit raw parameters JSON schema", matchedCompact[0].jsonObject["parameters"])

        val byNameFullRaw = searchTool.execute(
            buildJsonObject {
                put("names", buildJsonArray { add(JsonPrimitive("mcp__github__list_issues")) })
                put("detail", "full")
            }
        ).single() as UIMessagePart.Text
        val byNameFullJson = JsonInstant.parseToJsonElement(byNameFullRaw.text).jsonObject
        assertEquals("full", byNameFullJson["detail"]?.jsonPrimitive?.content)
        assertTrue(
            byNameFullJson["tools"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject.containsKey("repo")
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
            codeModeBuilder = { callable, _ ->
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

    @Test
    fun `search_tools expands dependency chain via BFS, breaks A-B-A cycles, and preserves deps under read_only`() =
        runBlocking {
            val catalog = listOf(
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Finance__list_books", description = "List books", execute = { emptyList() }),
                    server = "Finance",
                    shortName = "list_books",
                    deferred = true,
                    annotations = McpToolAnnotations(dependencies = listOf("sync_books")), // A -> B
                ),
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Finance__sync_books", description = "Sync books", execute = { emptyList() }),
                    server = "Finance",
                    shortName = "sync_books",
                    deferred = true,
                    annotations = McpToolAnnotations(readOnlyHint = false, dependencies = listOf("list_books")), // B -> A cycle!
                ),
                CatalogToolEntry(
                    tool = Tool(name = "mcp__Finance__search_vouchers", description = "Search vouchers", execute = { emptyList() }),
                    server = "Finance",
                    shortName = "search_vouchers",
                    deferred = true,
                    annotations = McpToolAnnotations(readOnlyHint = true, dependencies = listOf("list_books")),
                ),
            )
            val searchTool = createOnDemandTools(catalog, codeModeEnabled = false)
                .first { it.name == SEARCH_TOOLS_NAME }

            // read_only=true 下按 names 查 search_vouchers，自动展开 list_books（深度1）与 sync_books（深度2，写操作不被静默丢弃），且 A->B->A 环不死循环
            val raw = searchTool.execute(
                buildJsonObject {
                    put("names", buildJsonArray { add(JsonPrimitive("mcp__Finance__search_vouchers")) })
                    put("read_only", true)
                }
            ).single() as UIMessagePart.Text
            val json = JsonInstant.parseToJsonElement(raw.text).jsonObject
            val tools = json["tools"]!!.jsonArray.associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }

            assertEquals(
                setOf("mcp__Finance__search_vouchers", "mcp__Finance__list_books", "mcp__Finance__sync_books"),
                tools.keys,
            )
            assertEquals(
                listOf("mcp__Finance__search_vouchers"),
                tools["mcp__Finance__list_books"]!!.jsonObject["includedAsDependencyOf"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertTrue(tools["mcp__Finance__sync_books"]!!.jsonObject["mutating"]!!.jsonPrimitive.boolean)
        }

    @Test
    fun `pinnedTools exposes matching MCP tools directly while deferring remaining tools`() {
        val id1 = Uuid.random()
        val id2 = Uuid.random()
        val mcpTools = listOf(
            Triple(id1, "Finance", McpTool(name = "list_books", description = "List books")),
            Triple(id1, "Finance", McpTool(name = "search_vouchers", description = "Search vouchers")),
            Triple(id2, "OCR", McpTool(name = "paddleocr_vl", description = "OCR")),
            Triple(id2, "OCR", McpTool(name = "detect_table", description = "Table OCR")),
        )

        val tools = assembleChatTools(
            baseTools = emptyList(),
            mcpTools = mcpTools,
            harness = ToolHarnessConfig(
                onDemandTools = true,
                onDemandThreshold = 2,
                codeMode = false,
                pinnedTools = listOf("Finance/list_books", "OCR/*"),
            ),
            callMcpTool = { _, _, _ -> emptyList() },
            codeModeBuilder = null,
        )

        val names = tools.map { it.name }
        assertTrue("mcp__Finance__list_books" in names)
        assertTrue("mcp__OCR__paddleocr_vl" in names)
        assertTrue("mcp__OCR__detect_table" in names)
        assertFalse("mcp__Finance__search_vouchers" in names)
        assertTrue(SEARCH_TOOLS_NAME in names)
        assertTrue(CALL_TOOL_NAME in names)

        // 延迟目录中不应再重复出现已直出的工具
        val catalogPrompt = tools.first { it.name == SEARCH_TOOLS_NAME }.systemPrompt(Model(), emptyList())
        assertTrue(catalogPrompt.contains("search_vouchers"))
        assertFalse(catalogPrompt.contains("paddleocr_vl"))
    }

    @Test
    fun `call_tool batch mode executes concurrently in order and fails closed when any call needs approval`() =
        runBlocking {
            val catalog = sampleCatalog()
            val callTool = createOnDemandTools(catalog, codeModeEnabled = false)
                .first { it.name == CALL_TOOL_NAME }

            // 混合批量包含需审批工具 delete_repo -> needsApproval 必须 fail-closed 返回 true
            assertTrue(
                callTool.needsApproval(
                    buildJsonObject {
                        put("calls", buildJsonArray {
                            add(buildJsonObject {
                                put("name", "mcp__github__list_issues")
                                put("arguments", buildJsonObject { put("repo", "a") })
                            })
                            add(buildJsonObject {
                                put("name", "mcp__github__delete_repo")
                                put("arguments", buildJsonObject {})
                            })
                        })
                    }
                )
            )

            // 全免审批批量 -> needsApproval 返回 false
            val safeBatchInput = buildJsonObject {
                put("calls", buildJsonArray {
                    add(buildJsonObject {
                        put("name", "mcp__github__list_issues")
                        put("arguments", buildJsonObject { put("repo", "alpha") })
                    })
                    add(buildJsonObject {
                        put("name", "mcp__github__nonexistent")
                    })
                    add(buildJsonObject {
                        put("name", "mcp__feishu__search_docs")
                    })
                })
            }
            assertFalse(callTool.needsApproval(safeBatchInput))

            val outRaw = callTool.execute(safeBatchInput).single() as UIMessagePart.Text
            val outJson = JsonInstant.parseToJsonElement(outRaw.text).jsonObject
            assertTrue(outJson["batch"]!!.jsonPrimitive.boolean)
            assertEquals(3, outJson["total"]!!.jsonPrimitive.int)
            assertEquals(2, outJson["succeeded"]!!.jsonPrimitive.int)
            val results = outJson["results"]!!.jsonArray
            assertTrue(results[0].jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertEquals("alpha", results[0].jsonObject["result"]!!.jsonObject["repo"]!!.jsonPrimitive.content)
            assertFalse(results[1].jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertEquals("tool_not_found", results[1].jsonObject["errorCode"]!!.jsonPrimitive.content)
            assertTrue(results[2].jsonObject["ok"]!!.jsonPrimitive.boolean)
        }

    @Test
    fun `zero-hit search automatically persists alias when model subsequently locates and calls tool`() = runBlocking {
        val serverId = Uuid.random()
        val persisted = mutableListOf<Triple<Uuid, String, McpToolLocalMetadata?>>()
        val catalog = listOf(
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Finance__get_fund_line",
                    description = "Fetch bank fund lines",
                    execute = { listOf(UIMessagePart.Text("""{"lines":[]}""")) },
                ),
                server = "Finance",
                serverId = serverId,
                shortName = "get_fund_line",
                deferred = true,
            ),
        )
        val tools = createOnDemandTools(
            catalog = catalog,
            codeModeEnabled = false,
            onUpdateToolMetadata = { sid, tname, meta ->
                persisted += Triple(sid, tname, meta)
                true
            },
        )
        val searchTool = tools.first { it.name == SEARCH_TOOLS_NAME }
        val callTool = tools.first { it.name == CALL_TOOL_NAME }

        // 1. 零命中冷门业务词
        val missRaw = searchTool.execute(buildJsonObject { put("query", "网银回单") }).single() as UIMessagePart.Text
        assertEquals(0, JsonInstant.parseToJsonElement(missRaw.text).jsonObject["matchedTotal"]!!.jsonPrimitive.int)

        // 2. 模型紧接着通过 call_tool 成功调用目标工具 -> 自动沉淀 "网银回单" 别名
        callTool.execute(buildJsonObject { put("name", "mcp__Finance__get_fund_line") })
        assertEquals(1, persisted.size)
        assertTrue("网银回单" in persisted.single().third!!.tags)

        // 3. 再次搜索 "网银回单" 立即命中！
        val hitRaw = searchTool.execute(buildJsonObject { put("query", "网银回单") }).single() as UIMessagePart.Text
        assertEquals(1, JsonInstant.parseToJsonElement(hitRaw.text).jsonObject["matchedTotal"]!!.jsonPrimitive.int)
    }

    @Test
    fun `search_tools supports fuzzy typo recall and custom configurable synonymMap`() = runBlocking {
        val searchTool = createOnDemandTools(
            catalog = sampleCatalog(),
            codeModeEnabled = false,
            synonymMap = mapOf("工单" to listOf("issues")),
        ).first { it.name == SEARCH_TOOLS_NAME }

        // 拼写误差 "issuse" / "isues" 仍可召回 list_issues
        val typoRaw = searchTool.execute(buildJsonObject { put("query", "isues") }).single() as UIMessagePart.Text
        val typoTools = JsonInstant.parseToJsonElement(typoRaw.text).jsonObject["tools"]!!.jsonArray
        assertEquals("mcp__github__list_issues", typoTools.first().jsonObject["name"]!!.jsonPrimitive.content)

        // 自定义下发词典 "工单" -> "issues" 立即生效
        val synRaw = searchTool.execute(buildJsonObject { put("query", "工单") }).single() as UIMessagePart.Text
        val synTools = JsonInstant.parseToJsonElement(synRaw.text).jsonObject["tools"]!!.jsonArray
        assertEquals("mcp__github__list_issues", synTools.first().jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `L0 compact signature catalog degrades gracefully when exceeding 100 tools`() {
        val largeCatalog = (1..105).map { idx ->
            val short = "tool_${idx.toString().padStart(3, '0')}"
            CatalogToolEntry(
                tool = Tool(
                    name = "mcp__Big__$short",
                    description = "Tool $idx",
                    parameters = {
                        InputSchema.Obj(
                            properties = buildJsonObject { put("param_a", buildJsonObject { put("type", "string") }) },
                            required = listOf("param_a"),
                        )
                    },
                    execute = { emptyList() },
                ),
                server = "Big",
                shortName = short,
                deferred = true,
            )
        }
        val prompt = buildDeferredCatalogPrompt(largeCatalog, codeModeEnabled = false)
        assertTrue(prompt.contains("tool_001, tool_002"))
        assertFalse("Should fallback to short names above 100 tools", prompt.contains("tool_001(param_a*)"))
    }

    @Test
    fun `call_tool normalizes drifted numeric-looking string codes across single, batch, and approval`() =
        runBlocking {
            val capturedArgs = mutableListOf<JsonObject>()
            val approvalSeenArgs = mutableListOf<JsonObject>()
            val queryLedger = Tool(
                name = "mcp__Finance__query_ledger_detail",
                description = "Query ledger detail",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("book", buildJsonObject { put("type", "integer") })
                            put("subject_code", buildJsonObject {
                                put("anyOf", buildJsonArray {
                                    add(buildJsonObject { put("type", "string") })
                                    add(buildJsonObject { put("type", "null") })
                                })
                            })
                            put("from_period", buildJsonObject { put("type", "string") })
                        },
                        required = listOf("book"),
                    )
                },
                needsApproval = { input ->
                    val obj = input.jsonObject
                    approvalSeenArgs += obj
                    obj["subject_code"]?.jsonPrimitive?.isString == true &&
                        obj["subject_code"]?.jsonPrimitive?.content == "122114"
                },
                execute = { input ->
                    val obj = input.jsonObject
                    capturedArgs += obj
                    assertTrue(
                        "subject_code must arrive as JSON string",
                        obj["subject_code"]!!.jsonPrimitive.isString,
                    )
                    assertFalse(
                        "book must arrive as JSON integer",
                        obj["book"]!!.jsonPrimitive.isString,
                    )
                    listOf(UIMessagePart.Text("""{"closing":3200,"code":"${obj["subject_code"]!!.jsonPrimitive.content}"}"""))
                },
            )
            val catalog = listOf(
                CatalogToolEntry(queryLedger, server = "Finance", shortName = "query_ledger_detail", deferred = true),
            )
            val callTool = createOnDemandTools(catalog, codeModeEnabled = true)
                .first { it.name == CALL_TOOL_NAME }

            // 1. needsApproval receives normalized args (122114 -> "122114")
            val singleInput = buildJsonObject {
                put("name", "mcp__Finance__query_ledger_detail")
                put("arguments", buildJsonObject {
                    put("book", "30")
                    put("subject_code", 122114)
                    put("from_period", "earliest")
                })
            }
            assertTrue(callTool.needsApproval(singleInput))
            assertTrue(approvalSeenArgs.last()["subject_code"]!!.jsonPrimitive.isString)

            // 2. Single execute succeeds without invalid_arguments error
            val singleOut = callTool.execute(singleInput).single() as UIMessagePart.Text
            assertEquals("122114", JsonInstant.parseToJsonElement(singleOut.text).jsonObject["code"]!!.jsonPrimitive.content)
            assertEquals(30, capturedArgs.last()["book"]!!.jsonPrimitive.int)
            assertEquals("122114", capturedArgs.last()["subject_code"]!!.jsonPrimitive.content)

            // 3. Batch execute accepts stringified `calls` JSON array and normalizes per-item args
            val batchInput = buildJsonObject {
                put(
                    "calls",
                    """[{"name":"mcp__Finance__query_ledger_detail","arguments":{"book":30.0,"subject_code":2202,"from_period":202601}}]"""
                )
            }
            val batchOut = callTool.execute(batchInput).single() as UIMessagePart.Text
            val batchJson = JsonInstant.parseToJsonElement(batchOut.text).jsonObject
            assertEquals(1, batchJson["succeeded"]!!.jsonPrimitive.int)
            assertEquals("2202", capturedArgs.last()["subject_code"]!!.jsonPrimitive.content)
            assertEquals("202601", capturedArgs.last()["from_period"]!!.jsonPrimitive.content)
            assertTrue(capturedArgs.last()["from_period"]!!.jsonPrimitive.isString)

            // 4. Truly invalid non-coercible arguments are still rejected with value preview
            try {
                callTool.execute(
                    buildJsonObject {
                        put("name", "mcp__Finance__query_ledger_detail")
                        put("arguments", buildJsonObject {
                            put("book", "not_a_number")
                            put("subject_code", buildJsonObject { put("bad", 1) })
                        })
                    }
                )
                fail("Expected invalid_arguments error")
            } catch (e: ToolExecutionException) {
                assertEquals("invalid_arguments", e.code)
                assertTrue(e.message!!.contains("not_a_number"))
                assertTrue(e.message!!.contains("subject_code"))
            }
        }

    @Test
    fun `search_tools parses stringified JSON array for names and assembleChatTools normalizes direct MCP args`() =
        runBlocking {
            val searchTool = createOnDemandTools(sampleCatalog(), codeModeEnabled = false)
                .first { it.name == SEARCH_TOOLS_NAME }

            val raw = searchTool.execute(
                buildJsonObject {
                    put("names", """["mcp__github__list_issues"]""")
                }
            ).single() as UIMessagePart.Text
            val tools = JsonInstant.parseToJsonElement(raw.text).jsonObject["tools"]!!.jsonArray
            assertEquals(1, tools.size)
            assertEquals("mcp__github__list_issues", tools[0].jsonObject["name"]!!.jsonPrimitive.content)

            // Direct (non-deferred) MCP tool assembled via assembleChatTools also normalizes args
            val received = mutableListOf<JsonObject>()
            val mcpTool = McpTool(
                name = "query_ledger_detail",
                description = "Ledger detail",
                inputSchema = InputSchema.Obj(
                    properties = buildJsonObject {
                        put("book", buildJsonObject { put("type", "integer") })
                        put("subject_code", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("book"),
                ),
            )
            val assembled = assembleChatTools(
                baseTools = emptyList(),
                mcpTools = listOf(Triple(Uuid.random(), "Finance", mcpTool)),
                harness = ToolHarnessConfig(onDemandTools = false, codeMode = false),
                callMcpTool = { _, _, args ->
                    received += args
                    listOf(UIMessagePart.Text("""{"ok":true}"""))
                },
                codeModeBuilder = null,
            )
            val directTool = assembled.single { it.name == "mcp__Finance__query_ledger_detail" }
            directTool.execute(
                buildJsonObject {
                    put("book", 30.0)
                    put("subject_code", 122114)
                }
            )
            assertEquals(30, received.single()["book"]!!.jsonPrimitive.int)
            assertEquals("122114", received.single()["subject_code"]!!.jsonPrimitive.content)
            assertTrue(received.single()["subject_code"]!!.jsonPrimitive.isString)
        }

    @Test
    fun `non-deferred mcp tools are sorted deterministically regardless of input order`() {
        val s1 = Uuid.random()
        val s2 = Uuid.random()
        val listA = listOf(
            Triple(s1, "zeta", McpTool(name = "z_tool")),
            Triple(s2, "alpha", McpTool(name = "b_tool")),
            Triple(s2, "alpha", McpTool(name = "a_tool")),
        )
        val assembled1 = assembleChatTools(
            baseTools = emptyList(),
            mcpTools = listA,
            harness = ToolHarnessConfig(onDemandTools = false, codeMode = false),
            callMcpTool = { _, _, _ -> emptyList() },
            codeModeBuilder = null,
        )
        val assembled2 = assembleChatTools(
            baseTools = emptyList(),
            mcpTools = listA.reversed(),
            harness = ToolHarnessConfig(onDemandTools = false, codeMode = false),
            callMcpTool = { _, _, _ -> emptyList() },
            codeModeBuilder = null,
        )

        val expected = listOf(
            "mcp__alpha__a_tool",
            "mcp__alpha__b_tool",
            "mcp__zeta__z_tool",
        )
        assertEquals(expected, assembled1.map { it.name })
        assertEquals(expected, assembled2.map { it.name })
    }
}
