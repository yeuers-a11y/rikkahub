package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillPaths

// 与 Agent Skills 规范的 description 上限一致
private const val MAX_SKILL_DESCRIPTION_LENGTH = 1024

private const val SKILL_CATALOG_BUDGET_CHARS = 8 * 1024

private val SKILL_DESCRIPTION_TIERS = listOf(MAX_SKILL_DESCRIPTION_LENGTH, 512, 256, 128, 64, 32, 0)

fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
): List<Tool> {
    // 按名称升序输出，保证 <available_skills> 字节级稳定，不因文件系统目录顺序破坏 Prompt Cache
    val available = allSkills.filter { it.name in enabledSkills }.sortedBy { it.name }
    if (available.isEmpty()) return emptyList()

    return listOf(
        Tool(
            name = "use_skill",
            // 只读，同一批里可以和其他只读调用并发执行
            concurrencySafe = { true },
            description = """
                Load and apply a skill matching <available_skills>.
            """.trimIndent(),
            systemPrompt = { _, _ -> buildSkillCatalogPrompt(available) },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "Skill name from <available_skills>")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional path in skill dir; omit for SKILL.md. Use only Markdown-linked paths (never guess)."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                val name = it.jsonObject["name"]?.jsonPrimitive?.content
                    ?: error("name is required")
                // 模型可能照抄系统提示中转义后的名称，两种形式都接受
                val skill = available.firstOrNull { skill -> skill.name == name || skill.name.escapeXml() == name }
                    ?: error("Skill '$name' is not available. Available skills: ${available.joinToString { it.name }}")
                val path = it.jsonObject["path"]?.jsonPrimitive?.content
                val content = if (path.isNullOrBlank()) {
                    require(skill.skillFile.exists()) { "Skill '$name' not found" }
                    SkillFrontmatterParser.extractBody(skill.skillFile.readText())
                } else {
                    val target = SkillPaths.resolveSkillFile(skill.skillDir, path)
                        ?: error("Path '$path' is outside the skill directory")
                    require(target.exists()) { "File '$path' not found in skill '$name'" }
                    target.readText()
                }
                listOf(UIMessagePart.Text(content))
            }
        )
    )
}

internal fun buildSkillCatalogPrompt(available: List<SkillMetadata>): String {
    fun render(
        entries: List<SkillMetadata>,
        descriptionLimit: Int,
        budgetCapped: Boolean = false,
    ): String = buildString {
        appendLine("**Skills** — load with `use_skill`:")
        appendLine("<available_skills>")
        entries.forEach { skill ->
            // 技能可能来自第三方导入，转义并限长，防止 name/description 闭合标签注入任意系统提示
            appendLine(
                formatSkillCatalogEntry(
                    name = skill.name,
                    description = skill.description,
                    maxDescriptionChars = descriptionLimit,
                )
            )
        }
        append("</available_skills>")
        appendLine()
        val omitted = available.size - entries.size
        if (omitted > 0) {
            appendLine("($omitted more skills omitted to fit the prompt budget.)")
        }
        if (budgetCapped) {
            appendLine("Catalog capped to fit context; reduce enabled skills if more are needed.")
        }
        if (descriptionLimit < MAX_SKILL_DESCRIPTION_LENGTH) {
            appendLine("Descriptions shortened to fit; load a skill for full instructions.")
        }
    }

    var prompt = render(available, MAX_SKILL_DESCRIPTION_LENGTH)
    if (prompt.length > SKILL_CATALOG_BUDGET_CHARS) {
        for (tier in SKILL_DESCRIPTION_TIERS.drop(1)) {
            prompt = render(available, tier)
            if (prompt.length <= SKILL_CATALOG_BUDGET_CHARS) break
        }
    }
    if (prompt.length > SKILL_CATALOG_BUDGET_CHARS) {
        for (count in available.size - 1 downTo 0) {
            val candidate = render(
                entries = available.take(count),
                descriptionLimit = SKILL_DESCRIPTION_TIERS.last(),
                budgetCapped = true,
            )
            if (candidate.length <= SKILL_CATALOG_BUDGET_CHARS) {
                prompt = candidate
                break
            }
        }
    }
    return prompt
}

internal fun String.escapeXml(): String = buildString(length) {
    for (c in this@escapeXml) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}
