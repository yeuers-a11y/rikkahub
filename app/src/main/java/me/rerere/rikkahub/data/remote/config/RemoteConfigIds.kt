package me.rerere.rikkahub.data.remote.config

import java.util.UUID
import kotlin.uuid.Uuid

/**
 * 把后台的业务 key 映射成稳定的 UUID。
 *
 * 后台用可读的 key（"company-gateway"）标识配置项，客户端内部用 UUID。映射必须稳定：
 * 同一个 key 每次算出的 UUID 一样，重复下发才不会产生重复条目，助手引用 MCP 服务也不会断。
 */
object RemoteConfigIds {
    private const val NAMESPACE = "rikkahub:remote-config:"

    fun of(key: String): Uuid {
        val name = NAMESPACE + key
        return Uuid.parse(UUID.nameUUIDFromBytes(name.toByteArray()).toString())
    }

    /** 提供商下的模型用 "providerKey/modelKey" 定位，跨提供商不会撞 id */
    fun modelOf(providerKey: String, modelKey: String): Uuid = of("$providerKey/$modelKey")
}

/**
 * 这批受后台管理的 key 里是否包含 id 对应的条目。
 *
 * 受管的条目由后台统一维护，界面上要提示用户并禁止修改。
 */
fun Set<String>.managesRemoteItem(id: Uuid): Boolean = any { RemoteConfigIds.of(it) == id }

