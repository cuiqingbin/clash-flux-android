package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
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
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MihomoControllerClientTest {
    @Before
    fun setUp() {
        MihomoControllerClient.clearStartTimeCacheForTesting()
    }

    @Test
    fun `buildOverrideJson includes controller secret and settings`() {
        val jsonStr =
            MihomoControllerClient.buildOverrideJson(
                AppSettings(
                    allowLan = true,
                    ipv6Enabled = true,
                    proxyMode = ProxyMode.Global,
                    logLevel = "debug",
                ),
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
        val payload =
            """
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
            MihomoControllerClient.formatStartTime("2026-12-15T10:55:21.456Z", java.time.ZoneId.of("Asia/Shanghai")),
        )
    }

    @Test
    fun `parseProxiesJson extracts selector groups provider nodes and latest delay`() {
        val payload =
            """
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
    fun `executeProxyDelayRequest distinguishes Success ProbeFailed ControllerUnreachable and Cancellation`() =
        runBlocking {
            val request =
                Request
                    .Builder()
                    .url("${MihomoControllerClient.BASE_URL}/proxies/HK-01/delay?timeout=5000&url=https://www.gstatic.com/generate_204")
                    .get()
                    .build()

            fun fakeClient(handler: (Request) -> Response): OkHttpClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain -> handler(chain.request()) }
                    .build()

            fun jsonResponse(
                req: Request,
                code: Int,
                body: String,
            ): Response =
                Response
                    .Builder()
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
                    fakeClient { req -> jsonResponse(req, 200, """{"delay":123}""") },
                ),
            )

            // HTTP error (e.g. 504 timeout from controller) -> ProbeFailed
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ProbeFailed,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { req -> jsonResponse(req, 504, """{"message":"An error occurred in the delay test"}""") },
                ),
            )

            // Out-of-range delay (0 or 65535) or missing field -> ProbeFailed
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ProbeFailed,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { req -> jsonResponse(req, 200, """{"delay":0}""") },
                ),
            )
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ProbeFailed,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { req -> jsonResponse(req, 200, """{"delay":65535}""") },
                ),
            )
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ProbeFailed,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { req -> jsonResponse(req, 200, """{}""") },
                ),
            )

            // Malformed JSON -> ProbeFailed
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ProbeFailed,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { req -> jsonResponse(req, 200, "not-json") },
                ),
            )

            // IOException before receiving HTTP response -> ControllerUnreachable
            assertEquals(
                MihomoControllerClient.ProxyDelayResult.ControllerUnreachable,
                MihomoControllerClient.executeProxyDelayRequest(
                    request,
                    fakeClient { throw IOException("Connection refused") },
                ),
            )

            // Coroutine cancellation must propagate CancellationException and cancel OkHttp Call
            val probeStarted = CountDownLatch(1)
            val probeCallCanceled = AtomicBoolean(false)
            val hangingClient =
                OkHttpClient
                    .Builder()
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
                    }.build()
            var caughtCancellation = false
            val probeJob =
                launch(Dispatchers.IO) {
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
    fun `controller suspend requests cancel underlying OkHttp call when coroutine is cancelled`() =
        runBlocking {
            val requestStarted = CountDownLatch(1)
            val callCanceled = AtomicBoolean(false)
            val blockingClient =
                OkHttpClient
                    .Builder()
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
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("{}".toResponseBody("application/json".toMediaType()))
                            .build()
                    }.build()

            val request =
                Request
                    .Builder()
                    .url("${MihomoControllerClient.BASE_URL}/proxies")
                    .get()
                    .build()

            val job =
                launch(Dispatchers.IO) {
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
        val client =
            with(MihomoControllerClient) {
                OkHttpClient
                    .Builder()
                    .build()
                    .withSessionAuth()
            }.newBuilder()
                .addInterceptor { chain ->
                    capturedAuth = chain.request().header("Authorization")
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()

        val req =
            Request
                .Builder()
                .url("http://127.0.0.1:9090/version")
                .get()
                .build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("Bearer ${MihomoControllerClient.sessionSecret}", capturedAuth)
    }

    @Test
    fun `controller internal endpoints handle success http errors IOException and CancellationException`() =
        runBlocking {
            fun fakeClient(handler: (Request) -> Response): OkHttpClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain -> handler(chain.request()) }
                    .build()

            fun response(
                req: Request,
                code: Int,
                body: String = "",
            ): Response =
                Response
                    .Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()

            // 1. patchConfigInternal
            var lastMethod = ""
            var lastPath = ""
            val okClient =
                fakeClient { req ->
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
            val groupDelays =
                MihomoControllerClient.testGroupDelayInternal(
                    groupName = "Proxy Group",
                    testUrl = "https://www.gstatic.com/generate_204",
                    timeoutMs = 3000,
                    httpClient =
                        fakeClient { req ->
                            response(req, 200, """{"HK-01":88,"JP-02":0,"US-03":65535,"SG-04":120}""")
                        },
                )
            assertEquals(mapOf("HK-01" to 88, "SG-04" to 120), groupDelays)
            assertEquals(
                null,
                MihomoControllerClient.testGroupDelayInternal("Proxy", httpClient = fakeClient { response(it, 504) }),
            )
            assertEquals(
                null,
                MihomoControllerClient.testGroupDelayInternal("Proxy", httpClient = fakeClient { throw IOException("err") }),
            )

            // 5. getProxiesInternal
            val proxies =
                MihomoControllerClient.getProxiesInternal(
                    fakeClient { req ->
                        response(req, 200, """{"proxies":{"HK-01":{"name":"HK-01","type":"Vless"}}}""")
                    },
                )
            assertNotNull(proxies)
            assertTrue(proxies!!.containsKey("HK-01"))
            assertEquals(null, MihomoControllerClient.getProxiesInternal(fakeClient { response(it, 500) }))
            assertEquals(null, MihomoControllerClient.getProxiesInternal(fakeClient { throw IOException("err") }))

            // 6. getConnectionsInternal
            val conns =
                MihomoControllerClient.getConnectionsInternal(
                    fakeClient { req ->
                        response(req, 200, """{"connections":[{"id":"c1","metadata":{"host":"example.com"},"start":"10:11:12"}]}""")
                    },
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
            val blockingClient =
                fakeClient { req ->
                    started.countDown()
                    release.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    response(req, 204)
                }
            val job =
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    MihomoControllerClient.patchConfigInternal(
                        mode = ProxyMode.Global,
                        httpClient = blockingClient,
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
            MihomoControllerClient.formatStartTime("2026-11-13T10:15:30Z", java.time.ZoneId.of("UTC")),
        )
        assertEquals("invalid-time-str", MihomoControllerClient.formatStartTime("invalid-time-string-longer-than-19").take(16))
        assertEquals(19, MihomoControllerClient.formatStartTime("invalid-time-string-longer-than-19").length)
    }

    @Test
    fun `controlClient probeClient and baseClient use distinct Dispatchers and isolate control plane under probe saturation`() =
        runBlocking {
            val controlDispatcher = MihomoControllerClient.controlClient.dispatcher
            val probeDispatcher = MihomoControllerClient.probeClient.dispatcher
            val geoDispatcher = MihomoControllerClient.geoClient.dispatcher
            val baseDispatcher = NetworkClients.baseClient.dispatcher

            assertTrue(controlDispatcher !== probeDispatcher)
            assertTrue(controlDispatcher !== baseDispatcher)
            assertTrue(probeDispatcher !== baseDispatcher)
            assertTrue(geoDispatcher === probeDispatcher)
            assertTrue(controlDispatcher.maxRequestsPerHost >= 16)
            assertTrue(controlDispatcher.maxRequests >= 32)
            assertTrue(probeDispatcher.maxRequestsPerHost >= 12)
            assertTrue(probeDispatcher.maxRequests >= 24)
            assertEquals(45_000, MihomoControllerClient.geoClient.readTimeoutMillis)

            // Verify Authorization Bearer header is injected on both control and probe/geo clients
            val seenAuthHeaders = java.util.Collections.synchronizedList(mutableListOf<String?>())

            fun stubResponse(
                req: Request,
                body: String = "{}",
            ): Response =
                Response
                    .Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()

            val probeSaturated = CountDownLatch(probeDispatcher.maxRequestsPerHost)
            val releaseProbes = CountDownLatch(1)
            val probeTestClient =
                MihomoControllerClient.probeClient
                    .newBuilder()
                    .addInterceptor { chain ->
                        seenAuthHeaders.add(chain.request().header("Authorization"))
                        probeSaturated.countDown()
                        releaseProbes.await(5, TimeUnit.SECONDS)
                        stubResponse(chain.request(), """{"delay":55}""")
                    }.build()

            val controlTestClient =
                MihomoControllerClient.controlClient
                    .newBuilder()
                    .addInterceptor { chain ->
                        seenAuthHeaders.add(chain.request().header("Authorization"))
                        val body =
                            when (chain.request().url.encodedPath) {
                                "/connections" -> """{"connections":[]}"""
                                else -> "{}"
                            }
                        stubResponse(chain.request(), body)
                    }.build()

            val probeJobs =
                List(probeDispatcher.maxRequestsPerHost) { idx ->
                    launch(Dispatchers.IO) {
                        val req =
                            Request
                                .Builder()
                                .url("${MihomoControllerClient.BASE_URL}/proxies/Node-$idx/delay?timeout=5000")
                                .get()
                                .build()
                        MihomoControllerClient.executeProxyDelayRequest(req, httpClient = probeTestClient)
                    }
                }
            assertTrue("Probe pool must saturate all per-host slots", probeSaturated.await(3, TimeUnit.SECONDS))

            try {
                // Control-plane calls must succeed immediately without waiting for blocked probes
                assertTrue(MihomoControllerClient.selectProxyInternal("Proxy", "HK-01", httpClient = controlTestClient))
                assertTrue(MihomoControllerClient.patchConfigInternal(mode = ProxyMode.Rule, httpClient = controlTestClient))
                assertTrue(MihomoControllerClient.closeAllConnectionsInternal(httpClient = controlTestClient))
                assertEquals(emptyList<Any>(), MihomoControllerClient.getConnectionsInternal(httpClient = controlTestClient))
                assertTrue(
                    seenAuthHeaders.all { it == "Bearer ${MihomoControllerClient.sessionSecret}" },
                )
            } finally {
                releaseProbes.countDown()
                probeJobs.forEach { it.join() }
            }
        }

    @Test
    fun `streaming DTO parsers handle explicit nulls unknown nested fields fallbacks and invalid JSON`() =
        runBlocking {
            val connectionsPayload =
                """
                {
                  "downloadTotal": 100,
                  "unknownNested": { "a": [1, 2, { "b": true }] },
                  "connections": [
                    null,
                    { "id": "" },
                    { "id": null },
                    {
                      "id": "c-dest",
                      "metadata": {
                        "network": "",
                        "type": null,
                        "destinationIP": "1.1.1.1",
                        "remoteDestination": "9.9.9.9",
                        "uid": null,
                        "extraField": "ignored"
                      },
                      "chains": ["Proxy", null, "HK-01"],
                      "upload": null,
                      "download": 42
                    },
                    {
                      "id": "c-null-meta",
                      "metadata": null,
                      "chains": null
                    }
                  ]
                }
                """.trimIndent()

            val parsedConns =
                MihomoControllerClient.parseConnectionsStream(
                    connectionsPayload.byteInputStream(),
                    java.time.ZoneId.of("UTC"),
                )
            assertEquals(2, parsedConns.size)
            assertEquals("c-dest", parsedConns[0].id)
            assertEquals("tcp", parsedConns[0].metadata.network)
            assertEquals("Unknown", parsedConns[0].metadata.type)
            assertEquals("1.1.1.1", parsedConns[0].metadata.destinationIP)
            assertEquals(0, parsedConns[0].metadata.uid)
            assertEquals(0L, parsedConns[0].upload)
            assertEquals(42L, parsedConns[0].download)
            assertEquals(listOf("Proxy", "HK-01"), parsedConns[0].chains)

            assertEquals("c-null-meta", parsedConns[1].id)
            assertEquals("tcp", parsedConns[1].metadata.network)
            assertEquals("Unknown", parsedConns[1].metadata.type)
            assertEquals(emptyList<String>(), parsedConns[1].chains)

            assertEquals(
                emptyList<Any>(),
                MihomoControllerClient.parseConnectionsStream("""{"connections": null}""".byteInputStream()),
            )

            val proxiesPayload =
                """
                {
                  "unknownTop": [1, 2, 3],
                  "proxies": {
                    "NullEntry": null,
                    "Selector": {
                      "type": "",
                      "now": "HK-01",
                      "all": ["HK-01", null, "DIRECT"],
                      "history": null,
                      "extra": { "nested": 123 }
                    },
                    "InvalidDelayHigh": {
                      "type": "Vless",
                      "history": [{ "delay": 100 }, { "delay": 65535 }]
                    },
                    "InvalidDelayZero": {
                      "type": "Trojan",
                      "history": [{ "delay": 0 }]
                    },
                    "ValidDelay": {
                      "type": "Shadowsocks",
                      "history": [{ "delay": 0 }, { "delay": 77 }]
                    }
                  }
                }
                """.trimIndent()

            val parsedProxies = MihomoControllerClient.parseProxiesStream(proxiesPayload.byteInputStream())
            assertEquals(4, parsedProxies.size)
            assertEquals("Unknown", parsedProxies["Selector"]?.type)
            assertEquals(listOf("HK-01", "DIRECT"), parsedProxies["Selector"]?.all)
            assertEquals(-1, parsedProxies["Selector"]?.delay)
            assertEquals(-1, parsedProxies["InvalidDelayHigh"]?.delay)
            assertEquals(-1, parsedProxies["InvalidDelayZero"]?.delay)
            assertEquals(77, parsedProxies["ValidDelay"]?.delay)
            assertEquals(
                emptyMap<String, MihomoControllerClient.LiveProxyInfo>(),
                MihomoControllerClient.parseProxiesStream("""{"proxies": null}""".byteInputStream()),
            )

            // Malformed JSON via streaming request executors returns null cleanly
            val brokenJsonClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("{broken-json".toResponseBody("application/json".toMediaType()))
                            .build()
                    }.build()
            assertEquals(null, MihomoControllerClient.getConnectionsInternal(httpClient = brokenJsonClient))
            assertEquals(null, MihomoControllerClient.getProxiesInternal(httpClient = brokenJsonClient))
        }

    @Test
    fun `isControllerReachableInternal probes GET version with auth handles errors and propagates cancellation`() =
        runBlocking {
            var capturedMethod = ""
            var capturedPath = ""
            var capturedAuth: String? = null

            fun response(
                req: Request,
                code: Int,
                body: String = """{"version":"v1.19"}""",
            ): Response =
                Response
                    .Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()

            val authedOkClient =
                with(MihomoControllerClient) {
                    OkHttpClient.Builder().build().withSessionAuth()
                }.newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        capturedMethod = req.method
                        capturedPath = req.url.encodedPath
                        capturedAuth = req.header("Authorization")
                        response(req, 200)
                    }.build()

            assertTrue(MihomoControllerClient.isControllerReachableInternal(httpClient = authedOkClient))
            assertEquals("GET", capturedMethod)
            assertEquals("/version", capturedPath)
            assertEquals("Bearer ${MihomoControllerClient.sessionSecret}", capturedAuth)

            val errorClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain -> response(chain.request(), 503, "{}") }
                    .build()
            assertTrue(!MihomoControllerClient.isControllerReachableInternal(httpClient = errorClient))

            val ioErrorClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { throw IOException("Connection refused") }
                    .build()
            assertTrue(!MihomoControllerClient.isControllerReachableInternal(httpClient = ioErrorClient))

            val started = CountDownLatch(1)
            val callCanceled = AtomicBoolean(false)
            val hangingClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        started.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                            Thread.sleep(10)
                        }
                        if (chain.call().isCanceled()) {
                            callCanceled.set(true)
                            throw IOException("Canceled")
                        }
                        response(chain.request(), 200)
                    }.build()

            var caughtCancellation = false
            val job =
                launch(Dispatchers.IO) {
                    try {
                        MihomoControllerClient.isControllerReachableInternal(httpClient = hangingClient)
                    } catch (e: CancellationException) {
                        caughtCancellation = true
                        throw e
                    }
                }
            assertTrue("Reachability probe should start", started.await(2, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertTrue("Expected CancellationException to propagate", caughtCancellation)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!callCanceled.get() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("Expected OkHttp Call to be cancelled", callCanceled.get())
        }

    @Test
    fun `formatStartTime caches immutable connection start timestamps across 1 Hz polls and isolates zones`() {
        val utc = ZoneId.of("UTC")
        val shanghai = ZoneId.of("Asia/Shanghai")
        val payload =
            """
            {
              "connections": [
                {
                  "id": "conn-a",
                  "metadata": { "host": "a.example.com" },
                  "start": "2026-11-13T10:15:30.123456Z"
                },
                {
                  "id": "conn-b",
                  "metadata": { "host": "b.example.com" },
                  "start": "2026-11-13T11:22:33.654321Z"
                },
                {
                  "id": "conn-blank",
                  "metadata": { "host": "c.example.com" },
                  "start": "   "
                }
              ]
            }
            """.trimIndent()

        // 连续多轮轮询同一批活跃连接，仅首次触发解析，空白时间戳走快速路径不计入解析次数
        repeat(5) {
            val items = MihomoControllerClient.parseConnectionsJson(payload, utc)
            assertEquals(listOf("10:15:30", "11:22:33", ""), items.map { it.start })
        }
        assertEquals(2, MihomoControllerClient.startTimeParseCount.get())

        // 切换时区后应返回目标时区结果且不污染 UTC 缓存
        val shanghaiItems = MihomoControllerClient.parseConnectionsJson(payload, shanghai)
        assertEquals(listOf("18:15:30", "19:22:33", ""), shanghaiItems.map { it.start })
        assertEquals(4, MihomoControllerClient.startTimeParseCount.get())

        val utcItemsAgain = MihomoControllerClient.parseConnectionsJson(payload, utc)
        assertEquals(listOf("10:15:30", "11:22:33", ""), utcItemsAgain.map { it.start })
        assertEquals(4, MihomoControllerClient.startTimeParseCount.get())
    }

    @Test
    fun `formatStartTime caches non RFC3339 fallback strings and evicts LRU entries cleanly`() {
        val utc = ZoneId.of("UTC")
        val fallbackRaw = "invalid-time-string-longer-than-19"
        val plainClock = "09:08:07"

        repeat(4) {
            assertEquals("invalid-time-string", MihomoControllerClient.formatStartTime(fallbackRaw, utc))
            assertEquals("09:08:07", MihomoControllerClient.formatStartTime(plainClock, utc))
        }
        assertEquals(2, MihomoControllerClient.startTimeParseCount.get())

        // 写入超过单桶上限（1024）的唯一时间戳，触发 LRU 淘汰后仍能输出正确结果
        MihomoControllerClient.clearStartTimeCacheForTesting()
        val totalUnique = 1100
        for (i in 0 until totalUnique) {
            val hour = (i / 3600) % 24
            val minute = (i / 60) % 60
            val second = i % 60
            val raw = "2026-11-13T%02d:%02d:%02d.000Z".format(hour, minute, second)
            val expected = "%02d:%02d:%02d".format(hour, minute, second)
            assertEquals(expected, MihomoControllerClient.formatStartTime(raw, utc))
        }
        assertEquals(totalUnique, MihomoControllerClient.startTimeParseCount.get())

        // 最近访问的条目仍在缓存中（不会增加解析次数）
        val newestRaw = "2026-11-13T00:18:19.000Z"
        assertEquals("00:18:19", MihomoControllerClient.formatStartTime(newestRaw, utc))
        assertEquals(totalUnique, MihomoControllerClient.startTimeParseCount.get())

        // 最早写入的条目已被 LRU 淘汰，重新查询后会重新解析并返回正确结果
        val oldestRaw = "2026-11-13T00:00:00.000Z"
        assertEquals("00:00:00", MihomoControllerClient.formatStartTime(oldestRaw, utc))
        assertEquals(totalUnique + 1, MihomoControllerClient.startTimeParseCount.get())

        // 超过最大时区桶数（4）后淘汰最久未使用的时区桶，切回时仍返回正确结果
        MihomoControllerClient.clearStartTimeCacheForTesting()
        val sampleRaw = "2026-11-13T10:15:30Z"
        val zones =
            listOf(
                ZoneId.of("UTC"),
                ZoneId.of("Asia/Shanghai"),
                ZoneId.of("Asia/Tokyo"),
                ZoneId.of("Europe/London"),
                ZoneId.of("America/New_York"),
            )
        zones.forEach { zone -> MihomoControllerClient.formatStartTime(sampleRaw, zone) }
        assertEquals(5, MihomoControllerClient.startTimeParseCount.get())
        assertEquals("10:15:30", MihomoControllerClient.formatStartTime(sampleRaw, ZoneId.of("UTC")))
        assertEquals(6, MihomoControllerClient.startTimeParseCount.get())
    }

    @Test
    fun `parseConnectionsJson 300 active connections over 60 one Hz polls parses each start timestamp once`() {
        val utc = ZoneId.of("UTC")
        val connectionCount = 300
        val pollRounds = 60
        val connectionsJson =
            buildString {
                append("""{"connections":[""")
                for (i in 0 until connectionCount) {
                    if (i > 0) append(',')
                    val minute = (i / 60) % 60
                    val second = i % 60
                    val rawStart = "2026-11-13T08:%02d:%02d.%06dZ".format(minute, second, i)
                    append("""{"id":"conn-$i","metadata":{"host":"host-$i.example.com"},"start":"$rawStart"}""")
                }
                append("]}")
            }

        var lastItems = emptyList<com.clashflux.android.model.ConnectionItem>()
        repeat(pollRounds) {
            lastItems = MihomoControllerClient.parseConnectionsJson(connectionsJson, utc)
        }

        assertEquals(connectionCount, lastItems.size)
        assertEquals("08:00:00", lastItems.first().start)
        assertEquals("08:04:59", lastItems.last().start)
        // 300 条活跃连接连续 60 次 1 Hz 轮询，解析次数由 18000 次降至 300 次
        assertEquals(connectionCount, MihomoControllerClient.startTimeParseCount.get())
    }
}
