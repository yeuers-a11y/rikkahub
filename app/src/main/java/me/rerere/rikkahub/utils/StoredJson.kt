package me.rerere.rikkahub.utils

// 逐处还原最多试这么多处，正常的消息里不会有更多
private const val MAX_SINGLE_REPAIRS = 16

/** 从数据库读出来的 JSON 的解析结果；[repaired] 是还原过的文本，原文就能解析时为 null */
internal class StoredJson<T>(val value: T, val repaired: String?)

/**
 * 解析从数据库读出来的 JSON。解析失败时尝试还原被 SQLite 吞掉的引号和反斜杠（见 [replaceLoneSurrogates]），
 * 还原不了返回 null，由调用方决定跳过还是用默认值：一条坏数据不能让会话打不开。
 */
internal inline fun <reified T : Any> decodeStoredJson(text: String): StoredJson<T>? {
    decodeJsonOrNull<T>(text)?.let { return StoredJson(it, repaired = null) }
    return sqliteMergeRepairs(text).firstNotNullOfOrNull { candidate ->
        decodeJsonOrNull<T>(candidate)?.let { StoredJson(it, repaired = candidate) }
    }
}

// SerializationException 是 IllegalArgumentException 的子类；Uuid、日期等字段格式不对时抛的是后者
internal inline fun <reified T : Any> decodeJsonOrNull(text: String): T? = try {
    JsonInstant.decodeFromString<T>(text)
} catch (_: IllegalArgumentException) {
    null
}

/**
 * 依次给出可能的还原结果。一条消息通常只坏一处，先逐处单独还原：
 * 正常的 🐢 👜 也落在同样的码位上，全部拆开会把它们弄坏，所以放到最后。
 */
internal fun sqliteMergeRepairs(text: String): Sequence<String> = sequence {
    var tried = 0
    var i = 0
    while (i < text.length - 1 && tried < MAX_SINGLE_REPAIRS) {
        if (text[i].isHighSurrogate() && text[i + 1].isLowSurrogate()) {
            val pair = text.substring(i, i + 2)
            val split = pair.splitSqliteMergedSurrogates()
            if (split != pair) {
                tried++
                yield(text.replaceRange(i, i + 2, split))
            }
            i++
        }
        i++
    }
    val all = text.splitSqliteMergedSurrogates()
    if (all != text) yield(all)
}
