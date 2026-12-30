package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainCoordinatorCollaboratorsTest {

    @Test
    fun `LogBufferCoordinator gates upstream collection throttles flush trims capacity and clears`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 32)
        var activeCollectors = 0
        val logEnv = object : LogStreamEnvironment {
            override val logEvents: Flow<LogEntry> = upstream
                .onStart { activeCollectors++ }
                .onCompletion { activeCollectors-- }
        }
        val coordinator = LogBufferCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            logEnv = logEnv,
            logFlushWindowMs = 200L,
            maxLogEntries = 3
        )

        coordinator.start()
        runCurrent()
        assertEquals(0, activeCollectors)

        coordinator.setLogsMonitoringActive(true)
        runCurrent()
        assertEquals(1, activeCollectors)

        repeat(5) { idx ->
            upstream.tryEmit(LogEntry(type = "info", payload = "msg-$idx"))
        }
        runCurrent()
        assertTrue(coordinator.logs.value.isEmpty())

        advanceTimeBy(200L)
        runCurrent()
        assertEquals(listOf("msg-4", "msg-3", "msg-2"), coordinator.logs.value.map { it.payload })

        coordinator.clearLogs()
        assertTrue(coordinator.logs.value.isEmpty())

        coordinator.setLogsMonitoringActive(false)
        runCurrent()
        assertEquals(0, activeCollectors)
    }

    @Test
    fun `ConnectionsTelemetryCoordinator gates polling closes connections and resets on disconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
        var pollCount = 0
        val closedIds = mutableListOf<String>()
        var closedAllCalls = 0

        val conn1 = ConnectionItem(
            id = "c-1",
            metadata = ConnectionMetadata(host = "example.com", destinationPort = "443"),
            chains = listOf("Proxy")
        )
        val conn2 = ConnectionItem(
            id = "c-2",
            metadata = ConnectionMetadata(host = "api.example.com", destinationPort = "443"),
            chains = listOf("DIRECT")
        )

        val connectionEnv = object : ConnectionControlEnvironment {
            override suspend fun getLiveConnections(): List<ConnectionItem> {
                pollCount++
                return listOf(conn1, conn2)
            }

            override suspend fun closeControllerConnection(id: String): Boolean {
                closedIds.add(id)
                return true
            }

            override suspend fun closeAllControllerConnections(): Boolean {
                closedAllCalls++
                return true
            }
        }

        val coordinator = ConnectionsTelemetryCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            serviceState = serviceState,
            connectionEnv = connectionEnv
        )

        coordinator.start()
        coordinator.setConnectionsMonitoringActive(true)
        runCurrent()
        assertEquals(0, pollCount)

        serviceState.value = ConnectionStatus.Connected
        runCurrent()
        assertEquals(1, pollCount)
        assertEquals(listOf("c-1", "c-2"), coordinator.connections.value.map { it.id })

        coordinator.closeConnection("c-1")
        runCurrent()
        assertEquals(listOf("c-2"), coordinator.connections.value.map { it.id })
        assertEquals(listOf("c-1"), closedIds)

        val snapshot = TelemetrySnapshot(
            currentSpeed = TrafficStats(10, 20),
            sessionTraffic = TrafficStats(100, 200),
            totalTraffic = TrafficStats(1000, 2000),
            speedHistory = listOf(TrafficStats(10, 20))
        )
        coordinator.toggleTelemetryPaused(snapshot)
        coordinator.setConnectionsPaused(true)
        assertTrue(coordinator.isTelemetryPaused.value)
        assertEquals(snapshot, coordinator.pausedTelemetrySnapshot.value)
        assertTrue(coordinator.isConnectionsPaused.value)

        coordinator.onDisconnected()
        assertTrue(coordinator.connections.value.isEmpty())
        assertFalse(coordinator.isConnectionsPaused.value)
        assertFalse(coordinator.isTelemetryPaused.value)
        assertNull(coordinator.pausedTelemetrySnapshot.value)

        coordinator.closeAllConnectionsAndClear()
        assertEquals(1, closedAllCalls)
    }

    @Test
    fun `VpnLifecycleCoordinator enforces connect timeout watchdog surfaces errors and tracks pending restart`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
        val appliedSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
        val serviceErrors = MutableStateFlow<String?>(null)
        val settingsState = MutableStateFlow(AppSettings(bypassLan = false, ipv6Enabled = false))

        var initCoreCalls = 0
        var trafficLoadedCalls = 0
        var stopCalls = 0
        var connectedCallbacks = 0
        var disconnectedCallbacks = 0
        val toasts = mutableListOf<String>()

        val vpnEnv = object : VpnServiceEnvironment {
            override val serviceState: StateFlow<ConnectionStatus> = serviceState
            override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
            override val serviceErrors: StateFlow<String?> = serviceErrors
            override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected
            override fun clearServiceError() { serviceErrors.value = null }
            override fun ensureTotalTrafficLoaded() { trafficLoadedCalls++ }
            override fun startVpn() = Unit
            override fun stopVpn() {
                stopCalls++
                serviceState.value = ConnectionStatus.Disconnected
            }
            override fun restartVpn() = Unit
        }
        val coreEnv = object : CoreControlEnvironment {
            override suspend fun initCore() { initCoreCalls++ }
            override suspend fun loadCoreConfig(path: String): Boolean = true
            override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true
            override suspend fun updateGeoDatabase(): Boolean = true
        }
        val feedbackEnv = object : UiFeedbackEnvironment {
            override suspend fun showToast(message: String, long: Boolean) {
                toasts.add(message)
            }
        }

        val coordinator = VpnLifecycleCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            vpnEnv = vpnEnv,
            coreEnv = coreEnv,
            feedbackEnv = feedbackEnv,
            settingsState = settingsState,
            connectTimeoutMs = 500L,
            onConnected = { connectedCallbacks++ },
            onDisconnected = { disconnectedCallbacks++ }
        )

        coordinator.start()
        runCurrent()
        assertEquals(1, trafficLoadedCalls)
        assertEquals(1, initCoreCalls)
        assertEquals(1, disconnectedCallbacks)

        // Connect timeout watchdog triggers stopVpn + toast
        serviceState.value = ConnectionStatus.Connecting
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, stopCalls)
        assertTrue(toasts.any { it.contains("连接超时") })

        // Connected invokes callback and computes hasPendingVpnRestart
        appliedSnapshot.value = VpnRouteSnapshot(
            perAppMode = settingsState.value.perAppMode,
            perAppPackages = settingsState.value.perAppPackages,
            ipv6Enabled = settingsState.value.ipv6Enabled,
            bypassLan = settingsState.value.bypassLan
        )
        serviceState.value = ConnectionStatus.Connected
        runCurrent()
        assertEquals(1, connectedCallbacks)
        assertFalse(coordinator.hasPendingVpnRestart.value)

        settingsState.value = settingsState.value.copy(bypassLan = true)
        runCurrent()
        assertTrue(coordinator.hasPendingVpnRestart.value)

        // Service error emits toast and clears error
        serviceErrors.value = "隧道初始化失败"
        runCurrent()
        assertTrue(toasts.contains("隧道初始化失败"))
        assertNull(serviceErrors.value)
    }

    @Test
    fun `SettingsCoordinator validates ports falls back to loadCoreConfig and deduplicates geo updates`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsFlow = MutableStateFlow(AppSettings())
        val settingsStore = object : SettingsStore {
            override val settingsFlow: Flow<AppSettings> = settingsFlow
            override suspend fun getSnapshot(): AppSettings = settingsFlow.value
            override suspend fun setAllowLan(enabled: Boolean) { settingsFlow.update { it.copy(allowLan = enabled) } }
            override suspend fun setIpv6Enabled(enabled: Boolean) { settingsFlow.update { it.copy(ipv6Enabled = enabled) } }
            override suspend fun setStartOnBoot(enabled: Boolean) { settingsFlow.update { it.copy(startOnBoot = enabled) } }
            override suspend fun setBypassLan(enabled: Boolean) { settingsFlow.update { it.copy(bypassLan = enabled) } }
            override suspend fun setLogLevel(level: String) { settingsFlow.update { it.copy(logLevel = level) } }
            override suspend fun setProxyMode(mode: ProxyMode) { settingsFlow.update { it.copy(proxyMode = mode) } }
            override suspend fun setProxyPorts(mixedPort: Int, httpPort: Int, socksPort: Int) {
                settingsFlow.update { it.copy(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort) }
            }
            override suspend fun setAutoUpdateProfiles(enabled: Boolean) { settingsFlow.update { it.copy(autoUpdateProfiles = enabled) } }
            override suspend fun setPerAppMode(mode: PerAppMode) { settingsFlow.update { it.copy(perAppMode = mode) } }
            override suspend fun togglePerAppPackage(packageName: String) = Unit
            override suspend fun setPerAppPackages(packages: Set<String>) = Unit
            override suspend fun setHideSystemApps(hide: Boolean) = Unit
            override suspend fun setThemeMode(mode: ThemeMode) = Unit
            override suspend fun setDynamicColor(enabled: Boolean) = Unit
        }

        val loadedPaths = mutableListOf<String>()
        val geoGate = CompletableDeferred<Unit>()
        var geoCalls = 0
        val toasts = mutableListOf<String>()

        val coreEnv = object : CoreControlEnvironment {
            override suspend fun initCore() = Unit
            override suspend fun loadCoreConfig(path: String): Boolean {
                loadedPaths.add(path)
                return true
            }
            override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = false
            override suspend fun updateGeoDatabase(): Boolean {
                geoCalls++
                geoGate.await()
                return true
            }
        }
        val feedbackEnv = object : UiFeedbackEnvironment {
            override suspend fun showToast(message: String, long: Boolean) {
                toasts.add(message)
            }
        }

        val coordinator = SettingsCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            settingsStore = settingsStore,
            coreEnv = coreEnv,
            feedbackEnv = feedbackEnv,
            isVpnRunning = { false },
            activeProfilePath = { "/fake/active.yaml" },
            fileExists = { true },
            onSyncSelectors = {},
            onCloseAllConnections = {}
        )

        assertTrue(coordinator.setProxyPorts(999, 7890, 7891).isFailure)
        assertTrue(coordinator.setProxyPorts(7892, 7892, 7891).isFailure)
        assertTrue(coordinator.setProxyPorts(8892, 8890, 8891).isSuccess)
        // applySettingsUpdate returned false -> falls back to loadCoreConfig
        assertEquals(listOf("/fake/active.yaml"), loadedPaths)

        coordinator.updateGeoDatabase()
        coordinator.updateGeoDatabase()
        runCurrent()
        assertTrue(coordinator.isUpdatingGeo.value)
        assertEquals(1, geoCalls)

        geoGate.complete(Unit)
        runCurrent()
        assertFalse(coordinator.isUpdatingGeo.value)
        assertTrue(toasts.any { it.contains("已更新") })
    }

    @Test
    fun `ProxyGroupCoordinator rejects manual selection on url-test groups and falls back GLOBAL to primary group`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
        val yaml = """
            proxies:
              - name: NodeA
                type: ss
                server: 10.0.0.2
                port: 8388
                cipher: aes-128-gcm
                password: pass
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - Auto
                  - NodeA
              - name: Auto
                type: url-test
                proxies:
                  - NodeA
        """.trimIndent()

        val savedSelectors = mutableMapOf<String, String>()
        val nativePatches = mutableListOf<Pair<String, String>>()
        val controllerPatches = mutableListOf<Pair<String, String>>()
        val toasts = mutableListOf<String>()

        val proxyEnv = object : ProxyControlEnvironment {
            override fun getSelectorChoice(groupName: String): String? = savedSelectors[groupName]
            override fun putSelectorChoice(groupName: String, nodeName: String) {
                savedSelectors[groupName] = nodeName
            }
            override fun patchNativeSelector(groupName: String, nodeName: String): Boolean {
                nativePatches.add(groupName to nodeName)
                return false
            }
            override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null
            override suspend fun queryNativeGroupNames(): List<String> = emptyList()
            override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null
            override suspend fun selectControllerProxy(groupName: String, nodeName: String): Boolean {
                controllerPatches.add(groupName to nodeName)
                return false
            }
        }
        val delayEnv = object : ProxyDelayEnvironment {
            override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null
            override suspend fun testControllerProxyDelay(proxyName: String) =
                MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
            override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()
            override suspend fun measureDirectHttpDelay(): Int = -1
            override suspend fun measureTcpConnectDelay(host: String, port: Int): Int = -1
        }
        val feedbackEnv = object : UiFeedbackEnvironment {
            override suspend fun showToast(message: String, long: Boolean) {
                toasts.add(message)
            }
        }

        val coordinator = ProxyGroupCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            serviceState = serviceState,
            proxyEnv = proxyEnv,
            delayEnv = delayEnv,
            feedbackEnv = feedbackEnv,
            fileExists = { true },
            readFileText = { yaml }
        )

        coordinator.parseProxyGroupsFromYamlPath("/fake/config.yaml", profileId = "p1")
        assertEquals(2, coordinator.proxyGroups.value.size)

        // Manual selection on url-test group is rejected with toast
        coordinator.selectNode("Auto", "NodeA", activeProfileId = "p1")
        runCurrent()
        assertTrue(toasts.any { it.contains("自动策略组") })
        assertTrue(nativePatches.isEmpty())

        // Manual selection on select group updates state, saves scoped selector, and syncs GLOBAL with primary fallback
        coordinator.selectNode("Proxy", "NodeA", activeProfileId = "p1")
        runCurrent()
        assertEquals("NodeA", coordinator.proxyGroups.value.first { it.name == "Proxy" }.now)
        assertEquals("NodeA", savedSelectors[YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")])
        assertTrue(nativePatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "NodeA"))
        assertTrue(nativePatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "Proxy"))
        assertTrue(controllerPatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "Proxy"))
    }
}
