package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoCoreManager
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * 纯 Kotlin 主协调门面，组合各业务领域的 `internal` 协作单元，
 * 对 [MainViewModel] 统一暴露状态流与交互入口。
 */
class MainCoordinator(
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    settingsStore: SettingsStore,
    profileStore: ProfileStore,
    env: MainRuntimeEnvironment,
    fileExists: (String) -> Boolean = { path -> File(path).let { it.exists() && it.length() > 0L } },
    readFileText: (String) -> String = { path -> File(path).readText() },
    nowMillis: () -> Long = { System.currentTimeMillis() },
    connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    logFlushWindowMs: Long = DEFAULT_LOG_FLUSH_WINDOW_MS,
) : MainCoordinatorApi {
    private val logCoordinator =
        LogBufferCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            logEnv = env,
            logFlushWindowMs = logFlushWindowMs,
            maxLogEntries = MAX_LOG_ENTRIES,
        )

    private val connectionsCoordinator =
        ConnectionsTelemetryCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            serviceState = env.serviceState,
            connectionEnv = env,
        )

    private val proxyGroupCoordinator =
        ProxyGroupCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            serviceState = env.serviceState,
            proxyEnv = env,
            delayEnv = env,
            feedbackEnv = env,
            fileExists = fileExists,
            readFileText = readFileText,
        )

    private val profileCoordinator =
        ProfileCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            profileStore = profileStore,
            coreEnv = env,
            vpnEnv = env,
            feedbackEnv = env,
            proxyGroupCoordinator = proxyGroupCoordinator,
            shouldAutoUpdateProfiles = { settingsStore.getSnapshot().autoUpdateProfiles },
            onCloseAllConnections = { connectionsCoordinator.closeAllConnections() },
            fileExists = fileExists,
            nowMillis = nowMillis,
        )

    private val settingsCoordinator =
        SettingsCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            settingsStore = settingsStore,
            coreEnv = env,
            feedbackEnv = env,
            isVpnRunning = { env.isVpnRunning },
            activeProfilePath = { profileCoordinator.activeProfile()?.filePath },
            fileExists = fileExists,
            onSyncSelectors = proxyGroupCoordinator::syncSelectorsToCore,
            onCloseAllConnections = connectionsCoordinator::closeAllConnectionsAndClear,
        )

    private val vpnLifecycleCoordinator =
        VpnLifecycleCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            vpnEnv = env,
            coreEnv = env,
            feedbackEnv = env,
            settingsState = settingsCoordinator.settingsState,
            connectTimeoutMs = connectTimeoutMs,
            onConnected = {
                proxyGroupCoordinator.syncLiveProxyGroupsFromCore()
                proxyGroupCoordinator.syncGlobalSelectorToCoreIfNeeded()
                proxyGroupCoordinator.scheduleWarmUpPrimaryGroupDelays()
            },
            onDisconnected = connectionsCoordinator::onDisconnected,
        )

    override val status: StateFlow<ConnectionStatus> = vpnLifecycleCoordinator.status
    override val settingsState: StateFlow<AppSettings> = settingsCoordinator.settingsState
    override val selectedMode: StateFlow<ProxyMode> = settingsCoordinator.selectedMode
    override val hasPendingVpnRestart: StateFlow<Boolean> = vpnLifecycleCoordinator.hasPendingVpnRestart
    override val profiles: StateFlow<List<Profile>> = profileCoordinator.profiles
    override val proxyGroups: StateFlow<List<ProxyGroup>> = proxyGroupCoordinator.proxyGroups
    override val connections: StateFlow<List<ConnectionItem>> = connectionsCoordinator.connections
    override val isConnectionsPaused: StateFlow<Boolean> = connectionsCoordinator.isConnectionsPaused
    override val isTelemetryPaused: StateFlow<Boolean> = connectionsCoordinator.isTelemetryPaused
    override val pausedTelemetrySnapshot: StateFlow<TelemetrySnapshot?> =
        connectionsCoordinator.pausedTelemetrySnapshot
    override val logs: StateFlow<List<LogEntry>> = logCoordinator.logs
    override val isAddingProfile: StateFlow<Boolean> = profileCoordinator.isAddingProfile
    override val busyProfileIds: StateFlow<Set<String>> = profileCoordinator.busyProfileIds
    override val isUpdatingGeo: StateFlow<Boolean> = settingsCoordinator.isUpdatingGeo

    fun start(autoLoadSavedProfiles: Boolean = true) {
        vpnLifecycleCoordinator.start()
        logCoordinator.start()
        connectionsCoordinator.start()
        if (autoLoadSavedProfiles) {
            loadSavedProfiles()
        }
    }

    fun loadSavedProfiles() = profileCoordinator.loadSavedProfiles()

    override fun setConnectionsMonitoringActive(active: Boolean) = connectionsCoordinator.setConnectionsMonitoringActive(active)

    override fun setLogsMonitoringActive(active: Boolean) = logCoordinator.setLogsMonitoringActive(active)

    override fun setConnectionsPaused(paused: Boolean) = connectionsCoordinator.setConnectionsPaused(paused)

    override fun toggleConnectionsPaused() = connectionsCoordinator.toggleConnectionsPaused()

    override fun setTelemetryPaused(
        paused: Boolean,
        snapshot: TelemetrySnapshot?,
    ) = connectionsCoordinator.setTelemetryPaused(paused, snapshot)

    override fun toggleTelemetryPaused(snapshot: TelemetrySnapshot) = connectionsCoordinator.toggleTelemetryPaused(snapshot)

    override fun startVpnService() = vpnLifecycleCoordinator.startVpnService()

    override fun stopVpnService() = vpnLifecycleCoordinator.stopVpnService()

    override fun restartVpnIfRunning() = vpnLifecycleCoordinator.restartVpnIfRunning()

    override fun cancelConnecting() = vpnLifecycleCoordinator.cancelConnecting()

    override fun setProxyMode(mode: ProxyMode) = settingsCoordinator.setProxyMode(mode)

    override fun setAllowLan(enabled: Boolean) = settingsCoordinator.setAllowLan(enabled)

    override fun setIpv6Enabled(enabled: Boolean) = settingsCoordinator.setIpv6Enabled(enabled)

    override fun setLogLevel(level: String) = settingsCoordinator.setLogLevel(level)

    override fun setStartOnBoot(enabled: Boolean) = settingsCoordinator.setStartOnBoot(enabled)

    override fun setAutoUpdateProfiles(enabled: Boolean) = settingsCoordinator.setAutoUpdateProfiles(enabled)

    override suspend fun setProxyPorts(
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): Result<Unit> = settingsCoordinator.setProxyPorts(mixedPort, httpPort, socksPort)

    override fun setBypassLan(enabled: Boolean) = settingsCoordinator.setBypassLan(enabled)

    override fun setPerAppMode(mode: PerAppMode) = settingsCoordinator.setPerAppMode(mode)

    override fun togglePerAppPackage(packageName: String) = settingsCoordinator.togglePerAppPackage(packageName)

    override fun setPerAppPackages(packages: Set<String>) = settingsCoordinator.setPerAppPackages(packages)

    override fun setHideSystemApps(hide: Boolean) = settingsCoordinator.setHideSystemApps(hide)

    override fun setThemeMode(mode: ThemeMode) = settingsCoordinator.setThemeMode(mode)

    override fun setDynamicColor(enabled: Boolean) = settingsCoordinator.setDynamicColor(enabled)

    override fun updateGeoDatabase() = settingsCoordinator.updateGeoDatabase()

    override fun selectNode(
        groupName: String,
        nodeName: String,
    ) = proxyGroupCoordinator.selectNode(
        groupName = groupName,
        nodeName = nodeName,
        activeProfileId = profileCoordinator.activeProfile()?.id,
    )

    override fun testGroupDelay(groupName: String) = proxyGroupCoordinator.testGroupDelay(groupName)

    override fun testNodeDelay(
        groupName: String,
        nodeName: String,
    ) = proxyGroupCoordinator.testNodeDelay(groupName, nodeName)

    override fun selectProfile(profileId: String) = profileCoordinator.selectProfile(profileId)

    override suspend fun addProfile(
        name: String,
        url: String,
    ): Result<Unit> = profileCoordinator.addProfile(name, url)

    override suspend fun importLocalProfile(
        name: String,
        yamlText: String,
    ): Result<Unit> = profileCoordinator.importLocalProfile(name, yamlText)

    override fun updateProfile(profileId: String) = profileCoordinator.updateProfile(profileId)

    override fun updateAllRemoteProfiles() = profileCoordinator.updateAllRemoteProfiles()

    override fun editProfileInfo(
        profileId: String,
        name: String,
        url: String,
    ) = profileCoordinator.editProfileInfo(profileId, name, url)

    override fun deleteProfile(profileId: String) = profileCoordinator.deleteProfile(profileId)

    override suspend fun hasProfileBackup(profileId: String): Boolean = profileCoordinator.hasProfileBackup(profileId)

    override suspend fun restoreProfileBackup(profileId: String): Boolean = profileCoordinator.restoreProfileBackup(profileId)

    override suspend fun loadProfileYaml(profileId: String): String = profileCoordinator.loadProfileYaml(profileId)

    override suspend fun saveProfileYaml(
        profileId: String,
        content: String,
    ): Boolean = profileCoordinator.saveProfileYaml(profileId, content)

    override suspend fun loadProfileRulesData(profileId: String): Pair<List<ClashRule>, List<String>> = profileCoordinator.loadProfileRulesData(profileId)

    override suspend fun saveProfileRules(
        profileId: String,
        rules: List<ClashRule>,
    ): Boolean = profileCoordinator.saveProfileRules(profileId, rules)

    override suspend fun loadProfileProxies(profileId: String): List<Map<String, Any>> = profileCoordinator.loadProfileProxies(profileId)

    override suspend fun saveProfileProxies(
        profileId: String,
        proxies: List<Map<String, Any>>,
    ): Boolean = profileCoordinator.saveProfileProxies(profileId, proxies)

    override fun closeConnection(connectionId: String) = connectionsCoordinator.closeConnection(connectionId)

    override fun closeAllConnections() = connectionsCoordinator.closeAllConnections()

    override fun clearLogs() = logCoordinator.clearLogs()

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = MihomoCoreManager.NATIVE_LOAD_TIMEOUT_MS + 5_000L
        const val AUTO_UPDATE_INTERVAL_MS = 6L * 60 * 60 * 1000L
        const val MAX_CONCURRENT_PROFILE_UPDATES = 3
        const val MAX_LOG_ENTRIES = 300
        const val DEFAULT_LOG_FLUSH_WINDOW_MS = 200L
    }
}
