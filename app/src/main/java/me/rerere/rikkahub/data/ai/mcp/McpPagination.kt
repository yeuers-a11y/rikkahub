package me.rerere.rikkahub.data.ai.mcp

/** 分页列表最多翻这么多页，防止服务器反复返回新游标导致死循环 */
internal const val MCP_MAX_LIST_PAGES = 50

/**
 * 按 MCP 的游标分页把列表取全：[fetchPage] 传入上一页的 nextCursor（首页为 null），返回本页条目和下一页游标。
 * 游标为空、重复或超过 [maxPages] 页时停止。
 */
internal suspend fun <T> collectAllPages(
    maxPages: Int = MCP_MAX_LIST_PAGES,
    fetchPage: suspend (cursor: String?) -> Pair<List<T>, String?>,
): List<T> {
    val items = mutableListOf<T>()
    val seenCursors = HashSet<String>()
    var cursor: String? = null
    repeat(maxPages) {
        val (page, next) = fetchPage(cursor)
        items += page
        cursor = next?.takeIf { it.isNotEmpty() && seenCursors.add(it) } ?: return items
    }
    return items
}
