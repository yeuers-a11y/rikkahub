package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

private val InteractionCardShape = RoundedCornerShape(24.dp)
private val InnerShape = RoundedCornerShape(16.dp)

/**
 * 需要用户介入的卡片外框：色调底 + 强调色细描边 + 形状徽标 + 眉标题/主标题。
 */
@Composable
private fun InteractionCardFrame(
    accent: Color,
    accentContainer: Color,
    onAccentContainer: Color,
    icon: ImageVector,
    eyebrow: String,
    title: String,
    modifier: Modifier = Modifier,
    titleLoading: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val opacity = LocalSettings.current.displaySetting.bubbleOpacity
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(InteractionCardShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = opacity))
            .border(BorderStroke(1.dp, accent.copy(alpha = 0.22f)), InteractionCardShape)
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(MaterialShapes.Cookie9Sided.toShape())
                    .background(accentContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = onAccentContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = eyebrow,
                    style = MaterialTheme.typography.labelMedium,
                    color = accent,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.shimmer(isLoading = titleLoading),
                )
            }
        }
        content()
    }
}

/**
 * 等待用户批准的工具调用：参数预览 + 全宽「拒绝 / 允许」按钮，点参数区看完整详情。
 */
@Composable
internal fun ToolApprovalCard(
    tool: UIMessagePart.Tool,
    assistant: Assistant?,
    conversationId: Uuid?,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val renderer = remember(tool.toolName) { ToolUIRegistry.resolve(tool.toolName) }
    val arguments = remember(tool.input) { tool.inputAsJson() }
    val context = remember(tool, assistant, conversationId) {
        ToolUIContext(
            tool = tool,
            arguments = arguments,
            content = null,
            loading = false,
            assistant = assistant,
            conversationId = conversationId,
        )
    }
    val previewEntries = remember(arguments) { buildArgumentPreview(arguments) }
    val haptic = LocalHapticFeedback.current
    var showDetail by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }

    InteractionCardFrame(
        accent = MaterialTheme.colorScheme.tertiary,
        accentContainer = MaterialTheme.colorScheme.tertiaryContainer,
        onAccentContainer = MaterialTheme.colorScheme.onTertiaryContainer,
        icon = renderer.icon(context),
        eyebrow = "需要你的批准",
        title = renderer.title(context),
        modifier = modifier,
    ) {
        // 参数预览：只列顶层字段，长值截断；点按查看完整参数
        Surface(
            onClick = { showDetail = true },
            shape = InnerShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (previewEntries.isEmpty()) {
                    Text(
                        text = "无参数",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    previewEntries.forEach { (key, value) ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = key,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetbrainsMono),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                            Text(
                                text = value,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "查看完整参数",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Icon(
                        imageVector = HugeIcons.ArrowRight01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        if (onToolApproval != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { showDenyDialog = true },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.chat_message_tool_deny))
                }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        onToolApproval(tool.toolCallId, true, "")
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = HugeIcons.Tick01,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.chat_message_tool_approve))
                }
            }
        }
    }

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(tool.toolCallId, false, reason)
            },
        )
    }

    if (showDetail) {
        ModalBottomSheet(
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
            onDismissRequest = { showDetail = false },
        ) {
            renderer.Preview(context = context, onDismissRequest = { showDetail = false })
        }
    }
}

private fun buildArgumentPreview(arguments: JsonElement): List<Pair<String, String>> {
    val obj = arguments as? JsonObject ?: return emptyList()
    return obj.entries.take(4).map { (key, value) ->
        val text = when (value) {
            is JsonPrimitive -> value.contentOrNull ?: "null"
            JsonNull -> "null"
            is JsonArray -> if (value.all { it is JsonPrimitive }) {
                value.joinToString(", ") { (it as JsonPrimitive).contentOrNull ?: "null" }
            } else {
                value.toString()
            }
            is JsonObject -> value.toString()
        }
        key to text.take(240)
    }
}

private data class AskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
    val selectionType: String = "text", // "text" | "single" | "multi"
)

/**
 * ask_user 询问卡片：整行可点的选项（单选圆点 / 多选方框）+ 自由补充输入 + 全宽提交；
 * 回答后收成问答回顾。
 */
@Composable
internal fun AskUserCard(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val isPending = tool.isPending
    val answeredState = tool.approvalState as? ToolApprovalState.Answered
    val arguments = remember(tool.input) { tool.inputAsJson() }
    val questions = remember(arguments) {
        runCatching {
            arguments.jsonObject["questions"]?.jsonArray?.map { q ->
                val obj = q.jsonObject
                AskUserQuestion(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    question = obj["question"]?.jsonPrimitive?.contentOrNull ?: "",
                    options = obj["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull ?: "text",
                )
            } ?: emptyList()
        }.getOrElse { emptyList() }
    }
    val answeredMap = remember(answeredState) {
        answeredState?.let { state ->
            runCatching {
                JsonInstant.parseToJsonElement(state.answer).jsonObject["answers"]?.jsonObject
            }.getOrNull()
        }
    }

    // 选中的选项与自由输入分开记录，选项不再被灌进输入框
    val selected = remember { mutableStateMapOf<String, Set<String>>() }
    val custom = remember { mutableStateMapOf<String, String>() }

    fun answerOf(q: AskUserQuestion): String {
        val picked = selected[q.id].orEmpty()
        val typed = custom[q.id].orEmpty().trim()
        return when (q.selectionType) {
            "multi" -> (picked.toList() + listOfNotNull(typed.takeIf { it.isNotBlank() })).joinToString(", ")
            else -> typed.ifBlank { picked.firstOrNull().orEmpty() }
        }
    }

    val title = when {
        questions.size == 1 -> questions.first().question
        questions.size > 1 -> stringResource(R.string.chat_message_tool_ask_questions, questions.size)
        else -> "..."
    }
    val eyebrow = when {
        answeredState != null -> "已回答"
        tool.approvalState is ToolApprovalState.Denied -> "已跳过"
        else -> "需要你的回答"
    }
    val answered = answeredState != null

    InteractionCardFrame(
        accent = if (answered) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
        accentContainer = if (answered) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer,
        onAccentContainer = if (answered) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimaryContainer,
        icon = if (answered) HugeIcons.Tick01 else HugeIcons.BubbleChatQuestion,
        eyebrow = eyebrow,
        title = title,
        titleLoading = loading && !isPending && !answered,
        modifier = modifier,
    ) {
        val interactive = isPending && onToolAnswer != null
        questions.forEachIndexed { index, q ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // 只有一个问题时问题已作为标题展示，这里不重复
                if (questions.size > 1) {
                    Text(
                        text = "${index + 1}. ${q.question}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                when {
                    interactive -> {
                        val multi = q.selectionType == "multi"
                        if (q.options.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                q.options.forEach { option ->
                                    val picked = selected[q.id].orEmpty()
                                    val isSelected = option in picked && (multi || custom[q.id].isNullOrBlank())
                                    AskOptionRow(
                                        text = option,
                                        selected = isSelected,
                                        multi = multi,
                                        onClick = {
                                            if (multi) {
                                                selected[q.id] = if (option in picked) picked - option else picked + option
                                            } else {
                                                selected[q.id] = setOf(option)
                                                custom[q.id] = ""
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = custom[q.id].orEmpty(),
                            onValueChange = {
                                custom[q.id] = it
                                if (!multi && it.isNotBlank()) selected[q.id] = emptySet()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = InnerShape,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            placeholder = {
                                Text(
                                    text = if (q.options.isEmpty()) "输入你的回答" else "或者自己写…",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            minLines = 1,
                            maxLines = 4,
                        )
                    }

                    answered -> {
                        val answerText = answeredMap?.get(q.id)?.jsonPrimitive?.contentOrNull
                            ?: answeredState.answer
                        Row(
                            modifier = Modifier
                                .clip(InnerShape)
                                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Tick01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = answerText.ifBlank { "（未填写）" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
        }

        if (interactive) {
            val canSubmit = questions.isNotEmpty() && questions.all { answerOf(it).isNotBlank() }
            Button(
                onClick = {
                    val payload = buildJsonObject {
                        put(
                            "answers",
                            buildJsonObject {
                                questions.forEach { q -> put(q.id, JsonPrimitive(answerOf(q))) }
                            },
                        )
                    }
                    onToolAnswer(tool.toolCallId, payload.toString())
                },
                enabled = canSubmit,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = HugeIcons.Tick01,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.chat_message_tool_submit))
            }
        }
    }
}

/**
 * 整行可点的选项：左侧单选圆点 / 多选方框，选中后底色与指示器平滑过渡。
 */
@Composable
private fun AskOptionRow(
    text: String,
    selected: Boolean,
    multi: Boolean,
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val container by animateColorAsState(
        targetValue = if (selected) colorScheme.secondaryContainer else colorScheme.surfaceContainer,
        animationSpec = motion.fastEffectsSpec(),
        label = "AskOptionContainer",
    )
    val indicatorColor by animateColorAsState(
        targetValue = if (selected) colorScheme.primary else Color.Transparent,
        animationSpec = motion.fastEffectsSpec(),
        label = "AskOptionIndicator",
    )
    val indicatorShape = if (multi) RoundedCornerShape(6.dp) else CircleShape
    Surface(
        onClick = onClick,
        shape = InnerShape,
        color = container,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(indicatorShape)
                    .background(indicatorColor)
                    .border(
                        width = 1.5.dp,
                        color = if (selected) colorScheme.primary else colorScheme.outline,
                        shape = indicatorShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                AnimatedContent(
                    targetState = selected,
                    transitionSpec = {
                        (fadeIn() + scaleIn(initialScale = 0.4f)) togetherWith
                            (fadeOut() + scaleOut(targetScale = 0.4f))
                    },
                    label = "AskOptionTick",
                ) { isSelected ->
                    if (isSelected) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            tint = colorScheme.onPrimary,
                            modifier = Modifier.size(13.dp),
                        )
                    } else {
                        Spacer(Modifier.size(13.dp))
                    }
                }
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) colorScheme.onSecondaryContainer else colorScheme.onSurface,
            )
        }
    }
}
