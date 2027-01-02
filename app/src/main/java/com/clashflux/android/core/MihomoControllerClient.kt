package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * REST client for Mihomo's embedded external controller (`127.0.0.1:9090`) protected by a
 * per-session random bearer token injected into Mihomo's session override slot.
 */
object MihomoControllerClient {
    sealed interface ProxyDelayResult {
        data class Success(
            val delayMs: Int,
        ) : ProxyDelayResult

        data object ProbeFailed : ProxyDelayResult

        data object ControllerUnreachable : ProxyDelayResult
    }

    data class LiveProxyInfo(
        val name: String,
        val type: String,
        val now: String = "",
        val all: List<String> = emptyList(),
        val delay: Int = -1,
    )

    const val CONTROLLER_HOST = "127.0.0.1"
    const val CONTROLLER_PORT = 9090
    const val CONTROLLER_ADDRESS = "$CONTROLLER_HOST:$CONTROLLER_PORT"
    const val BASE_URL = "http://$CONTROLLER_ADDRESS"
    const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val json =
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

    @Serializable
    private data class ConnectionsResponseDto(
        val connections: List<ConnectionEntryDto?>? = null,
    )

    @Serializable
    private data class ConnectionEntryDto(
        val id: String? = null,
        val metadata: ConnectionMetadataDto? = null,
        val upload: Long? = null,
        val download: Long? = null,
        val start: String? = null,
        val rule: String? = null,
        val rulePayload: String? = null,
        val chains: List<String?>? = null,
    )

    @Serializable
    private data class ConnectionMetadataDto(
        val network: String? = null,
        val type: String? = null,
        val sourceIP: String? = null,
        val sourcePort: String? = null,
        val host: String? = null,
        val destinationIP: String? = null,
        val remoteDestination: String? = null,
        val destinationPort: String? = null,
        val process: String? = null,
        val processPath: String? = null,
        val uid: Int? = null,
    )

    @Serializable
    private data class ProxiesResponseDto(
        val proxies: Map<String, ProxyEntryDto?>? = null,
    )

    @Serializable
    private data class ProxyEntryDto(
        val type: String? = null,
        val now: String? = null,
        val all: List<String?>? = null,
        val history: List<ProxyHistoryEntryDto?>? = null,
    )

    @Serializable
    private data class ProxyHistoryEntryDto(
        val delay: Int? = null,
    )

    private const val CONTROL_MAX_REQUESTS = 32
    private const val CONTROL_MAX_REQUESTS_PER_HOST = 16
    private const val PROBE_MAX_REQUESTS = 24
    private const val PROBE_MAX_REQUESTS_PER_HOST = 12
    private const val START_TIME_CACHE_MAX_ZONES = 4
    private const val START_TIME_CACHE_MAX_ENTRIES_PER_ZONE = 1024

    private val startTimeCacheLock = Any()
    private val startTimeCacheByZone =
        object : LinkedHashMap<ZoneId, LinkedHashMap<String, String>>(
            START_TIME_CACHE_MAX_ZONES + 1,
            0.75f,
            true,
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ZoneId, LinkedHashMap<String, String>>?,
            ): Boolean = size > START_TIME_CACHE_MAX_ZONES
        }

    internal val startTimeParseCount = AtomicInteger(0)

    internal fun clearStartTimeCacheForTesting() {
        synchronized(startTimeCacheLock) {
            startTimeCacheByZone.clear()
        }
        startTimeParseCount.set(0)
    }

    private fun createStartTimeZoneBucket(): LinkedHashMap<String, String> =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > START_TIME_CACHE_MAX_ENTRIES_PER_ZONE
        }

    private fun createLocalDispatcher(
        namePrefix: String,
        maxRequests: Int,
        maxRequestsPerHost: Int,
    ): Dispatcher {
        val threadId = AtomicInteger(1)
        val executor =
            ThreadPoolExecutor(
                0,
                maxRequests,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { runnable ->
                    Thread(runnable, "$namePrefix-${threadId.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
            )
        return Dispatcher(executor).apply {
            this.maxRequests = maxRequests
            this.maxRequestsPerHost = maxRequestsPerHost
        }
    }

    val sessionSecret: String = UUID.randomUUID().toString().replace("-", "")

    internal fun OkHttpClient.withSessionAuth(): OkHttpClient =
        newBuilder()
            .addInterceptor { chain ->
                val req =
                    chain
                        .request()
                        .newBuilder()
                        .header("Authorization", "Bearer $sessionSecret")
                        .build()
                chain.proceed(req)
            }.build()

    internal val controlClient: OkHttpClient =
        NetworkClients.baseClient
            .newBuilder()
            .dispatcher(
                createLocalDispatcher(
                    namePrefix = "mihomo-ctrl",
                    maxRequests = CONTROL_MAX_REQUESTS,
                    maxRequestsPerHost = CONTROL_MAX_REQUESTS_PER_HOST,
                ),
            ).connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
            .withSessionAuth()

    internal val probeClient: OkHttpClient =
        NetworkClients.baseClient
            .newBuilder()
            .dispatcher(
                createLocalDispatcher(
                    namePrefix = "mihomo-probe",
                    maxRequests = PROBE_MAX_REQUESTS,
                    maxRequestsPerHost = PROBE_MAX_REQUESTS_PER_HOST,
                ),
            ).connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
            .withSessionAuth()

    internal val geoClient: OkHttpClient by lazy {
        probeClient
            .newBuilder()
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun buildOverrideJson(settings: AppSettings): String =
        buildJsonObject {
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
            put("ss-config", "")
            put("vmess-config", "")
            putJsonObject("tuic-server") {
                put("enable", false)
            }
            put("geo-auto-update", false)
            put("find-process-mode", "strict")
            putJsonObject("dns") {
                put("ipv6", settings.ipv6Enabled)
            }
        }.toString()

    suspend fun patchConfig(
        mode: ProxyMode? = null,
        allowLan: Boolean? = null,
        ipv6: Boolean? = null,
        logLevel: String? = null,
        mixedPort: Int? = null,
        port: Int? = null,
        socksPort: Int? = null,
    ): Boolean =
        patchConfigInternal(
            mode = mode,
            allowLan = allowLan,
            ipv6 = ipv6,
            logLevel = logLevel,
            mixedPort = mixedPort,
            port = port,
            socksPort = socksPort,
        )

    internal suspend fun patchConfigInternal(
        mode: ProxyMode? = null,
        allowLan: Boolean? = null,
        ipv6: Boolean? = null,
        logLevel: String? = null,
        mixedPort: Int? = null,
        port: Int? = null,
        socksPort: Int? = null,
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val payload =
                buildJsonObject {
                    mode?.let { put("mode", it.coreValue) }
                    allowLan?.let {
                        put("allow-lan", it)
                        put("bind-address", if (it) "*" else CONTROLLER_HOST)
                    }
                    ipv6?.let { put("ipv6", it) }
                    logLevel?.let { put("log-level", it) }
                    mixedPort?.let { put("mixed-port", it) }
                    port?.let { put("port", it) }
                    socksPort?.let { put("socks-port", it) }
                }
            if (payload.isEmpty()) return@withContext true

            val request =
                Request
                    .Builder()
                    .url("$baseUrl/configs")
                    .patch(payload.toString().toRequestBody(jsonMediaType))
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    suspend fun updateGeoDatabase(): Boolean = updateGeoDatabaseInternal()

    internal suspend fun updateGeoDatabaseInternal(
        httpClient: OkHttpClient = geoClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/configs/geo")
                    .post("{}".toRequestBody(jsonMediaType))
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    suspend fun isControllerReachable(): Boolean = isControllerReachableInternal()

    internal suspend fun isControllerReachableInternal(
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/version")
                    .get()
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    suspend fun getProxies(): Map<String, LiveProxyInfo>? = getProxiesInternal()

    internal suspend fun getProxiesInternal(
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Map<String, LiveProxyInfo>? =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/proxies")
                    .get()
                    .build()

            executeGetProxiesRequest(request, httpClient = httpClient)
        }

    internal suspend fun executeGetProxiesRequest(
        request: Request,
        httpClient: OkHttpClient = controlClient,
    ): Map<String, LiveProxyInfo>? =
        executeRequest(
            request = request,
            httpClient = httpClient,
            onError = { null },
        ) { response ->
            if (!response.isSuccessful) return@executeRequest null
            val body = response.body ?: return@executeRequest null
            body.byteStream().use { stream ->
                parseProxiesStream(stream)
            }
        }

    suspend fun selectProxy(
        groupName: String,
        proxyName: String,
    ): Boolean = selectProxyInternal(groupName = groupName, proxyName = proxyName)

    internal suspend fun selectProxyInternal(
        groupName: String,
        proxyName: String,
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val body = buildJsonObject { put("name", proxyName) }.toString()
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/proxies/${encodePathSegment(groupName)}")
                    .put(body.toRequestBody(jsonMediaType))
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    suspend fun testProxyDelayResult(
        proxyName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000,
    ): ProxyDelayResult =
        withContext(Dispatchers.IO) {
            val encodedName = encodePathSegment(proxyName)
            val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
            val request =
                Request
                    .Builder()
                    .url("$BASE_URL/proxies/$encodedName/delay?timeout=$timeoutMs&url=$encodedUrl")
                    .get()
                    .build()

            executeProxyDelayRequest(request, httpClient = probeClient)
        }

    internal suspend fun executeProxyDelayRequest(
        request: Request,
        httpClient: OkHttpClient = probeClient,
    ): ProxyDelayResult =
        executeRequest(
            request = request,
            httpClient = httpClient,
            onError = { e ->
                if (e is IOException) {
                    ProxyDelayResult.ControllerUnreachable
                } else {
                    ProxyDelayResult.ProbeFailed
                }
            },
        ) { response ->
            if (!response.isSuccessful) return@executeRequest ProxyDelayResult.ProbeFailed
            val body = response.body?.string() ?: return@executeRequest ProxyDelayResult.ProbeFailed
            parseProxyDelayResult(body)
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
        timeoutMs: Int = 5000,
    ): Map<String, Int>? =
        testGroupDelayInternal(
            groupName = groupName,
            testUrl = testUrl,
            timeoutMs = timeoutMs,
        )

    internal suspend fun testGroupDelayInternal(
        groupName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000,
        httpClient: OkHttpClient = probeClient,
        baseUrl: String = BASE_URL,
    ): Map<String, Int>? =
        withContext(Dispatchers.IO) {
            val encodedGroup = encodePathSegment(groupName)
            val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/group/$encodedGroup/delay?timeout=$timeoutMs&url=$encodedUrl")
                    .get()
                    .build()

            executeGroupDelayRequest(request, httpClient = httpClient)
        }

    internal suspend fun executeGroupDelayRequest(
        request: Request,
        httpClient: OkHttpClient = probeClient,
    ): Map<String, Int>? =
        executeRequest(
            request = request,
            httpClient = httpClient,
            onError = { null },
        ) { response ->
            if (!response.isSuccessful) return@executeRequest null
            val body = response.body?.string() ?: return@executeRequest null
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

    suspend fun getConnections(): List<ConnectionItem>? = getConnectionsInternal()

    internal suspend fun getConnectionsInternal(
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): List<ConnectionItem>? =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/connections")
                    .get()
                    .build()

            executeGetConnectionsRequest(request, httpClient = httpClient)
        }

    internal suspend fun executeGetConnectionsRequest(
        request: Request,
        httpClient: OkHttpClient = controlClient,
    ): List<ConnectionItem>? =
        executeRequest(
            request = request,
            httpClient = httpClient,
            onError = { null },
        ) { response ->
            if (!response.isSuccessful) return@executeRequest null
            val body = response.body ?: return@executeRequest null
            body.byteStream().use { stream ->
                parseConnectionsStream(stream)
            }
        }

    suspend fun closeConnection(connectionId: String): Boolean = closeConnectionInternal(connectionId = connectionId)

    internal suspend fun closeConnectionInternal(
        connectionId: String,
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/connections/${encodePathSegment(connectionId)}")
                    .delete()
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    suspend fun closeAllConnections(): Boolean = closeAllConnectionsInternal()

    internal suspend fun closeAllConnectionsInternal(
        httpClient: OkHttpClient = controlClient,
        baseUrl: String = BASE_URL,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url("$baseUrl/connections")
                    .delete()
                    .build()

            executeSuccess(request, httpClient = httpClient)
        }

    internal suspend fun executeSuccess(
        request: Request,
        httpClient: OkHttpClient = controlClient,
    ): Boolean =
        executeRequest(
            request = request,
            httpClient = httpClient,
            onError = { false },
        ) { it.isSuccessful }

    private suspend inline fun <T> executeRequest(
        request: Request,
        httpClient: OkHttpClient,
        onError: (Exception) -> T,
        onResponse: (Response) -> T,
    ): T =
        try {
            httpClient.newCall(request).awaitResponse().use(onResponse)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        }

    @OptIn(ExperimentalSerializationApi::class)
    internal fun parseConnectionsStream(
        inputStream: InputStream,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<ConnectionItem> {
        val dto = json.decodeFromStream<ConnectionsResponseDto>(inputStream)
        return mapConnectionsDto(dto, zoneId)
    }

    internal fun parseConnectionsJson(
        jsonStr: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<ConnectionItem> {
        val dto = json.decodeFromString<ConnectionsResponseDto>(jsonStr)
        return mapConnectionsDto(dto, zoneId)
    }

    private fun mapConnectionsDto(
        dto: ConnectionsResponseDto,
        zoneId: ZoneId,
    ): List<ConnectionItem> {
        val entries = dto.connections ?: return emptyList()
        return entries.mapNotNull { entry ->
            if (entry == null) return@mapNotNull null
            val id = entry.id.orEmpty().ifEmpty { return@mapNotNull null }
            val meta = entry.metadata
            val metadata =
                ConnectionMetadata(
                    network = meta?.network?.ifEmpty { "tcp" } ?: "tcp",
                    type = meta?.type?.ifEmpty { "Unknown" } ?: "Unknown",
                    sourceIP = meta?.sourceIP.orEmpty(),
                    sourcePort = meta?.sourcePort.orEmpty(),
                    host = meta?.host.orEmpty(),
                    destinationIP =
                        meta?.destinationIP?.takeIf { it.isNotEmpty() }
                            ?: meta?.remoteDestination.orEmpty(),
                    destinationPort = meta?.destinationPort.orEmpty(),
                    process = meta?.process.orEmpty(),
                    processPath = meta?.processPath.orEmpty(),
                    uid = meta?.uid ?: 0,
                )
            val chains = entry.chains?.filterNotNull() ?: emptyList()

            ConnectionItem(
                id = id,
                metadata = metadata,
                upload = entry.upload ?: 0L,
                download = entry.download ?: 0L,
                start = formatStartTime(entry.start.orEmpty(), zoneId),
                rule = entry.rule.orEmpty(),
                rulePayload = entry.rulePayload.orEmpty(),
                chains = chains,
            )
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    internal fun parseProxiesStream(inputStream: InputStream): Map<String, LiveProxyInfo> {
        val dto = json.decodeFromStream<ProxiesResponseDto>(inputStream)
        return mapProxiesDto(dto)
    }

    internal fun parseProxiesJson(jsonStr: String): Map<String, LiveProxyInfo> {
        val dto = json.decodeFromString<ProxiesResponseDto>(jsonStr)
        return mapProxiesDto(dto)
    }

    private fun mapProxiesDto(dto: ProxiesResponseDto): Map<String, LiveProxyInfo> {
        val proxiesMap = dto.proxies ?: return emptyMap()
        return buildMap(proxiesMap.size) {
            proxiesMap.forEach { (name, entry) ->
                if (entry == null) return@forEach
                val type = entry.type?.ifEmpty { "Unknown" } ?: "Unknown"
                val now = entry.now.orEmpty()
                val all = entry.all?.filterNotNull() ?: emptyList()
                val latestDelay =
                    entry.history
                        ?.lastOrNull()
                        ?.delay
                        ?.takeIf { it in 1..65534 }
                        ?: -1
                put(
                    name,
                    LiveProxyInfo(
                        name = name,
                        type = type,
                        now = now,
                        all = all,
                        delay = latestDelay,
                    ),
                )
            }
        }
    }

    internal fun formatStartTime(
        raw: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (raw.isBlank()) return ""
        synchronized(startTimeCacheLock) {
            startTimeCacheByZone[zoneId]?.get(raw)?.let { return it }
        }
        startTimeParseCount.incrementAndGet()
        val formatted =
            formatClockTime(
                raw = raw,
                zoneId = zoneId,
                acceptNumericEpoch = false,
                fallbackTruncateLength = 19,
            ).orEmpty()
        synchronized(startTimeCacheLock) {
            val bucket = startTimeCacheByZone.getOrPut(zoneId) { createStartTimeZoneBucket() }
            bucket[raw] = formatted
        }
        return formatted
    }

    internal fun encodePathSegment(segment: String): String = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
}
