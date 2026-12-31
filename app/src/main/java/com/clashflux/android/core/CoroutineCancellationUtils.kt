package com.clashflux.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/**
 * Runs [block] and wraps non-cancellation failures in [Result.failure], while always
 * rethrowing [CancellationException] to preserve structured concurrency cancellation.
 */
internal inline fun <R> runSuspendCatching(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/**
 * Executes an OkHttp [Call] asynchronously and bridges coroutine cancellation to [Call.cancel],
 * ensuring any unconsumed [Response] arriving during or after cancellation is safely closed.
 */
internal suspend fun Call.awaitResponse(): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            runCatching { cancel() }
        }

        enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    if (!continuation.isActive) {
                        runCatching { response.close() }
                        return
                    }
                    continuation.resume(response) { _, _, _ ->
                        runCatching { response.close() }
                    }
                }
            },
        )
    }
