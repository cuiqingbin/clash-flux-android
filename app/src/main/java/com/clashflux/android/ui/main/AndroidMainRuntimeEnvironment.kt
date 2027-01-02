package com.clashflux.android.ui.main

import android.content.Context
import android.net.Network
import android.widget.Toast
import androidx.core.content.edit
import com.clashflux.android.core.ClashVpnService
import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.MihomoCoreManager
import com.clashflux.android.core.NetworkClients
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.awaitResponse
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ConnectionStatus
import com.github.kr328.clash.core.bridge.Bridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal const val DIRECT_PROBE_CONNECT_TIMEOUT_MS = 2_000L
internal const val DIRECT_PROBE_READ_TIMEOUT_MS = 2_000L
internal const val DIRECT_PROBE_CALL_TIMEOUT_MS = 2_500L

internal fun buildBaseProbeHttpClient(baseClient: OkHttpClient = NetworkClients.baseClient): OkHttpClient =
    baseClient
        .newBuilder()
        .connectTimeout(DIRECT_PROBE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DIRECT_PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(DIRECT_PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

internal class ProbeClientCache<K : Any>(
    private val baseClient: OkHttpClient,
    private val bindClient: (OkHttpClient, K) -> OkHttpClient,
) {
    @Volatile
    private var cached: Pair<K, OkHttpClient>? = null

    fun resolve(key: K?): OkHttpClient {
        if (key == null) return baseClient
        val current = cached
        if (current != null && current.first == key) {
            return current.second
        }
        val boundClient = bindClient(baseClient, key)
        cached = key to boundClient
        return boundClient
    }
}

internal suspend fun executeDirectHttpDelayProbe(
    client: OkHttpClient,
    url: String = MihomoControllerClient.DEFAULT_TEST_URL,
    nowMs: () -> Long = { System.currentTimeMillis() },
    timeoutMs: Long = DIRECT_PROBE_CALL_TIMEOUT_MS,
): Int =
    try {
        if (timeoutMs <= 0L) return -1
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                val start = nowMs()
                val req =
                    Request
                        .Builder()
                        .url(url)
                        .head()
                        .build()
                client.newCall(req).awaitResponse().use { resp ->
                    if (resp.isSuccessful || resp.code == 204) {
                        (nowMs() - start).toInt().coerceAtLeast(1)
                    } else {
                        -1
                    }
                }
            } ?: -1
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        -1
    }

internal fun resolveTcpProbeAddress(
    target: String,
    hasUnderlyingNetwork: Boolean,
    underlyingLookup: (String) -> Array<InetAddress>?,
    fallbackLookup: (String) -> InetAddress = { InetAddress.getByName(it) },
): InetAddress =
    if (hasUnderlyingNetwork) {
        underlyingLookup(target)?.firstOrNull()
            ?: throw UnknownHostException("Unable to resolve $target on underlying network")
    } else {
        fallbackLookup(target)
    }

internal suspend fun executeTcpConnectDelayProbe(
    host: String,
    port: Int,
    hasUnderlyingNetwork: Boolean,
    underlyingLookup: (String) -> Array<InetAddress>?,
    fallbackLookup: (String) -> InetAddress = { InetAddress.getByName(it) },
    socketFactory: () -> Socket = { Socket() },
    timeoutMs: Int = 3000,
    nowMs: () -> Long = { System.currentTimeMillis() },
): Int =
    NetworkClients.measureTcpConnect(
        host = host,
        port = port,
        timeoutMs = timeoutMs,
        nowMs = nowMs,
        resolver = { target ->
            resolveTcpProbeAddress(
                target = target,
                hasUnderlyingNetwork = hasUnderlyingNetwork,
                underlyingLookup = underlyingLookup,
                fallbackLookup = fallbackLookup,
            )
        },
        socketFactory = socketFactory,
    )

internal suspend fun executeNativeHealthCheck(
    groupName: String,
    triggerHealthCheck: (CompletableDeferred<Unit>, String) -> Unit,
    queryGroupJson: (String) -> String,
    timeoutMs: Long = 4500L,
): Map<String, Int> {
    val result = mutableMapOf<String, Int>()
    try {
        val deferred = CompletableDeferred<Unit>()
        triggerHealthCheck(deferred, groupName)
        withTimeoutOrNull(timeoutMs) { deferred.await() }
        val snapshot = YamlProxyGroupParser.parseBridgeGroupSnapshot(queryGroupJson(groupName))
        if (snapshot != null) {
            result.putAll(snapshot.delays)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
    return result
}

/**
 * Android 平台上的 [MainRuntimeEnvironment] 实现，将 VPN 服务、Mihomo 内核、
 * REST Controller、底层网络探针与 Toast 反馈从 [MainViewModel] 中剥离。
 */
internal class AndroidMainRuntimeEnvironment(
    private val appContext: Context,
) : MainRuntimeEnvironment {
    internal val baseProbeHttpClient = buildBaseProbeHttpClient()

    private val probeClientCache =
        ProbeClientCache<Network>(baseProbeHttpClient) { base, underlying ->
            base
                .newBuilder()
                .socketFactory(underlying.socketFactory)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = underlying.getAllByName(hostname).toList()
                    },
                ).build()
        }

    private val selectorPrefs by lazy {
        appContext.getSharedPreferences(ClashVpnService.PREFS_SELECTORS, Context.MODE_PRIVATE)
    }

    override val serviceState: StateFlow<ConnectionStatus> = ClashVpnService.serviceState
    override val appliedRouteSnapshot = ClashVpnService.appliedRouteSnapshot
    override val serviceErrors: StateFlow<String?> = ClashVpnService.lastError
    override val logEvents = MihomoCoreManager.logEvents
    override val isVpnRunning: Boolean get() = ClashVpnService.isRunning.value

    override fun clearServiceError() = ClashVpnService.clearLastError()

    override fun ensureTotalTrafficLoaded() = ClashVpnService.ensureTotalTrafficLoaded(appContext)

    override fun startVpn() = ClashVpnService.start(appContext)

    override fun stopVpn() = ClashVpnService.stop(appContext)

    override fun restartVpn() = ClashVpnService.restart(appContext)

    override suspend fun initCore() {
        MihomoCoreManager.initCore(appContext)
    }

    override suspend fun loadCoreConfig(path: String) = MihomoCoreManager.loadConfig(appContext, path)

    override fun lastCoreLoadError(): String? = MihomoCoreManager.lastLoadError

    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = MihomoCoreManager.applySettingsUpdate(appContext, settings)

    override suspend fun applySettingsUpdate(
        settings: AppSettings,
        fallbackConfigPath: String?,
    ): Boolean =
        MihomoCoreManager.applySettingsUpdate(
            context = appContext,
            settings = settings,
            fallbackConfigPath = fallbackConfigPath,
        )

    override suspend fun updateGeoDatabase() = MihomoCoreManager.updateGeoDatabase()

    override fun getSelectorChoice(groupName: String): String? = selectorPrefs.getString(groupName, null)

    override fun putSelectorChoice(
        groupName: String,
        nodeName: String,
    ) {
        selectorPrefs.edit { putString(groupName, nodeName) }
    }

    override fun patchNativeSelector(
        groupName: String,
        nodeName: String,
    ): Boolean = MihomoCoreManager.patchSelector(groupName, nodeName)

    override suspend fun queryLiveProxies() = MihomoControllerClient.getProxies()

    override suspend fun queryNativeGroupNames(): List<String> =
        YamlProxyGroupParser.parseGroupNamesJson(
            runSuspendCatching { Bridge.nativeQueryGroupNames(false) }.getOrDefault(""),
        )

    override suspend fun queryNativeGroupSnapshot(groupName: String) = YamlProxyGroupParser.parseBridgeGroupSnapshot(Bridge.nativeQueryGroup(groupName, "default"))

    override suspend fun selectControllerProxy(
        groupName: String,
        nodeName: String,
    ) = MihomoControllerClient.selectProxy(groupName, nodeName)

    override suspend fun isControllerReachable() = MihomoControllerClient.isControllerReachable()

    override suspend fun testControllerGroupDelay(groupName: String) = MihomoControllerClient.testGroupDelay(groupName)

    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.testProxyDelayResult(proxyName)

    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> =
        executeNativeHealthCheck(
            groupName = groupName,
            triggerHealthCheck = { deferred, group -> Bridge.nativeHealthCheck(deferred, group) },
            queryGroupJson = { group -> Bridge.nativeQueryGroup(group, "default") },
        )

    override suspend fun measureDirectHttpDelay(): Int =
        executeDirectHttpDelayProbe(
            client = probeClientCache.resolve(ClashVpnService.currentUnderlyingNetwork),
        )

    override suspend fun measureTcpConnectDelay(
        host: String,
        port: Int,
    ): Int {
        val underlying = ClashVpnService.currentUnderlyingNetwork
        return executeTcpConnectDelayProbe(
            host = host,
            port = port,
            hasUnderlyingNetwork = underlying != null,
            underlyingLookup = { target -> underlying?.getAllByName(target) },
            socketFactory = { underlying?.socketFactory?.createSocket() ?: Socket() },
        )
    }

    override suspend fun getLiveConnections() = MihomoControllerClient.getConnections()

    override suspend fun closeControllerConnection(id: String) = MihomoControllerClient.closeConnection(id)

    override suspend fun closeAllControllerConnections() = MihomoControllerClient.closeAllConnections()

    override suspend fun showToast(
        message: String,
        long: Boolean,
    ) {
        withContext(Dispatchers.Main) {
            Toast
                .makeText(
                    appContext,
                    message,
                    if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
        }
    }
}
