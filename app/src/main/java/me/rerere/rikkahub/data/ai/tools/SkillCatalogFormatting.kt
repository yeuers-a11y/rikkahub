package me.rerere.rikkahub.data.ai.tools

private val SKILL_CATALOG_WHITESPACE = Regex("\\s+")

internal fun formatSkillCatalogEntry(
    name: String,
    description: String,
    maxDescriptionChars: Int,
    server: String? = null,
    indent: String = "  ",
): String {
    val normalized = description.trim().replace(SKILL_CATALOG_WHITESPACE, " ")
    val preview = if (maxDescriptionChars <= 0 || normalized.isEmpty()) {
        ""
    } else if (normalized.length <= maxDescriptionChars) {
        normalized
    } else {
        normalized.take(maxDescriptionChars).trimEnd() + "…"
    }
    val serverAttribute = server?.let { " server=\"${it.escapeXmlAttribute()}\"" }.orEmpty()
    return "$indent<skill$serverAttribute name=\"${name.escapeXmlAttribute()}\">${preview.escapeXml()}</skill>"
}

internal fun String.escapeXmlAttribute(): String = escapeXml().replace("\"", "&quot;")

/**
 * 在多个分组间轮转取前 [limit] 项，避免目录预算不足时总是截掉排在后面的服务器。
 * 输入分组和组内顺序必须已经稳定排序，输出才可用于 Prompt Cache 前缀。
 */
internal fun <T> selectRoundRobinSkillEntries(
    groups: List<List<T>>,
    limit: Int,
): List<T> {
    if (limit <= 0) return emptyList()
    val availableGroups = groups.filter { it.isNotEmpty() }
    val total = availableGroups.sumOf { it.size }
    val result = ArrayList<T>(minOf(limit, total))
    var index = 0
    while (result.size < limit) {
        var added = false
        for (group in availableGroups) {
            if (index < group.size && result.size < limit) {
                result += group[index]
                added = true
            }
        }
        if (!added) break
        index++
    }
    return result
}
