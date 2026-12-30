package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ProxyMode
import java.io.IOException
import java.net.URLEncoder
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * REST client for Mihomo's embedded external controller (`127.0.0.1:9090`) protected by a
 * per-session random bearer token injected into Mihomo's session override slot.
 */
object MihomoControllerClient {

    sealed interface ProxyDelayResult {
        data class Success(val delayMs: Int) : ProxyDelayResult
        data object ProbeFailed : ProxyDelayResult
        data object ControllerUnreachable : ProxyDelayResult
    }

    data class LiveProxyInfo(
        val name: String,
        val type: String,
        val now: String = "",
        val all: List<String> = emptyList(),
        val delay: Int = -1
    )

    const val CONTROLLER_HOST = "127.0.0.1"
    const val CONTROLLER_PORT = 9090
    const val CONTROLLER_ADDRESS = "$CONTROLLER_HOST:$CONTROLLER_PORT"
    const val BASE_URL = "http://$CONTROLLER_ADDRESS"
    const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    val sessionSecret: String = UUID.randomUUID().toString().replace("-", "")

    internal fun OkHttpClient.withSessionAuth(): OkHttpClient = newBuilder()
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("Authorization", "Bearer $sessionSecret")
                .build()
            chain.proceed(req)
        }
        .build()

    private val client: OkHttpClient = NetworkClients.baseClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()
        .withSessionAuth()

    private val geoClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun buildOverrideJson(settings: AppSettings): String {
        return buildJsonObject {
            put("external-controller", CONTROLLER_ADDRESS)
            put("external-controller-tls", "")
            put("external-controller-unix", "")
            put("external-ui", "")
            put("external-ui-url", "")
            put("secret", sessionSecret)
            put("allow-lan", settings.allowLan)
            put("bind-address", if (settings.allowLan) "*" else CONTROLLER_HOST)
            put("ipv6", settings.ipv6Enabled)
            put("log-level", settings.logLevel)
            put("mode", settings.proxyMode.coreValue)
            put("mixed-port", settings.mixedPort)
            put("port", settings.httpPort)
            put("socks-port", settings.socksPort)
            put("redir-port", 0)
            put("tproxy-port", 0)
            put("geo-auto-update", false)
            put("find-process-mode", "strict")
            putJsonObject("dns") {
                put("ipv6", settings.ipv6Enabled)
            }
        }.toString()
    }

    suspend fun patchConfig(
        mode: ProxyMode? = null,
        allowLan: Boolean? = null,
        ipv6: Boolean? = null,
        logLevel: String? = null,
        mixedPort: Int? = null,
        port: Int? = null,
        socksPort: Int? = null
    ): Boolean = patchConfigInternal(
        mode = mode,
        allowLan = allowLan,
        ipv6 = ipv6,
        logLevel = logLevel,
        mixedPort = mixedPort,
        port = port,
        socksPort = socksPort
    )

    internal suspend fun patchConfigInternal(
        mode: ProxyMode? = null,
        allowLan: Boolean? = null,
        ipv6: Boolean? = null,
        logLevel: String? = null,
        mixedPort: Int? = null,
        port: Int? = null,
        socksPort: Int? = null,
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Boolean = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            mode?.let { put("mode", it.coreValue) }
            allowLan?.let { put("allow-lan", it) }
            ipv6?.let { put("ipv6", it) }
            logLevel?.let { put("log-level", it) }
            mixedPort?.let { put("mixed-port", it) }
            port?.let { put("port", it) }
            socksPort?.let { put("socks-port", it) }
        }
        if (payload.isEmpty()) return@withContext true

        val request = Request.Builder()
            .url("$baseUrl/configs")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()

        executeSuccess(request, httpClient = httpClient)
    }

    suspend fun updateGeoDatabase(): Boolean = updateGeoDatabaseInternal()

    internal suspend fun updateGeoDatabaseInternal(
        httpClient: OkHttpClient = geoClient,
        baseUrl: String = BASE_URL
    ): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/configs/geo")
            .post("{}".toRequestBody(jsonMediaType))
            .build()

        executeSuccess(request, httpClient = httpClient)
    }

    suspend fun getProxies(): Map<String, LiveProxyInfo>? = getProxiesInternal()

    internal suspend fun getProxiesInternal(
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Map<String, LiveProxyInfo>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/proxies")
            .get()
            .build()

        executeGetProxiesRequest(request, httpClient = httpClient)
    }

    internal suspend fun executeGetProxiesRequest(
        request: Request,
        httpClient: OkHttpClient = client
    ): Map<String, LiveProxyInfo>? {
        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                parseProxiesJson(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun selectProxy(groupName: String, proxyName: String): Boolean =
        selectProxyInternal(groupName = groupName, proxyName = proxyName)

    internal suspend fun selectProxyInternal(
        groupName: String,
        proxyName: String,
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("name", proxyName) }.toString()
        val request = Request.Builder()
            .url("$baseUrl/proxies/${encodePathSegment(groupName)}")
            .put(body.toRequestBody(jsonMediaType))
            .build()

        executeSuccess(request, httpClient = httpClient)
    }

    suspend fun testProxyDelayResult(
        proxyName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000
    ): ProxyDelayResult = withContext(Dispatchers.IO) {
        val encodedName = encodePathSegment(proxyName)
        val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
        val request = Request.Builder()
            .url("$BASE_URL/proxies/$encodedName/delay?timeout=$timeoutMs&url=$encodedUrl")
            .get()
            .build()

        executeProxyDelayRequest(request)
    }

    internal suspend fun executeProxyDelayRequest(
        request: Request,
        httpClient: OkHttpClient = client
    ): ProxyDelayResult {
        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) return ProxyDelayResult.ProbeFailed
                val body = response.body?.string() ?: return ProxyDelayResult.ProbeFailed
                parseProxyDelayResult(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            ProxyDelayResult.ControllerUnreachable
        } catch (_: Exception) {
            ProxyDelayResult.ProbeFailed
        }
    }

    internal fun parseProxyDelayResult(body: String): ProxyDelayResult {
        return try {
            val obj = json.parseToJsonElement(body).jsonObject
            val delay = obj["delay"]?.jsonPrimitive?.intOrNull ?: return ProxyDelayResult.ProbeFailed
            if (delay in 1..65534) {
                ProxyDelayResult.Success(delay)
            } else {
                ProxyDelayResult.ProbeFailed
            }
        } catch (_: Exception) {
            ProxyDelayResult.ProbeFailed
        }
    }

    suspend fun testGroupDelay(
        groupName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000
    ): Map<String, Int>? = testGroupDelayInternal(
        groupName = groupName,
        testUrl = testUrl,
        timeoutMs = timeoutMs
    )

    internal suspend fun testGroupDelayInternal(
        groupName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000,
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Map<String, Int>? = withContext(Dispatchers.IO) {
        val encodedGroup = encodePathSegment(groupName)
        val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
        val request = Request.Builder()
            .url("$baseUrl/group/$encodedGroup/delay?timeout=$timeoutMs&url=$encodedUrl")
            .get()
            .build()

        executeGroupDelayRequest(request, httpClient = httpClient)
    }

    internal suspend fun executeGroupDelayRequest(
        request: Request,
        httpClient: OkHttpClient = client
    ): Map<String, Int>? {
        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val obj = json.parseToJsonElement(body).jsonObject
                buildMap {
                    obj.forEach { (nodeName, value) ->
                        val delay = (value as? JsonPrimitive)?.intOrNull
                        if (delay != null && delay in 1..65534) {
                            put(nodeName, delay)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getConnections(): List<ConnectionItem>? = getConnectionsInternal()

    internal suspend fun getConnectionsInternal(
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): List<ConnectionItem>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/connections")
            .get()
            .build()

        executeGetConnectionsRequest(request, httpClient = httpClient)
    }

    internal suspend fun executeGetConnectionsRequest(
        request: Request,
        httpClient: OkHttpClient = client
    ): List<ConnectionItem>? {
        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                parseConnectionsJson(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun closeConnection(connectionId: String): Boolean =
        closeConnectionInternal(connectionId = connectionId)

    internal suspend fun closeConnectionInternal(
        connectionId: String,
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/connections/${encodePathSegment(connectionId)}")
            .delete()
            .build()

        executeSuccess(request, httpClient = httpClient)
    }

    suspend fun closeAllConnections(): Boolean = closeAllConnectionsInternal()

    internal suspend fun closeAllConnectionsInternal(
        httpClient: OkHttpClient = client,
        baseUrl: String = BASE_URL
    ): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/connections")
            .delete()
            .build()

        executeSuccess(request, httpClient = httpClient)
    }

    internal suspend fun executeSuccess(
        request: Request,
        httpClient: OkHttpClient = client
    ): Boolean {
        return try {
            httpClient.newCall(request).awaitResponse().use { it.isSuccessful }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    internal fun parseConnectionsJson(
        jsonStr: String,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<ConnectionItem> {
        val root = json.parseToJsonElement(jsonStr).jsonObject
        val array = root["connections"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id").ifEmpty { return@mapNotNull null }
            val metaObj = obj["metadata"] as? JsonObject
            val metadata = ConnectionMetadata(
                network = metaObj?.str("network")?.ifEmpty { "tcp" } ?: "tcp",
                type = metaObj?.str("type")?.ifEmpty { "Unknown" } ?: "Unknown",
                sourceIP = metaObj?.str("sourceIP").orEmpty(),
                sourcePort = metaObj?.str("sourcePort").orEmpty(),
                host = metaObj?.str("host").orEmpty(),
                destinationIP = metaObj?.str("destinationIP")?.ifEmpty { metaObj.str("remoteDestination") }.orEmpty(),
                destinationPort = metaObj?.str("destinationPort").orEmpty(),
                process = metaObj?.str("process").orEmpty(),
                processPath = metaObj?.str("processPath").orEmpty(),
                uid = metaObj?.get("uid")?.jsonPrimitive?.intOrNull ?: 0
            )
            val chains = (obj["chains"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList()

            ConnectionItem(
                id = id,
                metadata = metadata,
                upload = obj["upload"]?.jsonPrimitive?.longOrNull ?: 0L,
                download = obj["download"]?.jsonPrimitive?.longOrNull ?: 0L,
                start = formatStartTime(obj.str("start"), zoneId),
                rule = obj.str("rule"),
                rulePayload = obj.str("rulePayload"),
                chains = chains
            )
        }
    }

    internal fun parseProxiesJson(jsonStr: String): Map<String, LiveProxyInfo> {
        val root = json.parseToJsonElement(jsonStr).jsonObject
        val proxiesObj = root["proxies"] as? JsonObject ?: return emptyMap()
        return buildMap {
            proxiesObj.forEach { (name, elem) ->
                val obj = elem as? JsonObject ?: return@forEach
                val type = obj.str("type").ifEmpty { "Unknown" }
                val now = obj.str("now")
                val all = (obj["all"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?: emptyList()
                val latestDelay = (obj["history"] as? JsonArray)
                    ?.lastOrNull()
                    ?.let { (it as? JsonObject)?.get("delay")?.jsonPrimitive?.intOrNull }
                    ?.takeIf { it in 1..65534 }
                    ?: -1
                put(
                    name,
                    LiveProxyInfo(
                        name = name,
                        type = type,
                        now = now,
                        all = all,
                        delay = latestDelay
                    )
                )
            }
        }
    }

    private fun JsonObject.str(key: String): String {
        return (this[key] as? JsonPrimitive)?.contentOrNull ?: ""
    }

    internal fun formatStartTime(
        raw: String,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        return formatClockTime(
            raw = raw,
            zoneId = zoneId,
            acceptNumericEpoch = false,
            fallbackTruncateLength = 19
        ).orEmpty()
    }

    internal fun encodePathSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }
}
