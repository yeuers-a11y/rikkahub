package me.rerere.rikkahub.data.ai.transformers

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
import org.junit.Test
import java.io.IOException

class WorkspaceReminderTransformerTest {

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
        // 写文件、编辑和后台命令的工具都已经提供, 提示词不能再说没有
        assertTrue(promptWith.contains("workspace_write_file"))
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
}
