package me.rerere.rikkahub.ui.pages.share.handler

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.ImportedChatFile
import kotlin.uuid.Uuid

data class ShareImportState(
    val importing: Boolean = false,
    val importedFiles: List<ImportedChatFile> = emptyList(),
    val unsupportedNames: List<String> = emptyList(),
    val failedCount: Int = 0,
)

class ShareHandlerVM(
    text: String,
    streamUris: List<String>,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
) : ViewModel() {
    val shareText: String = text
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    private val _importState = MutableStateFlow(ShareImportState(importing = streamUris.isNotEmpty()))
    val importState: StateFlow<ShareImportState> = _importState.asStateFlow()

    init {
        if (streamUris.isNotEmpty()) {
            importIncomingFiles(streamUris)
        }
    }

    /**
     * 进入分享页后立即把外部 `content://` URI 持久化拷贝到应用附件目录，
     * 避免切页或系统收回临时读权限导致后续聊天页读不到文件。
     */
    private fun importIncomingFiles(streamUris: List<String>) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val parsedUris = streamUris.mapNotNull { raw ->
                    raw.takeIf { it.isNotBlank() }?.let { runCatching { it.toUri() }.getOrNull() }
                }
                val supported = mutableListOf<android.net.Uri>()
                val unsupported = mutableListOf<String>()
                parsedUris.forEach { uri ->
                    val name = filesManager.getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                    val mime = filesManager.getFileMimeType(uri)
                    if (classifyIncomingAttachment(name, mime) == IncomingAttachmentKind.UNSUPPORTED) {
                        unsupported += name
                    } else {
                        supported += uri
                    }
                }
                val imported = if (supported.isNotEmpty()) {
                    filesManager.importChatFiles(supported)
                } else {
                    emptyList()
                }
                ShareImportState(
                    importing = false,
                    importedFiles = imported,
                    unsupportedNames = unsupported,
                    failedCount = (supported.size - imported.size).coerceAtLeast(0),
                )
            }
            _importState.value = result
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        settingsStore.selectAssistant(assistantId)
    }
}
