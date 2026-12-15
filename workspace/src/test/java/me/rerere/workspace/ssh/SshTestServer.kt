package me.rerere.workspace.ssh

import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertThrows
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** 嵌入式 SSH/SFTP 服务器, 命令用本机的 /bin/sh 执行 */
class SshTestServer : ExternalResource() {
    private val folder = TemporaryFolder()
    private lateinit var server: SshServer
    private lateinit var hostKey: SshHostKey

    lateinit var remoteDir: File
        private set

    /** 命令的 TMPDIR, 用来检查临时文件有没有清理 */
    lateinit var tempDir: File
        private set

    val port: Int get() = server.port

    override fun before() {
        folder.create()
        remoteDir = folder.newFolder("remote").canonicalFile
        tempDir = folder.newFolder("tmp").canonicalFile
        server = start(port = 0)
        hostKey = assertThrows(SshUnknownHostKeyException::class.java) {
            SshConnectionPool().use { it.probe(config(port, hostKey = null)) }
        }.hostKey
    }

    override fun after() {
        server.stop(true)
        folder.delete()
    }

    fun config(port: Int = this.port): SshConnectionConfig = config(port, hostKey)

    fun stop() = server.stop(true)

    /** 在原来的端口上重新启动, 主机密钥不变 */
    fun restart() {
        server = start(server.port)
    }

    private fun config(port: Int, hostKey: SshHostKey?) = SshConnectionConfig(
        host = "127.0.0.1",
        port = port,
        username = USER,
        authType = SshAuthType.PASSWORD,
        password = PASSWORD,
        remoteDir = remoteDir.path,
        hostKey = hostKey,
    )

    private fun start(port: Int): SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        this.port = port
        keyPairProvider = SimpleGeneratorHostKeyProvider(File(folder.root, "host_key").toPath())
        passwordAuthenticator =
            PasswordAuthenticator { username, password, _ -> username == USER && password == PASSWORD }
        subsystemFactories = listOf(SftpSubsystemFactory())
        commandFactory = CommandFactory { channel, command ->
            // 用空的 HOME 跑命令, 避免开发机上的 shell 配置往 stdout 打印内容
            ProcessShellFactory(
                command,
                "/usr/bin/env",
                "HOME=${folder.root.path}",
                "TMPDIR=${tempDir.path}",
                "/bin/sh",
                "-c",
                command,
            ).createShell(channel)
        }
        start()
    }

    private companion object {
        const val USER = "tester"
        const val PASSWORD = "secret"
    }
}

/** TCP 代理, 客户端发出指定的字节数之后断开或者停住, 用来复现上传中途断网 */
class FlakyProxy(private val targetPort: Int, private val targetHost: String = "127.0.0.1") : Closeable {
    // 接收缓冲区开小一点, 停住之后客户端的写入很快就会卡住
    private val listener = ServerSocket().apply {
        receiveBufferSize = 16 * 1024
        bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8)
    }
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val remaining = AtomicLong(Long.MAX_VALUE)

    @Volatile
    private var stall = false

    /** 达到 [cutAfter] 或 [stallAfter] 指定的字节数时放行 */
    val limitReached = CountDownLatch(1)

    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                val upstream = Socket(targetHost, targetPort)
                sockets += client
                sockets += upstream
                thread(isDaemon = true) { runCatching { upload(client, upstream) } }
                thread(isDaemon = true) {
                    runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) }
                    client.close()
                }
            }
        }
    }

    /** 再转发 [bytes] 字节后断开连接 */
    fun cutAfter(bytes: Long) {
        stall = false
        remaining.set(bytes)
    }

    /** 再转发 [bytes] 字节后不再转发, 但连接还开着 */
    fun stallAfter(bytes: Long) {
        stall = true
        remaining.set(bytes)
    }

    fun reset() = remaining.set(Long.MAX_VALUE)

    private fun upload(client: Socket, upstream: Socket) {
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = client.getInputStream().read(buffer)
            if (read < 0) break
            if (remaining.addAndGet(-read.toLong()) < 0) {
                limitReached.countDown()
                if (stall) return
                break
            }
            upstream.getOutputStream().write(buffer, 0, read)
        }
        client.close()
        upstream.close()
    }

    override fun close() {
        listener.close()
        sockets.toList().forEach { runCatching { it.close() } }
    }
}
