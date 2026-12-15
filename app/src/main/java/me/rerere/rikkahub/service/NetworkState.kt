package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.agent.DeviceNetwork

/**
 * 设备的网络状况，由 [NetworkChangeWatcher] 更新，供失败后决定什么时候重试。
 *
 * 没能注册上网络回调时一直算有网：误判成断网会让请求一直等下去，误判成有网只是多试几次。
 */
class NetworkState : DeviceNetwork {
    private val _online = MutableStateFlow(true)

    /** 系统有没有给应用一个可用的网络；有网不代表能连上某台服务器 */
    override val online: StateFlow<Boolean> = _online.asStateFlow()

    private val _generation = MutableStateFlow(0)

    /**
     * 断网后恢复、换到另一个网络时加一，之前建立的连接多半都不能用了。
     * 操作开始前记下，失败后比较，就不会漏掉操作期间发生的切换。
     */
    override val generation: StateFlow<Int> = _generation.asStateFlow()

    internal fun setOnline(online: Boolean) {
        val restored = online && !_online.value
        _online.value = online
        if (restored) onReconnected()
    }

    internal fun onReconnected() {
        _generation.update { it + 1 }
    }
}
