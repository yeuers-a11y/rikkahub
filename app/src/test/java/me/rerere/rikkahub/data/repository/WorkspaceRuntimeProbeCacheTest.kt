package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.service.FreshConversationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceRuntimeProbeCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `singleflight merges concurrent probes and cold start returns persisted snapshot immediately`() = runBlocking {
        val cacheFile = tempFolder.newFile("runtime_caps.json")
        val initialCaps = WorkspaceRuntimeCapabilities(
            hasPython3 = true,
            pythonVersion = "3.12.4",
            hasNode = true,
            nodeVersion = "v22.1.0",
            installedPyPackages = setOf("numpy", "pandas"),
        )

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache1 = WorkspaceRuntimeProbeCache(cacheFile = cacheFile, scope = scope1)
            val gate = CompletableDeferred<Unit>()
            val probeCalls = AtomicInteger(0)

            val d1 = async {
                cache1.getOrProbe("ws-1", "LOCAL:ws-1:0") {
                    probeCalls.incrementAndGet()
                    gate.await()
                    initialCaps
                }
            }
            val d2 = async {
                cache1.getOrProbe("ws-1", "LOCAL:ws-1:0") {
                    probeCalls.incrementAndGet()
                    gate.await()
                    initialCaps
                }
            }
            gate.complete(Unit)

            assertEquals(initialCaps, d1.await())
            assertEquals(initialCaps, d2.await())
            assertEquals(1, probeCalls.get())
            // 等异步写盘完成
            delay(50)
        } finally {
            scope1.cancel()
        }

        val updatedCaps = initialCaps.copy(installedPyPackages = setOf("numpy", "pandas", "scipy"))
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache2 = WorkspaceRuntimeProbeCache(cacheFile = cacheFile, scope = scope2)
            val bgStarted = CompletableDeferred<Unit>()
            val bgGate = CompletableDeferred<Unit>()

            val coldStartHit = cache2.getOrProbe("ws-1", "LOCAL:ws-1:0") {
                bgStarted.complete(Unit)
                bgGate.await()
                updatedCaps
            }
            // 冷启动首次调用不阻塞在 bgGate 上，直接拿到上次落盘结果
            assertEquals(initialCaps, coldStartHit)
            bgStarted.await()
            bgGate.complete(Unit)

            // 后台刷新完成后内存已更新为最新探测结果
            var attempts = 0
            while (cache2.getFreshInMemory("ws-1") != updatedCaps && attempts++ < 50) {
                delay(10)
            }
            assertEquals(updatedCaps, cache2.getFreshInMemory("ws-1"))
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun `fresh conversation registry tracks minted ids until unmarked`() {
        val id = FreshConversationRegistry.mint()
        assertTrue(FreshConversationRegistry.isFresh(id))
        FreshConversationRegistry.unmark(id)
        assertFalse(FreshConversationRegistry.isFresh(id))
    }
}
