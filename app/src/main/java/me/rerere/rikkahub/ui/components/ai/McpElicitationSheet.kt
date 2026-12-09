package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.McpElicitation
import me.rerere.rikkahub.data.ai.mcp.McpElicitationField
import me.rerere.rikkahub.data.ai.mcp.McpElicitationFieldError
import me.rerere.rikkahub.data.ai.mcp.McpElicitationResponse
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildElicitationContent
import me.rerere.rikkahub.data.ai.mcp.initialValue
import me.rerere.rikkahub.data.ai.mcp.validate
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.openUrl
import org.koin.compose.koinInject

/**
 * 全局承载 MCP elicitation：工具调用中途服务器需要用户补充信息时弹出底部表单，一次处理一个。
 * 放在应用根部，这样无论当前在哪个页面，后台进行中的对话都能把请求交给用户。
 */
@Composable
fun McpElicitationHost() {
    val mcpManager = koinInject<McpManager>()
    val pending by mcpManager.pendingElicitations.collectAsStateWithLifecycle()
    val current = pending.firstOrNull() ?: return
    key(current.id) {
        McpElicitationSheet(
            elicitation = current,
            onRespond = { mcpManager.respondElicitation(current.id, it) },
        )
    }
}

@Composable
private fun McpElicitationSheet(
    elicitation: McpElicitation,
    onRespond: (McpElicitationResponse) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = { onRespond(McpElicitationResponse.Cancel) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val mode = elicitation.mode
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = when (mode) {
                        is McpElicitation.Mode.Form ->
                            stringResource(R.string.mcp_elicitation_title, elicitation.serverName)
                        is McpElicitation.Mode.Url ->
                            stringResource(R.string.mcp_elicitation_url_title, elicitation.serverName)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (elicitation.message.isNotBlank()) {
                    Text(
                        text = elicitation.message,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                }
            }
            when (mode) {
                is McpElicitation.Mode.Form -> FormContent(mode.fields, onRespond)
                is McpElicitation.Mode.Url -> UrlContent(mode, onRespond)
            }
        }
    }
}

@Composable
private fun FormContent(
    fields: List<McpElicitationField>,
    onRespond: (McpElicitationResponse) -> Unit,
) {
    val values = remember(fields) {
        mutableStateMapOf<String, Any?>().apply { fields.forEach { put(it.key, it.initialValue()) } }
    }
    // 先让用户填写，点过一次提交之后才显示校验错误
    var showErrors by remember { mutableStateOf(false) }

    if (fields.isNotEmpty()) {
        CardGroup {
            fields.forEach { field -> fieldItem(field, values, showErrors) }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = { onRespond(McpElicitationResponse.Decline) },
            modifier = Modifier.weight(1f),
        ) {
            Text(stringResource(R.string.mcp_elicitation_decline))
        }
        Button(
            onClick = {
                val content = buildElicitationContent(fields, values)
                if (content == null) {
                    showErrors = true
                } else {
                    onRespond(McpElicitationResponse.Accept(content))
                }
            },
            modifier = Modifier.weight(1f),
        ) {
            Text(stringResource(R.string.mcp_elicitation_submit))
        }
    }
}

private fun CardGroupScope.fieldItem(
    field: McpElicitationField,
    values: SnapshotStateMap<String, Any?>,
    showErrors: Boolean,
) {
    val label = if (field.required) "${field.title} *" else field.title
    when (field) {
        is McpElicitationField.Toggle -> switchItem(
            checked = values[field.key] as? Boolean ?: false,
            onCheckedChange = { values[field.key] = it },
            supportingContent = textContent(field.description),
        ) {
            Text(label)
        }

        is McpElicitationField.Text, is McpElicitationField.Number -> formItem {
            val error = field.validate(values[field.key]).takeIf { showErrors }
            val supporting = error?.let { errorText(it) } ?: field.description
            OutlinedTextField(
                value = values[field.key] as? String ?: "",
                onValueChange = { values[field.key] = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(label) },
                supportingText = textContent(supporting),
                isError = error != null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = field.keyboardType()),
            )
        }

        is McpElicitationField.SingleSelect -> formItem(
            headlineContent = { Text(label) },
            supportingContent = supportingOf(field, values, showErrors),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                field.options.forEach { option ->
                    val selected = values[field.key] == option.value
                    FilterChip(
                        selected = selected,
                        onClick = {
                            // 可选字段再次点击取消选择
                            values[field.key] = if (selected && !field.required) null else option.value
                        },
                        label = { Text(option.label) },
                    )
                }
            }
        }

        is McpElicitationField.MultiSelect -> formItem(
            headlineContent = { Text(label) },
            supportingContent = supportingOf(field, values, showErrors),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                field.options.forEach { option ->
                    @Suppress("UNCHECKED_CAST")
                    val selectedValues = values[field.key] as? Set<String> ?: emptySet()
                    val selected = option.value in selectedValues
                    FilterChip(
                        selected = selected,
                        onClick = {
                            values[field.key] =
                                if (selected) selectedValues - option.value else selectedValues + option.value
                        },
                        label = { Text(option.label) },
                    )
                }
            }
        }
    }
}

private fun textContent(text: String?): (@Composable () -> Unit)? {
    if (text == null) return null
    return { Text(text) }
}

private fun supportingOf(
    field: McpElicitationField,
    values: SnapshotStateMap<String, Any?>,
    showErrors: Boolean,
): (@Composable () -> Unit)? {
    if (!showErrors && field.description == null) return null
    return {
        val error = field.validate(values[field.key]).takeIf { showErrors }
        val text = error?.let { errorText(it) } ?: field.description
        if (text != null) {
            Text(
                text = text,
                color = if (error != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

private fun McpElicitationField.keyboardType(): KeyboardType = when (this) {
    is McpElicitationField.Number -> if (integer) KeyboardType.Number else KeyboardType.Decimal
    is McpElicitationField.Text -> when (format) {
        McpElicitationField.Text.Format.EMAIL -> KeyboardType.Email
        McpElicitationField.Text.Format.URI -> KeyboardType.Uri
        else -> KeyboardType.Text
    }

    else -> KeyboardType.Text
}

@Composable
private fun errorText(error: McpElicitationFieldError): String = when (error) {
    McpElicitationFieldError.Required -> stringResource(R.string.mcp_elicitation_error_required)
    is McpElicitationFieldError.MinLength -> stringResource(R.string.mcp_elicitation_error_min_length, error.min)
    is McpElicitationFieldError.MaxLength -> stringResource(R.string.mcp_elicitation_error_max_length, error.max)
    McpElicitationFieldError.InvalidEmail -> stringResource(R.string.mcp_elicitation_error_email)
    McpElicitationFieldError.InvalidUri -> stringResource(R.string.mcp_elicitation_error_uri)
    McpElicitationFieldError.InvalidDate -> stringResource(R.string.mcp_elicitation_error_date)
    McpElicitationFieldError.InvalidDateTime -> stringResource(R.string.mcp_elicitation_error_date_time)
    McpElicitationFieldError.NotInteger -> stringResource(R.string.mcp_elicitation_error_not_integer)
    McpElicitationFieldError.NotNumber -> stringResource(R.string.mcp_elicitation_error_not_number)
    is McpElicitationFieldError.BelowMinimum ->
        stringResource(R.string.mcp_elicitation_error_below_minimum, error.min)

    is McpElicitationFieldError.AboveMaximum ->
        stringResource(R.string.mcp_elicitation_error_above_maximum, error.max)

    is McpElicitationFieldError.MinItems -> stringResource(R.string.mcp_elicitation_error_min_items, error.min)
    is McpElicitationFieldError.MaxItems -> stringResource(R.string.mcp_elicitation_error_max_items, error.max)
}

/**
 * 链接模式：先展示目标域名并取得同意再打开；打开后等用户回来确认完成，
 * 客户端随后重试原请求，由服务器判断外部操作是否真的完成。
 */
@Composable
private fun UrlContent(
    mode: McpElicitation.Mode.Url,
    onRespond: (McpElicitationResponse) -> Unit,
) {
    val context = LocalContext.current
    var opened by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.mcp_elicitation_url_host, mode.host),
                style = MaterialTheme.typography.titleSmallEmphasized,
            )
            Text(
                text = mode.url,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = JetbrainsMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
            )
            if (!mode.url.startsWith("https://", ignoreCase = true)) {
                Text(
                    text = stringResource(R.string.mcp_elicitation_url_insecure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    Text(
        text = stringResource(R.string.mcp_elicitation_url_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!opened) {
            OutlinedButton(
                onClick = { onRespond(McpElicitationResponse.Decline) },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.mcp_elicitation_decline))
            }
            Button(
                onClick = {
                    context.openUrl(mode.url)
                    opened = true
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.mcp_elicitation_open))
            }
        } else {
            OutlinedButton(
                onClick = { onRespond(McpElicitationResponse.Cancel) },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.mcp_elicitation_cancel))
            }
            Button(
                onClick = { onRespond(McpElicitationResponse.Accept(null)) },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.mcp_elicitation_done))
            }
        }
    }
    if (opened) {
        TextButton(
            onClick = { context.openUrl(mode.url) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.mcp_elicitation_reopen))
        }
    }
}
