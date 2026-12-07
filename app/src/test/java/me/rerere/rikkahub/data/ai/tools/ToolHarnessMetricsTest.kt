package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.repository.parseRuntimeCapabilitiesOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolHarnessMetricsTest {
    @Test
    fun `metrics tracks search zero-hit rate, tool latencies, and code execution stats`() {
        val metrics = ToolHarnessMetrics()
        metrics.recordSearch("凭证", matchedTotal = 3)
        metrics.recordSearch("不存在的能力", matchedTotal = 0)
        metrics.recordSearch("不存在的能力", matchedTotal = 0)
        metrics.recordSearch("冷门词", matchedTotal = 0)

        metrics.recordPreValidationRejection("mcp__Finance__search_vouchers")
        for (ms in listOf(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 200L)) {
            metrics.recordToolCall("mcp__Finance__search_vouchers", durationMs = ms, ok = ms < 200L)
        }

        metrics.recordCodeExecution(
            ok = true,
            timedOut = false,
            reusedPersistentWorker = false,
            internalToolCallCount = 3
        )
        metrics.recordCodeExecution(
            ok = true,
            timedOut = false,
            reusedPersistentWorker = true,
            internalToolCallCount = 5
        )
        metrics.recordCodeExecution(
            ok = false,
            timedOut = true,
            reusedPersistentWorker = true,
            internalToolCallCount = 1
        )

        val snap = metrics.snapshot()
        assertEquals(4L, snap.totalSearches)
        assertEquals(3L, snap.zeroHitSearches)
        assertEquals(0.75, snap.zeroHitRate, 1e-6)
        assertEquals("不存在的能力" to 2L, snap.topZeroHitQueries.first())

        val voucherStat = snap.toolStats.single { it.toolName == "mcp__Finance__search_vouchers" }
        assertEquals(11L, voucherStat.totalCalls)
        assertEquals(1L, voucherStat.preValidationRejections)
        assertEquals(1L, voucherStat.executionErrors)
        assertEquals(50L, voucherStat.p50LatencyMs)
        assertEquals(200L, voucherStat.p95LatencyMs)

        assertEquals(3L, snap.totalCodeRuns)
        assertEquals(2.0 / 3.0, snap.codeSuccessRate, 1e-6)
        assertEquals(1.0 / 3.0, snap.codeTimeoutRate, 1e-6)
        assertEquals(2.0 / 3.0, snap.persistentWorkerHitRate, 1e-6)
        assertEquals(3.0, snap.avgInternalCallsPerCodeRun, 1e-6)

        val json = snap.toJson()
        assertEquals(4, json["search"]!!.jsonObject["total"]!!.jsonPrimitive.int)
        assertEquals(3, json["codeExecute"]!!.jsonObject["totalRuns"]!!.jsonPrimitive.int)
        assertEquals(3.0, json["codeExecute"]!!.jsonObject["avgInternalCalls"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(1, json["tools"]!!.jsonArray.size)
    }

    @Test
    fun `parseRuntimeCapabilitiesOutput parses python, node, and pre-installed packages deterministically`() {
        val stdout = """
            PY:3.11.8
            PKGS:pandas,numpy,openpyxl,matplotlib
            NODE:v20.12.1
        """.trimIndent()
        val caps = parseRuntimeCapabilitiesOutput(stdout)!!
        assertTrue(caps.hasPython3)
        assertEquals("3.11.8", caps.pythonVersion)
        assertTrue(caps.hasNode)
        assertEquals("v20.12.1", caps.nodeVersion)
        assertEquals(setOf("matplotlib", "numpy", "openpyxl", "pandas"), caps.installedPyPackages)

        val nodeOnly = parseRuntimeCapabilitiesOutput("PY:no\nNODE:v22.0.0\n")!!
        assertFalse(nodeOnly.hasPython3)
        assertTrue(nodeOnly.hasNode)
        assertEquals("v22.0.0", nodeOnly.nodeVersion)
        assertTrue(nodeOnly.installedPyPackages.isEmpty())

        assertNull(parseRuntimeCapabilitiesOutput("unrelated MOTD output"))
    }
}
