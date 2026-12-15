package me.rerere.workspace

import java.io.File
import java.io.RandomAccessFile

/**
 * 在后台运行的命令, stdout 与 stderr 合并写入日志文件。
 *
 * 方法都是阻塞 IO, 调用方负责切到 IO 线程。命令在远程机器上时, 连不上会抛出 IOException:
 * 这不影响命令本身, 之后可以再调用一次。
 */
interface WorkspaceBackgroundCommand {
    /** 日志文件在执行环境内的绝对路径, 模型可以用 shell 直接读取 */
    val logPath: String

    /** 阻塞到命令退出, 返回退出码; 命令已经不在运行又没有留下退出码 (例如机器重启过) 时返回 null */
    fun waitFor(): Int?

    /** 日志当前的字节数 */
    fun outputSize(): Long

    /** 从 [offset] 起读取至多 [maxBytes] 字节的日志 */
    fun readOutput(offset: Long, maxBytes: Int): ByteArray

    /** 终止命令及其派生的所有进程, 阻塞到进程退出 */
    fun kill()

    /**
     * 命令从启动到结束实际用了多久, 在它结束之后调用; 执行环境没有记录时返回 null。
     * 远程命令可能早在断线期间就结束了, 不能拿发现它结束的时间来算。
     */
    fun runDurationMillis(): Long? = null
}

/** PRoot 内的后台命令; 终止方式见 [terminateProot] */
internal class ProotBackgroundCommand(
    private val process: Process,
    private val logFile: File,
    override val logPath: String,
    private val pidFile: File,
) : WorkspaceBackgroundCommand {
    override fun waitFor(): Int = process.waitFor()

    override fun outputSize(): Long = logFile.length()

    override fun readOutput(offset: Long, maxBytes: Int): ByteArray {
        if (!logFile.isFile) return ByteArray(0)
        return RandomAccessFile(logFile, "r").use { file ->
            val available = (file.length() - offset).coerceAtLeast(0)
            val buffer = ByteArray(minOf(available, maxBytes.toLong()).toInt())
            file.seek(offset)
            file.readFully(buffer)
            buffer
        }
    }

    override fun kill() = terminateProot(process, pidFile, TERMINATE_GRACE_MS)

    private companion object {
        const val TERMINATE_GRACE_MS = 3_000L
    }
}
