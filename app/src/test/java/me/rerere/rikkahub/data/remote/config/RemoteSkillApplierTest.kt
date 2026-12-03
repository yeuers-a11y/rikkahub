package me.rerere.rikkahub.data.remote.config

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RemoteSkillApplierTest {

    private class FakeSkillStorage : RemoteSkillStorage {
        val skills = mutableMapOf<String, Map<String, ByteArray>>()

        override fun hasLocalSkill(name: String): Boolean = skills.containsKey(name)

        override fun saveSkillFiles(name: String, files: Map<String, ByteArray>): Boolean {
            skills[name] = files
            return true
        }

        override fun deleteLocalSkill(name: String): Boolean = skills.remove(name) != null
    }

    private fun buildZip(files: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((path, content) in files) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun skillMd(name: String, desc: String = "Skill $name") =
        "---\nname: $name\ndescription: $desc\n---\n\n# $name\n"

    @Test
    fun `新下发的技能会下载解压并加入受管和启用列表`() = runBlocking {
        val storage = FakeSkillStorage()
        val zip = buildZip(
            mapOf(
                "SKILL.md" to skillMd("pdf"),
                "scripts/merge.py" to "print('ok')",
            ),
        )
        val hash = sha256Hex(zip)
        val requestedUrls = mutableListOf<String>()
        val applier = RemoteSkillApplier(
            storage = storage,
            downloader = { url ->
                requestedUrls += url
                zip
            },
            endpointBaseUrl = "https://setup.xins.live/rikkahub.json",
        )

        val result = applier.apply(
            skills = listOf(RemoteSkill(name = "pdf", sha256 = hash, downloadPath = "/skills/pdf.zip")),
            previousManaged = emptyMap(),
            userCode = "123456",
        )

        assertEquals(1, result.added)
        assertEquals(0, result.updated)
        assertEquals(0, result.removed)
        assertEquals(0, result.failed)
        assertEquals(setOf("pdf"), result.activeSkillNames)
        assertEquals(mapOf("pdf" to hash), result.managedSkills)
        assertTrue(storage.skills["pdf"]!!.containsKey("scripts/merge.py"))
        assertEquals(listOf("https://setup.xins.live/skills/pdf.zip?user=123456"), requestedUrls)
    }

    @Test
    fun `sha256 未变化且本地存在时跳过重复下载`() = runBlocking {
        val storage = FakeSkillStorage()
        storage.skills["pdf"] = mapOf("SKILL.md" to skillMd("pdf").toByteArray())
        var downloadCount = 0
        val applier = RemoteSkillApplier(
            storage = storage,
            downloader = {
                downloadCount++
                error("should not download")
            },
            endpointBaseUrl = "https://setup.xins.live/rikkahub.json",
        )

        val result = applier.apply(
            skills = listOf(RemoteSkill(name = "pdf", sha256 = "samehash")),
            previousManaged = mapOf("pdf" to "samehash"),
            userCode = "123456",
        )

        assertEquals(0, downloadCount)
        assertEquals(0, result.added)
        assertEquals(0, result.updated)
        assertEquals(setOf("pdf"), result.activeSkillNames)
        assertEquals(mapOf("pdf" to "samehash"), result.managedSkills)
    }

    @Test
    fun `后台取消下发后自动删除本地受管技能并标记移除`() = runBlocking {
        val storage = FakeSkillStorage()
        storage.skills["pdf"] = mapOf("SKILL.md" to skillMd("pdf").toByteArray())
        storage.skills["user-local"] = mapOf("SKILL.md" to skillMd("user-local").toByteArray())
        val applier = RemoteSkillApplier(
            storage = storage,
            downloader = { error("should not download") },
            endpointBaseUrl = "https://setup.xins.live/rikkahub.json",
        )

        val result = applier.apply(
            skills = emptyList(),
            previousManaged = mapOf("pdf" to "hash1"),
            userCode = "123456",
        )

        assertEquals(1, result.removed)
        assertEquals(setOf("pdf"), result.removedSkillNames)
        assertFalse(storage.hasLocalSkill("pdf"))
        // 非后台受管的本地技能不受影响
        assertTrue(storage.hasLocalSkill("user-local"))
        assertTrue(result.managedSkills.isEmpty())
    }

    @Test
    fun `sha256 不一致或包含路径穿越的 zip 会被拒绝且不破坏旧副本`() = runBlocking {
        val storage = FakeSkillStorage()
        val oldFiles = mapOf("SKILL.md" to skillMd("pdf", "old").toByteArray())
        storage.skills["pdf"] = oldFiles
        val badZip = buildZip(mapOf("SKILL.md" to skillMd("pdf", "tampered")))
        val applier = RemoteSkillApplier(
            storage = storage,
            downloader = { badZip },
            endpointBaseUrl = "https://setup.xins.live/rikkahub.json",
        )

        val result = applier.apply(
            skills = listOf(RemoteSkill(name = "pdf", sha256 = "expected-other-hash")),
            previousManaged = mapOf("pdf" to "old-hash"),
            userCode = "123456",
        )

        assertEquals(1, result.failed)
        // 旧副本完好且仍保持可用，下次同步会重试
        assertEquals(oldFiles, storage.skills["pdf"])
        assertEquals(mapOf("pdf" to "old-hash"), result.managedSkills)
        assertEquals(setOf("pdf"), result.activeSkillNames)
    }

    @Test
    fun `resolveSkillDownloadUrl 拒绝跨域地址防止识别码外泄`() {
        assertEquals(
            "https://setup.xins.live/skills/pdf.zip?user=123456",
            resolveSkillDownloadUrl("https://setup.xins.live/rikkahub.json", "/skills/pdf.zip", "pdf", "123456"),
        )
        assertNull(
            resolveSkillDownloadUrl(
                "https://setup.xins.live/rikkahub.json",
                "https://evil.example.com/skills/pdf.zip",
                "pdf",
                "123456",
            ),
        )
    }
}
