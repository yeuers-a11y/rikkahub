package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSkillsTest {
    // SEP-2640 规范示例里的两个文件，摘要和字节数取自规范
    private val skillMd = "---\nname: code-review\ndescription: Review code using the team's checklist.\n---\n\n" +
        "# Code review\n\nRead `references/checklist.md`, then review the diff.\n"
    private val checklist = "# Review checklist\n\nCheck correctness, tests, and compatibility.\n"

    private val listResult = Json.parseToJsonElement(
        """
        {
          "resultType": "complete",
          "skills": [
            {
              "uri": "skill://code-review/SKILL.md",
              "frontmatter": {"name": "code-review", "description": "Review code using the team's checklist."},
              "resources": [
                {"uri": "skill://code-review/SKILL.md", "digest": "sha256:d2489d6c182e8df9c178563ff9f2eac7998a0c1bb1278c52a7fd5306e4259160", "size": 149},
                {"uri": "skill://code-review/references/checklist.md", "digest": "sha256:dbab2de7bf7db9cc95cb6ce681c3690b26184db39f75b958a0287ca6d9e24e20", "size": 65}
              ]
            },
            {
              "uri": "skill://wrong-dir/SKILL.md",
              "frontmatter": {"name": "other", "description": "Name does not match the directory"},
              "resources": "dynamic"
            },
            {
              "uri": "skill://live/SKILL.md",
              "frontmatter": {"name": "live", "description": "Generated"},
              "resources": "dynamic"
            }
          ],
          "nextCursor": "page-2",
          "ttlMs": 300000,
          "cacheScope": "public"
        }
        """
    ).jsonObject

    private fun codeReview(): McpSkill = parseSkillsListResult(listResult).skills.first()

    @Test
    fun parsesListAndSkipsInvalidEntries() {
        val page = parseSkillsListResult(listResult)
        assertEquals(listOf("code-review", "live"), page.skills.map { it.name })
        assertEquals("page-2", page.nextCursor)
        assertEquals(1, page.skipped.size)
        assertTrue(page.skipped.single().contains("does not match name"))
        assertEquals(2, page.skills.first().files?.size)
        assertTrue(page.skills.last().dynamic)
    }

    @Test
    fun manifestMustIncludeSkillMd() {
        val entry = Json.parseToJsonElement(
            """{"uri":"skill://a/SKILL.md","frontmatter":{"name":"a","description":"d"},
               "resources":[{"uri":"skill://a/x.md","digest":"sha256:00","size":1}]}"""
        ).jsonObject
        assertTrue(parseSkillEntry(entry).isFailure)
    }

    @Test
    fun parsesSkillsGetResult() {
        val result = Json.parseToJsonElement(
            """{"resultType":"complete","skill":{"uri":"skill://live/SKILL.md",
               "frontmatter":{"name":"live","description":"Generated"},"resources":"dynamic"},"ttlMs":0,"cacheScope":"private"}"""
        ).jsonObject
        assertEquals("skill://live/SKILL.md", parseSkillsGetResult(result).uri)
    }

    @Test
    fun digestMatchesSpecExample() {
        val skill = codeReview()
        val manifest = skill.files!!
        assertNull(verifySkillFileBytes(skillMd.toByteArray(), manifest[0]))
        assertNull(verifySkillFileBytes(checklist.toByteArray(), manifest[1]))
        assertTrue(verifySkillFileBytes((checklist + "x").toByteArray(), manifest[1])!!.contains("size"))
        val sameSizeTampered = checklist.replace("tests", "TESTS").toByteArray()
        assertTrue(verifySkillFileBytes(sameSizeTampered, manifest[1])!!.contains("digest"))
    }

    @Test
    fun verifiesSkillContentWithFrontmatter() {
        val skill = codeReview()
        assertNull(verifySkillContent(skill, skill.uri, skillMd.toByteArray()))
        assertNull(verifySkillContent(skill, "skill://code-review/references/checklist.md", checklist.toByteArray()))
        assertTrue(verifySkillContent(skill, "skill://code-review/other.md", checklist.toByteArray()) != null)
    }

    @Test
    fun frontmatterComparedFieldByField() {
        val expected = Json.parseToJsonElement(
            """{"name":"demo","description":"d","version":1,"tags":["a","b"],"date":"2026-01-01"}"""
        ).jsonObject
        val good = "---\nname: demo\ndescription: d\nversion: 1.0\ntags: [a, b]\ndate: 2026-01-01\n---\nbody"
        assertNull(verifySkillFrontmatter(good, expected))
        val changed = good.replace("description: d", "description: changed")
        assertEquals("frontmatter field \"description\" does not match", verifySkillFrontmatter(changed, expected))
        val extra = good.replace("name: demo", "name: demo\nallowed-tools: [shell]")
        assertTrue(verifySkillFrontmatter(extra, expected)!!.contains("unexpected: allowed-tools"))
        assertTrue(verifySkillFrontmatter("no frontmatter", expected) != null)
    }

    @Test
    fun resolvesPathsInsideManifestOnly() {
        val skill = codeReview()
        assertEquals(skill.uri, resolveSkillFileUri(skill, null).getOrThrow())
        assertEquals(skill.uri, resolveSkillFileUri(skill, "SKILL.md").getOrThrow())
        assertEquals(
            "skill://code-review/references/checklist.md",
            resolveSkillFileUri(skill, "./references/checklist.md").getOrThrow(),
        )
        assertEquals(
            "skill://code-review/references/checklist.md",
            resolveSkillFileUri(skill, "skill://code-review/references/checklist.md").getOrThrow(),
        )
        assertTrue(resolveSkillFileUri(skill, "references/../../other/SKILL.md").isFailure)
        assertTrue(resolveSkillFileUri(skill, "/etc/passwd").isFailure)
        assertTrue(resolveSkillFileUri(skill, "skill://other/SKILL.md").isFailure)
        val missing = resolveSkillFileUri(skill, "references/missing.md").exceptionOrNull()!!.message!!
        assertTrue(missing.contains("references/checklist.md"))
    }

    @Test
    fun dynamicSkillsReadUnderRootOnly() {
        val live = parseSkillsListResult(listResult).skills.last()
        assertEquals("skill://live/notes/today.md", resolveSkillFileUri(live, "notes/today.md").getOrThrow())
        assertTrue(resolveSkillFileUri(live, "../code-review/SKILL.md").isFailure)
    }

    @Test
    fun relativePathsListSkillMdFirst() {
        assertEquals(listOf("SKILL.md", "references/checklist.md"), skillRelativePaths(codeReview()))
    }

    @Test
    fun findsResultInSseStream() {
        val lines = sequenceOf(
            ": keep-alive",
            "id: 1",
            "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
            "",
            "data: {\"jsonrpc\":\"2.0\",\"id\":\"req-1\",",
            "data: \"result\":{\"resultType\":\"complete\",\"skills\":[]}}",
            "",
        )
        val events = sseDataEvents(lines).map { Json.parseToJsonElement(it) }
        val result = findJsonRpcResult(events, "req-1")
        assertEquals(2, result!!.size)
    }

    @Test
    fun jsonRpcErrorsAreThrown() {
        val message = Json.parseToJsonElement(
            """{"jsonrpc":"2.0","id":"req-2","error":{"code":-32602,"message":"Unknown skill"}}"""
        )
        val error = runCatching { findJsonRpcResult(sequenceOf(message), "req-2") }.exceptionOrNull()
        assertTrue(error is McpExtensionRequestException)
        assertEquals(-32602L, (error as McpExtensionRequestException).code)
        assertNull(findJsonRpcResult(sequenceOf(message), "other-id"))
    }
}
