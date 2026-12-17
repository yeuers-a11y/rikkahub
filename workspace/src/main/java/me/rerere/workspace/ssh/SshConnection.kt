package me.rerere.workspace.ssh

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import me.rerere.workspace.StreamCollector
import me.rerere.workspace.StreamWriter
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceProcess
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * 一条 SSH 连接: 命令走 exec channel, 文件操作复用同一个 SFTP channel。
 *
 * Session 本身允许并发开多个 channel; SFTP channel 不是线程安全的, 由 [sftp] 串行化。
 * 阻塞操作响应线程中断, 调用方可以用中断取消卡在网络上的操作。
 */
internal class SshConnection private constructor(
    val config: SshConnectionConfig,
    private val session: Session,
    private val transport: Socket,
    val hostKey: SshHostKey,
    private val channelTimeoutMillis: Int,
    maxConcurrentChannels: Int,
) : Closeable {
    private val sftpLock = ReentrantLock()
    private var sftpChannel: ChannelSftp? = null
    private val ensuredDirs = ConcurrentHashMap.newKeySet<String>()

    // 限制单条连接同时打开的 exec/shell channel 数量, 避免触发服务端 MaxSessions 上限
    private val channelSlots = Semaphore(maxConcurrentChannels.coerceAtLeast(1), true)

    // 交互式终端、代码模式 REPL 这类常驻 channel 会一直占着槽位, 单独限额并给短命令预留
    // [RESERVED_EXEC_SLOTS] 个槽位: 否则常驻 channel 占满后, 读写文件、执行命令全部要等到超时才失败
    private val longLivedSlots = Semaphore(
        (maxConcurrentChannels - RESERVED_EXEC_SLOTS).coerceAtLeast(1),
        true,
    )

    val isConnected: Boolean
        get() = session.isConnected

    // lazy 在初始化抛异常时不会缓存结果, 连接恢复后下次访问会重新获取
    val homeDir: String by lazy { sftp { it.home } }

    val shell: String by lazy { detectShell() }

    fun <T> sftp(block: (ChannelSftp) -> T): T {
        // 可中断地等锁: 前一个操作卡在网络上时, 被取消的等待方能及时返回
        sftpLock.lockInterruptibly()
        try {
            val channel = sftpChannel?.takeIf { it.isConnected } ?: openSftpChannel().also { sftpChannel = it }
            try {
                return block(channel)
            } catch (e: Exception) {
                // 请求中途失败时服务端可能还会补发回应；继续复用会让下一条命令读到错位的数据。
                // 出错本来就少，统一丢弃这条 SFTP channel，下次访问重建，避免按异常类型猜测协议是否还同步。
                channel.disconnect()
                sftpChannel = null
                throw e
            }
        } finally {
            sftpLock.unlock()
        }
    }

    private fun openSftpChannel(): ChannelSftp = openChannelWithRetry(
        createAndConnect = {
            val channel = openChannel { session.openChannel("sftp") as ChannelSftp }
            try {
                connectChannel(
                    step = { openChannel { channel.connect(channelTimeoutMillis) } },
                    onAbandoned = channel::disconnect,
                )
                channel
            } catch (e: Exception) {
                if (!e.isInterruption()) runCatching { channel.disconnect() }
                throw e
            }
        },
    )

    /**
     * 在后台连接 channel, 被取消时放弃等待: 之后连上了就用 [onAbandoned] 关掉 channel; 失败了则断开整条连接。
     * 失败时 JSch 不会给服务器发 channel close, 远端 channel 可能已经开着, 没被取消时连接池收到异常后会断开连接,
     * 被取消后没有人处理这个异常, 只能在这里断开。
     */
    private fun connectChannel(step: () -> Unit, onAbandoned: () -> Unit) {
        awaitInterruptibly(step, onAbandoned = { onAbandoned() }, onAbandonedFailure = ::close)
    }

    /** 确保远程目录存在, 每条连接对同一目录只检查一次 */
    fun ensureDir(dir: String) {
        if (dir in ensuredDirs) return
        sftp { it.mkdirs(dir) }
        ensuredDirs += dir
    }

    fun exec(
        command: String,
        timeoutMillis: Long,
        stdin: ByteArray? = null,
        bypassSlotLimit: Boolean = false,
    ): WorkspaceCommandResult {
        if (!bypassSlotLimit) acquireChannelSlot()
        try {
            val (channel, streams) = openChannelWithRetry {
                val execChannel = openChannel { session.openChannel("exec") as ChannelExec }
                execChannel.setCommand(command)
                // 输入流必须在 connect 之前取, 否则开头的输出会丢
                val stdoutStream = execChannel.inputStream
                val stderrStream = execChannel.extInputStream
                try {
                    execChannel.connectExec()
                } catch (e: Exception) {
                    if (!e.isInterruption()) runCatching { execChannel.disconnect() }
                    throw e
                }
                execChannel to (stdoutStream to stderrStream)
            }
            val (stdoutStream, stderrStream) = streams
            val stdout = StreamCollector(stdoutStream)
            val stderr = StreamCollector(stderrStream)
            // 没有 stdin 时立即发送 EOF, 避免按 isatty 判断的工具一直等待输入
            val stdinWriter = if (stdin != null) {
                StreamWriter(channel.outputStream, stdin)
            } else {
                runCatching { channel.outputStream.close() }
                null
            }
            try {
                val deadline = System.nanoTime() + timeoutMillis * 1_000_000
                while (!channel.isClosed && System.nanoTime() < deadline) {
                    Thread.sleep(EXEC_POLL_INTERVAL_MS)
                }
                val finished = channel.isClosed
                if (!finished) {
                    abandon(channel)
                }
                stdinWriter?.join(1_000)
                stdout.join(1_000)
                stderr.join(1_000)
                // 读完输出再断开, 没结束的已经由 abandon 断开
                if (finished) channel.disconnect()
                return WorkspaceCommandResult(
                    exitCode = if (finished) channel.exitStatus else -1,
                    stdout = stdout.text(),
                    stderr = stderr.text(),
                    timedOut = !finished,
                    truncated = stdout.truncated || stderr.truncated,
                )
            } catch (e: InterruptedException) {
                // 协程取消时 runInterruptible 会中断这里的等待, 关掉 channel 避免命令继续执行
                abandon(channel)
                throw e
            }
        } finally {
            if (!bypassSlotLimit) channelSlots.release()
        }
    }

    /** 在带 PTY 的 exec channel 里运行 [command], [onClose] 在 shell 关闭时调用 */
    fun openShell(command: String, columns: Int, rows: Int, onClose: () -> Unit): SshShell {
        acquireLongLivedSlot()
        val slotReleased = AtomicBoolean(false)
        fun releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) releaseLongLivedSlot()
        }
        try {
            val (channel, streams) = openChannelWithRetry {
                val execChannel = openChannel { session.openChannel("exec") as ChannelExec }
                execChannel.setCommand(command)
                execChannel.setPty(true)
                execChannel.setPtyType(TERMINAL_TYPE, columns, rows, 0, 0)
                execChannel.setTerminalMode(TERMINAL_MODES)
                // 输入流必须在 connect 之前取, 否则开头的输出会丢
                val input = execChannel.inputStream
                val output = execChannel.outputStream
                // 连接失败时 JSch 自己会清理; 被取消时后台可能还在打开, 不能提前断开, 交给 connectExec 的放弃处理
                try {
                    execChannel.connectExec()
                } catch (e: Exception) {
                    if (!e.isInterruption()) runCatching { execChannel.disconnect() }
                    throw e
                }
                execChannel to (input to output)
            }
            val (input, output) = streams
            return SshShell(channel, input, output, this) {
                try {
                    onClose()
                } finally {
                    releaseSlot()
                }
            }
        } catch (e: Throwable) {
            releaseSlot()
            throw e
        }
    }

    /** 在无 PTY 的 exec channel 里启动流式进程（支持双向 stdin/stdout/stderr），关闭时释放连接租约 */
    fun startProcess(
        command: String,
        onClose: () -> Unit,
        onTerminate: (() -> Unit)? = null,
    ): WorkspaceProcess {
        acquireLongLivedSlot()
        val slotReleased = AtomicBoolean(false)
        fun releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) releaseLongLivedSlot()
        }
        try {
            val (channel, streams) = openChannelWithRetry {
                val execChannel = openChannel { session.openChannel("exec") as ChannelExec }
                execChannel.setCommand(command)
                // 流必须在 connect 之前取, 否则开头的输出会丢
                val stdoutStream = execChannel.inputStream
                val stderrStream = execChannel.extInputStream
                val stdinStream = execChannel.outputStream
                try {
                    execChannel.connectExec()
                } catch (e: Exception) {
                    if (!e.isInterruption()) runCatching { execChannel.disconnect() }
                    throw e
                }
                execChannel to Triple(stdoutStream, stderrStream, stdinStream)
            }
            val (stdoutStream, stderrStream, stdinStream) = streams
            val closed = AtomicBoolean(false)
            val terminated = AtomicBoolean(false)
            return object : WorkspaceProcess {
                override val stdin: OutputStream = stdinStream
                override val stdout: InputStream = stdoutStream
                override val stderr: InputStream = stderrStream

                override fun waitFor(timeoutMillis: Long): Int? {
                    val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(0L) * 1_000_000L
                    while (!channel.isClosed && System.nanoTime() < deadline) {
                        Thread.sleep(EXEC_POLL_INTERVAL_MS)
                    }
                    return if (channel.isClosed) channel.exitStatus else null
                }

                override fun terminate() {
                    if (!terminated.compareAndSet(false, true)) return
                    // 先关闭 stdin 传递 EOF，再在父 shell 尚未退出（子进程未被过继给 PID 1）前递归杀掉整棵进程树，最后断开 channel
                    runCatching { stdinStream.close() }
                    if (onTerminate != null && session.isConnected) {
                        // 网络不通但 keepalive 还没判定断线时，远程 kill 光打开 channel 就要等十几秒，
                        // 用户按停止也跟着卡住：最多等一小会儿就断开 channel，远程 kill 留在后台做完
                        val killer = Thread({ runCatching { onTerminate() } }, "ssh-remote-kill").apply {
                            isDaemon = true
                            start()
                        }
                        try {
                            killer.join(REMOTE_KILL_WAIT_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                    channel.kill()
                }

                override fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    try {
                        if (!channel.isClosed) {
                            terminate()
                        } else {
                            runCatching { channel.disconnect() }
                        }
                        runCatching { stdinStream.close() }
                        runCatching { stdoutStream.close() }
                        runCatching { stderrStream.close() }
                        onClose()
                    } finally {
                        releaseSlot()
                    }
                }
            }
        } catch (e: Throwable) {
            releaseSlot()
            throw e
        }
    }

    // 不等 SFTP 锁: 断开 session 会关闭所有 channel, 卡住的 SFTP 操作随之失败并释放锁。
    // 先关 socket: 网络不通时写 socket 的线程会占着 JSch 的锁一直卡住, 断开 session 也要等这把锁
    override fun close() {
        runCatching { transport.close() }
        session.disconnect()
    }

    private fun acquireChannelSlot() {
        if (!channelSlots.tryAcquire(channelTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)) {
            throw IOException("Too many concurrent SSH channels active on ${config.address}")
        }
    }

    /** 常驻 channel 先占常驻限额再占总槽位, 保证总有 [RESERVED_EXEC_SLOTS] 个槽位留给短命令 */
    private fun acquireLongLivedSlot() {
        if (!longLivedSlots.tryAcquire(channelTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)) {
            throw IOException("Too many long-lived SSH channels (terminals/processes) active on ${config.address}")
        }
        try {
            acquireChannelSlot()
        } catch (e: Throwable) {
            longLivedSlots.release()
            throw e
        }
    }

    private fun releaseLongLivedSlot() {
        channelSlots.release()
        longLivedSlots.release()
    }

    /**
     * 在连接仍存活时遇到服务端快速拒绝打开 channel (常见于 MaxSessions 满返回 SSH_MSG_CHANNEL_OPEN_FAILURE),
     * 先在同一条 session 上带抖动短退避重试, 避免轻易踢断整条连接连坐杀死正在运行的终端和命令。
     * 若单次等待已接近 channel 超时 (大概率是半开僵死连接), 则不重试, 直接交给连接池处理。
     */
    private fun <T> openChannelWithRetry(createAndConnect: () -> T): T {
        var attempt = 0
        while (true) {
            val startedAt = System.nanoTime()
            try {
                return createAndConnect()
            } catch (e: SshChannelOpenException) {
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                val quickChannelRefusal = e.sessionAlive &&
                    session.isConnected &&
                    e.cause?.message == CHANNEL_NOT_OPENED_MESSAGE &&
                    elapsedMillis < channelTimeoutMillis / 2L
                if (!quickChannelRefusal || attempt >= CHANNEL_OPEN_MAX_RETRIES) {
                    throw SshChannelOpenException(e.cause ?: e, sessionAlive = session.isConnected)
                }
                val delayMillis = CHANNEL_OPEN_RETRY_BASE_DELAY_MS * (attempt + 1) * (attempt + 1) +
                    ThreadLocalRandom.current().nextLong(0L, RETRY_JITTER_MAX_MS)
                Thread.sleep(delayMillis)
                attempt++
            }
        }
    }

    private inline fun <T> openChannel(block: () -> T): T = try {
        block()
    } catch (e: JSchException) {
        throw SshChannelOpenException(e, sessionAlive = session.isConnected && e.message != SESSION_DOWN_MESSAGE)
    }

    /**
     * 连接 exec channel。JSch 的 connect 先打开 channel, 再发送 exec 请求并等待服务器回应:
     * 只有打开阶段的失败能确定命令还没发出去, 按 [SshChannelOpenException] 允许重试或重连重试;
     * 等待回应超时等其余失败时命令可能已经在执行, 原样抛出, 不可重复的命令不会再执行一遍。
     *
     * 后一种情况下 JSch 不会给服务器发 channel close, 远端的 channel 和进程会一直留到连接断开,
     * 而单独关闭这个 channel 的方法不对外开放, 所以断开整条连接, 连接上的其他操作也会随之失败。
     *
     * 被取消时的处理见 [connectChannel]。
     */
    private fun ChannelExec.connectExec() {
        connectChannel(
            step = {
                try {
                    connect(channelTimeoutMillis)
                } catch (e: JSchException) {
                    // JSch 没有区分这两个阶段的接口, 只能按打开阶段的异常信息判断
                    if (e.message in CHANNEL_OPEN_FAILURE_MESSAGES) {
                        throw SshChannelOpenException(
                            e,
                            sessionAlive = session.isConnected && e.message != SESSION_DOWN_MESSAGE,
                        )
                    }
                    this@SshConnection.close()
                    throw e
                }
            },
            onAbandoned = { kill() },
        )
    }

    /**
     * 关掉命令还没结束的 channel, 最多等 [ABANDON_WAIT_MS]: JSch 会等服务器回应 signal 请求,
     * 网络不通时要等到超时, 这些留在后台等, 不让取消跟着卡住。
     */
    private fun abandon(channel: ChannelExec) {
        val closing = CompletableFuture.runAsync({ channel.kill() }, blockingSteps)
        try {
            closing.get(ABANDON_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            blockingSteps.execute {
                try {
                    closing.get(channelTimeoutMillis * 2L, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // 等回应的时间也过了还没关掉, 是写 socket 的线程卡住了: 它占着 JSch 的锁,
                    // 这条连接上的其他操作和 keepalive 都发不出去, 不断开就会一直卡下去
                    close()
                }
            }
        }
    }

    // 不少 sshd 不处理 signal 请求, 断开 channel 后远程进程会在下次读写管道时退出
    private fun ChannelExec.kill() {
        runCatching { sendSignal("KILL") }
        disconnect()
    }

    private fun detectShell(): String {
        val result = exec("command -v bash", SHELL_DETECT_TIMEOUT_MS)
        // 超时只说明网络在抖：抛出去让 lazy 不缓存，下次再测；否则整条连接都会退回 /bin/sh，bash 写法全部报错
        check(!result.timedOut) { "Timed out detecting remote shell" }
        // 用户的 rc 文件可能会往 stdout 打印内容, 只认最后一个绝对路径
        val bash = result.stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("/") }
        return if (result.exitCode == 0 && bash != null) bash else "/bin/sh"
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        const val DEFAULT_CHANNEL_TIMEOUT_MS = 15_000
        // OpenSSH 默认 MaxSessions=10, 再算上常驻的 SFTP channel, 8 个仍留有余量
        const val DEFAULT_MAX_CONCURRENT_CHANNELS = 8
        // 无论常驻 channel 开了多少, 都给 exec 短命令留出的槽位数
        const val RESERVED_EXEC_SLOTS = 2
        private const val KEEPALIVE_INTERVAL_MS = 15_000
        // 15s * 6 = 90s 容错窗口: 保持高频探测防止 NAT/防火墙回收, 同时扛住瞬时丢包和短暂后台切回
        private const val KEEPALIVE_COUNT_MAX = 6
        private const val CONNECT_MAX_RETRIES = 2
        private const val CONNECT_RETRY_BASE_DELAY_MS = 250L
        private const val CHANNEL_OPEN_MAX_RETRIES = 2
        private const val CHANNEL_OPEN_RETRY_BASE_DELAY_MS = 200L
        private const val RETRY_JITTER_MAX_MS = 150L
        private const val EXEC_POLL_INTERVAL_MS = 20L
        private const val REMOTE_KILL_WAIT_MS = 2_000L
        private const val ABANDON_WAIT_MS = 1_000L
        private const val SHELL_DETECT_TIMEOUT_MS = 15_000L
        private const val TERMINAL_TYPE = "xterm-256color"

        // RFC 4254 的 PTY 模式编码: 开启 IUTF8 (RFC 8160 opcode 42), 让行编辑按 UTF-8 字符退格; 以 TTY_OP_END 结尾
        private val TERMINAL_MODES = byteArrayOf(42, 0, 0, 0, 1, 0)

        private const val SESSION_DOWN_MESSAGE = "session is down"
        private const val CHANNEL_NOT_OPENED_MESSAGE = "channel is not opened."

        // Channel.sendChannelOpen 失败时的异常信息, 此时 exec 请求还没发出
        private val CHANNEL_OPEN_FAILURE_MESSAGES = setOf(SESSION_DOWN_MESSAGE, CHANNEL_NOT_OPENED_MESSAGE)

        fun open(
            config: SshConnectionConfig,
            channelTimeoutMillis: Int = DEFAULT_CHANNEL_TIMEOUT_MS,
            maxConcurrentChannels: Int = DEFAULT_MAX_CONCURRENT_CHANNELS,
        ): SshConnection {
            val target = SshEndpoint(
                host = config.host,
                port = config.port,
                username = config.username,
                authType = config.authType,
                password = config.password,
                privateKey = config.privateKey,
                passphrase = config.passphrase,
                hostKey = config.hostKey,
                jumpHost = false,
            )
            val jump = config.jumpHost?.let {
                SshEndpoint(
                    host = it.host,
                    port = it.port,
                    username = it.username,
                    authType = it.authType,
                    password = it.password,
                    privateKey = it.privateKey,
                    passphrase = it.passphrase,
                    hostKey = it.hostKey,
                    jumpHost = true,
                )
            }
            // 两边的凭据都先检查, 配置有误时不必先连上跳板机
            val targetJsch = target.newJSch()
            val jumpJsch = jump?.let { it to it.newJSch() }
            val startedAt = System.nanoTime()
            var attempt = 0
            while (true) {
                var proxy: JumpHostProxy? = null
                try {
                    // 隧道的读超时同时充当握手超时 (直连时是 CONNECT_TIMEOUT_MS) 和 keepalive 间隔, 两者一致
                    proxy = jumpJsch?.let { (endpoint, jsch) ->
                        JumpHostProxy(connectSession(endpoint, jsch, proxy = null), KEEPALIVE_INTERVAL_MS.toLong())
                    }
                    val connected = connectSession(target, targetJsch, proxy)
                    return SshConnection(
                        config = config,
                        session = connected.session,
                        transport = connected.transport,
                        hostKey = connected.hostKey,
                        channelTimeoutMillis = channelTimeoutMillis,
                        maxConcurrentChannels = maxConcurrentChannels,
                    )
                } catch (e: Exception) {
                    // 目标主机连接失败时 JSch 会关掉 proxy, 这里兜底, 保证跳板机的连接不会遗留
                    proxy?.close()
                    val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    if (attempt >= CONNECT_MAX_RETRIES ||
                        elapsedMillis >= CONNECT_TIMEOUT_MS ||
                        !e.isRetryableConnectFailure()
                    ) {
                        throw e
                    }
                    val delayMillis = CONNECT_RETRY_BASE_DELAY_MS * (attempt + 1) * (attempt + 1) +
                        ThreadLocalRandom.current().nextLong(0L, RETRY_JITTER_MAX_MS)
                    Thread.sleep(delayMillis)
                    attempt++
                }
            }
        }

        private fun SshEndpoint.newJSch(): JSch {
            val jsch = JSch()
            when (authType) {
                SshAuthType.PASSWORD -> {
                    if (password.isNullOrEmpty()) throw IOException("SSH password is required for $label")
                }

                SshAuthType.PRIVATE_KEY -> {
                    val privateKey = privateKey?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IOException("SSH private key is required for $label")
                    try {
                        jsch.addIdentity(
                            "rikkahub",
                            "$privateKey\n".toByteArray(),
                            null,
                            passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(),
                        )
                    } catch (e: JSchException) {
                        throw IOException("Invalid SSH private key or passphrase for $label: ${e.message}", e)
                    }
                }
            }
            return jsch
        }

        /** 建立 SSH 会话并完成主机密钥校验和认证; [proxy] 不为空时经它连接 */
        private fun connectSession(endpoint: SshEndpoint, jsch: JSch, proxy: JumpHostProxy?): ConnectedSession {
            val hostKeys = TrustedHostKeyRepository(endpoint.hostKey, endpoint.jumpHost)
            val socketFactory = KeepAliveSocketFactory(CONNECT_TIMEOUT_MS)
            val session = jsch.getSession(endpoint.username, endpoint.host, endpoint.port).apply {
                setHostKeyRepository(hostKeys)
                setConfig("StrictHostKeyChecking", "yes")
                when (endpoint.authType) {
                    SshAuthType.PASSWORD -> {
                        setConfig("PreferredAuthentications", "password,keyboard-interactive")
                        setPassword(endpoint.password)
                        userInfo = PasswordUserInfo(endpoint.password!!)
                    }

                    SshAuthType.PRIVATE_KEY -> setConfig("PreferredAuthentications", "publickey")
                }
                setServerAliveInterval(KEEPALIVE_INTERVAL_MS)
                serverAliveCountMax = KEEPALIVE_COUNT_MAX
                if (proxy != null) {
                    setProxy(proxy)
                } else {
                    setSocketFactory(socketFactory)
                }
            }
            try {
                session.connect(CONNECT_TIMEOUT_MS)
            } catch (e: JSchException) {
                hostKeys.rejection?.let { throw it }
                val message = "SSH connection to ${endpoint.label} failed: ${e.message}"
                throw if (e.isAuthFailure()) SshAuthException(message, e) else IOException(message, e)
            }
            val hostKey = hostKeys.presented ?: run {
                session.disconnect()
                throw IOException("SSH server ${endpoint.label} did not present a host key")
            }
            return ConnectedSession(session, hostKey, proxy?.transport ?: socketFactory.socket)
        }

        /** 用一条临时连接验证配置, 并取回远程环境的基本信息 */
        fun probe(config: SshConnectionConfig): SshProbeResult {
            // 被取消时放弃等待, 之后建好的连接直接关掉
            val connection = awaitInterruptibly({ open(config) }, onAbandoned = { it.close() })
            return connection.use {
                val remoteDir = config.remoteDir.trim()
                SshProbeResult(
                    hostKey = connection.hostKey,
                    homeDir = connection.homeDir,
                    shell = connection.shell,
                    remoteDirExists = remoteDir.startsWith("/") && connection.sftp { sftp ->
                        sftp.statOrNull(remoteDir)?.isDir == true
                    },
                )
            }
        }
    }
}

/** 一台要连接的 SSH 服务器: 目标主机或跳板机 */
private class SshEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val authType: SshAuthType,
    val password: String?,
    val privateKey: String?,
    val passphrase: String?,
    val hostKey: SshHostKey?,
    val jumpHost: Boolean,
) {
    val label: String
        get() = if (jumpHost) "jump host $username@$host:$port" else "$username@$host:$port"
}

/** [transport] 是本机连出去的那条 TCP 连接, 经跳板机时是到跳板机的 */
private class ConnectedSession(val session: Session, val hostKey: SshHostKey, val transport: Socket)

/**
 * 经跳板机的 direct-tcpip channel 连接目标主机, 目标会话断开时连同跳板机的会话一起断开;
 * 跳板机断开时 channel 随之关闭, 目标会话读到 EOF 也会断开。
 *
 * 隧道没有 socket, JSch 设不了读超时: 握手时目标主机不回应会一直等下去, 连上之后也没有触发 keepalive 的超时,
 * 跳板机还在而目标主机失联时发现不了。所以接收数据的管道自带 [readTimeoutMillis] 读超时,
 * 抛出的 [SocketTimeoutException] 在 JSch 看来和 socket 读超时一样: 握手时连接失败, 连上之后发送 keepalive。
 */
private class JumpHostProxy(jump: ConnectedSession, readTimeoutMillis: Long) : Proxy {
    private val jumpSession = jump.session
    val transport = jump.transport
    private val input = TunnelInputStream(readTimeoutMillis)

    @Volatile
    private var channel: Channel? = null

    @Volatile
    private var output: OutputStream? = null

    override fun connect(socketFactory: SocketFactory?, host: String, port: Int, timeout: Int) {
        val channel = jumpSession.getStreamForwarder(host, port)
        this.channel = channel
        // 收到的数据写进管道; 必须在 connect 之前设置, 否则开头的数据会丢
        channel.setOutputStream(input.sink)
        try {
            channel.connect(timeout)
        } catch (e: JSchException) {
            // 常见原因: 跳板机连不到目标主机, 或者 sshd 设置了 AllowTcpForwarding no
            throw JSchException("jump host could not open a tunnel to $host:$port (${e.message})", e)
        }
        output = channel.outputStream
    }

    override fun getInputStream(): InputStream = input

    override fun getOutputStream(): OutputStream = output ?: throw IOException("Tunnel is not connected")

    override fun getSocket(): Socket? = null

    override fun close() {
        channel?.disconnect()
        jumpSession.disconnect()
        input.close()
    }
}

/**
 * 隧道收到的数据: 跳板机会话的读线程写入 [sink], 目标会话从这里读取。
 *
 * 不限容量: 写入方阻塞会卡住跳板机会话的读线程, 窗口调整也收不到, 和目标会话互相等待;
 * 堆积的数据受目标会话各 channel 的窗口限制, 不会无限增长。
 * 和 socket 一样不响应线程中断, 断开时靠 [close] 唤醒读取方。
 */
private class TunnelInputStream(private val readTimeoutMillis: Long) : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private var current: ByteArray = EMPTY
    private var position = 0

    @Volatile
    private var closed = false

    val sink: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("Tunnel closed")
            if (len > 0) chunks.put(b.copyOfRange(off, off + len))
        }

        override fun close() = this@TunnelInputStream.close()
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (position == current.size) {
            current = nextChunk() ?: return -1
            position = 0
        }
        val count = minOf(len, current.size - position)
        System.arraycopy(current, position, b, off, count)
        position += count
        return count
    }

    override fun available(): Int = current.size - position

    override fun close() {
        closed = true
        chunks.offer(END)
    }

    private fun nextChunk(): ByteArray? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis)
        var interrupted = false
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("Read timed out")
                val chunk = try {
                    chunks.poll(remaining, TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) {
                    interrupted = true
                    continue
                } ?: continue
                if (chunk === END) {
                    // 之后的读取同样返回 EOF
                    chunks.offer(END)
                    return null
                }
                return chunk
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
        val END = ByteArray(0)
    }
}

/** 打开 channel 失败, 请求还没有发到服务器, 重试或重连后重试是安全的 */
internal class SshChannelOpenException(
    cause: Throwable,
    /** 打开失败时底层 SSH session 是否仍处于连接状态 */
    val sessionAlive: Boolean = false,
) : IOException(cause.message, cause)

/** 为直连 TCP socket 开启 SO_KEEPALIVE, 同时保留明确的 TCP 建连超时 */
private class KeepAliveSocketFactory(private val connectTimeoutMillis: Int) : SocketFactory {
    /** 创建出来的 socket, 连接成功之后才能访问 */
    lateinit var socket: Socket
        private set

    override fun createSocket(host: String, port: Int): Socket {
        socket = Socket()
        try {
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMillis)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    override fun getInputStream(socket: Socket): InputStream = socket.inputStream

    override fun getOutputStream(socket: Socket): OutputStream = socket.outputStream
}

/**
 * 判断建连异常是否属于可短退避重试的瞬态故障 (例如服务端 MaxStartups 满随机丢包/断连)。
 * 排除主机密钥拒绝、认证失败、用户取消以及跳板机明确拒绝转发等确定性错误。
 */
private fun Throwable.isRetryableConnectFailure(): Boolean {
    if (this is SshUnknownHostKeyException || this is SshHostKeyChangedException || this is SshAuthException) return false
    if (isInterruption()) return false
    val messages = generateSequence(this) { it.cause }
        .mapNotNull { it.message?.lowercase() }
        .toList()
    if (messages.any { msg ->
            "administratively prohibited" in msg ||
                "open failed" in msg ||
                "unknownhost" in msg ||
                "nodename nor servname" in msg
        }
    ) {
        return false
    }
    return true
}

// JSch 没有给认证失败单独的公开异常类型, 只能看消息
private fun JSchException.isAuthFailure(): Boolean = message?.lowercase()?.let { msg ->
    listOf("auth fail", "auth cancel", "userauth fail", "too many authentication failures").any { it in msg }
} == true

// JSch 等服务器回应时会吞掉线程中断, 这类步骤放到这里的线程上执行, 见 awaitInterruptibly
private val blockingSteps: ExecutorService = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "ssh-blocking-step").apply { isDaemon = true }
}

/**
 * 在后台线程执行 [step], 当前线程可中断地等待结果。
 *
 * JSch 建立连接、打开 channel 和等待请求回应时会吞掉线程中断, 直接调用的话, 取消要等到服务器回应或超时,
 * 中断标记也会丢失。等待被中断时立即抛出 [InterruptedException], 之后 [step] 成功得到的结果交给 [onAbandoned] 清理,
 * 失败则调用 [onAbandonedFailure]。
 */
internal fun <T> awaitInterruptibly(
    step: () -> T,
    onAbandoned: (T) -> Unit,
    onAbandonedFailure: () -> Unit = {},
): T {
    if (Thread.interrupted()) throw InterruptedException()
    val future = CompletableFuture.supplyAsync({ step() }, blockingSteps)
    try {
        return future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        future.whenComplete { result, error -> if (error == null) onAbandoned(result) else onAbandonedFailure() }
        throw e
    }
}

/** 是否因线程中断而失败: JSch 会把读管道时的 InterruptedIOException 包进 SftpException 等异常里 */
internal fun Throwable.isInterruption(): Boolean = generateSequence(this) { it.cause }.any {
    it is InterruptedException || it is InterruptedIOException && it !is SocketTimeoutException
}

/** 逐级创建目录, 已存在的跳过 */
internal fun ChannelSftp.mkdirs(dir: String) {
    var current = ""
    dir.split('/').filter { it.isNotEmpty() }.forEach { segment ->
        current += "/$segment"
        val attrs = statOrNull(current)
        if (attrs == null) {
            // mkdir 不做通配符展开, 传原始路径
            mkdir(current)
        } else if (!attrs.isDir) {
            throw IOException("Not a directory: $current")
        }
    }
}

internal fun ChannelSftp.statOrNull(path: String) = try {
    stat(path.sftpQuote())
} catch (e: SftpException) {
    if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
}

/** JSch 的 stat/ls/get/put/rm/rmdir 会把路径里的 * ? 当通配符展开, 反斜杠转义后按字面处理 */
internal fun String.sftpQuote(): String =
    replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")

/**
 * 只认用户确认过的那一把主机公钥。校验发生在认证之前,
 * 未知或不一致时连接直接失败, 密码不会发给未经确认的服务器。
 */
private class TrustedHostKeyRepository(
    private val trusted: SshHostKey?,
    private val jumpHost: Boolean,
) : HostKeyRepository {
    @Volatile
    var presented: SshHostKey? = null

    @Volatile
    var rejection: IOException? = null

    override fun check(host: String, key: ByteArray): Int {
        val type = runCatching { HostKey(host, key).type }.getOrDefault("unknown")
        val actual = SshHostKey(type = type, key = Base64.getEncoder().encodeToString(key))
        presented = actual
        return when {
            trusted == null -> {
                rejection = SshUnknownHostKeyException(actual, jumpHost)
                HostKeyRepository.NOT_INCLUDED
            }

            trusted.key == actual.key -> {
                rejection = null
                HostKeyRepository.OK
            }

            else -> {
                rejection = SshHostKeyChangedException(trusted, actual, jumpHost)
                HostKeyRepository.CHANGED
            }
        }
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = Unit

    override fun remove(host: String, type: String) = Unit

    override fun remove(host: String, type: String, key: ByteArray) = Unit

    override fun getKnownHostsRepositoryID(): String = "rikkahub"

    override fun getHostKey(): Array<HostKey> = trustedHostKeys(host = "", type = null)

    // JSch 会把这里返回的算法排到协商列表最前, 保证服务器出示的是已信任的那一类密钥
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = trustedHostKeys(host.orEmpty(), type)

    private fun trustedHostKeys(host: String, type: String?): Array<HostKey> {
        val hostKey = trusted?.let {
            runCatching { HostKey(host, Base64.getDecoder().decode(it.key)) }.getOrNull()
        } ?: return emptyArray()
        return if (type == null || hostKey.type == type) arrayOf(hostKey) else emptyArray()
    }
}

/** 密码认证, 同时应答 keyboard-interactive 的密码提示 */
private class PasswordUserInfo(private val password: String) : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null

    override fun getPassword(): String = password

    override fun promptPassword(message: String?): Boolean = true

    override fun promptPassphrase(message: String?): Boolean = false

    override fun promptYesNo(message: String?): Boolean = false

    override fun showMessage(message: String?) = Unit

    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<out String>?,
        echo: BooleanArray?,
    ): Array<String> = Array(prompt?.size ?: 0) { password }
}
