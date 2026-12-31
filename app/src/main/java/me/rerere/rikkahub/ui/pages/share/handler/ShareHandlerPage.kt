package me.rerere.rikkahub.ui.pages.share.handler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.ImportedChatFile
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.toast.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun ShareHandlerPage(text: String, streamUris: List<String>) {
    val vm: ShareHandlerVM = koinViewModel(parameters = { parametersOf(text, streamUris) })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val importState by vm.importState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    var autoHandled by remember { mutableStateOf(false) }

    LaunchedEffect(importState.importing, importState.unsupportedNames, importState.failedCount) {
        if (importState.importing) return@LaunchedEffect
        if (importState.unsupportedNames.isNotEmpty()) {
            toaster.show(
                "已跳过不支持的文件：${importState.unsupportedNames.take(2).joinToString("、")}",
                type = ToastType.Error,
            )
        } else if (importState.failedCount > 0) {
            toaster.show("有 ${importState.failedCount} 个文件读取失败", type = ToastType.Error)
        }
    }

    // 只有一个助手（自维护分支最常见场景）时无需停在选助手中间页，导入完成后直接进聊天页
    LaunchedEffect(settings.init, settings.assistants.size, importState.importing) {
        if (autoHandled || settings.init || importState.importing) return@LaunchedEffect
        val hasPayload = vm.shareText.isNotBlank() || importState.importedFiles.isNotEmpty()
        if (!hasPayload) {
            autoHandled = true
            navController.popBackStack()
            return@LaunchedEffect
        }
        if (settings.assistants.size <= 1) {
            autoHandled = true
            settings.assistants.singleOrNull()?.let { vm.updateAssistant(it.id) }
            navigateToChatPage(
                navigator = navController,
                initText = vm.shareText.takeIf { it.isNotBlank() }?.base64Encode(),
                initFiles = importState.importedFiles.map { it.uri },
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.share_handler_page_title))
                }
            )
        }
    ) { innerPadding ->
        if (importState.importing || settings.init || settings.assistants.size <= 1) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = if (importState.importing) "正在接收文件…" else "正在打开对话…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                SharePreviewCard(
                    text = vm.shareText,
                    files = importState.importedFiles,
                )
            }

            items(settings.assistants, key = { it.id }) { assistant ->
                Surface(
                    onClick = {
                        scope.launch {
                            vm.updateAssistant(assistant.id)
                            navigateToChatPage(
                                navigator = navController,
                                initText = vm.shareText.takeIf { it.isNotBlank() }?.base64Encode(),
                                initFiles = importState.importedFiles.map { it.uri },
                            )
                        }
                    },
                    tonalElevation = 4.dp,
                    shape = MaterialTheme.shapes.medium
                ) {
                    ListItem(
                        headlineContent = {
                            Text(
                                text = assistant.name.ifEmpty {
                                    stringResource(R.string.assistant_page_default_assistant)
                                },
                                maxLines = 1
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SharePreviewCard(
    text: String,
    files: List<ImportedChatFile>,
) {
    val images = remember(files) {
        files.filter { classifyIncomingAttachment(it.displayName, it.mimeType) == IncomingAttachmentKind.IMAGE }
    }
    val documents = remember(files) {
        files.filter { classifyIncomingAttachment(it.displayName, it.mimeType) != IncomingAttachmentKind.IMAGE }
    }
    Card {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (text.isNotBlank()) {
                Text(
                    text = text,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (images.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    images.take(6).forEach { image ->
                        AsyncImage(
                            model = image.uri,
                            contentDescription = image.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(76.dp)
                                .clip(RoundedCornerShape(12.dp)),
                        )
                    }
                    if (images.size > 6) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.size(76.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "+${images.size - 6}",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        }
                    }
                }
            }

            if (documents.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    documents.forEach { file ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            androidx.compose.foundation.layout.Row(
                                modifier = Modifier
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .height(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.File02,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = file.displayName,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 220.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
