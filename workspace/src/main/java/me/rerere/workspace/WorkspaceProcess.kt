package me.rerere.workspace

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * 工作区内启动的流式进程句柄（支持双向 stdin/stdout/stderr 通信），
 * 用于代码模式等需要与工作区进程持续交互的场景。
 *
 * 调用方使用完毕后必须调用 [close] 释放底层进程、连接租约与临时文件。
 */
interface WorkspaceProcess : Closeable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream

    /**
     * 等待进程结束并返回退出码；若在 [timeoutMillis] 内未结束则返回 null。
     */
    fun waitFor(timeoutMillis: Long): Int?

    /** 立即终止进程（及其子进程树），可重复调用。 */
    fun terminate()
}
