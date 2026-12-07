package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * 纯本地内存轻量可观测性（无任何外部上报），用于量化调优词典、Pinned 工具清单与工具 `note`。
 *
 * 统计维度：
 * - `search_tools`：总检索次数、零命中率、Top 10 零命中查询；
 * - 工具调用：按工具名统计前置参数拦截次数、执行报错次数、P50/P95 耗时；
 * - `code_execute`：总执行数、首次成功率、超时率、常驻 Worker 命中率、平均内部调用数。
 */
internal class ToolHarnessMetrics {
    private val totalSearches = AtomicLong(0)
    private val zeroHitSearches = AtomicLong(0)
    private val zeroHitQueryCounts = ConcurrentHashMap<String, AtomicLong>()

    private val toolStats = ConcurrentHashMap<String, ToolStatBucket>()
    private val coercionCounts = ConcurrentHashMap<String, AtomicLong>()

    private val totalCodeRuns = AtomicLong(0)
    private val codeRunSuccesses = AtomicLong(0)
    private val codeRunTimeouts = AtomicLong(0)
    private val persistentWorkerHits = AtomicLong(0)
    private val totalInternalToolCalls = AtomicLong(0)

    private class ToolStatBucket {
        val totalCalls = AtomicLong(0)
        val preValidationRejections = AtomicLong(0)
        val argumentCoercions = AtomicLong(0)
        val executionErrors = AtomicLong(0)
        private val lock = Any()
        private val latencies = LongArray(MAX_LATENCY_SAMPLES)
        private var sampleCount = 0
        private var writeIndex = 0

        fun recordLatency(ms: Long) {
            val bounded = ms.coerceAtLeast(0L)
            synchronized(lock) {
                latencies[writeIndex] = bounded
                writeIndex = (writeIndex + 1) % MAX_LATENCY_SAMPLES
                if (sampleCount < MAX_LATENCY_SAMPLES) sampleCount++
            }
        }

        fun percentile(p: Double): Long {
            val copy = synchronized(lock) {
                if (sampleCount == 0) return 0L
                latencies.copyOf(sampleCount)
            }
            copy.sort()
            val idx = (ceil(p * copy.size).toInt() - 1).coerceIn(0, copy.lastIndex)
            return copy[idx]
        }
    }

    data class ToolMetricSnapshot(
        val toolName: String,
        val totalCalls: Long,
        val preValidationRejections: Long,
        val argumentCoercions: Long,
        val executionErrors: Long,
        val p50LatencyMs: Long,
        val p95LatencyMs: Long,
    )

    data class Snapshot(
        val totalSearches: Long,
        val zeroHitSearches: Long,
        val zeroHitRate: Double,
        val topZeroHitQueries: List<Pair<String, Long>>,
        val topArgumentCoercions: List<Pair<String, Long>>,
        val toolStats: List<ToolMetricSnapshot>,
        val totalCodeRuns: Long,
        val codeSuccessRate: Double,
        val codeTimeoutRate: Double,
        val persistentWorkerHitRate: Double,
        val avgInternalCallsPerCodeRun: Double,
    ) {
        fun toJson(): JsonObject = buildJsonObject {
            put("search", buildJsonObject {
                put("total", totalSearches)
                put("zeroHits", zeroHitSearches)
                put("zeroHitRate", zeroHitRate)
                put("topZeroHitQueries", buildJsonArray {
                    topZeroHitQueries.forEach { (q, count) ->
                        add(buildJsonObject {
                            put("query", q)
                            put("count", count)
                        })
                    }
                })
            })
            put("argumentCoercions", buildJsonArray {
                topArgumentCoercions.forEach { (signature, count) ->
                    add(buildJsonObject {
                        put("mapping", signature)
                        put("count", count)
                    })
                }
            })
            put("codeExecute", buildJsonObject {
                put("totalRuns", totalCodeRuns)
                put("successRate", codeSuccessRate)
                put("timeoutRate", codeTimeoutRate)
                put("persistentWorkerHitRate", persistentWorkerHitRate)
                put("avgInternalCalls", avgInternalCallsPerCodeRun)
            })
            put("tools", buildJsonArray {
                toolStats.forEach { stat ->
                    add(buildJsonObject {
                        put("name", stat.toolName)
                        put("totalCalls", stat.totalCalls)
                        put("preValidationRejections", stat.preValidationRejections)
                        put("argumentCoercions", stat.argumentCoercions)
                        put("executionErrors", stat.executionErrors)
                        put("p50LatencyMs", stat.p50LatencyMs)
                        put("p95LatencyMs", stat.p95LatencyMs)
                    })
                }
            })
        }
    }

    fun recordSearch(query: String, matchedTotal: Int) {
        totalSearches.incrementAndGet()
        if (matchedTotal == 0 && query.isNotBlank()) {
            zeroHitSearches.incrementAndGet()
            val normalized = query.trim().lowercase(Locale.ROOT).take(MAX_QUERY_KEY_CHARS)
            if (zeroHitQueryCounts.size < MAX_TRACKED_ZERO_HIT_QUERIES || zeroHitQueryCounts.containsKey(normalized)) {
                zeroHitQueryCounts.computeIfAbsent(normalized) { AtomicLong(0) }.incrementAndGet()
            }
        }
    }

    fun recordPreValidationRejection(toolName: String) {
        val bucket = toolStats.computeIfAbsent(toolName) { ToolStatBucket() }
        bucket.totalCalls.incrementAndGet()
        bucket.preValidationRejections.incrementAndGet()
    }

    fun recordArgumentCoercions(toolName: String, coercions: List<ArgumentCoercion>) {
        if (coercions.isEmpty()) return
        val bucket = toolStats.computeIfAbsent(toolName) { ToolStatBucket() }
        bucket.argumentCoercions.addAndGet(coercions.size.toLong())
        for (c in coercions) {
            val key = "$toolName.${c.path}: ${c.fromType}->${c.toType}".take(MAX_COERCION_KEY_CHARS)
            if (coercionCounts.size < MAX_TRACKED_COERCIONS || coercionCounts.containsKey(key)) {
                coercionCounts.computeIfAbsent(key) { AtomicLong(0) }.incrementAndGet()
            }
        }
    }

    fun recordToolCall(toolName: String, durationMs: Long, ok: Boolean) {
        val bucket = toolStats.computeIfAbsent(toolName) { ToolStatBucket() }
        bucket.totalCalls.incrementAndGet()
        if (!ok) bucket.executionErrors.incrementAndGet()
        bucket.recordLatency(durationMs)
    }

    fun recordCodeExecution(
        ok: Boolean,
        timedOut: Boolean,
        reusedPersistentWorker: Boolean,
        internalToolCallCount: Int,
    ) {
        totalCodeRuns.incrementAndGet()
        if (ok) codeRunSuccesses.incrementAndGet()
        if (timedOut) codeRunTimeouts.incrementAndGet()
        if (reusedPersistentWorker) persistentWorkerHits.incrementAndGet()
        totalInternalToolCalls.addAndGet(internalToolCallCount.coerceAtLeast(0).toLong())
    }

    fun snapshot(): Snapshot {
        val searches = totalSearches.get()
        val zeroHits = zeroHitSearches.get()
        val topQueries = zeroHitQueryCounts.entries
            .map { it.key to it.value.get() }
            .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
            .take(TOP_ZERO_HIT_LIMIT)

        val topCoercions = coercionCounts.entries
            .map { it.key to it.value.get() }
            .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
            .take(TOP_COERCION_LIMIT)

        val tools = toolStats.entries
            .map { (name, bucket) ->
                ToolMetricSnapshot(
                    toolName = name,
                    totalCalls = bucket.totalCalls.get(),
                    preValidationRejections = bucket.preValidationRejections.get(),
                    argumentCoercions = bucket.argumentCoercions.get(),
                    executionErrors = bucket.executionErrors.get(),
                    p50LatencyMs = bucket.percentile(0.50),
                    p95LatencyMs = bucket.percentile(0.95),
                )
            }
            .sortedByDescending { it.totalCalls }

        val runs = totalCodeRuns.get()
        return Snapshot(
            totalSearches = searches,
            zeroHitSearches = zeroHits,
            zeroHitRate = if (searches > 0) zeroHits.toDouble() / searches else 0.0,
            topZeroHitQueries = topQueries,
            topArgumentCoercions = topCoercions,
            toolStats = tools,
            totalCodeRuns = runs,
            codeSuccessRate = if (runs > 0) codeRunSuccesses.get().toDouble() / runs else 0.0,
            codeTimeoutRate = if (runs > 0) codeRunTimeouts.get().toDouble() / runs else 0.0,
            persistentWorkerHitRate = if (runs > 0) persistentWorkerHits.get().toDouble() / runs else 0.0,
            avgInternalCallsPerCodeRun = if (runs > 0) totalInternalToolCalls.get().toDouble() / runs else 0.0,
        )
    }

    fun reset() {
        totalSearches.set(0)
        zeroHitSearches.set(0)
        zeroHitQueryCounts.clear()
        toolStats.clear()
        coercionCounts.clear()
        totalCodeRuns.set(0)
        codeRunSuccesses.set(0)
        codeRunTimeouts.set(0)
        persistentWorkerHits.set(0)
        totalInternalToolCalls.set(0)
    }

    companion object {
        val global = ToolHarnessMetrics()
        private const val MAX_LATENCY_SAMPLES = 200
        private const val MAX_TRACKED_ZERO_HIT_QUERIES = 128
        private const val MAX_QUERY_KEY_CHARS = 80
        private const val TOP_ZERO_HIT_LIMIT = 10
        private const val MAX_TRACKED_COERCIONS = 128
        private const val MAX_COERCION_KEY_CHARS = 120
        private const val TOP_COERCION_LIMIT = 15
    }
}
