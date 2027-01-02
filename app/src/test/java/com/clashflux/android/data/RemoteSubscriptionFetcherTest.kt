package com.clashflux.android.data

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class RemoteSubscriptionFetcherTest {
    private val validClashYaml =
        """
        mixed-port: 7892
        proxies:
          - name: NodeA
            type: ss
            server: 1.2.3.4
            port: 8388
            cipher: aes-128-gcm
            password: secret
        proxy-groups:
          - name: Proxy
            type: select
            proxies:
              - NodeA
              - DIRECT
        rules:
          - MATCH,Proxy
        """.trimIndent()

    private fun buildClient(handler: (Interceptor.Chain) -> Response): OkHttpClient =
        OkHttpClient
            .Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor(handler))
            .build()

    private fun textResponse(
        chain: Interceptor.Chain,
        code: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder =
            Response
                .Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP $code")
                .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    @Test
    fun `rejects cleartext http url by default and invalid url format`() =
        runTest {
            val fetcher = RemoteSubscriptionFetcher(buildClient { error("Should not hit network") })

            val cleartext = fetcher.fetchAndResolveConfig("http://example.com/sub.yaml", "Default")
            assertTrue(cleartext.yamlContent.isEmpty())
            assertTrue(cleartext.errorMessage?.contains("仅支持 HTTPS") == true)

            val invalidPort = fetcher.fetchAndResolveConfig("https://example.com:99999/sub.yaml", "Default")
            assertTrue(invalidPort.yamlContent.isEmpty())
            assertEquals("订阅链接格式无效", invalidPort.errorMessage)

            val missingHost = fetcher.fetchAndResolveConfig("https://", "Default")
            assertEquals("订阅链接格式无效", missingHost.errorMessage)
        }

    @Test
    fun `returns error when redirect is missing Location header`() =
        runTest {
            val client =
                buildClient { chain ->
                    textResponse(chain, code = 302)
                }
            val fetcher = RemoteSubscriptionFetcher(client)

            val result = fetcher.fetchAndResolveConfig("https://example.com/sub", "Default")
            assertEquals("订阅重定向缺少目标地址", result.errorMessage)
        }

    @Test
    fun `rejects non-http redirect schemes and invalid redirect targets`() =
        runTest {
            val ftpClient =
                buildClient { chain ->
                    textResponse(chain, code = 302, headers = mapOf("Location" to "ftp://example.com/sub.yaml"))
                }
            val ftpResult =
                RemoteSubscriptionFetcher(ftpClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            val ftpError = requireNotNull(ftpResult.errorMessage)
            assertTrue(
                ftpError.contains("目标地址无效") ||
                    ftpError.contains("不支持的订阅重定向协议"),
            )

            val jsClient =
                buildClient { chain ->
                    textResponse(chain, code = 301, headers = mapOf("Location" to "javascript:alert(1)"))
                }
            val jsResult =
                RemoteSubscriptionFetcher(jsClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            val jsError = requireNotNull(jsResult.errorMessage)
            assertTrue(
                jsError.contains("目标地址无效") ||
                    jsError.contains("不支持的订阅重定向协议"),
            )
        }

    @Test
    fun `blocks https to http downgrade redirect`() =
        runTest {
            val client =
                buildClient { chain ->
                    textResponse(chain, code = 302, headers = mapOf("Location" to "http://insecure.example.com/sub.yaml"))
                }
            val fetcher = RemoteSubscriptionFetcher(client)

            val result = fetcher.fetchAndResolveConfig("https://secure.example.com/sub", "Default")
            assertEquals("已拦截不安全的 HTTPS 到 HTTP 降级重定向", result.errorMessage)
        }

    @Test
    fun `rejects redirect loops exceeding max hops`() =
        runTest {
            var hops = 0
            val client =
                buildClient { chain ->
                    hops++
                    textResponse(chain, code = 307, headers = mapOf("Location" to "https://example.com/hop-$hops"))
                }
            val fetcher = RemoteSubscriptionFetcher(client)

            val result = fetcher.fetchAndResolveConfig("https://example.com/start", "Default")
            assertEquals("订阅重定向次数过多（超过 ${RemoteSubscriptionFetcher.MAX_REDIRECT_HOPS} 次）", result.errorMessage)
            assertEquals(RemoteSubscriptionFetcher.MAX_REDIRECT_HOPS + 1, hops)
        }

    @Test
    fun `returns http status error on non-2xx responses and network error on IOException`() =
        runTest {
            for (statusCode in listOf(400, 403, 404, 500, 503)) {
                val client = buildClient { chain -> textResponse(chain, code = statusCode, body = "err") }
                val result =
                    RemoteSubscriptionFetcher(client)
                        .fetchAndResolveConfig("https://example.com/sub", "Default")
                assertEquals("订阅请求失败: HTTP $statusCode", result.errorMessage)
            }

            val ioClient = buildClient { throw IOException("connection reset") }
            val ioResult =
                RemoteSubscriptionFetcher(ioClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            assertTrue(ioResult.errorMessage?.contains("网络错误: connection reset") == true)
        }

    @Test
    fun `follows valid https redirect and parses yaml with subscription headers`() =
        runTest {
            val visitedUrls = mutableListOf<String>()
            val client =
                buildClient { chain ->
                    val url = chain.request().url.toString()
                    visitedUrls.add(url)
                    if (url.endsWith("/start")) {
                        textResponse(chain, code = 308, headers = mapOf("Location" to "/final.yaml"))
                    } else {
                        textResponse(
                            chain,
                            code = 200,
                            body = validClashYaml,
                            headers =
                                mapOf(
                                    "Content-Disposition" to "attachment; filename=\"MySub.yaml\"",
                                    "Subscription-Userinfo" to "upload=100; download=200; total=1000; expire=1800000000",
                                ),
                        )
                    }
                }
            val fetcher = RemoteSubscriptionFetcher(client)

            val result = fetcher.fetchAndResolveConfig("https://example.com/start", "FallbackName")
            assertNull(result.errorMessage)
            assertTrue(result.yamlContent.contains("NodeA"))
            assertEquals("MySub", result.inferredName)
            assertEquals(100L, result.userInfo.uploadBytes)
            assertEquals(200L, result.userInfo.downloadBytes)
            assertEquals(1000L, result.userInfo.totalBytes)
            assertEquals(1_800_000_000_000L, result.userInfo.expireTimestamp)
            assertEquals(listOf("https://example.com/start", "https://example.com/final.yaml"), visitedUrls)
        }

    @Test
    fun `readBoundedUtf8Stream enforces maxBytes limit`() {
        val small = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        assertEquals("hello", RemoteSubscriptionFetcher.readBoundedUtf8Stream(small, maxBytes = 10L))

        val oversized = ByteArrayInputStream(ByteArray(32) { 'a'.code.toByte() })
        try {
            RemoteSubscriptionFetcher.readBoundedUtf8Stream(oversized, maxBytes = 16L, errorLabel = "订阅响应")
            fail("Expected IllegalArgumentException when stream exceeds maxBytes")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message?.contains("订阅响应超过") == true)
        }
    }

    @Test
    fun `falls back cleanly without null when network exception has null or blank message`() =
        runTest {
            val timeoutClient = buildClient { throw java.net.SocketTimeoutException() }
            val timeoutResult =
                RemoteSubscriptionFetcher(timeoutClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            val timeoutMsg = requireNotNull(timeoutResult.errorMessage)
            assertTrue(timeoutMsg.startsWith("网络错误: "))
            assertTrue("异常文案不得包含 null: $timeoutMsg", !timeoutMsg.contains("null"))
            assertTrue(timeoutMsg.contains("SocketTimeoutException"))

            val eofClient = buildClient { throw java.io.EOFException() }
            val eofResult =
                RemoteSubscriptionFetcher(eofClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            val eofMsg = requireNotNull(eofResult.errorMessage)
            assertTrue(eofMsg.startsWith("网络错误: "))
            assertTrue("异常文案不得包含 null: $eofMsg", !eofMsg.contains("null"))
            assertTrue(eofMsg.contains("EOFException"))

            val blankClient = buildClient { throw IOException("   ") }
            val blankResult =
                RemoteSubscriptionFetcher(blankClient)
                    .fetchAndResolveConfig("https://example.com/sub", "Default")
            val blankMsg = requireNotNull(blankResult.errorMessage)
            assertTrue(blankMsg.startsWith("网络错误: "))
            assertTrue("空白消息不得回退为 null: $blankMsg", !blankMsg.contains("null"))
            assertTrue(blankMsg.contains("IOException"))
        }
}
