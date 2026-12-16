package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpProgressMonitor
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.shellQuote
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val START_TIMEOUT_MS = 30_000L
private const val STATUS_TIMEOUT_MS = 15_000L

// 终止脚本最多等命令自己退出 3 秒, 再加上连接的时间
private const val KILL_TIMEOUT_MS = 20_000L

// 查询间隔取已等待时间的十分之一: 短命令很快就能发现它结束了, 长命令不必频繁查询
private const val MIN_POLL_INTERVAL_MS = 1_000L
private const val MAX_POLL_INTERVAL_MS = 15_000L

// 没有退出码时, 隔多久确认一次进程还在
private const val LIVENESS_INTERVAL_MS = 60_000L

private const val EXIT_NOT_RUNNING = 3

/**
 * 启动命令, 参数: 任务目录、[SUPERVISE_SCRIPT]、要运行的命令。
 * 输入输出都和 SSH channel 脱开, 脚本返回后命令继续运行。
 */
private val START_SCRIPT = $$"""
    dir=$1
    mkdir -m 700 "$dir" || exit 1
    # 有 setsid 时命令自成一个进程组, 终止时能发给组里的所有进程; macOS 没有这个命令
    if command -v setsid > /dev/null 2>&1; then detach=setsid; else detach=nohup; fi
    $detach "$0" -c "$2" "$0" "$dir" "$3" > /dev/null 2>&1 < /dev/null &
    echo $! > "$dir/pid"

    # 顺便清掉早就结束的任务留下的日志
    find /tmp/ -maxdepth 1 -type d -user "$(id -u)" -name 'rikkahub-bg-*' -mtime +7 2>/dev/null | while read -r old; do
      [ -f "$old/exit" ] && rm -rf "$old"
    done
    exit 0
""".trimIndent()

/**
 * 在远程一直陪着命令运行, 命令结束后写下退出码。
 * 终止时信号会发给整个进程组: 空的处理函数让这个 shell 自己留下来, 又不像忽略信号那样会传给子进程。
 * 日志最多留 8 MiB：dd 一直排空管道，写满后只留下截断标记，避免持续输出撑爆服务器磁盘。
 */
private val SUPERVISE_SCRIPT = $$"""
    trap : HUP INT TERM
    if command -v mkfifo > /dev/null 2>&1 && command -v head > /dev/null 2>&1; then
      fifo="$1/output.pipe"
      rm -f "$fifo" "$1/exit.tmp"
      if mkfifo "$fifo"; then
        (
          if command -v perl > /dev/null 2>&1; then
            perl -e 'binmode STDIN; binmode STDOUT; my $left=shift; my $buf; while ($left > 0) { my $want=$left > 65536 ? 65536 : $left; my $n=sysread(STDIN,$buf,$want); last if !defined($n) || $n == 0; my $off=0; while ($off < $n) { my $w=syswrite(STDOUT,$buf,$n-$off,$off); last if !defined($w) || $w == 0; $off+=$w; } $left-=$n; }' 8384512 > "$1/output.log"
          elif command -v stdbuf > /dev/null 2>&1; then
            stdbuf -o0 head -c 8384512 > "$1/output.log"
          else
            head -c 8384512 > "$1/output.log"
          fi
          # head 可能多读走管道里的数据，只看剩余字节会漏掉截断标记，所以日志写满也算截断
          extra=$(dd bs=1 count=1 2>/dev/null | wc -c)
          size=$(wc -c < "$1/output.log" 2>/dev/null || echo 0)
          if [ $((extra + 0)) -gt 0 ] || [ $((size + 0)) -ge 8384512 ]; then
            printf '\n[output truncated at 8 MiB]\n' >> "$1/output.log"
            dd bs=4096 > /dev/null 2>&1
          fi
          rm -f "$fifo"
        ) < "$fifo" &
        reader=$!
        "$0" -c "$2" > "$fifo" 2>&1
        status=$?
        rm -f "$fifo"
        # 等读管道的子进程把日志写完再写退出码，否则刚看到退出码时日志尾部可能还没落盘。
        # 命令留下的后台进程可能一直占着输出，最多等 5 秒
        n=0
        while kill -0 "$reader" 2>/dev/null && [ $n -lt 50 ]; do
          sleep 0.1 2>/dev/null || sleep 1
          n=$((n + 1))
        done
        echo $status > "$1/exit.tmp" && mv "$1/exit.tmp" "$1/exit"
        exit 0
      fi
    fi
    "$0" -c "$2" > "$1/output.log" 2>&1
    echo $? > "$1/exit.tmp" && mv "$1/exit.tmp" "$1/exit"
""".trimIndent()

// 服务器重启后, 原来的进程号可能已经属于别的进程, 所以还要核对它的命令行里有这个任务的目录
private val FIND_PROCESS = $$"""
    dir=$1
    pid=$(cat "$dir/pid" 2>/dev/null)
    running() {
      kill -0 "$pid" 2>/dev/null || return 1
      if [ -r "/proc/$pid/cmdline" ]; then tr '\0' '\n' < "/proc/$pid/cmdline"; else ps -ww -o args= -p "$pid"; fi |
        grep -qF -- "$dir"
    }
""".trimIndent()

private val STATUS_SCRIPT = "$FIND_PROCESS\nrunning || exit $EXIT_NOT_RUNNING"

/** 终止命令派生的所有进程, 3 秒内没有退出就强杀; 最后一行输出退出码 */
private val KILL_SCRIPT = FIND_PROCESS + "\n" + $$"""
    descendants() {
      { ps -e -o pid= -o ppid= 2>/dev/null || ps -o pid,ppid; } | awk -v root="$pid" '
        { parent[$1] = $2 }
        END {
          for (p in parent) {
            q = p
            while (q != root && (q in parent) && parent[q] != q) q = parent[q]
            if (q == root && p != root) print p
          }
        }'
    }
    alive() {
      for p in "$pid" $targets; do kill -0 "$p" 2>/dev/null && return 0; done
      kill -0 "-$pid" 2>/dev/null
    }
    if [ ! -f "$dir/exit" ] && running; then
      targets=$(descendants)
      kill -TERM $targets 2>/dev/null
      kill -TERM "-$pid" 2>/dev/null
      n=0
      while alive && [ $n -lt 30 ]; do
        sleep 0.1 2>/dev/null || sleep 1
        n=$((n + 1))
      done
      kill -KILL $targets $(descendants) "$pid" 2>/dev/null
      kill -KILL "-$pid" 2>/dev/null
    fi
    if [ -d "$dir" ] && [ ! -f "$dir/exit" ]; then
      echo 137 > "$dir/exit.tmp" && mv "$dir/exit.tmp" "$dir/exit"
    fi
    cat "$dir/exit" 2>/dev/null
    exit 0
""".trimIndent()

/**
 * 在远程主机上脱离 SSH 连接运行的命令: 断线、应用退出都不影响它, 凭任务 id 随时可以重新接上。
 *
 * 状态都在远程的任务目录里: output.log 是输出, pid 是 [SUPERVISE_SCRIPT] 的进程号, exit 在命令结束后写入退出码。
 */
internal class SshBackgroundCommand(
    private val pool: SshConnectionPool,
    private val workspaceId: String,
    private val config: SshConnectionConfig,
    taskId: String,
) : WorkspaceBackgroundCommand {
    private val dir = "/tmp/rikkahub-bg-$taskId"
    private val pidFile = "$dir/pid"
    private val exitFile = "$dir/exit"

    // 命令被 kill 终止后的退出码, 让 waitFor 不必等到下次查询
    private val killed = CompletableFuture<Int?>()

    override val logPath = "$dir/output.log"

    /** 在远程启动命令, 返回时命令已经在运行; 抛异常时命令可能启动了也可能没有, 需要调用方再 [kill] 一次 */
    fun start(remoteCommand: (SshConnection) -> String) {
        val result = pool.use(workspaceId, config, retry = false) { connection ->
            connection.exec(
                connection.script(START_SCRIPT, SUPERVISE_SCRIPT, remoteCommand(connection)),
                START_TIMEOUT_MS,
            )
        }
        if (result.exitCode != 0) {
            throw IOException(
                "Failed to start background command: " +
                    result.stderr.trim().ifEmpty { "exit code ${result.exitCode}" }
            )
        }
    }

    override fun waitFor(): Int? {
        val startedAt = System.nanoTime()
        var checkedAt: Long? = null
        while (true) {
            readExitCode()?.let { return it }
            val now = System.nanoTime()
            if (checkedAt == null || now - checkedAt >= TimeUnit.MILLISECONDS.toNanos(LIVENESS_INTERVAL_MS)) {
                // 进程没了又没有退出码: 服务器重启过, 或者外层 shell 也被强杀了; 再读一次是因为命令可能刚好在两次查询之间结束
                if (!isRunning()) return readExitCode()
                checkedAt = now
            }
            val interval = (TimeUnit.NANOSECONDS.toMillis(now - startedAt) / 10)
                .coerceIn(MIN_POLL_INTERVAL_MS, MAX_POLL_INTERVAL_MS)
            try {
                return killed.get(interval, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // 还在运行, 继续查询
            }
        }
    }

    override fun outputSize(): Long = remote { connection ->
        connection.sftp { it.statOrNull(logPath)?.size ?: 0L }
    }

    override fun readOutput(offset: Long, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        return remote { connection ->
            connection.sftp { sftp ->
                if (sftp.statOrNull(logPath) == null) ByteArray(0) else sftp.read(logPath, offset, maxBytes)
            }
        }
    }

    override fun kill() {
        val result = remote { connection ->
            connection.exec(connection.script(KILL_SCRIPT), KILL_TIMEOUT_MS, bypassSlotLimit = true)
                // 没有退出码说明连接在脚本结束之前断了, 抛出来让连接池重连重试
                .also { if (it.exitCode < 0) throw IOException("SSH connection was lost while stopping the command") }
        }
        if (result.exitCode != 0) {
            throw IOException("Failed to stop background command: ${result.stderr.trim()}")
        }
        killed.complete(result.stdout.trim().lines().last().toIntOrNull())
    }

    // 两个文件分别在启动和结束时写下, 时间都取自服务器, 不受手机时钟影响
    override fun runDurationMillis(): Long? = remote { connection ->
        connection.sftp { sftp ->
            val startedAt = sftp.statOrNull(pidFile)?.mTime ?: return@sftp null
            val endedAt = sftp.statOrNull(exitFile)?.mTime ?: return@sftp null
            TimeUnit.SECONDS.toMillis((endedAt - startedAt).toLong()).coerceAtLeast(0)
        }
    }

    /** 命令还没结束时返回 null */
    private fun readExitCode(): Int? = remote { connection ->
        connection.sftp { sftp ->
            if (sftp.statOrNull(exitFile) == null) return@sftp null
            sftp.read(exitFile, offset = 0, maxBytes = 16).decodeToString().trim().toIntOrNull()
        }
    }

    private fun isRunning(): Boolean {
        val result = remote { connection ->
            connection.exec(connection.script(STATUS_SCRIPT), STATUS_TIMEOUT_MS)
        }
        return when (result.exitCode) {
            0 -> true
            EXIT_NOT_RUNNING -> false
            else -> throw IOException("Failed to check background command: ${result.stderr.trim()}")
        }
    }

    private fun SshConnection.script(script: String, vararg args: String): String =
        listOf(shell, "-c", script, shell, dir, *args).joinToString(" ") { it.shellQuote() }

    /** 这里的操作都可以重复执行, 断线时重连重试一次; 连不上统一抛出 [IOException], 被中断时抛出 [InterruptedException] */
    private fun <T> remote(block: (SshConnection) -> T): T = try {
        pool.use(workspaceId, config, retry = true, block)
    } catch (e: Exception) {
        if (e.isInterruption()) throw InterruptedException().apply { initCause(e) }
        throw e as? IOException ?: IOException("SSH error: ${e.message}", e)
    }
}

/** 从 [offset] 起读取至多 [maxBytes] 字节; 日志可能一直在增长, 读够就停, 不等到文件末尾 */
private fun ChannelSftp.read(path: String, offset: Long, maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val limit = object : SftpProgressMonitor {
        override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit

        override fun count(count: Long): Boolean = output.size() < maxBytes

        override fun end() = Unit
    }
    get(path.sftpQuote(), output, limit, ChannelSftp.RESUME, offset)
    return output.toByteArray().let { if (it.size > maxBytes) it.copyOf(maxBytes) else it }
}
