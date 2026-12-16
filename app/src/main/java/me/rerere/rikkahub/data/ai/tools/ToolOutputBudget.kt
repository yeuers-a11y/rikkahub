package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart

internal const val MAX_STEP_TOOL_OUTPUT_CHARS = 64 * 1024
internal const val MAX_DISPLAYED_TOOL_QUERY_CHARS = 160
private val DISPLAYED_TOOL_QUERY_WHITESPACE = Regex("\\s+")

/** 模型已经知道自己的输入，结果里回显查询词时只需保留足以辨认请求的短标签。 */
internal fun normalizeDisplayedToolQuery(
    raw: String,
    maxChars: Int = MAX_DISPLAYED_TOOL_QUERY_CHARS,
): String {
    if (maxChars <= 0) return ""
    val normalized = raw.trim().replace(DISPLAYED_TOOL_QUERY_WHITESPACE, " ")
    if (normalized.length <= maxChars) return normalized
    return normalized.take(maxChars - 1).trimEnd() + "…"
}

/**
 * 单个模型步骤内所有工具输出的共享文本预算。
 *
 * 每步开始时按工具调用数预留等额基础份额，某个工具用得少时结余分给同一步的其他工具；
 * 预留发生在工具输出写回会话之前，因此不会通过修改请求副本破坏前缀缓存。
 */
class StepToolOutputBudget internal constructor(
    maxChars: Int = MAX_STEP_TOOL_OUTPUT_CHARS,
) {
    private val budgetChars = maxChars.coerceAtLeast(0)
    private val lock = Any()
    private var availableChars = budgetChars
    private var remainingSlots = 0
    private var fairShareChars = 0

    internal data class Reservation(val allowanceChars: Int)

    internal fun beginStep(toolCallCount: Int) {
        val calls = toolCallCount.coerceAtLeast(0)
        synchronized(lock) {
            availableChars = budgetChars
            remainingSlots = calls
            fairShareChars = if (calls > 0) budgetChars / calls else 0
        }
    }

    internal fun reserve(requestedChars: Int): Reservation = synchronized(lock) {
        val requested = requestedChars.coerceAtLeast(0)
        if (remainingSlots == 0) {
            val allowance = minOf(requested, availableChars)
            availableChars -= allowance
            return Reservation(allowance)
        }

        remainingSlots--
        val reservedForFuture = remainingSlots.toLong() * fairShareChars
        val spare = (availableChars.toLong() - reservedForFuture - fairShareChars)
            .coerceAtLeast(0L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val allowance = minOf(requested, fairShareChars + spare)
        availableChars -= allowance
        Reservation(allowance)
    }

    internal fun commit(reservation: Reservation, actualChars: Int) {
        val used = actualChars.coerceIn(0, reservation.allowanceChars)
        synchronized(lock) {
            availableChars += reservation.allowanceChars - used
        }
    }
}

/**
 * 本步预算已经用完时替换正文的短标记。不计入预算：空正文会让模型以为工具什么也没返回，
 * 一句话的代价远小于模型因此误判后重复调用。
 */
internal fun stepBudgetExhaustedMarker(originalChars: Int): String =
    "[Output omitted: this step's tool output budget is used up ($originalChars chars not shown). " +
        "Call the tool again in a later step if you need the result.]"

internal suspend fun applyStepToolOutputBudget(
    budget: StepToolOutputBudget,
    output: List<UIMessagePart>,
    fitOutput: suspend (maxChars: Int) -> List<UIMessagePart>,
): List<UIMessagePart> {
    val originalChars = toolOutputTextChars(output)
    val reservation = budget.reserve(originalChars)
    val allowed = reservation.allowanceChars
    if (allowed <= 0 && originalChars > 0) {
        budget.commit(reservation, 0)
        val metadata = output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { it.metadata }
        return listOf(UIMessagePart.Text(text = stepBudgetExhaustedMarker(originalChars), metadata = metadata)) +
            output.filterNot { it is UIMessagePart.Text }
    }
    val processed = when {
        allowed <= 0 -> stripTextForZeroBudget(output)
        else -> fitOutput(allowed)
    }
    val bounded = if (toolOutputTextChars(processed) <= allowed) {
        processed
    } else {
        boundToolOutputToChars(processed, allowed)
    }
    budget.commit(reservation, toolOutputTextChars(bounded))
    return bounded
}

internal fun toolOutputTextChars(output: List<UIMessagePart>): Int {
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    if (textParts.isEmpty()) return 0
    var total = 0L
    textParts.forEachIndexed { index, part ->
        if (index > 0) total++
        total += part.text.length
    }
    return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun boundToolOutputToChars(
    output: List<UIMessagePart>,
    maxChars: Int,
): List<UIMessagePart> {
    val nonTextParts = output.filterNot { it is UIMessagePart.Text }
    if (maxChars <= 0) return stripTextForZeroBudget(output)

    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    if (textParts.isEmpty()) return output
    val fullText = if (textParts.size == 1) textParts.single().text else textParts.joinToString("\n") { it.text }
    if (fullText.length <= maxChars) return output

    val parsedJson = parseJsonContainer(fullText)
    val boundedText = if (parsedJson != null) {
        truncateStructuredJson(parsedJson, originalChars = fullText.length, maxChars = maxChars)
    } else {
        truncatePlainTextToFit(fullText, maxChars)
    }
    val metadata = textParts.firstNotNullOfOrNull { it.metadata }
    return listOf(UIMessagePart.Text(text = boundedText.take(maxChars), metadata = metadata)) + nonTextParts
}

internal fun stripTextForZeroBudget(output: List<UIMessagePart>): List<UIMessagePart> {
    val nonTextParts = output.filterNot { it is UIMessagePart.Text }
    val textMetadata = output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { it.metadata }
    return when {
        nonTextParts.isNotEmpty() -> {
            if (textMetadata != null) {
                listOf(UIMessagePart.Text(text = "", metadata = textMetadata)) + nonTextParts
            } else {
                nonTextParts
            }
        }
        output.isEmpty() -> nonTextParts
        // AgentLoop 会把空输出列表替换成 "(no output)"，保留空文本 part 避免额外占用预算
        else -> listOf(UIMessagePart.Text(text = "", metadata = textMetadata))
    }
}

private fun truncatePlainTextToFit(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    if (maxChars <= 0) return ""

    var headChars = maxChars * 3 / 4
    val tailChars = maxChars - headChars
    var omitted = text.length - headChars - tailChars
    var marker = "\n[truncated $omitted chars]\n"
    if (headChars + tailChars + marker.length > maxChars) {
        headChars = (headChars - (headChars + tailChars + marker.length - maxChars)).coerceAtLeast(0)
        omitted = text.length - headChars - tailChars
        marker = "\n[truncated $omitted chars]\n"
    }
    if (headChars <= 0 && tailChars + marker.length > maxChars) return text.take(maxChars)
    val result = text.take(headChars) + marker + text.takeLast(tailChars)
    return if (result.length <= maxChars) result else text.take(maxChars)
}
