package me.rerere.rikkahub.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** 页面要停留这么久才算数：应用回到前台时，会先闪过上次停留的会话，再跳到要打开的那个 */
internal val PRESENCE_SETTLE_DELAY = 1.seconds

/** 用户此刻看得到什么：应用在不在前台，屏幕上是哪个会话。要不要发通知由它决定 */
class ChatPresence(appScope: AppScope) {
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    // 切换页面时新旧两页会同时在屏幕上，可能还是同一个会话，所以每打开一页记一次
    private val _visibleConversations = MutableStateFlow<List<Uuid>>(emptyList())
    val visibleConversations: StateFlow<List<Uuid>> = _visibleConversations.asStateFlow()

    /** 同上，不含只是闪过的：用户打开看了，它的通知就可以收回了 */
    @OptIn(FlowPreview::class)
    val openedConversations: Flow<List<Uuid>> = _visibleConversations.debounce(PRESENCE_SETTLE_DELAY)

    init {
        // ProcessLifecycleOwner 要求在主线程注册观察者
        appScope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> _isForeground.value = true
                        Lifecycle.Event.ON_STOP -> _isForeground.value = false
                        else -> {}
                    }
                }
            )
        }
    }

    fun enter(conversationId: Uuid) {
        _visibleConversations.update { it + conversationId }
    }

    fun leave(conversationId: Uuid) {
        _visibleConversations.update { it - conversationId }
    }
}
