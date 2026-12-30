package com.clashflux.android.ui.main

import android.app.Application
import android.content.Context
import android.net.Network
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.clashflux.android.core.ClashVpnService
import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.MihomoCoreManager
import com.clashflux.android.core.NetworkClients
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.awaitResponse
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyMode
import com.github.kr328.clash.core.bridge.Bridge
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

internal class ProbeClientCache<K : Any>(
    private val baseClient: OkHttpClient,
    private val bindClient: (OkHttpClient, K) -> OkHttpClient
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

internal class MainViewModelDelegate(
    private val coordinator: MainCoordinator,
    autoStart: Boolean = true
) {
    val status: StateFlow<ConnectionStatus> = coordinator.status
    val settingsState = coordinator.settingsState
    val selectedMode = coordinator.selectedMode
    val profiles = coordinator.profiles
    val proxyGroups = coordinator.proxyGroups
    val connections = coordinator.connections
    val isConnectionsPaused = coordinator.isConnectionsPaused
    val isTelemetryPaused = coordinator.isTelemetryPaused
    val pausedTelemetrySnapshot = coordinator.pausedTelemetrySnapshot
    val logs = coordinator.logs
    val isAddingProfile = coordinator.isAddingProfile
    val busyProfileIds = coordinator.busyProfileIds
    val isUpdatingGeo = coordinator.isUpdatingGeo
    val hasPendingVpnRestart = coordinator.hasPendingVpnRestart

    init {
        if (autoStart) {
            coordinator.start(autoLoadSavedProfiles = true)
        }
    }

    fun setConnectionsMonitoringActive(active: Boolean) = coordinator.setConnectionsMonitoringActive(active)
    fun setLogsMonitoringActive(active: Boolean) = coordinator.setLogsMonitoringActive(active)
    fun setConnectionsPaused(paused: Boolean) = coordinator.setConnectionsPaused(paused)
    fun toggleConnectionsPaused() = coordinator.toggleConnectionsPaused()
    fun setTelemetryPaused(paused: Boolean, snapshot: TelemetrySnapshot? = null) =
        coordinator.setTelemetryPaused(paused, snapshot)
    fun toggleTelemetryPaused(snapshot: TelemetrySnapshot) = coordinator.toggleTelemetryPaused(snapshot)
    fun startVpnService() = coordinator.startVpnService()
    fun stopVpnService() = coordinator.stopVpnService()
    fun restartVpnIfRunning() = coordinator.restartVpnIfRunning()
    fun cancelConnecting() = coordinator.cancelConnecting()

    fun setProxyMode(mode: ProxyMode) = coordinator.setProxyMode(mode)
    fun setAllowLan(enabled: Boolean) = coordinator.setAllowLan(enabled)
    fun setIpv6Enabled(enabled: Boolean) = coordinator.setIpv6Enabled(enabled)
    fun setLogLevel(level: String) = coordinator.setLogLevel(level)
    fun setStartOnBoot(enabled: Boolean) = coordinator.setStartOnBoot(enabled)
    fun setBypassLan(enabled: Boolean) = coordinator.setBypassLan(enabled)
    fun setAutoUpdateProfiles(enabled: Boolean) = coordinator.setAutoUpdateProfiles(enabled)
    suspend fun setProxyPorts(mixedPort: Int, httpPort: Int, socksPort: Int): Result<Unit> =
        coordinator.setProxyPorts(mixedPort, httpPort, socksPort)

    fun updateGeoDatabase() = coordinator.updateGeoDatabase()

    fun setPerAppMode(mode: PerAppMode) = coordinator.setPerAppMode(mode)
    fun togglePerAppPackage(packageName: String) = coordinator.togglePerAppPackage(packageName)
    fun setPerAppPackages(packages: Set<String>) = coordinator.setPerAppPackages(packages)
    fun setHideSystemApps(hide: Boolean) = coordinator.setHideSystemApps(hide)
    fun setThemeMode(mode: ThemeMode) = coordinator.setThemeMode(mode)
    fun setDynamicColor(enabled: Boolean) = coordinator.setDynamicColor(enabled)

    fun selectNode(groupName: String, nodeName: String) = coordinator.selectNode(groupName, nodeName)
    fun testGroupDelay(groupName: String) = coordinator.testGroupDelay(groupName)
    fun testNodeDelay(groupName: String, nodeName: String) = coordinator.testNodeDelay(groupName, nodeName)

    fun selectProfile(profileId: String) = coordinator.selectProfile(profileId)
    suspend fun addProfile(name: String, url: String): Result<Unit> = coordinator.addProfile(name, url)
    suspend fun importLocalProfile(name: String, yamlText: String): Result<Unit> =
        coordinator.importLocalProfile(name, yamlText)

    fun updateProfile(profileId: String) = coordinator.updateProfile(profileId)
    fun updateAllRemoteProfiles() = coordinator.updateAllRemoteProfiles()
    fun editProfileInfo(profileId: String, name: String, url: String) =
        coordinator.editProfileInfo(profileId, name, url)

    fun deleteProfile(profileId: String) = coordinator.deleteProfile(profileId)
    suspend fun hasProfileBackup(profileId: String): Boolean = coordinator.hasProfileBackup(profileId)
    suspend fun restoreProfileBackup(profileId: String): Boolean = coordinator.restoreProfileBackup(profileId)

    suspend fun loadProfileYaml(profileId: String) = coordinator.loadProfileYaml(profileId)
    suspend fun saveProfileYaml(profileId: String, content: String) = coordinator.saveProfileYaml(profileId, content)
    suspend fun loadProfileRulesData(profileId: String) = coordinator.loadProfileRulesData(profileId)
    suspend fun saveProfileRules(profileId: String, rules: List<ClashRule>) =
        coordinator.saveProfileRules(profileId, rules)

    suspend fun loadProfileProxies(profileId: String) = coordinator.loadProfileProxies(profileId)
    suspend fun saveProfileProxies(profileId: String, proxies: List<Map<String, Any>>) =
        coordinator.saveProfileProxies(profileId, proxies)

    fun closeConnection(connectionId: String) = coordinator.closeConnection(connectionId)
    fun closeAllConnections() = coordinator.closeAllConnections()
    fun clearLogs() = coordinator.clearLogs()
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val settingsRepo = SettingsRepository.getInstance(appContext)
    private val profileRepo = ProfileRepository.getInstance(appContext)

    private val baseProbeHttpClient = NetworkClients.baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val probeClientCache = ProbeClientCache<Network>(baseProbeHttpClient) { base, underlying ->
        base.newBuilder()
            .socketFactory(underlying.socketFactory)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        return underlying.getAllByName(hostname).toList()
                    }
                }
            )
            .build()
    }

    private val selectorPrefs by lazy {
        appContext.getSharedPreferences(ClashVpnService.PREFS_SELECTORS, Context.MODE_PRIVATE)
    }

    private fun resolveProbeClient(underlying: Network?): OkHttpClient {
        return probeClientCache.resolve(underlying)
    }

    private val runtimeEnv = object : MainRuntimeEnvironment {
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
        override suspend fun applySettingsUpdate(settings: AppSettings): Boolean =
            MihomoCoreManager.applySettingsUpdate(appContext, settings)

        override suspend fun updateGeoDatabase() = MihomoCoreManager.updateGeoDatabase()

        override fun getSelectorChoice(groupName: String): String? = selectorPrefs.getString(groupName, null)
        override fun putSelectorChoice(groupName: String, nodeName: String) {
            selectorPrefs.edit { putString(groupName, nodeName) }
        }

        override fun patchNativeSelector(groupName: String, nodeName: String): Boolean {
            return runCatching { Bridge.nativePatchSelector(groupName, nodeName) }.getOrDefault(false)
        }

        override suspend fun queryLiveProxies() = MihomoControllerClient.getProxies()

        override suspend fun queryNativeGroupNames(): List<String> =
            YamlProxyGroupParser.parseGroupNamesJson(
                runSuspendCatching { Bridge.nativeQueryGroupNames(false) }.getOrDefault("")
            )

        override suspend fun queryNativeGroupSnapshot(groupName: String) =
            YamlProxyGroupParser.parseBridgeGroupSnapshot(Bridge.nativeQueryGroup(groupName, "default"))

        override suspend fun selectControllerProxy(groupName: String, nodeName: String) =
            MihomoControllerClient.selectProxy(groupName, nodeName)

        override suspend fun testControllerGroupDelay(groupName: String) =
            MihomoControllerClient.testGroupDelay(groupName)

        override suspend fun testControllerProxyDelay(proxyName: String) =
            MihomoControllerClient.testProxyDelayResult(proxyName)

        override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> {
            val result = mutableMapOf<String, Int>()
            try {
                val deferred = CompletableDeferred<Unit>()
                Bridge.nativeHealthCheck(deferred, groupName)
                withTimeoutOrNull(4500) { deferred.await() }
                val snapshot = YamlProxyGroupParser.parseBridgeGroupSnapshot(
                    Bridge.nativeQueryGroup(groupName, "default")
                )
                if (snapshot != null) {
                    result.putAll(snapshot.delays)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {}
            return result
        }

        override suspend fun measureDirectHttpDelay(): Int {
            return try {
                val start = System.currentTimeMillis()
                val req = Request.Builder()
                    .url(MihomoControllerClient.DEFAULT_TEST_URL)
                    .head()
                    .build()
                val client = resolveProbeClient(ClashVpnService.currentUnderlyingNetwork)
                client.newCall(req).awaitResponse().use { resp ->
                    if (resp.isSuccessful || resp.code == 204) {
                        (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
                    } else {
                        -1
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                -1
            }
        }

        override suspend fun measureTcpConnectDelay(host: String, port: Int): Int {
            val underlying = ClashVpnService.currentUnderlyingNetwork
            return NetworkClients.measureTcpConnect(
                host = host,
                port = port,
                resolver = { target ->
                    underlying?.getAllByName(target)?.firstOrNull()
                        ?: if (underlying == null) {
                            InetAddress.getByName(target)
                        } else {
                            throw UnknownHostException("Unable to resolve $target on underlying network")
                        }
                },
                socketFactory = { underlying?.socketFactory?.createSocket() ?: Socket() }
            )
        }

        override suspend fun getLiveConnections() = MihomoControllerClient.getConnections()
        override suspend fun closeControllerConnection(id: String) = MihomoControllerClient.closeConnection(id)
        override suspend fun closeAllControllerConnections() = MihomoControllerClient.closeAllConnections()

        override suspend fun showToast(message: String, long: Boolean) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appContext,
                    message,
                    if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val coordinatorExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        Log.e(TAG, "Uncaught coroutine exception in MainCoordinator", throwable)
        viewModelScope.launch(Dispatchers.Main) {
            Toast.makeText(
                appContext,
                "操作失败: ${throwable.message ?: "未知错误"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val delegate = MainViewModelDelegate(
        coordinator = MainCoordinator(
            scope = viewModelScope + coordinatorExceptionHandler,
            ioDispatcher = Dispatchers.IO,
            settingsStore = settingsRepo,
            profileStore = profileRepo,
            env = runtimeEnv
        )
    )

    val status: StateFlow<ConnectionStatus> = delegate.status
    val currentSpeed = ClashVpnService.currentSpeed
    val sessionTraffic = ClashVpnService.sessionTraffic
    val totalTraffic = ClashVpnService.totalTraffic
    val connectedDurationSeconds = ClashVpnService.connectedDurationSeconds
    val speedHistory = ClashVpnService.speedHistory

    val settingsState = delegate.settingsState
    val selectedMode = delegate.selectedMode
    val profiles = delegate.profiles
    val proxyGroups = delegate.proxyGroups
    val connections = delegate.connections
    val isConnectionsPaused = delegate.isConnectionsPaused
    val isTelemetryPaused = delegate.isTelemetryPaused
    val pausedTelemetrySnapshot = delegate.pausedTelemetrySnapshot
    val logs = delegate.logs
    val isAddingProfile = delegate.isAddingProfile
    val busyProfileIds = delegate.busyProfileIds
    val isUpdatingGeo = delegate.isUpdatingGeo
    val appliedRouteSnapshot = ClashVpnService.appliedRouteSnapshot
    val hasPendingVpnRestart = delegate.hasPendingVpnRestart

    fun setConnectionsMonitoringActive(active: Boolean) = delegate.setConnectionsMonitoringActive(active)
    fun setLogsMonitoringActive(active: Boolean) = delegate.setLogsMonitoringActive(active)
    fun setConnectionsPaused(paused: Boolean) = delegate.setConnectionsPaused(paused)
    fun toggleConnectionsPaused() = delegate.toggleConnectionsPaused()
    fun setTelemetryPaused(paused: Boolean, snapshot: TelemetrySnapshot? = null) =
        delegate.setTelemetryPaused(paused, snapshot)
    fun toggleTelemetryPaused(snapshot: TelemetrySnapshot) = delegate.toggleTelemetryPaused(snapshot)
    fun startVpnService() = delegate.startVpnService()
    fun stopVpnService() = delegate.stopVpnService()
    fun restartVpnIfRunning() = delegate.restartVpnIfRunning()
    fun cancelConnecting() = delegate.cancelConnecting()

    fun setProxyMode(mode: ProxyMode) = delegate.setProxyMode(mode)
    fun setAllowLan(enabled: Boolean) = delegate.setAllowLan(enabled)
    fun setIpv6Enabled(enabled: Boolean) = delegate.setIpv6Enabled(enabled)
    fun setLogLevel(level: String) = delegate.setLogLevel(level)
    fun setStartOnBoot(enabled: Boolean) = delegate.setStartOnBoot(enabled)
    fun setBypassLan(enabled: Boolean) = delegate.setBypassLan(enabled)
    fun setAutoUpdateProfiles(enabled: Boolean) = delegate.setAutoUpdateProfiles(enabled)
    suspend fun setProxyPorts(mixedPort: Int, httpPort: Int, socksPort: Int): Result<Unit> =
        delegate.setProxyPorts(mixedPort, httpPort, socksPort)

    fun updateGeoDatabase() = delegate.updateGeoDatabase()

    fun setPerAppMode(mode: PerAppMode) = delegate.setPerAppMode(mode)
    fun togglePerAppPackage(packageName: String) = delegate.togglePerAppPackage(packageName)
    fun setPerAppPackages(packages: Set<String>) = delegate.setPerAppPackages(packages)
    fun setHideSystemApps(hide: Boolean) = delegate.setHideSystemApps(hide)
    fun setThemeMode(mode: ThemeMode) = delegate.setThemeMode(mode)
    fun setDynamicColor(enabled: Boolean) = delegate.setDynamicColor(enabled)

    fun selectNode(groupName: String, nodeName: String) = delegate.selectNode(groupName, nodeName)
    fun testGroupDelay(groupName: String) = delegate.testGroupDelay(groupName)
    fun testNodeDelay(groupName: String, nodeName: String) = delegate.testNodeDelay(groupName, nodeName)

    fun selectProfile(profileId: String) = delegate.selectProfile(profileId)
    suspend fun addProfile(name: String, url: String): Result<Unit> = delegate.addProfile(name, url)
    suspend fun importLocalProfile(name: String, yamlText: String): Result<Unit> =
        delegate.importLocalProfile(name, yamlText)

    fun updateProfile(profileId: String) = delegate.updateProfile(profileId)
    fun updateAllRemoteProfiles() = delegate.updateAllRemoteProfiles()
    fun editProfileInfo(profileId: String, name: String, url: String) =
        delegate.editProfileInfo(profileId, name, url)

    fun deleteProfile(profileId: String) = delegate.deleteProfile(profileId)
    suspend fun hasProfileBackup(profileId: String): Boolean = delegate.hasProfileBackup(profileId)
    suspend fun restoreProfileBackup(profileId: String): Boolean = delegate.restoreProfileBackup(profileId)

    suspend fun loadProfileYaml(profileId: String) = delegate.loadProfileYaml(profileId)
    suspend fun saveProfileYaml(profileId: String, content: String) = delegate.saveProfileYaml(profileId, content)
    suspend fun loadProfileRulesData(profileId: String) = delegate.loadProfileRulesData(profileId)
    suspend fun saveProfileRules(profileId: String, rules: List<ClashRule>) =
        delegate.saveProfileRules(profileId, rules)

    suspend fun loadProfileProxies(profileId: String) = delegate.loadProfileProxies(profileId)
    suspend fun saveProfileProxies(profileId: String, proxies: List<Map<String, Any>>) =
        delegate.saveProfileProxies(profileId, proxies)

    fun closeConnection(connectionId: String) = delegate.closeConnection(connectionId)
    fun closeAllConnections() = delegate.closeAllConnections()
    fun clearLogs() = delegate.clearLogs()

    companion object {
        private const val TAG = "MainViewModel"
    }
}
