package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * 记录当前进程内刚刚用 [Uuid.random] 生成、尚未落库也未写入过草稿的新会话 ID。
 *
 * - 冷启动默认新建会话或点击“新对话”时，可据此跳过必定为空的数据库查询和草稿文件读取，避免首屏与首条消息等待冷库打开。
 * - 仅保存在内存中：一旦会话落库或保存了非空草稿即移除；若进程被系统杀死后由 SavedState 恢复，集合为空，仍正常走数据库与草稿恢复。
 */
object FreshConversationRegistry {
    private val freshIds = ConcurrentHashMap.newKeySet<Uuid>()

    fun mint(): Uuid = Uuid.random().also(freshIds::add)

    fun isFresh(id: Uuid): Boolean = id in freshIds

    fun unmark(id: Uuid) {
        freshIds.remove(id)
    }
}
