package me.rerere.rikkahub.ui.pages.memory

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.remote.config.managesRemoteItem
import me.rerere.rikkahub.data.repository.MemoryRepository
import kotlin.uuid.Uuid

private const val TAG = "AssistantMemoryVM"

/** 助手记忆页：查看、整理、删除记忆，以及改助手上的记忆开关 */
class AssistantMemoryVM(
    id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    /** 助手由后台强制管理时，用户改不动 */
    private val managedByRemote: StateFlow<Boolean> = settingsStore
        .settingsFlow
        .map { settings -> settings.remoteConfigManagedKeys.managesRemoteItem(assistantId) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = Assistant()
        )

    val memories = assistant
        .flatMapLatest { currentAssistant ->
            memoryRepository.getFilesFlow(memoryIdOf(currentAssistant))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    val memoryConsolidation: StateFlow<MemoryConsolidationStatus> = assistant
        .flatMapLatest { currentAssistant ->
            memoryConsolidationScheduler.statusOf(memoryIdOf(currentAssistant))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = MemoryConsolidationStatus()
        )

    fun update(assistant: Assistant) {
        viewModelScope.launch {
            // 后台强制管理的助手不接受用户修改：改了也会在下次同步时被覆盖回去
            if (managedByRemote.value) {
                Log.w(TAG, "Assistant $assistantId is managed by remote config, ignoring update")
                return@launch
            }
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants.map {
                    if (it.id == assistant.id) assistant else it
                })
            }
        }
    }

    // 助手还没加载出来时 assistant 是个占位对象，记忆库要按页面拿到的 assistantId 来定位
    private fun memoryIdOf(assistant: Assistant) = if (assistant.useGlobalMemory) {
        MemoryRepository.GLOBAL_MEMORY_ID
    } else {
        assistantId.toString()
    }

    /** 当前助手读写的记忆库 */
    val memoryId: String get() = memoryIdOf(assistant.value)

    /** 整理所有待整理的对话，并把整个记忆库清理一遍 */
    fun organizeMemory() {
        memoryConsolidationScheduler.organize(memoryId)
    }

    fun deleteMemory(memory: MemoryFile) {
        viewModelScope.launch {
            memoryRepository.deleteFile(memoryIdOf(assistant.value), memory.path)
        }
    }
}
