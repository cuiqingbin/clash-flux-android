package com.clashflux.android.data

import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.NetworkClients
import com.clashflux.android.core.VlessParser
import com.clashflux.android.core.awaitResponse
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Fetches and validates remote Clash/Mihomo subscriptions (with strict HTTPS & redirect safety
 * checks) and resolves node URIs or raw YAML into [ResolvedConfigPayload].
 */
internal class RemoteSubscriptionFetcher(
    private val httpClient: OkHttpClient,
    private val allowCleartextForTesting: Boolean = false,
) {
    /**
     * Resolves an input URL / node URI / YAML text into validated Clash YAML + optional metadata.
     */
    internal suspend fun fetchAndResolveConfig(
        input: String,
        defaultName: String,
    ): ResolvedConfigPayload {
        if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
            if (!allowCleartextForTesting && input.startsWith("http://", ignoreCase = true)) {
                return ResolvedConfigPayload(
                    yamlContent = "",
                    inferredName = null,
                    errorMessage = "为保障传输安全，远程订阅仅支持 HTTPS 链接，请使用 https:// 开头",
                )
            }
            val initialUrl =
                input.toHttpUrlOrNull() ?: return ResolvedConfigPayload(
                    yamlContent = "",
                    inferredName = null,
                    errorMessage = "订阅链接格式无效",
                )
            return fetchRemoteSubscription(initialUrl, defaultName)
        }

        return resolveAndValidateYaml(
            rawContent = input,
            defaultName = defaultName,
            emptyErrorMessage = "未能解析出有效代理节点，请检查链接或 YAML 格式",
        )
    }

    private fun resolveAndValidateYaml(
        rawContent: String,
        defaultName: String,
        emptyErrorMessage: String,
        inferredName: String? = null,
        userInfo: SubscriptionUserInfo = SubscriptionUserInfo(),
    ): ResolvedConfigPayload {
        val resolvedYaml = VlessParser.parseToClashYaml(rawContent, defaultName)
        if (resolvedYaml.isBlank()) {
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = emptyErrorMessage,
            )
        }
        val syntaxError = ClashConfigEditor.validateYamlSyntax(resolvedYaml)
        if (syntaxError != null) {
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = syntaxError,
            )
        }
        return ResolvedConfigPayload(
            yamlContent = resolvedYaml,
            inferredName = inferredName,
            userInfo = userInfo,
            errorMessage = null,
        )
    }

    private suspend fun fetchRemoteSubscription(
        initialUrl: HttpUrl,
        defaultName: String,
    ): ResolvedConfigPayload {
        try {
            var currentUrl = initialUrl
            var redirectCount = 0

            while (true) {
                val request =
                    Request
                        .Builder()
                        .url(currentUrl)
                        .header("User-Agent", "ClashMeta/1.18.0 ClashFlux/1.0.0 clash")
                        .build()

                var nextRedirectUrl: HttpUrl? = null
                val finalPayload: ResolvedConfigPayload? =
                    httpClient.newCall(request).awaitResponse().use { response ->
                        if (response.code in REDIRECT_STATUS_CODES) {
                            if (redirectCount >= MAX_REDIRECT_HOPS) {
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = "订阅重定向次数过多（超过 $MAX_REDIRECT_HOPS 次）",
                                )
                            }
                            val location = response.header("Location")?.trim()
                            if (location.isNullOrEmpty()) {
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = "订阅重定向缺少目标地址",
                                )
                            }
                            val resolvedUrl =
                                currentUrl.resolve(location)
                                    ?: return@use ResolvedConfigPayload(
                                        yamlContent = "",
                                        inferredName = null,
                                        errorMessage = "订阅重定向目标地址无效",
                                    )
                            if (resolvedUrl.scheme != "https" && resolvedUrl.scheme != "http") {
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = "不支持的订阅重定向协议: ${resolvedUrl.scheme}",
                                )
                            }
                            if (currentUrl.isHttps && !resolvedUrl.isHttps) {
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = "已拦截不安全的 HTTPS 到 HTTP 降级重定向",
                                )
                            }
                            if (!allowCleartextForTesting && !resolvedUrl.isHttps) {
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = "为保障传输安全，订阅重定向仅支持 HTTPS 链接",
                                )
                            }
                            nextRedirectUrl = resolvedUrl
                            return@use null
                        }

                        if (!response.isSuccessful) {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "订阅请求失败: HTTP ${response.code}",
                            )
                        }

                        val body =
                            readBoundedUtf8(response.body).getOrElse { err ->
                                return@use ResolvedConfigPayload(
                                    yamlContent = "",
                                    inferredName = null,
                                    errorMessage = err.message?.trim()?.takeIf { it.isNotEmpty() } ?: "读取订阅响应失败",
                                )
                            }
                        val userInfo =
                            SubscriptionHeaderParser.parseSubscriptionUserInfo(
                                response.header("Subscription-Userinfo"),
                            )
                        val headerName =
                            SubscriptionHeaderParser.parseContentDispositionName(
                                response.header("Content-Disposition"),
                            )
                        resolveAndValidateYaml(
                            rawContent = body,
                            defaultName = defaultName,
                            emptyErrorMessage = "订阅内容不包含有效的节点或 Clash 配置",
                            inferredName = headerName,
                            userInfo = userInfo,
                        )
                    }

                if (finalPayload != null) {
                    return finalPayload
                }
                currentUrl = nextRedirectUrl ?: return ResolvedConfigPayload(
                    yamlContent = "",
                    inferredName = null,
                    errorMessage = "订阅重定向处理异常",
                )
                redirectCount++
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail =
                e.message?.trim()?.takeIf { it.isNotEmpty() }
                    ?: e.javaClass.simpleName.takeIf { it.isNotBlank() }
                    ?: "连接异常，请稍后重试"
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = "网络错误: $detail",
            )
        }
    }

    private fun readBoundedUtf8(
        body: ResponseBody?,
        maxBytes: Long = MAX_SUBSCRIPTION_BYTES,
    ): Result<String> {
        if (body == null) return Result.success("")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            return Result.failure(IllegalArgumentException("订阅响应超过 ${maxBytes / (1024 * 1024)}MB 大小限制"))
        }
        return runCatching {
            body.byteStream().use { input ->
                readBoundedUtf8Stream(input, maxBytes = maxBytes, errorLabel = "订阅响应")
            }
        }
    }

    internal companion object {
        internal const val MAX_SUBSCRIPTION_BYTES = 16L * 1024L * 1024L
        internal const val MAX_REDIRECT_HOPS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        internal fun defaultHttpClient(): OkHttpClient =
            NetworkClients.baseClient
                .newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(NetworkClients.publicOnlyDns())
                .addInterceptor(NetworkClients.publicOnlyHostInterceptor())
                .build()

        internal fun readBoundedUtf8Stream(
            stream: InputStream,
            maxBytes: Long = MAX_SUBSCRIPTION_BYTES,
            errorLabel: String = "配置文件",
        ): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("${errorLabel}超过 ${maxBytes / (1024 * 1024)}MB 大小限制")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
