package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MihomoControllerClientTest {

    @Test
    fun `buildOverrideJson includes controller secret and settings`() {
        val jsonStr = MihomoControllerClient.buildOverrideJson(
            AppSettings(
                allowLan = true,
                ipv6Enabled = true,
                proxyMode = ProxyMode.Global,
                logLevel = "debug"
            )
        )
        val root = Json.parseToJsonElement(jsonStr).jsonObject
        assertEquals("127.0.0.1:9090", root["external-controller"]?.jsonPrimitive?.content)
        assertEquals(MihomoControllerClient.sessionSecret, root["secret"]?.jsonPrimitive?.content)
        assertEquals("true", root["allow-lan"]?.jsonPrimitive?.content)
        assertEquals("true", root["ipv6"]?.jsonPrimitive?.content)
        assertEquals("global", root["mode"]?.jsonPrimitive?.content)
        assertEquals("debug", root["log-level"]?.jsonPrimitive?.content)
        assertEquals("strict", root["find-process-mode"]?.jsonPrimitive?.content)
        val dns = root["dns"]?.jsonObject
        assertEquals("true", dns?.get("ipv6")?.jsonPrimitive?.content)
    }

    @Test
    fun `parseConnectionsJson extracts mihomo connection fields and skips invalid entries`() {
        val payload = """
            {
              "downloadTotal": 4096,
              "uploadTotal": 1024,
              "connections": [
                {
                  "id": "conn-1",
                  "metadata": {
                    "network": "tcp",
                    "type": "HTTP",
                    "sourceIP": "192.168.1.10",
                    "sourcePort": "54321",
                    "host": "api.github.com",
                    "remoteDestination": "140.82.114.6",
                    "destinationPort": "443",
                    "process": "com.android.chrome",
                    "processPath": "/data/app/chrome",
                    "uid": 10248
                  },
                  "upload": 512,
                  "download": 2048,
                  "start": "2026-11-13T10:15:30.123456Z",
                  "chains": ["🚀 节点选择", "HK-01"],
                  "rule": "DOMAIN-SUFFIX",
                  "rulePayload": "github.com"
                },
                {
                  "id": ""
                }
              ]
            }
        """.trimIndent()

        val items = MihomoControllerClient.parseConnectionsJson(payload, java.time.ZoneId.of("UTC"))
        assertEquals(1, items.size)
        val first = items.single()
        assertEquals("conn-1", first.id)
        assertEquals("tcp", first.metadata.network)
        assertEquals("api.github.com", first.metadata.host)
        assertEquals("140.82.114.6", first.metadata.destinationIP)
        assertEquals("443", first.metadata.destinationPort)
        assertEquals(512L, first.upload)
        assertEquals(2048L, first.download)
        assertEquals("10:15:30", first.start)
        assertEquals(listOf("🚀 节点选择", "HK-01"), first.chains)
        assertEquals("DOMAIN-SUFFIX", first.rule)
        assertEquals("github.com", first.rulePayload)
        assertEquals("com.android.chrome", first.metadata.process)
        assertEquals("/data/app/chrome", first.metadata.processPath)
        assertEquals(10248, first.metadata.uid)

        val shanghaiItems = MihomoControllerClient.parseConnectionsJson(payload, java.time.ZoneId.of("Asia/Shanghai"))
        assertEquals("18:15:30", shanghaiItems.single().start)
        assertEquals(
            "18:55:21",
            MihomoControllerClient.formatStartTime("2026-12-15T10:55:21.456Z", java.time.ZoneId.of("Asia/Shanghai"))
        )
    }

    @Test
    fun `parseProxiesJson extracts selector groups provider nodes and latest delay`() {
        val payload = """
            {
              "proxies": {
                "🚀 节点选择": {
                  "name": "🚀 节点选择",
                  "type": "Selector",
                  "now": "HK-01",
                  "all": ["HK-01", "JP-02", "DIRECT"]
                },
                "HK-01": {
                  "name": "HK-01",
                  "type": "Vless",
                  "history": [
                    { "time": "2026-11-13T10:00:00Z", "delay": 210 },
                    { "time": "2026-11-13T10:05:00Z", "delay": 86 }
                  ]
                },
                "JP-02": {
                  "name": "JP-02",
                  "type": "Trojan",
                  "history": [
                    { "time": "2026-11-13T10:05:00Z", "delay": 0 }
                  ]
                }
              }
            }
        """.trimIndent()

        val parsed = MihomoControllerClient.parseProxiesJson(payload)
        assertEquals(3, parsed.size)
        val group = parsed["🚀 节点选择"]
        assertNotNull(group)
        assertEquals("Selector", group?.type)
        assertEquals("HK-01", group?.now)
        assertEquals(listOf("HK-01", "JP-02", "DIRECT"), group?.all)
        assertEquals(86, parsed["HK-01"]?.delay)
        assertEquals(-1, parsed["JP-02"]?.delay)
    }

    @Test
    fun `executeProxyDelayRequest distinguishes Success ProbeFailed ControllerUnreachable and Cancellation`() = runBlocking {
        val request = Request.Builder()
            .url("${MihomoControllerClient.BASE_URL}/proxies/HK-01/delay?timeout=5000&url=https://www.gstatic.com/generate_204")
            .get()
            .build()

        fun fakeClient(handler: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

        fun jsonResponse(req: Request, code: Int, body: String): Response = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

        // Valid HTTP 200 with delay in 1..65534 -> Success
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.Success(123),
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 200, """{"delay":123}""") }
            )
        )

        // HTTP error (e.g. 504 timeout from controller) -> ProbeFailed
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ProbeFailed,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 504, """{"message":"An error occurred in the delay test"}""") }
            )
        )

        // Out-of-range delay (0 or 65535) or missing field -> ProbeFailed
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ProbeFailed,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 200, """{"delay":0}""") }
            )
        )
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ProbeFailed,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 200, """{"delay":65535}""") }
            )
        )
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ProbeFailed,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 200, """{}""") }
            )
        )

        // Malformed JSON -> ProbeFailed
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ProbeFailed,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { req -> jsonResponse(req, 200, "not-json") }
            )
        )

        // IOException before receiving HTTP response -> ControllerUnreachable
        assertEquals(
            MihomoControllerClient.ProxyDelayResult.ControllerUnreachable,
            MihomoControllerClient.executeProxyDelayRequest(
                request,
                fakeClient { throw IOException("Connection refused") }
            )
        )

        // Coroutine cancellation must propagate CancellationException and cancel OkHttp Call
        val probeStarted = CountDownLatch(1)
        val probeCallCanceled = AtomicBoolean(false)
        val hangingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                probeStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (chain.call().isCanceled()) {
                    probeCallCanceled.set(true)
                    throw IOException("Canceled")
                }
                jsonResponse(chain.request(), 200, """{"delay":50}""")
            }
            .build()
        var caughtCancellation = false
        val probeJob = launch(Dispatchers.IO) {
            try {
                MihomoControllerClient.executeProxyDelayRequest(request, hangingClient)
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }
        assertTrue("Probe should start", probeStarted.await(2, TimeUnit.SECONDS))
        probeJob.cancel()
        probeJob.join()
        assertTrue("Expected CancellationException to be rethrown", caughtCancellation)
        val cancelWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!probeCallCanceled.get() && System.nanoTime() < cancelWaitDeadline) {
            Thread.sleep(10)
        }
        assertTrue("Expected underlying OkHttp Call to be cancelled", probeCallCanceled.get())
    }

    @Test
    fun `controller suspend requests cancel underlying OkHttp call when coroutine is cancelled`() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val callCanceled = AtomicBoolean(false)
        val blockingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (chain.call().isCanceled()) {
                    callCanceled.set(true)
                    throw IOException("Canceled")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val request = Request.Builder()
            .url("${MihomoControllerClient.BASE_URL}/proxies")
            .get()
            .build()

        val job = launch(Dispatchers.IO) {
            MihomoControllerClient.executeGetProxiesRequest(request, blockingClient)
        }
        assertTrue("Request should start", requestStarted.await(2, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        // Wait briefly for interceptor loop to observe isCanceled()
        val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!callCanceled.get() && System.nanoTime() < waitDeadline) {
            Thread.sleep(10)
        }
        assertTrue("Cancelling coroutine must cancel underlying OkHttp call", callCanceled.get())
    }

    @Test
    fun `encodePathSegment encodes spaces unicode slashes plus and percent`() {
        assertEquals("HK-01", MihomoControllerClient.encodePathSegment("HK-01"))
        assertEquals("HK%2001", MihomoControllerClient.encodePathSegment("HK 01"))
        assertEquals("a%2Fb%2Bc%25d", MihomoControllerClient.encodePathSegment("a/b+c%d"))
        assertEquals("%E8%8A%82%E7%82%B9", MihomoControllerClient.encodePathSegment("节点"))
    }

    @Test
    fun `withSessionAuth attaches Bearer sessionSecret header`() {
        var capturedAuth: String? = null
        val client = with(MihomoControllerClient) {
            OkHttpClient.Builder()
                .build()
                .withSessionAuth()
        }.newBuilder()
            .addInterceptor { chain ->
                capturedAuth = chain.request().header("Authorization")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val req = Request.Builder().url("http://127.0.0.1:9090/version").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("Bearer ${MihomoControllerClient.sessionSecret}", capturedAuth)
    }

    @Test
    fun `controller internal endpoints handle success http errors IOException and CancellationException`() = runBlocking {
        fun fakeClient(handler: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

        fun response(req: Request, code: Int, body: String = ""): Response = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

        // 1. patchConfigInternal
        var lastMethod = ""
        var lastPath = ""
        val okClient = fakeClient { req ->
            lastMethod = req.method
            lastPath = req.url.encodedPath
            response(req, 204)
        }
        assertTrue(MihomoControllerClient.patchConfigInternal(mode = ProxyMode.Global, allowLan = true, httpClient = okClient))
        assertEquals("PATCH", lastMethod)
        assertEquals("/configs", lastPath)
        assertTrue(!MihomoControllerClient.patchConfigInternal(mode = ProxyMode.Rule, httpClient = fakeClient { response(it, 500) }))
        assertTrue(!MihomoControllerClient.patchConfigInternal(mode = ProxyMode.Rule, httpClient = fakeClient { throw IOException("down") }))

        // 2. updateGeoDatabaseInternal
        assertTrue(MihomoControllerClient.updateGeoDatabaseInternal(okClient))
        assertEquals("POST", lastMethod)
        assertEquals("/configs/geo", lastPath)
        assertTrue(!MihomoControllerClient.updateGeoDatabaseInternal(fakeClient { response(it, 502) }))
        assertTrue(!MihomoControllerClient.updateGeoDatabaseInternal(fakeClient { throw IOException("timeout") }))

        // 3. selectProxyInternal
        assertTrue(MihomoControllerClient.selectProxyInternal("🚀 节点选择", "HK-01", okClient))
        assertEquals("PUT", lastMethod)
        assertTrue(lastPath.startsWith("/proxies/"))
        assertTrue(!MihomoControllerClient.selectProxyInternal("Proxy", "HK-01", fakeClient { response(it, 400) }))
        assertTrue(!MihomoControllerClient.selectProxyInternal("Proxy", "HK-01", fakeClient { throw IOException("err") }))

        // 4. testGroupDelayInternal
        val groupDelays = MihomoControllerClient.testGroupDelayInternal(
            groupName = "Proxy Group",
            testUrl = "https://www.gstatic.com/generate_204",
            timeoutMs = 3000,
            httpClient = fakeClient { req ->
                response(req, 200, """{"HK-01":88,"JP-02":0,"US-03":65535,"SG-04":120}""")
            }
        )
        assertEquals(mapOf("HK-01" to 88, "SG-04" to 120), groupDelays)
        assertEquals(
            null,
            MihomoControllerClient.testGroupDelayInternal("Proxy", httpClient = fakeClient { response(it, 504) })
        )
        assertEquals(
            null,
            MihomoControllerClient.testGroupDelayInternal("Proxy", httpClient = fakeClient { throw IOException("err") })
        )

        // 5. getProxiesInternal
        val proxies = MihomoControllerClient.getProxiesInternal(
            fakeClient { req ->
                response(req, 200, """{"proxies":{"HK-01":{"name":"HK-01","type":"Vless"}}}""")
            }
        )
        assertNotNull(proxies)
        assertTrue(proxies!!.containsKey("HK-01"))
        assertEquals(null, MihomoControllerClient.getProxiesInternal(fakeClient { response(it, 500) }))
        assertEquals(null, MihomoControllerClient.getProxiesInternal(fakeClient { throw IOException("err") }))

        // 6. getConnectionsInternal
        val conns = MihomoControllerClient.getConnectionsInternal(
            fakeClient { req ->
                response(req, 200, """{"connections":[{"id":"c1","metadata":{"host":"example.com"},"start":"10:11:12"}]}""")
            }
        )
        assertEquals(1, conns?.size)
        assertEquals("c1", conns?.single()?.id)
        assertEquals(null, MihomoControllerClient.getConnectionsInternal(fakeClient { response(it, 503) }))
        assertEquals(null, MihomoControllerClient.getConnectionsInternal(fakeClient { throw IOException("err") }))

        // 7. closeConnectionInternal & closeAllConnectionsInternal
        assertTrue(MihomoControllerClient.closeConnectionInternal("c/1", okClient))
        assertEquals("DELETE", lastMethod)
        assertEquals("/connections/c%2F1", lastPath)
        assertTrue(!MihomoControllerClient.closeConnectionInternal("c1", fakeClient { response(it, 404) }))
        assertTrue(!MihomoControllerClient.closeConnectionInternal("c1", fakeClient { throw IOException("err") }))

        assertTrue(MihomoControllerClient.closeAllConnectionsInternal(okClient))
        assertEquals("DELETE", lastMethod)
        assertEquals("/connections", lastPath)
        assertTrue(!MihomoControllerClient.closeAllConnectionsInternal(fakeClient { response(it, 500) }))
        assertTrue(!MihomoControllerClient.closeAllConnectionsInternal(fakeClient { throw IOException("err") }))

        // 8. CancellationException propagation check when coroutine is cancelled mid-flight
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blockingClient = fakeClient { req ->
            started.countDown()
            release.await(2, java.util.concurrent.TimeUnit.SECONDS)
            response(req, 204)
        }
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            MihomoControllerClient.patchConfigInternal(
                mode = ProxyMode.Global,
                httpClient = blockingClient
            )
        }
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `formatStartTime handles blank clock strings ISO timestamps and fallback truncation`() {
        assertEquals("", MihomoControllerClient.formatStartTime(""))
        assertEquals("09:08:07", MihomoControllerClient.formatStartTime("09:08:07"))
        assertEquals(
            "10:15:30",
            MihomoControllerClient.formatStartTime("2026-11-13T10:15:30Z", java.time.ZoneId.of("UTC"))
        )
        assertEquals("invalid-time-str", MihomoControllerClient.formatStartTime("invalid-time-string-longer-than-19").take(16))
        assertEquals(19, MihomoControllerClient.formatStartTime("invalid-time-string-longer-than-19").length)
    }
}
