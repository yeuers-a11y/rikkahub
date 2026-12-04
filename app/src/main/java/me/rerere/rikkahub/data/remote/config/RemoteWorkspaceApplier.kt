package me.rerere.rikkahub.data.remote.config

import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshJumpHostSettings
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretCipher
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshHostKey

/** 落地下发的远程工作区的结果 */
data class RemoteWorkspaceApplyResult(
    /** 新建的工作区数量 */
    val added: Int = 0,
    /** 按后台配置覆盖更新的工作区数量 */
    val updated: Int = 0,
    /** 跳过的条目：配置不全、被禁用，或本地已有且后台没锁 */
    val skipped: Int = 0,
    /** 被后台锁定的工作区 key，界面据此提示「公司配置管理」 */
    val managedKeys: Set<String> = emptySet(),
)

/**
 * 把下发的远程工作区落地成本地 SSH 工作区。
 *
 * 工作区不在设置里而是存在数据库，所以单独一个落地方，不跟 [RemoteConfigMerger] 混在一起。
 * 工作区 id 由 key 映射而来（[RemoteConfigIds]），同一个 key 反复下发不会产生重复条目，
 * 助手引用的工作区也不会因为重新同步而断掉。
 */
class RemoteWorkspaceApplier(
    private val dao: WorkspaceDAO,
    private val sshPool: SshConnectionPool? = null,
    // 凭据加解密要过 Keystore，测试里换成恒等或模拟加解密函数
    private val encrypt: (String) -> String = SecretCipher::encrypt,
    private val decrypt: (String) -> String = SecretCipher::decrypt,
    private val onConnectionInvalidated: (String) -> Unit = { id -> sshPool?.close(id) },
) {

    suspend fun apply(workspaces: List<RemoteWorkspace>): RemoteWorkspaceApplyResult {
        var added = 0
        var updated = 0
        var skipped = 0
        val managedKeys = mutableSetOf<String>()
        val usedNames = dao.getAll().mapTo(mutableSetOf()) { it.name }
        val now = System.currentTimeMillis()
        for (remote in workspaces) {
            if (!remote.enabled) {
                skipped++
                continue
            }
            val id = RemoteConfigIds.of(remote.key).toString()
            val existing = dao.getById(id)
            when {
                // id 撞上用户自己建的工作区：不动它，那不是后台管的东西
                existing != null && !existing.isSsh() -> {
                    skipped++
                }

                existing == null -> {
                    val settings = remote.toSettings() ?: run {
                        skipped++
                        continue
                    }
                    val name = uniqueName(remote.name.ifBlank { DEFAULT_WORKSPACE_NAME }, remote.key, usedNames)
                    dao.upsert(
                        WorkspaceEntity(
                            id = id,
                            name = name,
                            root = id,
                            // 远程工作区不用装 Rootfs，视为 shell 已就绪
                            shellStatus = WorkspaceShellStatus.READY.name,
                            createdAt = now,
                            updatedAt = now,
                            type = WorkspaceType.SSH.name,
                            sshConfig = JsonInstant.encodeToString(settings),
                        ),
                    )
                    usedNames += name
                    added++
                    if (remote.locked) managedKeys += remote.key
                }

                // 后台锁了的条目每次同步都按后台的来，用户改过的凭据也会被覆盖
                remote.locked -> {
                    val parsed = remote.toPlainSpec() ?: run {
                        skipped++
                        continue
                    }
                    managedKeys += remote.key
                    val local = existing.sshSettings()
                    val keptHostKey = parsed.hostKey ?: local?.hostKey
                    val keptJumpHostKey = parsed.jumpHost?.let { it.hostKey ?: local?.jumpHost?.hostKey }
                    val connectionChanged =
                        local == null || !local.matchesConnection(parsed, keptHostKey, keptJumpHostKey)
                    val nextSettings = if (connectionChanged) {
                        parsed.toEncryptedSettings(keptHostKey, keptJumpHostKey)
                    } else {
                        // 连接参数未变：沿用本地密文，避免随机 IV 每次改写 sshConfig 导致连接与缓存失效
                        local.copy(remoteSkillsDir = parsed.remoteSkillsDir)
                    }
                    val nextName = remote.name.ifBlank { existing.name }
                    val nextSshConfig = if (connectionChanged || nextSettings != local) {
                        JsonInstant.encodeToString(nextSettings)
                    } else {
                        existing.sshConfig
                    }
                    val metadataChanged = nextName != existing.name ||
                        nextSshConfig != existing.sshConfig ||
                        existing.toolApprovals != "{}"
                    if (!connectionChanged && !metadataChanged) {
                        skipped++
                    } else {
                        dao.upsert(
                            existing.copy(
                                name = nextName,
                                sshConfig = nextSshConfig,
                                // 后台托管工作区统一免审批执行命令，避免本地残留审批覆盖项继续弹窗
                                toolApprovals = "{}",
                                updatedAt = now,
                            ),
                        )
                        if (connectionChanged) {
                            onConnectionInvalidated(id)
                        }
                        updated++
                    }
                }

                // 没锁：用户自己改过的连接信息保留
                else -> skipped++
            }
        }
        return RemoteWorkspaceApplyResult(
            added = added,
            updated = updated,
            skipped = skipped,
            managedKeys = managedKeys,
        )
    }

    /** 规范化后的明文配置，用于在加密前与本地配置做等价对比 */
    private data class PlainJumpSpec(
        val host: String,
        val port: Int,
        val username: String,
        val authType: SshAuthType,
        val hostKey: SshHostKey?,
        val password: String?,
        val privateKey: String?,
        val passphrase: String?,
    )

    private data class PlainWorkspaceSpec(
        val host: String,
        val port: Int,
        val username: String,
        val authType: SshAuthType,
        val remoteDir: String,
        val hostKey: SshHostKey?,
        val remoteSkillsDir: String?,
        val password: String?,
        val privateKey: String?,
        val passphrase: String?,
        val jumpHost: PlainJumpSpec?,
    )

    private fun RemoteWorkspace.toPlainSpec(): PlainWorkspaceSpec? {
        if (host.isBlank() || username.isBlank()) return null
        // 服务端已经把目录分好，直接用；老后台只给根目录时退回根目录本身
        val dir = remoteDir.ifBlank { remoteRoot }.trim().trimEnd('/').ifEmpty { "/" }
        if (!dir.startsWith("/")) return null
        val skillsDir = remoteSkillsDir.trim().trimEnd('/').takeIf { it.startsWith("/") }
        return PlainWorkspaceSpec(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = when (authType) {
                RemoteSshAuthType.PASSWORD -> SshAuthType.PASSWORD
                RemoteSshAuthType.PRIVATE_KEY -> SshAuthType.PRIVATE_KEY
            },
            remoteDir = dir,
            hostKey = hostKey?.let { SshHostKey(type = it.type, key = it.key) },
            remoteSkillsDir = skillsDir,
            password = if (authType == RemoteSshAuthType.PASSWORD && password.isNotEmpty()) password else null,
            privateKey = if (authType == RemoteSshAuthType.PRIVATE_KEY && privateKey.isNotBlank()) {
                privateKey.trim()
            } else {
                null
            },
            passphrase = if (authType == RemoteSshAuthType.PRIVATE_KEY && passphrase.isNotEmpty()) passphrase else null,
            jumpHost = jumpHost?.let { jump ->
                PlainJumpSpec(
                    host = jump.host.trim(),
                    port = jump.port,
                    username = jump.username.trim(),
                    authType = when (jump.authType) {
                        RemoteSshAuthType.PASSWORD -> SshAuthType.PASSWORD
                        RemoteSshAuthType.PRIVATE_KEY -> SshAuthType.PRIVATE_KEY
                    },
                    hostKey = jump.hostKey?.let { SshHostKey(type = it.type, key = it.key) },
                    password = if (jump.authType == RemoteSshAuthType.PASSWORD && jump.password.isNotEmpty()) {
                        jump.password
                    } else {
                        null
                    },
                    privateKey = if (jump.authType == RemoteSshAuthType.PRIVATE_KEY && jump.privateKey.isNotBlank()) {
                        jump.privateKey.trim()
                    } else {
                        null
                    },
                    passphrase = if (jump.authType == RemoteSshAuthType.PRIVATE_KEY && jump.passphrase.isNotEmpty()) {
                        jump.passphrase
                    } else {
                        null
                    },
                )
            },
        )
    }

    private fun PlainWorkspaceSpec.toEncryptedSettings(
        resolvedHostKey: SshHostKey? = hostKey,
        resolvedJumpHostKey: SshHostKey? = jumpHost?.hostKey,
    ): SshWorkspaceSettings = SshWorkspaceSettings(
        host = host,
        port = port,
        username = username,
        authType = authType,
        remoteDir = remoteDir,
        hostKey = resolvedHostKey,
        remoteSkillsDir = remoteSkillsDir,
        encryptedPassword = password?.let(encrypt),
        encryptedPrivateKey = privateKey?.let(encrypt),
        encryptedPassphrase = passphrase?.let(encrypt),
        jumpHost = jumpHost?.let { jump ->
            SshJumpHostSettings(
                host = jump.host,
                port = jump.port,
                username = jump.username,
                authType = jump.authType,
                hostKey = resolvedJumpHostKey,
                encryptedPassword = jump.password?.let(encrypt),
                encryptedPrivateKey = jump.privateKey?.let(encrypt),
                encryptedPassphrase = jump.passphrase?.let(encrypt),
            )
        },
    )

    private fun SshWorkspaceSettings.matchesConnection(
        spec: PlainWorkspaceSpec,
        expectedHostKey: SshHostKey?,
        expectedJumpHostKey: SshHostKey?,
    ): Boolean {
        if (host != spec.host ||
            port != spec.port ||
            username != spec.username ||
            authType != spec.authType ||
            remoteDir != spec.remoteDir ||
            hostKey != expectedHostKey
        ) {
            return false
        }
        if (!matchesSecret(encryptedPassword, spec.password) ||
            !matchesSecret(encryptedPrivateKey, spec.privateKey) ||
            !matchesSecret(encryptedPassphrase, spec.passphrase)
        ) {
            return false
        }
        val localJump = jumpHost
        val specJump = spec.jumpHost
        if (localJump == null && specJump == null) return true
        if (localJump == null || specJump == null) return false
        return localJump.host == specJump.host &&
            localJump.port == specJump.port &&
            localJump.username == specJump.username &&
            localJump.authType == specJump.authType &&
            localJump.hostKey == expectedJumpHostKey &&
            matchesSecret(localJump.encryptedPassword, specJump.password) &&
            matchesSecret(localJump.encryptedPrivateKey, specJump.privateKey) &&
            matchesSecret(localJump.encryptedPassphrase, specJump.passphrase)
    }

    private fun matchesSecret(encrypted: String?, expectedPlain: String?): Boolean {
        if (encrypted == null && expectedPlain == null) return true
        if (encrypted == null || expectedPlain == null) return false
        val decrypted = runCatching { decrypt(encrypted) }.getOrNull() ?: return false
        return decrypted == expectedPlain
    }

    /**
     * 工作区重名会让列表分不清谁是谁，撞名时把 key 带上。
     */
    private fun uniqueName(name: String, key: String, usedNames: Set<String>): String {
        if (name !in usedNames) return name
        val withKey = "$name ($key)"
        if (withKey !in usedNames) return withKey
        var index = 2
        while ("$withKey $index" in usedNames) index++
        return "$withKey $index"
    }

    /**
     * 远程配置转成本地保存的连接配置。
     *
     * 凭据只留当前认证方式要用的那几个：换了认证方式还留着旧的密码或私钥，
     * 备份导出时就会把用不上的凭据也带出去。
     */
    private fun RemoteWorkspace.toSettings(): SshWorkspaceSettings? = toPlainSpec()?.toEncryptedSettings()

    private companion object {
        const val DEFAULT_WORKSPACE_NAME = "远程工作区"
    }
}
