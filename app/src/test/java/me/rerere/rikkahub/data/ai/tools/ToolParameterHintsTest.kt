package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolParameterHintsTest {
    private val voucherSchema = InputSchema.Obj(
        properties = buildJsonObject {
            put("book_id", buildJsonObject { put("type", "string") })
            put("status", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray {
                    add(JsonPrimitive("draft"))
                    add(JsonPrimitive("posted"))
                    add(JsonPrimitive("void"))
                })
                put("default", "draft")
            })
            put("limit", buildJsonObject { put("type", "integer") })
            put("include_archived", buildJsonObject { put("type", "boolean") })
            put("tags", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
            })
            put("filter", buildJsonObject {
                put("anyOf", buildJsonArray {
                    add(buildJsonObject { put("type", "object") })
                    add(buildJsonObject { put("type", "null") })
                })
            })
        },
        required = listOf("book_id", "status"),
    )

    @Test
    fun `validateTopLevelArguments catches missing required, unknown parameter typos, invalid enum, and type mismatches`() {
        val issues = validateTopLevelArguments(
            schema = voucherSchema,
            args = buildJsonObject {
                put("bookId", "b1") // camelCase typo for book_id
                put("status", "published") // invalid enum
                put("limit", "50") // string instead of integer
                put("include_archived", "yes") // string instead of boolean
                put("tags", "not_an_array") // string instead of array
            },
        )

        val byKind = issues.groupBy { it.kind }
        // book_id is missing (status has default so not missing!)
        assertEquals(listOf("book_id"), byKind[ArgumentIssueKind.MISSING_REQUIRED]?.map { it.parameter })

        // bookId suggests book_id
        val unknown = byKind[ArgumentIssueKind.UNKNOWN_PARAMETER]?.single()
        assertNotNull(unknown)
        assertEquals("bookId", unknown!!.parameter)
        assertEquals("book_id", unknown.suggestion)
        assertTrue(unknown.message.contains("Did you mean 'book_id'"))

        // enum violation
        val enumIssue = byKind[ArgumentIssueKind.INVALID_ENUM]?.single()
        assertNotNull(enumIssue)
        assertEquals("status", enumIssue!!.parameter)
        assertTrue(enumIssue.message.contains("draft"))

        // type mismatches
        val typeIssues = byKind[ArgumentIssueKind.TYPE_MISMATCH].orEmpty().associateBy { it.parameter }
        assertTrue("limit" in typeIssues)
        assertTrue("include_archived" in typeIssues)
        assertTrue("tags" in typeIssues)
    }

    @Test
    fun `validateTopLevelArguments accepts valid args including nullable union and integral numbers`() {
        val issues = validateTopLevelArguments(
            schema = voucherSchema,
            args = buildJsonObject {
                put("book_id", "b1")
                put("status", "posted")
                put("limit", 25)
                put("include_archived", false)
                put("tags", buildJsonArray { add(JsonPrimitive("tax")) })
                put("filter", kotlinx.serialization.json.JsonNull)
            },
        )
        assertTrue("Expected no issues, got $issues", issues.isEmpty())
    }

    @Test
    fun `validateTopLevelArguments rejects float for integer and suggests levenshtein typo`() {
        val issues = validateTopLevelArguments(
            schema = voucherSchema,
            args = buildJsonObject {
                put("book_id", "b1")
                put("limt", 10) // Levenshtein distance 1 from limit
                put("limit", 3.5) // non-integral float
            },
        )
        val unknown = issues.first { it.kind == ArgumentIssueKind.UNKNOWN_PARAMETER }
        assertEquals("limit", unknown.suggestion)
        val typeErr = issues.first { it.kind == ArgumentIssueKind.TYPE_MISMATCH }
        assertEquals("limit", typeErr.parameter)
    }

    @Test
    fun `formatArgumentValidationError includes actionable diagnostics and minimal example`() {
        val tool = Tool(
            name = "mcp__Finance__search_vouchers",
            description = "Search",
            parameters = { voucherSchema },
            execute = { emptyList() },
        )
        val issues = validateTopLevelArguments(voucherSchema, buildJsonObject { put("bookId", "b1") })
        val formatted = formatArgumentValidationError(tool, issues)
        assertTrue(formatted.contains("book_id"))
        assertTrue(formatted.contains("Did you mean 'book_id'"))
        assertTrue(formatted.contains("Minimal example arguments:"))
    }

    @Test
    fun `validation errors bound long parameter and enum candidate lists`() {
        val schema = InputSchema.Obj(
            properties = buildJsonObject {
                repeat(40) { index ->
                    put("field_$index", buildJsonObject { put("type", "string") })
                }
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        repeat(30) { index -> add(JsonPrimitive("mode_$index")) }
                    })
                })
            },
            required = listOf("field_0"),
        )
        val longKey = "k".repeat(500)
        val issues = validateTopLevelArguments(
            schema,
            buildJsonObject {
                put("bogus", "x")
                put("mode", "z".repeat(5_000))
                put(longKey, "x")
            },
        )

        val unknown = issues.first { it.kind == ArgumentIssueKind.UNKNOWN_PARAMETER }
        assertTrue(unknown.message.contains("… (+"))
        assertTrue(unknown.message.length < 1_000)

        val longKeyIssue = issues.first { it.parameter == longKey }
        assertFalse(longKeyIssue.message.contains(longKey))
        assertTrue(longKeyIssue.message.contains("…"))

        val invalidEnum = issues.first { it.kind == ArgumentIssueKind.INVALID_ENUM }
        assertTrue(invalidEnum.message.contains("… (+18 more)"))
        assertFalse(invalidEnum.message.contains("z".repeat(100)))
        assertTrue(invalidEnum.message.length < 1_000)
    }

    @Test
    fun `validation summary caps issue count and omits required list duplicated by example`() {
        val tool = Tool(
            name = "mcp__Finance__batch_update",
            description = "Update records",
            parameters = { voucherSchema },
            execute = { emptyList() },
        )
        val issues = (1..12).map { index ->
            ArgumentIssue(
                kind = ArgumentIssueKind.MISSING_REQUIRED,
                parameter = "field_$index",
                message = "Missing required 'field_$index'.",
            )
        }

        val formatted = formatArgumentValidationError(tool, issues)
        assertTrue(formatted.contains("(+4 more)"))
        assertFalse(formatted.contains("field_1 "))
        assertFalse(formatted.contains("Required: ["))
        assertTrue(formatted.contains("Minimal example arguments:"))

        val hint = formatParameterExampleHint(
            tool,
            missingRequired = (1..30).map { "field_$it" },
        )
        assertTrue(hint.contains("… (+6 more)"))
        assertFalse(hint.contains("Required: ["))
    }

    @Test
    fun `truncateToolOutputForNoWorkspace preserves JSON structure and samples large arrays`() {
        val hugeArray = buildJsonObject {
            put("book", "2026-main")
            put("items", buildJsonArray {
                for (i in 0 until 800) {
                    add(buildJsonObject {
                        put("id", i)
                        put("memo", "Voucher entry #$i " + "x".repeat(60))
                    })
                }
            })
        }
        val raw = hugeArray.toString()
        assertTrue("Payload should exceed 32KB", raw.length > MAX_TOOL_OUTPUT_CHARS)

        val parts = listOf(
            UIMessagePart.Text(raw),
            UIMessagePart.Image(url = "file:///tmp/chart.png"),
        )
        val truncated = truncateToolOutputForNoWorkspace(parts)
        assertEquals(2, truncated.size)
        assertTrue(truncated[1] is UIMessagePart.Image)

        val text = (truncated[0] as UIMessagePart.Text).text
        assertTrue("Truncated JSON must fit within budget", text.length <= MAX_TOOL_OUTPUT_CHARS)

        val parsed = JsonInstant.parseToJsonElement(text).jsonObject
        assertTrue(parsed["_truncated"]!!.jsonPrimitive.boolean)
        assertEquals("2026-main", parsed["book"]!!.jsonPrimitive.content)
        val sampledItems = parsed["items"]!!.jsonObject
        assertTrue(sampledItems["_truncatedArray"]!!.jsonPrimitive.boolean)
        assertEquals(800, sampledItems["totalCount"]!!.jsonPrimitive.int)
        val sampleArr = sampledItems["sample"]!!.jsonArray
        assertEquals(4, sampleArr.size) // first 3 + last 1
        assertEquals(0, sampleArr[0].jsonObject["id"]!!.jsonPrimitive.int)
        assertEquals(799, sampleArr.last().jsonObject["id"]!!.jsonPrimitive.int)
    }

    @Test
    fun `truncateToolOutputForNoWorkspace keeps head and tail for large plain text`() {
        val head = "HEADER_START_" + "A".repeat(20_000)
        val tail = "B".repeat(20_000) + "_FOOTER_END"
        val bigText = head + tail
        val result = truncateToolOutputForNoWorkspace(listOf(UIMessagePart.Text(bigText)))
        val out = (result.single() as UIMessagePart.Text).text
        assertTrue(out.startsWith("[Tool output truncated:"))
        assertTrue(out.contains("HEADER_START_"))
        assertTrue(out.contains("_FOOTER_END"))
        assertTrue(out.length < MAX_TOOL_OUTPUT_CHARS)
        assertFalse(out.length > NO_WORKSPACE_HEAD_CHARS + NO_WORKSPACE_TAIL_CHARS + 500)
    }

    @Test
    fun `structured json uses one documented compact marker for omitted string chars`() {
        val payload = buildJsonObject {
            put("body", "x".repeat(3_000))
            put(
                "items",
                buildJsonArray {
                    repeat(20) { index ->
                        add(buildJsonObject {
                            put("id", index)
                            put("text", "y".repeat(3_000))
                        })
                    }
                },
            )
        }

        val truncated = truncateStructuredJson(payload, maxChars = 4_096)
        val parsed = JsonInstant.parseToJsonElement(truncated).jsonObject

        assertTrue(truncated.length <= 4_096)
        assertTrue(parsed["_note"]!!.jsonPrimitive.content.contains("[+N]"))
        assertTrue(truncated.contains("…[+"))
        assertFalse(truncated.contains("[truncated"))
    }

    @Test
    fun `normalizeArgumentsForSchema coerces numeric-looking string codes, stringified primitives, and nested containers`() {
        val ledgerSchema = InputSchema.Obj(
            properties = buildJsonObject {
                put("book", buildJsonObject { put("type", "integer") })
                put("page", buildJsonObject { put("type", "integer") })
                put("subject_code", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "string") })
                        add(buildJsonObject { put("type", "null") })
                    })
                })
                put("flag_str", buildJsonObject { put("type", "string") })
                put("include_zero", buildJsonObject { put("type", "boolean") })
                put("amount", buildJsonObject { put("type", "number") })
                put("optional_limit", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "integer") })
                        add(buildJsonObject { put("type", "null") })
                    })
                })
                put("level", buildJsonObject {
                    put("enum", buildJsonArray {
                        add(JsonPrimitive("1"))
                        add(JsonPrimitive("2"))
                    })
                })
                put("subject_codes", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("entries", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("subject_code", buildJsonObject { put("type", "string") })
                            put("debit", buildJsonObject { put("type", "number") })
                        })
                    })
                })
                put("filter", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("code_prefix", buildJsonObject { put("type", "string") })
                            })
                        })
                        add(buildJsonObject { put("type", "null") })
                    })
                })
                put("extra_labels", buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", buildJsonObject { put("type", "string") })
                })
                put("wrapped_code", buildJsonObject {
                    put("allOf", buildJsonArray {
                        add(buildJsonObject { put("type", "string") })
                    })
                })
            },
            required = listOf("book"),
        )

        val rawArgs = buildJsonObject {
            put("book", "30") // string -> integer
            put("page", 2.0) // integral float (Protobuf Struct) -> integer
            put("subject_code", 122114) // int -> string (nullable anyOf)
            put("flag_str", true) // bool -> string
            put("include_zero", "true") // string -> boolean
            put("amount", "100.50") // string -> number
            put("optional_limit", "null") // string "null" -> JsonNull on non-string nullable
            put("level", 1) // enum ["1", "2"] without explicit type -> "1"
            put("subject_codes", buildJsonArray {
                add(JsonPrimitive(1001))
                add(JsonPrimitive("1002"))
            })
            put("entries", """[{"subject_code": 122114, "debit": "3200.5"}]""") // stringified JSON array + nested coercion
            put("filter", """{"code_prefix": 22}""") // stringified nullable object + nested coercion
            put("extra_labels", buildJsonObject { put("dept", 42) }) // additionalProperties schema
            put("wrapped_code", 202601) // allOf string
        }

        val result = normalizeArgumentsForSchema(ledgerSchema, rawArgs)
        val out = result.arguments

        assertTrue(validateTopLevelArguments(ledgerSchema, out).isEmpty())
        assertEquals(30L, out["book"]!!.jsonPrimitive.long)
        assertFalse(out["book"]!!.jsonPrimitive.isString)
        assertEquals(2L, out["page"]!!.jsonPrimitive.long)
        assertEquals("2", out["page"]!!.jsonPrimitive.content)
        assertEquals("122114", out["subject_code"]!!.jsonPrimitive.content)
        assertTrue(out["subject_code"]!!.jsonPrimitive.isString)
        assertEquals("true", out["flag_str"]!!.jsonPrimitive.content)
        assertTrue(out["flag_str"]!!.jsonPrimitive.isString)
        assertEquals(true, out["include_zero"]!!.jsonPrimitive.boolean)
        assertEquals(100.5, out["amount"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(JsonNull, out["optional_limit"])
        assertEquals("1", out["level"]!!.jsonPrimitive.content)
        assertTrue(out["level"]!!.jsonPrimitive.isString)

        val codes = out["subject_codes"]!!.jsonArray
        assertEquals("1001", codes[0].jsonPrimitive.content)
        assertTrue(codes[0].jsonPrimitive.isString)
        assertEquals("1002", codes[1].jsonPrimitive.content)

        val entry0 = out["entries"]!!.jsonArray[0].jsonObject
        assertEquals("122114", entry0["subject_code"]!!.jsonPrimitive.content)
        assertTrue(entry0["subject_code"]!!.jsonPrimitive.isString)
        assertEquals(3200.5, entry0["debit"]!!.jsonPrimitive.double, 0.0001)

        val filter = out["filter"]!!.jsonObject
        assertEquals("22", filter["code_prefix"]!!.jsonPrimitive.content)
        assertTrue(filter["code_prefix"]!!.jsonPrimitive.isString)

        assertEquals("42", out["extra_labels"]!!.jsonObject["dept"]!!.jsonPrimitive.content)
        assertTrue(out["extra_labels"]!!.jsonObject["dept"]!!.jsonPrimitive.isString)
        assertEquals("202601", out["wrapped_code"]!!.jsonPrimitive.content)
        assertTrue(out["wrapped_code"]!!.jsonPrimitive.isString)

        // Coercion observability records exact path mappings
        val paths = result.coercions.map { "${it.path}:${it.fromType}->${it.toType}" }.toSet()
        assertTrue("subject_code:integer->string" in paths)
        assertTrue("book:string->integer" in paths)
        assertTrue("page:number->integer" in paths)
        assertTrue("entries:string->array" in paths)
        assertTrue("entries[0].subject_code:integer->string" in paths)
        assertTrue("entries[0].debit:string->number" in paths)
        assertTrue("filter.code_prefix:integer->string" in paths)

        // Normalization is strictly idempotent
        val secondPass = normalizeArgumentsForSchema(ledgerSchema, out)
        assertEquals(out, secondPass.arguments)
        assertTrue(secondPass.coercions.isEmpty())
    }

    @Test
    fun `normalizeArgumentsForSchema preserves safety boundaries and rejects ambiguous or lossy coercions`() {
        val strictSchema = InputSchema.Obj(
            properties = buildJsonObject {
                put("union_id", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "string") })
                        add(buildJsonObject { put("type", "integer") })
                    })
                })
                put("nullable_str", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "string") })
                        add(buildJsonObject { put("type", "null") })
                    })
                })
                put("status", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add(JsonPrimitive("draft"))
                        add(JsonPrimitive("posted"))
                    })
                })
                put("limit", buildJsonObject { put("type", "integer") })
                put("amount", buildJsonObject { put("type", "number") })
                put("flag", buildJsonObject { put("type", "boolean") })
                put("name", buildJsonObject { put("type", "string") })
            },
            required = listOf("limit"),
        )

        // 1. Union string|integer must not coerce valid integer
        val unionRes = normalizeArgumentsForSchema(
            strictSchema,
            buildJsonObject {
                put("union_id", 122114)
                put("nullable_str", "null") // stays string "null" because string is allowed
                put("limit", 10)
            },
        )
        assertTrue(unionRes.coercions.isEmpty())
        assertFalse(unionRes.arguments["union_id"]!!.jsonPrimitive.isString)
        assertEquals("null", unionRes.arguments["nullable_str"]!!.jsonPrimitive.content)
        assertTrue(unionRes.arguments["nullable_str"]!!.jsonPrimitive.isString)

        // 2. Ambiguous / lossy values must NOT be coerced and must be caught by validator
        val badArgs = buildJsonObject {
            put("limit", "3.5") // non-integer string
            put("amount", "NaN") // non-finite string
            put("flag", "yes") // ambiguous bool
            put("status", 123) // would not match enum ["draft", "posted"]
            put("name", buildJsonObject { put("nested", 1) }) // object -> string forbidden
            put("nullable_str", JsonNull) // JsonNull -> "null" forbidden
        }
        val badNorm = normalizeArgumentsForSchema(strictSchema, badArgs)
        assertTrue("Expected zero coercions for unsafe inputs, got ${badNorm.coercions}", badNorm.coercions.isEmpty())
        val issues = validateTopLevelArguments(strictSchema, badNorm.arguments)
        val issueParams = issues.map { it.parameter }.toSet()
        assertTrue("limit" in issueParams)
        assertTrue("amount" in issueParams)
        assertTrue("flag" in issueParams)
        assertTrue("status" in issueParams)
        assertTrue("name" in issueParams)
        assertFalse("nullable_str" in issueParams) // JsonNull is valid for string|null
    }

    @Test
    fun `buildMinimalParameterExample unwraps nullable anyOf types`() {
        val schema = InputSchema.Obj(
            properties = buildJsonObject {
                put("book", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "integer") })
                        add(buildJsonObject { put("type", "null") })
                    })
                })
            },
            required = listOf("book"),
        )
        val example = buildMinimalParameterExample(schema)
        assertEquals(1, example["book"]!!.jsonPrimitive.int)
        assertFalse(example["book"]!!.jsonPrimitive.isString)
    }
}
