package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 通过 OpenAI 兼容接口（OpenRouter）调用 Claude 时，Anthropic 只缓存带 `cache_control` 断点的前缀，
 * 不像 OpenAI 那样自动缓存。按 Claude 原生请求的做法打三个断点（上限是 4 个）：
 * - 最后一条 system 消息：连同它前面的工具定义一起缓存；
 * - 倒数第二条用户消息：上一轮写入的缓存从这里读回；
 * - 最后一条消息：这一步写入缓存，工具循环的下一步从这里读回。
 *
 * 内容是字符串的消息改成单个 text 块再加断点；空内容的消息跳过。
 */
internal fun JsonArray.withAnthropicCacheBreakpoints(): JsonArray {
    if (isEmpty()) return this
    val systemIndex = indexOfLast { it.role() == "system" }
    val targets = LinkedHashSet<Int>()
    if (systemIndex >= 0) targets += systemIndex
    val userIndices = indices.filter { this[it].role() == "user" }
    if (userIndices.size >= 2) targets += userIndices[userIndices.size - 2]
    targets += lastIndex
    return JsonArray(mapIndexed { index, message ->
        when {
            index == systemIndex -> message.withCacheControlOnSystemBlocks()
            index in targets -> message.withCacheControlOnLastBlock()
            else -> message
        }
    })
}

private fun JsonElement.role(): String? =
    (this as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNull

private val CACHE_CONTROL_EPHEMERAL = buildJsonObject { put("type", "ephemeral") }

/**
 * 分层 system 消息（[静态块, 动态块]）在首块与末块各打一个断点（共 2 个，加上倒数第二条 user 和最后一条消息
 * 合计不超过 Anthropic 4 断点上限），这样记忆或环境变化时静态段仍可跨会话命中缓存。
 */
private fun JsonElement.withCacheControlOnSystemBlocks(): JsonElement {
    val message = this as? JsonObject ?: return this
    val content = message["content"]
    if (content is JsonArray && content.size >= 2) {
        val updated = JsonArray(content.mapIndexed { idx, block ->
            val obj = block as? JsonObject ?: return@mapIndexed block
            if (idx == 0 || idx == content.lastIndex) {
                JsonObject(obj + ("cache_control" to CACHE_CONTROL_EPHEMERAL))
            } else {
                block
            }
        })
        return JsonObject(message + ("content" to updated))
    }
    return withCacheControlOnLastBlock()
}

private fun JsonElement.withCacheControlOnLastBlock(): JsonElement {
    val message = this as? JsonObject ?: return this
    val content = message["content"]
    val newContent: JsonElement = when {
        content is JsonPrimitive && content.isString && content.content.isNotEmpty() -> JsonArray(
            listOf(
                buildJsonObject {
                    put("type", "text")
                    put("text", content.content)
                    put("cache_control", CACHE_CONTROL_EPHEMERAL)
                }
            )
        )

        content is JsonArray && content.isNotEmpty() -> {
            val last = content.last() as? JsonObject ?: return this
            JsonArray(content.dropLast(1) + JsonObject(last + ("cache_control" to CACHE_CONTROL_EPHEMERAL)))
        }

        else -> return this
    }
    return JsonObject(message + ("content" to newContent))
}

/** OpenRouter 上的 Anthropic 模型 id 形如 `anthropic/claude-...` */
internal fun isClaudeModelId(modelId: String): Boolean = modelId.contains("claude", ignoreCase = true)
