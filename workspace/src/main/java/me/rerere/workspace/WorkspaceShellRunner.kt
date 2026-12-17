package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

interface WorkspaceShellRunner {
    fun execute(context: WorkspaceShellContext): WorkspaceCommandResult

    /** 启动可双向读写的流式进程; [WorkspaceShellContext.timeoutMillis] 与 [WorkspaceShellContext.stdin] 不生效 */
    fun startProcess(context: WorkspaceShellContext): WorkspaceProcess =
        throw UnsupportedOperationException("Streaming process is not supported by this shell")

    /** 在后台启动命令并立即返回, [id] 用来命名日志文件; [WorkspaceShellContext.timeoutMillis] 不起作用 */
    fun startBackground(context: WorkspaceShellContext, id: String): WorkspaceBackgroundCommand =
        throw UnsupportedOperationException("Background commands are not supported by this shell")

    /** 交互式终端的启动参数, 不支持交互式终端时返回 null */
    fun terminalLaunch(context: WorkspaceTerminalContext): WorkspaceTerminalLaunch? = null
}

data class WorkspaceTerminalContext(
    val filesDir: File,
    val linuxDir: File,
    val tempDir: File,
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    val shellCompatibilityMode: Boolean = false,
)

/** 交给终端模拟器拉起的本地进程 */
data class WorkspaceTerminalLaunch(
    val executable: String,
    val cwd: String,
    val args: List<String>,
    val env: List<String>,
)

data class WorkspaceShellContext(
    val root: String,
    val command: String,
    val cwd: String,
    val filesDir: File,
    val linuxDir: File,
    val tempDir: File,
    val workingDir: File,
    val timeoutMillis: Long,
    val stdin: ByteArray? = null,
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    val shellCompatibilityMode: Boolean = false,
)

class HostShellRunner : WorkspaceShellRunner {
    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        val process = ProcessBuilder(defaultShell(), "-c", context.command)
            .directory(context.workingDir)
            .redirectErrorStream(false)
            .start()
        return process.readResult(context.timeoutMillis, context.stdin)
    }

    override fun startProcess(context: WorkspaceShellContext): WorkspaceProcess {
        val process = ProcessBuilder(defaultShell(), "-c", context.command)
            .directory(context.workingDir)
            .redirectErrorStream(false)
            .start()
        return LocalJvmWorkspaceProcess(process)
    }

    private fun defaultShell(): String =
        if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
}

internal class LocalJvmWorkspaceProcess(
    private val process: Process,
    private val onTerminate: Process.() -> Unit = { destroyForcibly() },
    private val onClose: () -> Unit = {},
) : WorkspaceProcess {
    override val stdin: java.io.OutputStream get() = process.outputStream
    override val stdout: InputStream get() = process.inputStream
    override val stderr: InputStream get() = process.errorStream

    override fun waitFor(timeoutMillis: Long): Int? {
        val finished = process.waitFor(timeoutMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return if (finished) process.exitValue() else null
    }

    override fun terminate() {
        runCatching { process.onTerminate() }
    }

    override fun close() {
        if (process.isAlive) {
            terminate()
        }
        runCatching { stdin.close() }
        runCatching { stdout.close() }
        runCatching { stderr.close() }
        runCatching { onClose() }
    }
}

// 单个流保留的最大字符数, 防止命令疯狂输出导致 OOM 或撑爆 LLM 上下文
const val MAX_OUTPUT_CHARS = 128 * 1024

/** 等待命令结束并收集输出; 超时或线程被中断时用 [terminate] 结束进程 */
fun Process.readResult(
    timeoutMillis: Long,
    stdin: ByteArray? = null,
    terminate: Process.() -> Unit = { destroyForcibly() },
): WorkspaceCommandResult {
    val stdout = StreamCollector(inputStream)
    val stderr = StreamCollector(errorStream)
    val stdinWriter = stdin?.let { bytes -> StreamWriter(outputStream, bytes) }
    if (stdinWriter == null) {
        // 没有 stdin 输入时立即关闭管道, 让子进程读到 EOF;
        // 否则 cat/gh/kubectl 等按 isatty 判断的工具会把这根永不写入的管道当成待输入流而永久阻塞
        try {
            outputStream.close()
        } catch (_: IOException) {
            // 子进程已提前退出导致管道关闭, 忽略
        }
    }
    try {
        val finished = waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        if (!finished) {
            terminate()
        }
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        return WorkspaceCommandResult(
            exitCode = if (finished) exitValue() else -1,
            stdout = stdout.text(),
            stderr = stderr.text(),
            timedOut = !finished,
            truncated = stdout.truncated || stderr.truncated,
        )
    } catch (e: InterruptedException) {
        // 调用方线程被中断（如协程取消时的 runInterruptible），杀掉进程避免命令继续执行
        terminate()
        // 进程被杀后 stdout/stderr 会关闭, 这里 join 回收两个采集线程, 避免每次取消泄漏一对线程
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        throw e
    }
}

internal class StreamWriter(
    private val stream: java.io.OutputStream,
    private val bytes: ByteArray,
) {
    private val thread = Thread {
        try {
            stream.use { output ->
                output.write(bytes)
                output.flush()
            }
        } catch (_: IOException) {
            // 子进程提前退出或被强杀时 stdin 可能关闭, 忽略即可, 退出状态会由进程本身返回
        }
    }.apply {
        isDaemon = true
        start()
    }

    fun join(millis: Long) = thread.join(millis)
}

/**
 * 收集一个输出流。超过 [maxChars] 时保留开头和结尾各一半、丢掉中间：
 * 构建、测试这类命令的报错和汇总都在最后，只留开头会把真正有用的部分丢掉。
 */
internal class StreamCollector(
    stream: InputStream,
    private val maxChars: Int = MAX_OUTPUT_CHARS,
) {
    private val headLimit = maxChars - maxChars / 2
    private val head = StringBuilder()

    // 结尾的环形缓冲，只在开头写满之后使用
    private val tail = CharArray(maxChars / 2)
    private var tailStart = 0
    private var tailSize = 0
    private var totalChars = 0L

    @Volatile
    var truncated = false
        private set

    private val thread = Thread {
        try {
            stream.bufferedReader().use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    // 超出上限后继续读到 EOF，否则管道写满会阻塞子进程导致其无法退出
                    synchronized(head) { append(buffer, read) }
                }
            }
        } catch (_: IOException) {
            // 进程被强杀（超时/取消）时流会被关闭，阻塞中的 read 会抛 InterruptedIOException 等，
            // 保留已读取的内容即可；不能让异常逃逸，否则会触发线程默认异常处理导致应用崩溃
        }
    }.apply {
        // 设为 daemon: 即使 proot grandchild 残留 fd 导致 read() 永久阻塞, 也不会阻止 JVM 退出
        isDaemon = true
        start()
    }

    private fun append(buffer: CharArray, length: Int) {
        totalChars += length
        var offset = 0
        val toHead = minOf(length, headLimit - head.length)
        if (toHead > 0) {
            head.append(buffer, 0, toHead)
            offset = toHead
        }
        if (offset == length) return
        if (tail.isEmpty()) {
            truncated = true
            return
        }
        for (i in offset until length) {
            if (tailSize < tail.size) {
                tail[(tailStart + tailSize) % tail.size] = buffer[i]
                tailSize++
            } else {
                tail[tailStart] = buffer[i]
                tailStart = (tailStart + 1) % tail.size
                truncated = true
            }
        }
    }

    fun join(millis: Long) = thread.join(millis)

    fun text(): String = synchronized(head) {
        if (tailSize == 0) return head.toString()
        if (totalChars <= head.length + tailSize) {
            return buildString(head.length + tailSize) {
                append(head)
                for (i in 0 until tailSize) append(tail[(tailStart + i) % tail.size])
            }
        }
        // 省略标记占用结尾的额度，总长度仍不超过 maxChars；标记里的数字会随占用的长度变化，算到稳定为止
        var skip = 0
        var marker: String
        while (true) {
            val omitted = totalChars - head.length - (tailSize - skip)
            marker = "\n[... $omitted chars omitted ...]\n"
            val needed = marker.length.coerceAtMost(tailSize)
            if (needed == skip) break
            skip = needed
        }
        buildString(head.length + marker.length + tailSize - skip) {
            append(head)
            append(marker)
            for (i in skip until tailSize) append(tail[(tailStart + i) % tail.size])
        }
    }
}

/** POSIX shell 单引号转义 */
internal fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"
