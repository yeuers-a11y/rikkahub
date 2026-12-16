package me.rerere.workspace

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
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
    private val logPump: BoundedLogPump,
) : WorkspaceBackgroundCommand {
    override fun waitFor(): Int {
        val exitCode = process.waitFor()
        // 进程退出后管道通常马上到达 EOF；等一小段把最后的数据写完，但不能被仍持有管道孙进程卡住。
        logPump.await(1_000)
        return exitCode
    }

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

internal const val MAX_BACKGROUND_LOG_BYTES = 8L * 1024 * 1024

/**
 * 把持续输出写到有界日志：达到上限后写入截断标记并继续读到 EOF 后丢弃。
 * 不能直接停止读取，否则子进程会卡在写管道上；写盘失败时也必须继续排空。
 */
internal class BoundedLogPump(
    private val input: InputStream,
    private val logFile: File,
    private val maxBytes: Long = MAX_BACKGROUND_LOG_BYTES,
) {
    private val thread = Thread({ pump() }, "workspace-background-log").apply {
        isDaemon = true
        start()
    }

    fun await(timeoutMillis: Long) {
        thread.join(timeoutMillis.coerceAtLeast(0L))
    }

    private fun pump() {
        val marker = "\n[output truncated at $maxBytes bytes]\n".toByteArray()
        require(maxBytes > marker.size) { "Background log limit is too small" }
        val contentLimit = maxBytes - marker.size
        var remaining = contentLimit
        var markerWritten = false
        var output = runCatching { FileOutputStream(logFile) }.getOrNull()
        try {
            input.use { source ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val read = try {
                        source.read(buffer)
                    } catch (_: IOException) {
                        break
                    }
                    if (read < 0) break

                    var written = 0
                    val currentOutput = output
                    if (remaining > 0 && currentOutput != null) {
                        val toWrite = minOf(read.toLong(), remaining).toInt()
                        try {
                            currentOutput.write(buffer, 0, toWrite)
                            remaining -= toWrite
                            written = toWrite
                        } catch (_: IOException) {
                            // 写盘失败后继续排空，不能反过来阻塞仍在输出的命令。
                            runCatching { currentOutput.close() }
                            output = null
                            remaining = 0
                        }
                    }

                    val markerOutput = output
                    if (written < read && !markerWritten && markerOutput != null) {
                        val wroteMarker = runCatching {
                            markerOutput.write(marker)
                            markerOutput.flush()
                        }.isSuccess
                        markerWritten = wroteMarker
                        if (!wroteMarker) {
                            runCatching { markerOutput.close() }
                            output = null
                        }
                    }
                }
            }
        } finally {
            runCatching { output?.close() }
        }
    }
}
