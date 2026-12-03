package me.rerere.common.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.internal.closeQuietly
import okio.IOException
import kotlin.coroutines.resumeWithException

suspend fun Call.await(): Response {
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            runCatching { cancel() }
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, _, _ ->
                    response.closeQuietly()
                }
            }
        })
    }
}

/**
 * 在 IO 线程发起请求并消费响应（包括读取响应体），协程被取消或超时时立即 cancel 底层 OkHttp [Call]，
 * 防止阻塞在 `response.body.string()` 上直到 readTimeout 才返回。
 */
suspend fun <T> Call.awaitAndUse(block: (Response) -> T): T = withContext(Dispatchers.IO) {
    val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
        if (cause != null) runCatching { cancel() }
    }
    try {
        await().use(block)
    } finally {
        cancelHandle.dispose()
    }
}
