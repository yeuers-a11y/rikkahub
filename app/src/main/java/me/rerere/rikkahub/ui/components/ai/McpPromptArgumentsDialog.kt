package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.ai.mcp.McpPrompt

/** 填写 MCP 提示词模板的参数；必填项没填时不能确认，空着的选填项不发送 */
@Composable
fun McpPromptArgumentsDialog(
    prompt: McpPrompt,
    serverName: String,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, String>) -> Unit,
) {
    val values = remember(prompt) { mutableStateMapOf<String, String>() }
    val canConfirm = prompt.arguments.all { !it.required || !values[it.name].isNullOrBlank() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(prompt.displayName) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = listOfNotNull(serverName.takeIf { it.isNotBlank() }, prompt.description)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                prompt.arguments.forEach { argument ->
                    OutlinedTextField(
                        value = values[argument.name].orEmpty(),
                        onValueChange = { values[argument.name] = it },
                        label = { Text(if (argument.required) "${argument.displayName} *" else argument.displayName) },
                        supportingText = argument.description?.let { description -> { Text(description) } },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 4,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        prompt.arguments
                            .mapNotNull { argument ->
                                values[argument.name]?.trim()?.takeIf { it.isNotEmpty() }?.let { argument.name to it }
                            }
                            .toMap()
                    )
                },
                enabled = canConfirm,
            ) {
                Text("填入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
