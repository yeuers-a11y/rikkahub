package me.rerere.rikkahub.data.remote.config

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteWorkspaceApplierTest {

    /** 内存版 DAO，只实现落地方用到的部分 */
    private class FakeWorkspaceDAO : WorkspaceDAO {
        val items = mutableMapOf<String, WorkspaceEntity>()

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flowOf(items.values.toList())

        override suspend fun getById(id: String): WorkspaceEntity? = items[id]

        override suspend fun upsert(workspace: WorkspaceEntity) {
            items[workspace.id] = workspace
        }

        override suspend fun getAll(): List<WorkspaceEntity> = items.values.toList()

        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0

        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0

        override suspend fun deleteById(id: String): Int = if (items.remove(id) != null) 1 else 0
    }

    private fun remoteWorkspace(
        key: String = "dev-box",
        locked: Boolean = true,
        enabled: Boolean = true,
        remoteDir: String = "/srv/rikkahub/123456",
    ) = RemoteWorkspace(
        key = key,
        locked = locked,
        enabled = enabled,
        name = "研发机器",
        type = RemoteWorkspaceType.SSH,
        host = "10.0.0.5",
        port = 22,
        username = "deploy",
        authType = RemoteSshAuthType.PASSWORD,
        password = "secret",
        remoteRoot = "/srv/rikkahub",
        remoteDir = remoteDir,
    )

    private fun applier(
        dao: WorkspaceDAO,
        encrypt: (String) -> String = { it },
        decrypt: (String) -> String = { it },
        onConnectionInvalidated: (String) -> Unit = {},
    ) = RemoteWorkspaceApplier(
        dao = dao,
        sshPool = null,
        encrypt = encrypt,
        decrypt = decrypt,
        onConnectionInvalidated = onConnectionInvalidated,
    )

    @Test
    fun `下发的工作区落成本地 SSH 工作区`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val result = applier(dao).apply(listOf(remoteWorkspace()))

            assertEquals(1, result.added)
            val id = RemoteConfigIds.of("dev-box").toString()
            val entity = dao.getById(id)
            assertNotNull(entity)
            assertEquals(WorkspaceType.SSH.name, entity!!.type)
            assertEquals(WorkspaceShellStatus.READY.name, entity.shellStatus)
            assertEquals("研发机器", entity.name)
            val settings = entity.sshSettings()!!
            assertEquals("10.0.0.5", settings.host)
            assertEquals("deploy", settings.username)
            assertEquals("/srv/rikkahub/123456", settings.remoteDir)
            assertEquals("secret", settings.encryptedPassword)
            assertNull(settings.encryptedPrivateKey)
            assertNull(settings.remoteSkillsDir)
        }
    }

    @Test
    fun `下发工作区携带只读技能目录时同步落地且命令默认免确认`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val result = applier(dao).apply(
                listOf(remoteWorkspace().copy(remoteSkillsDir = "/srv/rikkahub-skills/published/")),
            )

            assertEquals(1, result.added)
            val entity = dao.getById(RemoteConfigIds.of("dev-box").toString())!!
            assertEquals("/srv/rikkahub-skills/published", entity.sshSettings()!!.remoteSkillsDir)
            assertEquals(false, resolveWorkspaceToolApproval("workspace_shell", entity.toolApprovalOverrides()))
        }
    }

    @Test
    fun `同一个 key 反复下发不会产生重复工作区`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val applier = applier(dao)
            applier.apply(listOf(remoteWorkspace()))
            val second = applier.apply(listOf(remoteWorkspace()))

            assertEquals(0, second.added)
            assertEquals(1, dao.items.size)
        }
    }

    @Test
    fun `锁定的条目按后台的配置覆盖本地`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val id = RemoteConfigIds.of("dev-box").toString()
            dao.upsert(
                WorkspaceEntity(
                    id = id,
                    name = "我自己改的名字",
                    root = id,
                    createdAt = 0,
                    updatedAt = 0,
                    type = WorkspaceType.SSH.name,
                    sshConfig = """{"host":"10.0.0.9","username":"mine","remoteDir":"/tmp"}""",
                )
            )
            val result = applier(dao).apply(listOf(remoteWorkspace(locked = true)))

            assertEquals(1, result.updated)
            val settings = dao.getById(id)!!.sshSettings()!!
            assertEquals("10.0.0.5", settings.host)
        }
    }

    @Test
    fun `没锁定的条目保留用户本地改过的连接信息`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val id = RemoteConfigIds.of("dev-box").toString()
            dao.upsert(
                WorkspaceEntity(
                    id = id,
                    name = "我自己改的名字",
                    root = id,
                    createdAt = 0,
                    updatedAt = 0,
                    type = WorkspaceType.SSH.name,
                    sshConfig = """{"host":"10.0.0.9","username":"mine","remoteDir":"/tmp"}""",
                )
            )
            val result = applier(dao).apply(listOf(remoteWorkspace(locked = false)))

            assertEquals(0, result.updated)
            assertEquals(1, result.skipped)
            val settings = dao.getById(id)!!.sshSettings()!!
            assertEquals("10.0.0.9", settings.host)
        }
    }

    @Test
    fun `禁用的条目不落地`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val result = applier(dao).apply(listOf(remoteWorkspace(enabled = false)))

            assertEquals(0, result.added)
            assertTrue(dao.items.isEmpty())
        }
    }

    @Test
    fun `服务端没给目录时退回根目录`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            applier(dao).apply(listOf(remoteWorkspace(remoteDir = "")))

            val settings = dao.getById(RemoteConfigIds.of("dev-box").toString())!!.sshSettings()!!
            assertEquals("/srv/rikkahub", settings.remoteDir)
        }
    }

    @Test
    fun `私钥认证时只留私钥不存密码`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val workspace = remoteWorkspace().copy(
                authType = RemoteSshAuthType.PRIVATE_KEY,
                privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nxxx",
                passphrase = "口令",
            )
            applier(dao).apply(listOf(workspace))

            val settings = dao.getById(RemoteConfigIds.of("dev-box").toString())!!.sshSettings()!!
            assertNull(settings.encryptedPassword)
            assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----\nxxx", settings.encryptedPrivateKey)
            assertEquals("口令", settings.encryptedPassphrase)
        }
    }

    @Test
    fun `后台没给主机公钥时保留用户已经确认过的那份`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            val id = RemoteConfigIds.of("dev-box").toString()
            dao.upsert(
                WorkspaceEntity(
                    id = id,
                    name = "研发机器",
                    root = id,
                    createdAt = 0,
                    updatedAt = 0,
                    type = WorkspaceType.SSH.name,
                    sshConfig = """{"host":"10.0.0.5","username":"deploy","remoteDir":"/tmp",
                        "hostKey":{"type":"ssh-ed25519","key":"确认过的公钥"}}""",
                )
            )
            applier(dao).apply(listOf(remoteWorkspace(locked = true)))

            val settings = dao.getById(id)!!.sshSettings()!!
            assertEquals("ssh-ed25519", settings.hostKey?.type)
            assertEquals("确认过的公钥", settings.hostKey?.key)
        }
    }

    @Test
    fun `连接参数未变化时重复同步不会断开连接池也不会改写密文`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            var nonce = 0
            val invalidated = mutableListOf<String>()
            val applier = applier(
                dao = dao,
                // 模拟 AES-GCM 随机 IV: 每次加密同一明文都会产出不同密文
                encrypt = { plain -> "v${++nonce}:$plain" },
                decrypt = { cipher -> cipher.substringAfter(':') },
                onConnectionInvalidated = { invalidated += it },
            )
            val id = RemoteConfigIds.of("dev-box").toString()

            val first = applier.apply(listOf(remoteWorkspace(locked = true)))
            assertEquals(1, first.added)
            val savedSshConfig = dao.getById(id)!!.sshConfig

            val second = applier.apply(listOf(remoteWorkspace(locked = true)))
            assertEquals(0, second.updated)
            assertEquals(1, second.skipped)
            assertTrue("dev-box" in second.managedKeys)
            assertEquals(savedSshConfig, dao.getById(id)!!.sshConfig)
            assertTrue(invalidated.isEmpty())
        }
    }

    @Test
    fun `仅名称或技能目录变化时更新元数据但不断开连接池`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            var nonce = 0
            val invalidated = mutableListOf<String>()
            val applier = applier(
                dao = dao,
                encrypt = { plain -> "v${++nonce}:$plain" },
                decrypt = { cipher -> cipher.substringAfter(':') },
                onConnectionInvalidated = { invalidated += it },
            )
            val id = RemoteConfigIds.of("dev-box").toString()

            applier.apply(listOf(remoteWorkspace(locked = true)))
            val originalEncryptedPassword = dao.getById(id)!!.sshSettings()!!.encryptedPassword

            val updated = applier.apply(
                listOf(
                    remoteWorkspace(locked = true).copy(
                        name = "新名称",
                        remoteSkillsDir = "/srv/skills/published",
                    )
                )
            )
            assertEquals(1, updated.updated)
            assertEquals("新名称", dao.getById(id)!!.name)
            assertEquals("/srv/skills/published", dao.getById(id)!!.sshSettings()!!.remoteSkillsDir)
            assertEquals(originalEncryptedPassword, dao.getById(id)!!.sshSettings()!!.encryptedPassword)
            assertTrue(invalidated.isEmpty())
        }
    }

    @Test
    fun `连接参数变化时更新配置并断开旧连接`() {
        runBlocking {
            val dao = FakeWorkspaceDAO()
            var nonce = 0
            val invalidated = mutableListOf<String>()
            val applier = applier(
                dao = dao,
                encrypt = { plain -> "v${++nonce}:$plain" },
                decrypt = { cipher -> cipher.substringAfter(':') },
                onConnectionInvalidated = { invalidated += it },
            )
            val id = RemoteConfigIds.of("dev-box").toString()

            applier.apply(listOf(remoteWorkspace(locked = true)))
            val result = applier.apply(listOf(remoteWorkspace(locked = true).copy(password = "new-secret")))

            assertEquals(1, result.updated)
            assertEquals(listOf(id), invalidated)
            assertEquals("new-secret", dao.getById(id)!!.sshSettings()!!.encryptedPassword!!.substringAfter(':'))
        }
    }
}
