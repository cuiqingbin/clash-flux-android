package com.clashflux.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CoroutineCancellationUtilsTest {
    @Test
    fun runSuspendCatching_rethrowsCancellationAndWrapsRegularFailures() {
        val ok = runSuspendCatching { 42 }
        assertEquals(42, ok.getOrNull())

        val failed = runSuspendCatching { throw IllegalStateException("boom") }
        assertTrue(failed.isFailure)
        assertEquals("boom", failed.exceptionOrNull()?.message)

        try {
            runSuspendCatching { throw CancellationException("cancelled") }
            fail("Expected CancellationException to be rethrown")
        } catch (_: CancellationException) {
            // Expected
        }
    }

    @Test
    fun awaitResponse_cancelsOkHttpCallAndClosesLateResponseOnCoroutineCancellation() =
        runBlocking {
            val enqueued = CountDownLatch(1)
            val cancelled = AtomicBoolean(false)
            val responseClosed = AtomicBoolean(false)
            var capturedCallback: Callback? = null

            val request =
                Request
                    .Builder()
                    .url("http://127.0.0.1:9090/test")
                    .get()
                    .build()
            val fakeCall =
                object : Call {
                    override fun request(): Request = request

                    override fun execute(): Response = error("Not used")

                    override fun enqueue(responseCallback: Callback) {
                        capturedCallback = responseCallback
                        enqueued.countDown()
                    }

                    override fun cancel() {
                        cancelled.set(true)
                    }

                    override fun isExecuted(): Boolean = enqueued.count == 0L

                    override fun isCanceled(): Boolean = cancelled.get()

                    override fun timeout(): Timeout = Timeout.NONE

                    override fun clone(): Call = this
                }

            val job =
                launch(Dispatchers.IO) {
                    fakeCall.awaitResponse().close()
                }
            assertTrue("Call should be enqueued", enqueued.await(2, TimeUnit.SECONDS))

            job.cancel()
            job.join()

            assertTrue("Cancelling coroutine must invoke Call.cancel()", cancelled.get())

            // Simulate a late response callback firing after cancellation -> body must be closed
            val bodySource =
                object : okio.ForwardingSource(okio.Buffer().writeUtf8("late")) {
                    override fun close() {
                        responseClosed.set(true)
                        super.close()
                    }
                }
            val lateResponse =
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        object : okhttp3.ResponseBody() {
                            override fun contentType() = "text/plain".toMediaType()

                            override fun contentLength() = 4L

                            override fun source(): okio.BufferedSource =
                                okio.Buffer().apply {
                                    writeAll(bodySource)
                                }

                            override fun close() {
                                responseClosed.set(true)
                                super.close()
                            }
                        },
                    ).build()

            capturedCallback?.onResponse(fakeCall, lateResponse)
            assertTrue("Late response arriving after cancellation must be closed", responseClosed.get())
        }
}
