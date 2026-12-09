package me.rerere.workspace.ssh

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 按工作区复用 SSH 连接; 配置变化或连接断开时重新连接。
 *
 * 空闲超过 [idleTimeoutMillis] 且没有进行中操作 (包括打开着的 [SshShell]) 的连接会被关闭,
 * 下次使用时再重连, 避免连接和 keepalive 在 App 存活期间一直挂着。
 *
 * 清理任务持有连接池本身, 不再使用时必须调用 [close] 停止调度线程并关闭所有连接。
 */
class SshConnectionPool(
    private val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MS,
    sweepIntervalMillis: Long = DEFAULT_SWEEP_INTERVAL_MS,
    /** 打开 channel 并等待请求回应的超时 */
    private val channelTimeoutMillis: Int = SshConnection.DEFAULT_CHANNEL_TIMEOUT_MS,
    /** 单条 SSH 连接最多并发打开的 exec/shell channel 数量, 避免打满服务端 MaxSessions */
    private val maxConcurrentChannels: Int = SshConnection.DEFAULT_MAX_CONCURRENT_CHANNELS,
) : Closeable {
    private val connections = ConcurrentHashMap<String, PooledConnection>()

    // 按工作区串行化建连; 可中断地等待, 前一个建连卡住时被取消的调用方能及时返回
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    // 关闭与新连接登记共用这把锁: close() 在锁内标记关闭并取走已登记的连接,
    // 登记前在锁内检查 closed, 关闭期间才建好的连接会自行释放, 不会遗留在已关闭的池里
    private val lifecycleLock = Any()

    @Volatile
    private var closed = false
    private val sweeper = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ssh-idle-sweeper").apply { isDaemon = true }
    }

    init {
        sweeper.scheduleWithFixedDelay(
            // 定时任务抛异常后不会再被调度, 这里吞掉异常保证后续还能清理
            { runCatching { closeIdle() } },
            sweepIntervalMillis,
            sweepIntervalMillis,
            TimeUnit.MILLISECONDS,
        )
    }

    /** 用一条临时连接测试配置, 不进入连接池 */
    fun probe(config: SshConnectionConfig): SshProbeResult = SshConnection.probe(config)

    fun close(id: String) {
        lockOf(id).withLock {
            connections.remove(id)?.connection?.close()
        }
    }

    /**
     * 设备默认网络变化 (如 WiFi 切到流量、连上 VPN) 后调用, 让之后的操作在新网络上重新建连。
     *
     * 旧连接的 socket 仍绑在上一个网络上: 那个网络已经不通时, 要等 keepalive 连续超时
     * (约 90 秒) 才会发现连接断开, 期间复用它的新操作都会卡住。这里把现有连接全部移出连接池:
     * 空闲的立即关闭; 正在使用的 (终端、常驻进程、进行中的命令) 不打断, 等最后一个使用方释放后再关闭。
     *
     * @return 受影响的工作区 id, 调用方可据此重置挂在这些连接上的长连接资源
     */
    fun invalidateAll(): Set<String> {
        val affected = mutableSetOf<String>()
        for (id in connections.keys.toList()) {
            lockOf(id).withLock {
                connections.remove(id)?.let { pooled ->
                    affected += id
                    pooled.retire()
                }
            }
        }
        return affected
    }

    /** 停止空闲清理并关闭所有连接, 之后连接池不能再使用 */
    override fun close() {
        // 不等正在建立的连接, 它们登记时会看到 closed
        val remaining = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            connections.values.toList().also { connections.clear() }
        }
        sweeper.shutdownNow()
        remaining.forEach { it.connection.close() }
    }

    /**
     * 在 [id] 对应的连接上执行 [block]。连接已断开时重连并重试一次:
     * [retry] 为 true 表示操作可重复执行; 否则只在请求尚未发出 (打开 channel 失败) 时重试。
     */
    internal fun <T> use(
        id: String,
        config: SshConnectionConfig,
        retry: Boolean,
        block: (SshConnection) -> T,
    ): T {
        val pooled = acquire(id, config)
        return try {
            block(pooled.connection)
        } catch (e: Exception) {
            if (e.isInterruption()) throw e
            val channelOpenError = e as? SshChannelOpenException
            if (channelOpenError != null &&
                channelOpenError.sessionAlive &&
                pooled.connection.isConnected &&
                pooled.activeCount > 1
            ) {
                // 连接本身仍存活且有其他终端/进程正在复用, 避免因服务端 MaxSessions 满而踢断整条连接
                throw e
            }
            val channelFailed = channelOpenError != null
            if (pooled.connection.isConnected && !channelFailed) throw e
            evict(id, pooled)
            if (!retry && !channelFailed) throw e
            val retried = acquire(id, config)
            try {
                block(retried.connection)
            } finally {
                retried.release()
            }
        } finally {
            pooled.release()
        }
    }

    /**
     * 在 [id] 对应的连接上打开交互式 shell, shell 关闭前一直占用这条连接。
     * 只在 channel 没打开 (请求尚未发出) 时重连重试一次。
     */
    internal fun openShell(
        id: String,
        config: SshConnectionConfig,
        open: (SshConnection, onClose: () -> Unit) -> SshShell,
    ): SshShell = openManaged(id, config, open)

    /**
     * 在 [id] 对应的连接上打开长连接资源（如交互式 shell 或流式进程），关闭前一直占用连接租约。
     * 只在 channel 没打开 (请求尚未发出) 时重连重试一次。
     */
    internal fun <T> openManaged(
        id: String,
        config: SshConnectionConfig,
        open: (SshConnection, onClose: () -> Unit) -> T,
    ): T {
        val pooled = acquire(id, config)
        return try {
            open(pooled.connection, pooled::release)
        } catch (e: Exception) {
            val hasOtherActiveUses = pooled.activeCount > 1
            pooled.release()
            if (e.isInterruption()) throw e
            val channelOpenError = e as? SshChannelOpenException
            if (channelOpenError != null &&
                channelOpenError.sessionAlive &&
                pooled.connection.isConnected &&
                hasOtherActiveUses
            ) {
                throw e
            }
            val channelFailed = channelOpenError != null
            if (pooled.connection.isConnected && !channelFailed) throw e
            evict(id, pooled)
            if (!channelFailed) throw e
            val retried = acquire(id, config)
            try {
                open(retried.connection, retried::release)
            } catch (retryError: Exception) {
                retried.release()
                throw retryError
            }
        }
    }

    /** 连接池里 [id] 是否有可用连接, 供测试观察空闲断开 */
    internal fun isConnected(id: String): Boolean = connections[id]?.connection?.isConnected == true

    // 在锁内登记使用, 清理线程同样持锁检查, 保证拿到手的连接不会被当成空闲关掉
    private fun acquire(id: String, config: SshConnectionConfig): PooledConnection {
        val lock = lockOf(id)
        lock.lockInterruptibly()
        try {
            check(!closed) { "SSH connection pool is closed" }
            connections[id]?.let { existing ->
                if (existing.connection.config == config && existing.connection.isConnected) {
                    existing.retain()
                    return existing
                }
                connections.remove(id)
                existing.connection.close()
            }
            // 被取消时放弃等待, 之后建好的连接直接关掉
            val connection = awaitInterruptibly(
                step = { SshConnection.open(config, channelTimeoutMillis, maxConcurrentChannels) },
                onAbandoned = { it.close() },
            )
            val pooled = PooledConnection(connection).also { it.retain() }
            synchronized(lifecycleLock) {
                if (!closed) {
                    connections[id] = pooled
                    return pooled
                }
            }
            pooled.connection.close()
            throw IllegalStateException("SSH connection pool is closed")
        } finally {
            lock.unlock()
        }
    }

    private fun evict(id: String, pooled: PooledConnection) {
        lockOf(id).withLock {
            connections.remove(id, pooled)
        }
        pooled.connection.close()
    }

    private fun closeIdle() {
        val now = System.nanoTime()
        connections.forEach { (id, pooled) ->
            lockOf(id).withLock {
                if (connections[id] === pooled && pooled.isIdle(now, idleTimeoutMillis)) {
                    connections.remove(id)
                    pooled.connection.close()
                }
            }
        }
    }

    private fun lockOf(id: String): ReentrantLock = locks.computeIfAbsent(id) { ReentrantLock() }

    private class PooledConnection(val connection: SshConnection) {
        private val activeUses = AtomicInteger()

        // 已移出连接池: 不会再被 retain, 最后一个使用方释放时关闭
        @Volatile
        private var retired = false
        private val closedOnRetire = AtomicBoolean(false)

        @Volatile
        private var lastUsedAt = System.nanoTime()

        val activeCount: Int
            get() = activeUses.get()

        fun retain() {
            activeUses.incrementAndGet()
        }

        fun release() {
            lastUsedAt = System.nanoTime()
            if (activeUses.decrementAndGet() == 0 && retired) closeRetired()
        }

        /**
         * 只在持有该工作区锁、且已从连接池移除后调用。
         * 与 [release] 并发时, 先改计数的一方和先置标记的一方至少有一个会看到对方, 不会漏关。
         */
        fun retire() {
            retired = true
            if (activeUses.get() == 0) closeRetired()
        }

        private fun closeRetired() {
            if (closedOnRetire.compareAndSet(false, true)) connection.close()
        }

        fun isIdle(now: Long, timeoutMillis: Long): Boolean =
            activeUses.get() == 0 && now - lastUsedAt >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    }

    private companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 10 * 60_000L
        const val DEFAULT_SWEEP_INTERVAL_MS = 30_000L
    }
}
