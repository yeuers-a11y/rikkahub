package me.rerere.rikkahub.ui.components.message

import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap

/**
 * 按对象身份缓存由消息内容推导出来的展示数据。
 *
 * 消息的 parts 列表是不可变的，内容没变时一直是同一个实例。LazyColumn 里的消息滑出屏幕后
 * remember 的结果就丢了，再滑回来要重新解析工具输出的 JSON、扫描正文里的路径，这些都在主线程上，
 * 用身份做键缓存下来，滑回来时直接复用。比较只用 ===，不会去逐项比较大段文本。
 */
internal class IdentityLruCache<V : Any>(maxSize: Int) {
    private class IdentityKey(val ref: Any, val extra: Any?) {
        override fun hashCode(): Int = System.identityHashCode(ref) * 31 + (extra?.hashCode() ?: 0)

        override fun equals(other: Any?): Boolean =
            other is IdentityKey && other.ref === ref && other.extra == extra
    }

    private val cache = LruCache<IdentityKey, V>(maxSize)

    fun getOrPut(ref: Any, extra: Any? = null, compute: () -> V): V {
        val key = IdentityKey(ref, extra)
        cache.get(key)?.let { return it }
        val value = compute()
        cache.put(key, value)
        return value
    }
}

internal object MessageRenderCache {
    /** parts -> 分组后的展示块 */
    val groupedParts = IdentityLruCache<List<MessagePartBlock>>(maxSize = 256)

    /** parts + 工作区目录 -> 正文里提到的工作区文件 */
    val fallbackWorkspaceFiles = IdentityLruCache<List<String>>(maxSize = 256)

    /** 工作区 id -> 工作区目录，查过一次后再组合时直接给出初始值，不用先按空目录算一遍 */
    val workspaceDirs = ConcurrentHashMap<String, String>()
}
