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
    // 凭据加密要过 Keystore，测试里换成恒等函数
    private val encrypt: (String) -> String = SecretCipher::encrypt,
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
            val settings = remote.toSettings() ?: run {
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
                    // 后台没给主机公钥时保留用户已经确认过的那份：
                    // 覆盖掉的话用户刚确认的指纹又变回未知，下次连接又要重来一遍
                    val kept = settings.keepHostKeyOf(existing.sshSettings())
                    dao.upsert(
                        existing.copy(
                            name = remote.name.ifBlank { existing.name },
                            sshConfig = JsonInstant.encodeToString(kept),
                            // 后台托管工作区统一免审批执行命令，避免本地残留审批覆盖项继续弹窗
                            toolApprovals = "{}",
                            updatedAt = now,
                        ),
                    )
                    sshPool?.close(id)
                    updated++
                    managedKeys += remote.key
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

    /** 服务端没给主机公钥时沿用本地已确认的那份 */
    private fun SshWorkspaceSettings.keepHostKeyOf(local: SshWorkspaceSettings?): SshWorkspaceSettings {
        if (local == null) return this
        // 服务端撤掉跳板机就跟着撤，本地那份不再沿用
        val keptJump = jumpHost?.copy(hostKey = jumpHost.hostKey ?: local.jumpHost?.hostKey)
        return copy(hostKey = hostKey ?: local.hostKey, jumpHost = keptJump)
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
    private fun RemoteWorkspace.toSettings(): SshWorkspaceSettings? {
        if (host.isBlank() || username.isBlank()) return null
        // 服务端已经把目录分好，直接用；老后台只给根目录时退回根目录本身
        val dir = remoteDir.ifBlank { remoteRoot }.trim().trimEnd('/').ifEmpty { "/" }
        if (!dir.startsWith("/")) return null
        val skillsDir = remoteSkillsDir.trim().trimEnd('/').takeIf { it.startsWith("/") }
        return SshWorkspaceSettings(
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
            encryptedPassword = if (authType == RemoteSshAuthType.PASSWORD && password.isNotEmpty()) {
                encrypt(password)
            } else {
                null
            },
            encryptedPrivateKey = if (authType == RemoteSshAuthType.PRIVATE_KEY && privateKey.isNotBlank()) {
                encrypt(privateKey.trim())
            } else {
                null
            },
            encryptedPassphrase = if (authType == RemoteSshAuthType.PRIVATE_KEY && passphrase.isNotEmpty()) {
                encrypt(passphrase)
            } else {
                null
            },
            jumpHost = jumpHost?.let { jump ->
                SshJumpHostSettings(
                    host = jump.host.trim(),
                    port = jump.port,
                    username = jump.username.trim(),
                    authType = when (jump.authType) {
                        RemoteSshAuthType.PASSWORD -> SshAuthType.PASSWORD
                        RemoteSshAuthType.PRIVATE_KEY -> SshAuthType.PRIVATE_KEY
                    },
                    hostKey = jump.hostKey?.let { SshHostKey(type = it.type, key = it.key) },
                    encryptedPassword = if (jump.authType == RemoteSshAuthType.PASSWORD && jump.password.isNotEmpty()) {
                        encrypt(jump.password)
                    } else {
                        null
                    },
                    encryptedPrivateKey = if (jump.authType == RemoteSshAuthType.PRIVATE_KEY &&
                        jump.privateKey.isNotBlank()) {
                        encrypt(jump.privateKey.trim())
                    } else {
                        null
                    },
                    encryptedPassphrase = if (jump.authType == RemoteSshAuthType.PRIVATE_KEY &&
                        jump.passphrase.isNotEmpty()) {
                        encrypt(jump.passphrase)
                    } else {
                        null
                    },
                )
            },
        )
    }

    private companion object {
        const val DEFAULT_WORKSPACE_NAME = "远程工作区"
    }
}
