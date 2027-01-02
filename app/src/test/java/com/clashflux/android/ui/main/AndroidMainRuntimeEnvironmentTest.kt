package com.clashflux.android.ui.main

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AndroidMainRuntimeEnvironmentTest {
    private fun buildProbeClient(handler: (Interceptor.Chain) -> Response): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(Interceptor(handler))
            .build()

    private fun emptyResponse(
        chain: Interceptor.Chain,
        code: Int,
    ): Response =
        Response
            .Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body("".toResponseBody("text/plain".toMediaType()))
            .build()

    @Test
    fun `executeDirectHttpDelayProbe accepts 2xx and 204 coerces minimum 1ms and rejects non-success or errors`() =
        runTest {
            var now = 1000L
            val client204 =
                buildProbeClient { chain ->
                    assertEquals("HEAD", chain.request().method)
                    emptyResponse(chain, 204)
                }
            assertEquals(
                1,
                executeDirectHttpDelayProbe(
                    client = client204,
                    url = "https://example.com/generate_204",
                    nowMs = { now },
                ),
            )

            val tick = AtomicInteger(0)
            val client200 = buildProbeClient { chain -> emptyResponse(chain, 200) }
            assertEquals(
                42,
                executeDirectHttpDelayProbe(
                    client = client200,
                    url = "https://example.com/ok",
                    nowMs = { if (tick.getAndIncrement() == 0) 1000L else 1042L },
                ),
            )

            for (code in listOf(302, 403, 404, 500)) {
                val nonSuccessClient = buildProbeClient { chain -> emptyResponse(chain, code) }
                assertEquals(
                    -1,
                    executeDirectHttpDelayProbe(
                        client = nonSuccessClient,
                        url = "https://example.com/status-$code",
                    ),
                )
            }

            val failingClient = buildProbeClient { throw IOException("timeout") }
            assertEquals(
                -1,
                executeDirectHttpDelayProbe(
                    client = failingClient,
                    url = "https://example.com/timeout",
                ),
            )
        }

    @Test
    fun `resolveTcpProbeAddress uses underlying DNS when present throws on empty underlying result and falls back only when null`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val fallbackAddr = InetAddress.getByName("127.0.0.2")

        // When underlying network exists and returns addresses -> uses first address without calling fallback
        var fallbackCalls = 0
        val resolvedUnderlying =
            resolveTcpProbeAddress(
                target = "probe.example",
                hasUnderlyingNetwork = true,
                underlyingLookup = { arrayOf(loopback) },
                fallbackLookup = {
                    fallbackCalls++
                    fallbackAddr
                },
            )
        assertEquals(loopback, resolvedUnderlying)
        assertEquals(0, fallbackCalls)

        // When underlying network exists but resolves empty -> throws UnknownHostException without calling system fallback
        try {
            resolveTcpProbeAddress(
                target = "missing.example",
                hasUnderlyingNetwork = true,
                underlyingLookup = { emptyArray() },
                fallbackLookup = {
                    fallbackCalls++
                    fallbackAddr
                },
            )
            fail("Expected UnknownHostException when underlying network returns empty result")
        } catch (e: UnknownHostException) {
            assertTrue(e.message?.contains("missing.example") == true)
            assertEquals(0, fallbackCalls)
        }

        // When underlying network is null -> falls back to system resolver
        val resolvedFallback =
            resolveTcpProbeAddress(
                target = "fallback.example",
                hasUnderlyingNetwork = false,
                underlyingLookup = { null },
                fallbackLookup = {
                    fallbackCalls++
                    fallbackAddr
                },
            )
        assertEquals(fallbackAddr, resolvedFallback)
        assertEquals(1, fallbackCalls)
    }

    @Test
    fun `executeTcpConnectDelayProbe measures loopback socket delay and returns -1 on dns failure`() =
        runBlocking {
            val loopback = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, loopback).use { server ->
                val rtt =
                    executeTcpConnectDelayProbe(
                        host = "loopback.test",
                        port = server.localPort,
                        hasUnderlyingNetwork = true,
                        underlyingLookup = { arrayOf(loopback) },
                        timeoutMs = 1500,
                    )
                assertTrue("Expected positive loopback RTT, got $rtt", rtt >= 1)
            }

            val failedDns =
                executeTcpConnectDelayProbe(
                    host = "unresolvable.test",
                    port = 443,
                    hasUnderlyingNetwork = true,
                    underlyingLookup = { emptyArray() },
                    timeoutMs = 500,
                )
            assertEquals(-1, failedDns)
        }

    @Test
    fun `executeNativeHealthCheck handles completion timeout fallback cancellation and error fallback`() =
        runTest {
            val groupJson =
                """
                {
                  "name": "Proxy",
                  "type": "Selector",
                  "now": "NodeA",
                  "proxies": [
                    {"name": "NodeA", "type": "Shadowsocks", "delay": 35},
                    {"name": "NodeB", "type": "Trojan", "delay": 120}
                  ]
                }
                """.trimIndent()

            // 1. Completes immediately and returns parsed delays
            val completed =
                executeNativeHealthCheck(
                    groupName = "Proxy",
                    triggerHealthCheck = { deferred, _ -> deferred.complete(Unit) },
                    queryGroupJson = { groupJson },
                    timeoutMs = 100L,
                )
            assertEquals(mapOf("NodeA" to 35, "NodeB" to 120), completed)

            // 2. Times out waiting for deferred -> still queries group snapshot and returns delays
            val timedOut =
                executeNativeHealthCheck(
                    groupName = "Proxy",
                    triggerHealthCheck = { _, _ ->
                        // never completes
                    },
                    queryGroupJson = { groupJson },
                    timeoutMs = 10L,
                )
            assertEquals(mapOf("NodeA" to 35, "NodeB" to 120), timedOut)

            // 3. Non-cancellation exception -> returns emptyMap safely
            val failed =
                executeNativeHealthCheck(
                    groupName = "Proxy",
                    triggerHealthCheck = { _, _ -> throw IllegalStateException("bridge failure") },
                    queryGroupJson = { groupJson },
                    timeoutMs = 50L,
                )
            assertTrue(failed.isEmpty())

            // 4. CancellationException -> rethrown
            try {
                executeNativeHealthCheck(
                    groupName = "Proxy",
                    triggerHealthCheck = { _, _ -> throw CancellationException("cancelled") },
                    queryGroupJson = { groupJson },
                    timeoutMs = 50L,
                )
                fail("Expected CancellationException to be rethrown")
            } catch (_: CancellationException) {
                // expected
            }
        }

    @Test
    fun `ProbeClientCache caches per key and returns baseClient when key is null`() {
        val base = OkHttpClient()
        var bindCount = 0
        val cache =
            ProbeClientCache<String>(base) { client, _ ->
                bindCount++
                client.newBuilder().build()
            }

        assertSame(base, cache.resolve(null))
        val first = cache.resolve("net-1")
        val second = cache.resolve("net-1")
        val third = cache.resolve("net-2")

        assertSame(first, second)
        assertNotSame(first, third)
        assertEquals(2, bindCount)
    }

    @Test
    fun `buildBaseProbeHttpClient configures non-zero callTimeout and tightened connect and read timeouts`() {
        val client = buildBaseProbeHttpClient()
        assertEquals(DIRECT_PROBE_CALL_TIMEOUT_MS.toInt(), client.callTimeoutMillis)
        assertEquals(DIRECT_PROBE_CONNECT_TIMEOUT_MS.toInt(), client.connectTimeoutMillis)
        assertEquals(DIRECT_PROBE_READ_TIMEOUT_MS.toInt(), client.readTimeoutMillis)
        assertTrue("callTimeoutMillis 必须为非零正值", client.callTimeoutMillis > 0)
    }

    @Test
    fun `executeDirectHttpDelayProbe returns -1 within timeout budget on slow DNS or slow response`() =
        runBlocking {
            // 1. 模拟底层同步 DNS 长时间阻塞 -> 协程超时边界在 timeoutMs 内返回 -1
            val dnsBlocker = CountDownLatch(1)
            val slowDnsClient =
                OkHttpClient
                    .Builder()
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                dnsBlocker.await(5, TimeUnit.SECONDS)
                                return listOf(InetAddress.getByName("127.0.0.1"))
                            }
                        },
                    ).build()
            try {
                val startNs = System.nanoTime()
                val dnsResult =
                    executeDirectHttpDelayProbe(
                        client = slowDnsClient,
                        url = "https://slow-dns.invalid/generate_204",
                        timeoutMs = 120L,
                    )
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertEquals(-1, dnsResult)
                assertTrue("慢 DNS 必须在总超时预算内返回，实际耗时 ${elapsedMs}ms", elapsedMs < 1_500L)
            } finally {
                dnsBlocker.countDown()
                slowDnsClient.dispatcher.executorService.shutdownNow()
            }

            // 2. 模拟慢响应拦截器 -> 在 timeoutMs 内返回 -1 并取消请求
            val responseBlocker = CountDownLatch(1)
            val slowResponseClient =
                OkHttpClient
                    .Builder()
                    .callTimeout(5, TimeUnit.SECONDS)
                    .addInterceptor { chain ->
                        responseBlocker.await(5, TimeUnit.SECONDS)
                        emptyResponse(chain, 204)
                    }.build()
            try {
                val startNs = System.nanoTime()
                val responseResult =
                    executeDirectHttpDelayProbe(
                        client = slowResponseClient,
                        url = "https://slow-resp.invalid/generate_204",
                        timeoutMs = 120L,
                    )
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertEquals(-1, responseResult)
                assertTrue("慢响应必须在总超时预算内返回，实际耗时 ${elapsedMs}ms", elapsedMs < 1_500L)
            } finally {
                responseBlocker.countDown()
                slowResponseClient.dispatcher.executorService.shutdownNow()
            }
        }
}
