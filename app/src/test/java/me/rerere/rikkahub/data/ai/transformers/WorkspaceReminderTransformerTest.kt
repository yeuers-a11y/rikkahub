package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceReminderTransformerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `os-release should prefer pretty name`() {
        val content = """
            NAME="Alpine Linux"
            ID=alpine
            VERSION_ID=3.24.1
            PRETTY_NAME="Alpine Linux v3.24"
            HOME_URL="https://alpinelinux.org/"
        """.trimIndent()
        assertEquals("Alpine Linux v3.24", parseOsReleaseName(content))
    }

    @Test
    fun `os-release should fall back to name and version`() {
        val content = """
            # comment
            NAME='Ubuntu'
            VERSION_ID="24.04"
        """.trimIndent()
        assertEquals("Ubuntu 24.04", parseOsReleaseName(content))
    }

    @Test
    fun `os-release without name should return null`() {
        assertNull(parseOsReleaseName("ID=unknown\nnot a key value line\n"))
    }

    @Test
    fun `os-release name should be sanitized and truncated`() {
        val name = parseOsReleaseName("PRETTY_NAME=\"Distro\u0007 ${"x".repeat(200)}\"")!!
        assertEquals(80, name.length)
        assertEquals("Distro x", name.take(8))
    }

    @Test
    fun `workspace agents prompt bounds large files and keeps a read hint`() {
        val content = buildString {
            append("START_RULE\n")
            append("a".repeat(30_000))
            append("\nMIDDLE_RULE\n")
            append("b".repeat(30_000))
            append("\nEND_RULE")
        }
        val prompt = formatWorkspaceAgentsPrompt(
            instructions = listOf("/workspace/AGENTS.md" to content),
            maxTotalChars = 4_096,
        )
        val bounded = prompt
            .substringAfter("AGENTS.md source: /workspace/AGENTS.md\n")
            .substringBefore("\n</workspace_instructions>")

        assertTrue(bounded.length <= 4_096)
        assertTrue(bounded.contains("START_RULE"))
        assertTrue(bounded.contains("END_RULE"))
        assertFalse(bounded.contains("MIDDLE_RULE"))
        assertTrue(bounded.contains("AGENTS.md truncated: ${content.length} chars total"))
        assertTrue(bounded.contains("workspace_read_file(path=\"/workspace/AGENTS.md\")"))
        assertEquals("", formatWorkspaceAgentsPrompt(emptyList()))
    }

    @Test
    fun `workspace agents prompt keeps identical content once and lists all sources`() {
        val shared = "SAME_RULE"
        val prompt = formatWorkspaceAgentsPrompt(
            instructions = listOf(
                "/workspace/AGENTS.md" to shared,
                "/workspace/subdir/AGENTS.md" to shared,
                "/root/.agents/AGENTS.md" to "OTHER_RULE",
            ),
        )

        assertEquals(1, Regex("SAME_RULE").findAll(prompt).count())
        assertTrue(prompt.contains("AGENTS.md sources: /workspace/AGENTS.md, /workspace/subdir/AGENTS.md"))
        assertTrue(prompt.contains("AGENTS.md source: /root/.agents/AGENTS.md"))
    }

    @Test
    fun `remote environment should be loaded once per config`() = runTest {
        val cache = RemoteEnvironmentCache()
        var loads = 0
        val load = suspend { RemoteEnvironment("/bin/bash", "Debian ${++loads}") }

        assertEquals("Debian 1", cache.get("w", "config-a", load).getOrThrow().distro)
        assertEquals("Debian 1", cache.get("w", "config-a", load).getOrThrow().distro)
        // 连接配置改了, 可能已经换了一台机器
        assertEquals("Debian 2", cache.get("w", "config-b", load).getOrThrow().distro)
        assertEquals(2, loads)
    }

    @Test
    fun `remote failure should be reused until it expires`() = runTest {
        var now = 0L
        val cache = RemoteEnvironmentCache(failureTtlMillis = 60_000, now = { now })
        var loads = 0
        val failing = suspend {
            loads++
            throw IOException("unreachable")
        }

        assertTrue(cache.get("w", "config", failing).isFailure)
        now = 59_999
        assertTrue(cache.get("w", "config", failing).isFailure)
        assertEquals(1, loads)

        now = 60_000
        val recovered = cache.get("w", "config") { RemoteEnvironment("/bin/sh", null) }
        assertEquals("/bin/sh", recovered.getOrThrow().shell)
    }

    @Test
    fun `workspace dynamic prompt keeps stable segments before cwd for prefix caching`() {
        val existingDynamic = "CODE_MODE_ENV\n\n<runtime_state>state</runtime_state>"
        val agentsPrompt = "\n\n<workspace_instructions>\nFollow rules.\n</workspace_instructions>"
        val workspaceEnvironment = "<workspace>\nWorkspace details.\n</workspace>"

        val first = appendWorkspaceDynamicPrompt(
            existingDynamic,
            composeLocalWorkspaceDynamicPrompt(
                baseEnvironment = workspaceEnvironment,
                agentsPrompt = agentsPrompt,
                cwd = "src/main",
            ),
        )
        val second = appendWorkspaceDynamicPrompt(
            existingDynamic,
            composeLocalWorkspaceDynamicPrompt(
                baseEnvironment = workspaceEnvironment,
                agentsPrompt = agentsPrompt,
                cwd = "src/test",
            ),
        )

        assertTrue(first.startsWith(existingDynamic))
        assertTrue(first.startsWith("$existingDynamic\n\n<workspace_instructions>"))
        assertEquals(first.substringBefore("- CWD:"), second.substringBefore("- CWD:"))
        assertTrue(first.indexOf("<workspace_instructions>") < first.indexOf("- CWD:"))
        assertTrue(first.endsWith("</workspace>"))
    }

    @Test
    fun `ssh workspace prompt includes read-only shared skills dir when configured`() {
        val withSkills = WorkspaceEntity(
            id = "ws-1",
            name = "远程工作区",
            root = "ws-1",
            createdAt = 0L,
            updatedAt = 0L,
            type = WorkspaceType.SSH.name,
            sshConfig = JsonInstant.encodeToString(
                SshWorkspaceSettings(
                    host = "43.138.178.174",
                    username = "rikkahub",
                    remoteDir = "/srv/rikkahub/892355",
                    remoteSkillsDir = "/srv/rikkahub-skills/files",
                )
            ),
        )
        val layout = WorkspaceLayout(
            workspaceDir = "/srv/rikkahub/892355",
            writableRoots = listOf("/srv/rikkahub/892355"),
        )
        val promptWith = buildSshWorkspacePrompt(
            workspace = withSkills,
            layout = layout,
            shell = "/bin/bash",
            distro = "Debian 13",
        )
        assertTrue(promptWith.contains("/srv/rikkahub-skills/files/<skill-name>/"))
        assertTrue(promptWith.contains("READ-ONLY"))
        assertTrue(promptWith.contains("/srv/rikkahub/892355/uploads/"))
        assertTrue(promptWith.contains("workspace_send_file"))
        // 工具级说明由顶层 schema 提供, 提示词只保留使用约束, 且不能再说没有写文件能力
        assertTrue(promptWith.contains("workspace_edit_file"))
        assertTrue(promptWith.contains("run_in_background"))
        assertFalse(promptWith.contains("no file write"))

        val withoutSkills = withSkills.copy(
            sshConfig = JsonInstant.encodeToString(
                SshWorkspaceSettings(
                    host = "43.138.178.174",
                    username = "rikkahub",
                    remoteDir = "/srv/rikkahub/892355",
                )
            ),
        )
        val promptWithout = buildSshWorkspacePrompt(
            workspace = withoutSkills,
            layout = layout,
            shell = "/bin/bash",
            distro = "Debian 13",
        )
        assertFalse(promptWithout.contains("Shared skills are available"))
    }

    @Test
    fun `remote environment cache deduplicates concurrent loads and serves persisted snapshot on cold start`() =
        runBlocking {
            val cacheFile = tempFolder.newFile("remote_env.json")
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cache1 = RemoteEnvironmentCache(cacheFile = cacheFile, scope = scope1)
                val gate = CompletableDeferred<Unit>()
                val loads = AtomicInteger(0)
                val load: suspend () -> RemoteEnvironment = {
                    loads.incrementAndGet()
                    gate.await()
                    RemoteEnvironment("/bin/bash", "Ubuntu 24.04")
                }

                val first = async { cache1.get("ws-1", "cfg-1", load) }
                val second = async { cache1.get("ws-1", "cfg-1", load) }
                gate.complete(Unit)

                assertEquals("Ubuntu 24.04", first.await().getOrThrow().distro)
                assertEquals("Ubuntu 24.04", second.await().getOrThrow().distro)
                assertEquals(1, loads.get())
            } finally {
                scope1.cancel()
            }

            // 模拟冷启动新实例：立刻命中磁盘快照返回，同时后台静默刷新
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val refreshStarted = CompletableDeferred<Unit>()
                val refreshGate = CompletableDeferred<Unit>()
                val refreshedDone = CompletableDeferred<Unit>()
                val cache2 = RemoteEnvironmentCache(cacheFile = cacheFile, scope = scope2)

                val instant = cache2.get("ws-1", "cfg-1") {
                    refreshStarted.complete(Unit)
                    refreshGate.await()
                    RemoteEnvironment("/bin/zsh", "Ubuntu 24.04.1").also { refreshedDone.complete(Unit) }
                }
                // 不等待 refreshGate 也已立即返回上次持久化的结果
                assertEquals("/bin/bash", instant.getOrThrow().shell)
                refreshStarted.await()
                refreshGate.complete(Unit)
                refreshedDone.await()
            } finally {
                scope2.cancel()
            }
        }
}
