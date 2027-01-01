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
import kotlinx.coroutines.CancellationException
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
    fun `LogBufferCoordinator gates upstream collection throttles flush trims capacity and clears`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 32)
            var activeCollectors = 0
            val logEnv =
                object : LogStreamEnvironment {
                    override val logEvents: Flow<LogEntry> =
                        upstream
                            .onStart { activeCollectors++ }
                            .onCompletion { activeCollectors-- }
                }
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv = logEnv,
                    logFlushWindowMs = 200L,
                    maxLogEntries = 3,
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
    fun `ConnectionsTelemetryCoordinator gates polling closes connections and resets on disconnect`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            var pollCount = 0
            val closedIds = mutableListOf<String>()
            var closedAllCalls = 0

            val conn1 =
                ConnectionItem(
                    id = "c-1",
                    metadata = ConnectionMetadata(host = "example.com", destinationPort = "443"),
                    chains = listOf("Proxy"),
                )
            val conn2 =
                ConnectionItem(
                    id = "c-2",
                    metadata = ConnectionMetadata(host = "api.example.com", destinationPort = "443"),
                    chains = listOf("DIRECT"),
                )

            val connectionEnv =
                object : ConnectionControlEnvironment {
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

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = connectionEnv,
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

            val snapshot =
                TelemetrySnapshot(
                    currentSpeed = TrafficStats(10, 20),
                    sessionTraffic = TrafficStats(100, 200),
                    totalTraffic = TrafficStats(1000, 2000),
                    speedHistory = listOf(TrafficStats(10, 20)),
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
    fun `ConnectionsTelemetryCoordinator catches controller close failures and propagates cancellation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            var closeAllFailure: Throwable = IllegalStateException("controller unreachable")

            val conn1 =
                ConnectionItem(
                    id = "c-1",
                    metadata = ConnectionMetadata(host = "example.com", destinationPort = "443"),
                    chains = listOf("Proxy"),
                )
            val conn2 =
                ConnectionItem(
                    id = "c-2",
                    metadata = ConnectionMetadata(host = "api.example.com", destinationPort = "443"),
                    chains = listOf("DIRECT"),
                )

            val connectionEnv =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem> = listOf(conn1, conn2)

                    override suspend fun closeControllerConnection(id: String): Boolean = throw IllegalStateException("close single failed")

                    override suspend fun closeAllControllerConnections(): Boolean = throw closeAllFailure
                }

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = connectionEnv,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(listOf("c-1", "c-2"), coordinator.connections.value.map { it.id })

            // 单条关闭抛异常时仍能安全结束并移除 UI 列表项
            coordinator.closeConnection("c-1")
            runCurrent()
            assertEquals(listOf("c-2"), coordinator.connections.value.map { it.id })

            // 全部关闭抛异常时安全完成并清空列表
            coordinator.closeAllConnections()
            runCurrent()
            assertTrue(coordinator.connections.value.isEmpty())

            // closeAllConnectionsAndClear 捕获非取消异常
            coordinator.closeAllConnectionsAndClear()
            assertTrue(coordinator.connections.value.isEmpty())

            // closeAllConnectionsAndClear 遇 CancellationException 必须透传
            closeAllFailure = CancellationException("cancelled")
            val cancelled = runCatching { coordinator.closeAllConnectionsAndClear() }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
        }

    @Test
    fun `VpnLifecycleCoordinator enforces connect timeout watchdog surfaces errors and tracks pending restart`() =
        runTest {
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

            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
                    override val serviceErrors: StateFlow<String?> = serviceErrors
                    override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected

                    override fun clearServiceError() {
                        serviceErrors.value = null
                    }

                    override fun ensureTotalTrafficLoaded() {
                        trafficLoadedCalls++
                    }

                    override fun startVpn() = Unit

                    override fun stopVpn() {
                        stopCalls++
                        serviceState.value = ConnectionStatus.Disconnected
                    }

                    override fun restartVpn() = Unit
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() {
                        initCoreCalls++
                    }

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }

            val coordinator =
                VpnLifecycleCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    vpnEnv = vpnEnv,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    settingsState = settingsState,
                    connectTimeoutMs = 500L,
                    onConnected = { connectedCallbacks++ },
                    onDisconnected = { disconnectedCallbacks++ },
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
            appliedSnapshot.value =
                VpnRouteSnapshot(
                    perAppMode = settingsState.value.perAppMode,
                    perAppPackages = settingsState.value.perAppPackages,
                    ipv6Enabled = settingsState.value.ipv6Enabled,
                    bypassLan = settingsState.value.bypassLan,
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
    fun `SettingsCoordinator validates ports falls back to loadCoreConfig and deduplicates geo updates`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsFlow = MutableStateFlow(AppSettings())
            val settingsStore =
                object : SettingsStore {
                    override val settingsFlow: Flow<AppSettings> = settingsFlow

                    override suspend fun getSnapshot(): AppSettings = settingsFlow.value

                    override suspend fun setAllowLan(enabled: Boolean) {
                        settingsFlow.update { it.copy(allowLan = enabled) }
                    }

                    override suspend fun setIpv6Enabled(enabled: Boolean) {
                        settingsFlow.update { it.copy(ipv6Enabled = enabled) }
                    }

                    override suspend fun setStartOnBoot(enabled: Boolean) {
                        settingsFlow.update { it.copy(startOnBoot = enabled) }
                    }

                    override suspend fun setBypassLan(enabled: Boolean) {
                        settingsFlow.update { it.copy(bypassLan = enabled) }
                    }

                    override suspend fun setLogLevel(level: String) {
                        settingsFlow.update { it.copy(logLevel = level) }
                    }

                    override suspend fun setProxyMode(mode: ProxyMode) {
                        settingsFlow.update { it.copy(proxyMode = mode) }
                    }

                    override suspend fun setProxyPorts(
                        mixedPort: Int,
                        httpPort: Int,
                        socksPort: Int,
                    ) {
                        settingsFlow.update { it.copy(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort) }
                    }

                    override suspend fun setAutoUpdateProfiles(enabled: Boolean) {
                        settingsFlow.update { it.copy(autoUpdateProfiles = enabled) }
                    }

                    override suspend fun setPerAppMode(mode: PerAppMode) {
                        settingsFlow.update { it.copy(perAppMode = mode) }
                    }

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

            val coreEnv =
                object : CoreControlEnvironment {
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
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }

            val coordinator =
                SettingsCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    isVpnRunning = { false },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onSyncSelectors = {},
                    onCloseAllConnections = {},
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
    fun `ProxyGroupCoordinator rejects manual selection on url-test groups and falls back GLOBAL to primary group`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val yaml =
                """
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

            val proxyEnv =
                object : ProxyControlEnvironment {
                    override fun getSelectorChoice(groupName: String): String? = savedSelectors[groupName]

                    override fun putSelectorChoice(
                        groupName: String,
                        nodeName: String,
                    ) {
                        savedSelectors[groupName] = nodeName
                    }

                    override fun patchNativeSelector(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        nativePatches.add(groupName to nodeName)
                        return groupName != YamlProxyGroupParser.GLOBAL_GROUP_NAME
                    }

                    override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                    override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                    override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

                    override suspend fun selectControllerProxy(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        controllerPatches.add(groupName to nodeName)
                        return false
                    }
                }
            val delayEnv =
                object : ProxyDelayEnvironment {
                    override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                    override suspend fun measureDirectHttpDelay(): Int = -1

                    override suspend fun measureTcpConnectDelay(
                        host: String,
                        port: Int,
                    ): Int = -1
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }

            val coordinator =
                ProxyGroupCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    proxyEnv = proxyEnv,
                    delayEnv = delayEnv,
                    feedbackEnv = feedbackEnv,
                    fileExists = { true },
                    readFileText = { yaml },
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
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
            assertEquals("NodeA", savedSelectors[YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")])
            assertTrue(nativePatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "NodeA"))
            assertTrue(nativePatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "Proxy"))
            assertTrue(controllerPatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "Proxy"))
        }

    @Test
    fun `ProxyGroupCoordinator selectNode uses JNI-first and targeted snapshot with null-snapshot fallback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            val yaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                  - name: NodeB
                    type: trojan
                    server: 2.2.2.2
                    port: 443
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, NodeB]
                  - name: GLOBAL
                    type: select
                    proxies: [Proxy, NodeA, NodeB]
                """.trimIndent()

            val savedSelectors = mutableMapOf<String, String>()
            val nativePatches = mutableListOf<Pair<String, String>>()
            val controllerPatches = mutableListOf<Pair<String, String>>()
            var liveQueryCount = 0
            var snapshotResponses: Map<String, YamlProxyGroupParser.BridgeGroupSnapshot?> =
                mapOf(
                    "Proxy" to
                        YamlProxyGroupParser.BridgeGroupSnapshot(
                            type = "Selector",
                            now = "NodeB",
                            nodes =
                                listOf(
                                    com.clashflux.android.model
                                        .ProxyNode("NodeA", "ss"),
                                    com.clashflux.android.model
                                        .ProxyNode("NodeB", "trojan"),
                                ),
                            delays = emptyMap(),
                        ),
                    "GLOBAL" to
                        YamlProxyGroupParser.BridgeGroupSnapshot(
                            type = "Selector",
                            now = "NodeB",
                            nodes =
                                listOf(
                                    com.clashflux.android.model
                                        .ProxyNode("Proxy", "Selector"),
                                    com.clashflux.android.model
                                        .ProxyNode("NodeA", "ss"),
                                    com.clashflux.android.model
                                        .ProxyNode("NodeB", "trojan"),
                                ),
                            delays = emptyMap(),
                        ),
                )

            val proxyEnv =
                object : ProxyControlEnvironment {
                    override fun getSelectorChoice(groupName: String): String? = savedSelectors[groupName]

                    override fun putSelectorChoice(
                        groupName: String,
                        nodeName: String,
                    ) {
                        savedSelectors[groupName] = nodeName
                    }

                    override fun patchNativeSelector(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        nativePatches.add(groupName to nodeName)
                        return true
                    }

                    override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? {
                        liveQueryCount++
                        return mapOf(
                            "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "NodeB"), -1),
                        )
                    }

                    override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                    override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = snapshotResponses[groupName]

                    override suspend fun selectControllerProxy(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        controllerPatches.add(groupName to nodeName)
                        return true
                    }
                }
            val delayEnv =
                object : ProxyDelayEnvironment {
                    override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                    override suspend fun measureDirectHttpDelay(): Int = -1

                    override suspend fun measureTcpConnectDelay(
                        host: String,
                        port: Int,
                    ): Int = -1
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) = Unit
                }

            val coordinator =
                ProxyGroupCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    proxyEnv = proxyEnv,
                    delayEnv = delayEnv,
                    feedbackEnv = feedbackEnv,
                    fileExists = { true },
                    readFileText = { yaml },
                )

            coordinator.parseProxyGroupsFromYamlPath("/fake/config.yaml", profileId = "p1")

            // 1. JNI succeeds and single-group snapshots are available -> 0 controller PUTs, 0 full GET /proxies
            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            runCurrent()
            assertEquals(0, controllerPatches.size)
            assertEquals(0, liveQueryCount)
            assertEquals(
                "NodeB",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
            assertEquals(
                "NodeB",
                coordinator.proxyGroups.value
                    .first { it.name == "GLOBAL" }
                    .now,
            )
            assertTrue(nativePatches.contains("Proxy" to "NodeB"))
            assertTrue(nativePatches.contains("GLOBAL" to "NodeA"))

            // 2. When single-group JNI snapshot returns null -> falls back to syncLiveProxyGroupsFromCore()
            snapshotResponses = emptyMap()
            coordinator.selectNode("Proxy", "NodeA", activeProfileId = "p1")
            runCurrent()
            assertEquals(1, liveQueryCount)
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
        }

    @Test
    fun `ProfileCoordinator loadSavedProfiles syncs GLOBAL selector only once when disconnected or connected`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val yaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, DIRECT]
                """.trimIndent()
            val p1 =
                com.clashflux.android.model.Profile(
                    id = "p1",
                    name = "Default",
                    url = "",
                    filePath = "/fake/p1.yaml",
                    isSelected = true,
                )

            suspend fun runStartupAndCountGlobalSyncs(initialStatus: ConnectionStatus): Int {
                val serviceState = MutableStateFlow(initialStatus)
                val globalSyncs = mutableListOf<Pair<String, String>>()
                val proxyEnv =
                    object : ProxyControlEnvironment {
                        override fun getSelectorChoice(groupName: String): String? = null

                        override fun putSelectorChoice(
                            groupName: String,
                            nodeName: String,
                        ) = Unit

                        override fun patchNativeSelector(
                            groupName: String,
                            nodeName: String,
                        ): Boolean {
                            if (groupName == YamlProxyGroupParser.GLOBAL_GROUP_NAME) {
                                globalSyncs.add(groupName to nodeName)
                            }
                            return true
                        }

                        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                        override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                        override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

                        override suspend fun selectControllerProxy(
                            groupName: String,
                            nodeName: String,
                        ): Boolean = true
                    }
                val delayEnv =
                    object : ProxyDelayEnvironment {
                        override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                        override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                        override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                        override suspend fun measureDirectHttpDelay(): Int = -1

                        override suspend fun measureTcpConnectDelay(
                            host: String,
                            port: Int,
                        ): Int = -1
                    }
                val feedbackEnv =
                    object : UiFeedbackEnvironment {
                        override suspend fun showToast(
                            message: String,
                            long: Boolean,
                        ) = Unit
                    }
                val proxyGroupCoordinator =
                    ProxyGroupCoordinator(
                        scope = backgroundScope,
                        ioDispatcher = dispatcher,
                        serviceState = serviceState,
                        proxyEnv = proxyEnv,
                        delayEnv = delayEnv,
                        feedbackEnv = feedbackEnv,
                        fileExists = { true },
                        readFileText = { yaml },
                    )
                val profileStore =
                    object : com.clashflux.android.data.ProfileStore {
                        override suspend fun loadProfiles() = listOf(p1)

                        override suspend fun selectProfile(profileId: String) = Result.success(listOf(p1) to p1)

                        override suspend fun addProfile(
                            nameInput: String,
                            rawInput: String,
                        ) = Result.failure<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>>(UnsupportedOperationException())

                        override suspend fun importLocalYamlProfile(
                            nameInput: String,
                            yamlText: String,
                        ) = Result.failure<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>>(UnsupportedOperationException())

                        override suspend fun updateProfile(profileId: String) = Result.failure<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>>(UnsupportedOperationException())

                        override suspend fun editProfileInfo(
                            profileId: String,
                            name: String,
                            url: String,
                        ) = Result.success(listOf(p1))

                        override suspend fun deleteProfile(profileId: String) = Result.success(emptyList<com.clashflux.android.model.Profile>() to null)

                        override suspend fun readProfileYaml(profileId: String) = yaml

                        override suspend fun writeProfileYaml(
                            profileId: String,
                            content: String,
                        ) = Result.success(p1)

                        override suspend fun hasProfileBackup(profileId: String) = false

                        override suspend fun restoreProfileBackup(profileId: String) = Result.success(p1)
                    }
                val coreEnv =
                    object : CoreControlEnvironment {
                        override suspend fun initCore() = Unit

                        override suspend fun loadCoreConfig(path: String) = true

                        override fun lastCoreLoadError(): String? = null

                        override suspend fun applySettingsUpdate(settings: com.clashflux.android.data.AppSettings) = true

                        override suspend fun updateGeoDatabase() = true
                    }
                val vpnEnv =
                    object : VpnServiceEnvironment {
                        override val serviceState: kotlinx.coroutines.flow.StateFlow<ConnectionStatus> = serviceState
                        override val appliedRouteSnapshot = MutableStateFlow<com.clashflux.android.data.VpnRouteSnapshot?>(null)
                        override val serviceErrors = MutableStateFlow<String?>(null)
                        override val isVpnRunning: Boolean
                            get() = serviceState.value == ConnectionStatus.Connected

                        override fun clearServiceError() = Unit

                        override fun ensureTotalTrafficLoaded() = Unit

                        override fun startVpn() = Unit

                        override fun stopVpn() = Unit

                        override fun restartVpn() = Unit
                    }
                val profileCoordinator =
                    ProfileCoordinator(
                        scope = backgroundScope,
                        ioDispatcher = dispatcher,
                        profileStore = profileStore,
                        coreEnv = coreEnv,
                        vpnEnv = vpnEnv,
                        feedbackEnv = feedbackEnv,
                        proxyGroupCoordinator = proxyGroupCoordinator,
                        shouldAutoUpdateProfiles = { false },
                        onCloseAllConnections = {},
                        fileExists = { true },
                        nowMillis = { 1_000L },
                    )
                profileCoordinator.loadSavedProfiles()
                runCurrent()
                return globalSyncs.size
            }

            assertEquals(
                "Disconnected startup must sync GLOBAL selector exactly once",
                1,
                runStartupAndCountGlobalSyncs(ConnectionStatus.Disconnected),
            )
            assertEquals(
                "Connected startup must sync GLOBAL selector exactly once",
                1,
                runStartupAndCountGlobalSyncs(ConnectionStatus.Connected),
            )
        }

    @Test
    fun `ProxyGroupCoordinator selectNode persists selector on ioDispatcher before native patch and serializes rapid clicks`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            val yaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                  - name: NodeB
                    type: trojan
                    server: 2.2.2.2
                    port: 443
                  - name: NodeC
                    type: vless
                    server: 3.3.3.3
                    port: 443
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, NodeB, NodeC]
                """.trimIndent()

            val events = mutableListOf<String>()
            val savedSelectors = mutableMapOf<String, String>()
            val firstControllerGate = CompletableDeferred<Unit>()
            var firstSelectBlocked = false

            val proxyEnv =
                object : ProxyControlEnvironment {
                    override fun getSelectorChoice(groupName: String): String? = savedSelectors[groupName]

                    override fun putSelectorChoice(
                        groupName: String,
                        nodeName: String,
                    ) {
                        events.add("put:$nodeName")
                        savedSelectors[groupName] = nodeName
                    }

                    override fun patchNativeSelector(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        if (groupName == "Proxy") {
                            events.add("native:$nodeName")
                            return false
                        }
                        return true
                    }

                    override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                    override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                    override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? =
                        YamlProxyGroupParser.BridgeGroupSnapshot(
                            type = "Selector",
                            now = savedSelectors[YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")] ?: "NodeA",
                            nodes =
                                listOf(
                                    com.clashflux.android.model
                                        .ProxyNode("NodeA", "ss"),
                                    com.clashflux.android.model
                                        .ProxyNode("NodeB", "trojan"),
                                    com.clashflux.android.model
                                        .ProxyNode("NodeC", "vless"),
                                ),
                            delays = emptyMap(),
                        )

                    override suspend fun selectControllerProxy(
                        groupName: String,
                        nodeName: String,
                    ): Boolean {
                        if (groupName == "Proxy") {
                            events.add("ctrl:$nodeName")
                            if (nodeName == "NodeA" && !firstSelectBlocked) {
                                firstSelectBlocked = true
                                firstControllerGate.await()
                            }
                        }
                        return true
                    }
                }
            val delayEnv =
                object : ProxyDelayEnvironment {
                    override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                    override suspend fun measureDirectHttpDelay(): Int = -1

                    override suspend fun measureTcpConnectDelay(
                        host: String,
                        port: Int,
                    ): Int = -1
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) = Unit
                }

            val coordinator =
                ProxyGroupCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    proxyEnv = proxyEnv,
                    delayEnv = delayEnv,
                    feedbackEnv = feedbackEnv,
                    fileExists = { true },
                    readFileText = { yaml },
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/config.yaml", profileId = "p1")

            // 1. selectNode updates _proxyGroups immediately, without calling putSelectorChoice synchronously
            coordinator.selectNode("Proxy", "NodeA", activeProfileId = "p1")
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )
            assertTrue("putSelectorChoice must not run synchronously on caller thread", events.isEmpty())

            // Start NodeA on ioDispatcher so it acquires selectMutex and suspends in selectControllerProxy
            runCurrent()
            assertEquals(listOf("put:NodeA", "native:NodeA", "ctrl:NodeA"), events)

            // 2. Rapidly click NodeB then NodeC while NodeA is still in-flight
            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            coordinator.selectNode("Proxy", "NodeC", activeProfileId = "p1")
            assertEquals(
                "NodeC",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            // Release NodeA -> stale NodeB is skipped, NodeC persists before native patch and wins cleanly
            firstControllerGate.complete(Unit)
            runCurrent()

            val selectorKey = YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")
            assertEquals("NodeC", savedSelectors[selectorKey])
            assertEquals(
                "NodeC",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )
            assertFalse("Superseded intermediate click NodeB should be skipped", events.contains("put:NodeB"))
            val putCIndex = events.indexOf("put:NodeC")
            val nativeCIndex = events.indexOf("native:NodeC")
            assertTrue("putSelectorChoice must run before patchNativeSelector", putCIndex in 0 until nativeCIndex)
        }

    @Test
    fun `ConnectionsTelemetryCoordinator survives transient poll exception and continues polling`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            var attempts = 0
            val conn =
                ConnectionItem(
                    id = "c-ok",
                    metadata = ConnectionMetadata(host = "ok.example.com", destinationPort = "443"),
                    chains = listOf("Proxy"),
                )
            val connectionEnv =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem> {
                        attempts++
                        if (attempts == 1) throw RuntimeException("transient controller error")
                        return listOf(conn)
                    }

                    override suspend fun closeControllerConnection(id: String): Boolean = true

                    override suspend fun closeAllControllerConnections(): Boolean = true
                }
            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = connectionEnv,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, attempts)
            assertTrue(coordinator.connections.value.isEmpty())

            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(listOf("c-ok"), coordinator.connections.value.map { it.id })
        }

    @Test
    fun `LogBufferCoordinator flushes residual buffered logs when monitoring resumes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 16)
            val logEnv =
                object : LogStreamEnvironment {
                    override val logEvents: Flow<LogEntry> = upstream
                }
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv = logEnv,
                    logFlushWindowMs = 200L,
                    maxLogEntries = 10,
                )

            coordinator.start()
            coordinator.setLogsMonitoringActive(true)
            runCurrent()

            upstream.tryEmit(LogEntry(type = "info", payload = "buffered-1"))
            upstream.tryEmit(LogEntry(type = "info", payload = "buffered-2"))
            runCurrent()
            // Flush window has not elapsed yet
            assertTrue(coordinator.logs.value.isEmpty())

            // Leaving logs screen cancels the pending flush job
            coordinator.setLogsMonitoringActive(false)
            runCurrent()
            advanceTimeBy(300L)
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())

            // Returning to logs screen immediately flushes residual entries without waiting for new events
            coordinator.setLogsMonitoringActive(true)
            runCurrent()
            assertEquals(listOf("buffered-2", "buffered-1"), coordinator.logs.value.map { it.payload })
        }

    @Test
    fun `VpnLifecycleCoordinator cancels in-flight onConnected coroutine on disconnect`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val appliedSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
            val serviceErrors = MutableStateFlow<String?>(null)
            val settingsState = MutableStateFlow(AppSettings())
            val connectGate = CompletableDeferred<Unit>()
            var onConnectedCancelled = false

            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
                    override val serviceErrors: StateFlow<String?> = serviceErrors
                    override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected

                    override fun clearServiceError() = Unit

                    override fun ensureTotalTrafficLoaded() = Unit

                    override fun startVpn() = Unit

                    override fun stopVpn() = Unit

                    override fun restartVpn() = Unit
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() = Unit

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) = Unit
                }

            val coordinator =
                VpnLifecycleCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    vpnEnv = vpnEnv,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    settingsState = settingsState,
                    onConnected = {
                        try {
                            connectGate.await()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            onConnectedCancelled = true
                            throw e
                        }
                    },
                    onDisconnected = {},
                )

            coordinator.start()
            serviceState.value = ConnectionStatus.Connected
            runCurrent()
            assertFalse(onConnectedCancelled)

            serviceState.value = ConnectionStatus.Disconnected
            runCurrent()
            assertTrue("In-flight onConnected must be cancelled on Disconnected", onConnectedCancelled)
        }

    @Test
    fun `SettingsCoordinator rolls back store and reports failure when core apply and reload fail`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsFlow =
                MutableStateFlow(
                    AppSettings(
                        proxyMode = ProxyMode.Rule,
                        allowLan = false,
                        ipv6Enabled = false,
                        bypassLan = false,
                        logLevel = "info",
                        mixedPort = 7890,
                        httpPort = 7891,
                        socksPort = 7892,
                    ),
                )
            val settingsStore =
                object : SettingsStore {
                    override val settingsFlow: Flow<AppSettings> = settingsFlow

                    override suspend fun getSnapshot(): AppSettings = settingsFlow.value

                    override suspend fun setAllowLan(enabled: Boolean) {
                        settingsFlow.update { it.copy(allowLan = enabled) }
                    }

                    override suspend fun setIpv6Enabled(enabled: Boolean) {
                        settingsFlow.update { it.copy(ipv6Enabled = enabled) }
                    }

                    override suspend fun setStartOnBoot(enabled: Boolean) {
                        settingsFlow.update { it.copy(startOnBoot = enabled) }
                    }

                    override suspend fun setBypassLan(enabled: Boolean) {
                        settingsFlow.update { it.copy(bypassLan = enabled) }
                    }

                    override suspend fun setLogLevel(level: String) {
                        settingsFlow.update { it.copy(logLevel = level) }
                    }

                    override suspend fun setProxyMode(mode: ProxyMode) {
                        settingsFlow.update { it.copy(proxyMode = mode) }
                    }

                    override suspend fun setProxyPorts(
                        mixedPort: Int,
                        httpPort: Int,
                        socksPort: Int,
                    ) {
                        settingsFlow.update { it.copy(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort) }
                    }

                    override suspend fun setAutoUpdateProfiles(enabled: Boolean) = Unit

                    override suspend fun setPerAppMode(mode: PerAppMode) = Unit

                    override suspend fun togglePerAppPackage(packageName: String) = Unit

                    override suspend fun setPerAppPackages(packages: Set<String>) = Unit

                    override suspend fun setHideSystemApps(hide: Boolean) = Unit

                    override suspend fun setThemeMode(mode: ThemeMode) = Unit

                    override suspend fun setDynamicColor(enabled: Boolean) = Unit
                }
            val toasts = mutableListOf<String>()
            var closeAllCalls = 0
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() = Unit

                    override suspend fun loadCoreConfig(path: String): Boolean = false

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = false

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }
            val coordinator =
                SettingsCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    isVpnRunning = { true },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onSyncSelectors = {},
                    onCloseAllConnections = { closeAllCalls++ },
                )

            val portResult = coordinator.setProxyPorts(8890, 8891, 8892)
            assertTrue(portResult.isFailure)
            assertEquals(7890, settingsFlow.value.mixedPort)
            assertEquals(7891, settingsFlow.value.httpPort)
            assertEquals(7892, settingsFlow.value.socksPort)
            assertTrue(toasts.any { it.contains("代理端口应用失败") })

            coordinator.setBypassLan(true)
            runCurrent()
            assertFalse(settingsFlow.value.bypassLan)
            assertTrue(toasts.any { it.contains("规则重载失败") })

            coordinator.setProxyMode(ProxyMode.Global)
            runCurrent()
            assertEquals(ProxyMode.Rule, settingsFlow.value.proxyMode)
            assertEquals(0, closeAllCalls)

            coordinator.setAllowLan(true)
            runCurrent()
            assertFalse(settingsFlow.value.allowLan)

            coordinator.setIpv6Enabled(true)
            runCurrent()
            assertFalse(settingsFlow.value.ipv6Enabled)

            coordinator.setLogLevel("debug")
            runCurrent()
            assertEquals("info", settingsFlow.value.logLevel)
        }

    @Test
    fun `ProxyGroupCoordinator selectNode rolls back choice and group state when native and controller both fail`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            val yaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                  - name: NodeB
                    type: trojan
                    server: 2.2.2.2
                    port: 443
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, NodeB]
                """.trimIndent()
            val selectorKey = YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")
            val savedSelectors = mutableMapOf(selectorKey to "NodeA")
            val toasts = mutableListOf<String>()

            val proxyEnv =
                object : ProxyControlEnvironment {
                    override fun getSelectorChoice(groupName: String): String? = savedSelectors[groupName]

                    override fun putSelectorChoice(
                        groupName: String,
                        nodeName: String,
                    ) {
                        savedSelectors[groupName] = nodeName
                    }

                    override fun patchNativeSelector(
                        groupName: String,
                        nodeName: String,
                    ): Boolean = false

                    override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                    override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                    override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

                    override suspend fun selectControllerProxy(
                        groupName: String,
                        nodeName: String,
                    ): Boolean = false
                }
            val delayEnv =
                object : ProxyDelayEnvironment {
                    override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                    override suspend fun measureDirectHttpDelay(): Int = -1

                    override suspend fun measureTcpConnectDelay(
                        host: String,
                        port: Int,
                    ): Int = -1
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }
            val coordinator =
                ProxyGroupCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    proxyEnv = proxyEnv,
                    delayEnv = delayEnv,
                    feedbackEnv = feedbackEnv,
                    fileExists = { true },
                    readFileText = { yaml },
                )

            coordinator.parseProxyGroupsFromYamlPath("/fake/config.yaml", profileId = "p1")
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            runCurrent()

            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )
            assertEquals("NodeA", savedSelectors[selectorKey])
            assertTrue(toasts.any { it.contains("切换节点「NodeB」失败") })
        }

    @Test
    fun `ProfileCoordinator rolls back failed selectProfile deduplicates concurrent updates and prevents deleted resurrection`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val yaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA]
                """.trimIndent()
            val p1 =
                com.clashflux.android.model.Profile(
                    id = "p1",
                    name = "First",
                    url = "https://example.com/1",
                    filePath = "/fake/p1.yaml",
                    isSelected = true,
                )
            val p2 =
                com.clashflux.android.model.Profile(
                    id = "p2",
                    name = "Second",
                    url = "https://example.com/2",
                    filePath = "/fake/p2.yaml",
                    isSelected = false,
                )
            val storedProfiles = mutableListOf(p1, p2)
            val updateGate = CompletableDeferred<Unit>()
            var updateCalls = 0
            var failPath: String? = null
            val toasts = mutableListOf<String>()

            val profileStore =
                object : com.clashflux.android.data.ProfileStore {
                    override suspend fun loadProfiles() = storedProfiles.toList()

                    override suspend fun selectProfile(profileId: String): Result<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile?>> {
                        val updated = storedProfiles.map { it.copy(isSelected = it.id == profileId) }
                        storedProfiles.clear()
                        storedProfiles.addAll(updated)
                        return Result.success(updated to updated.find { it.id == profileId })
                    }

                    override suspend fun addProfile(
                        nameInput: String,
                        rawInput: String,
                    ) = Result.failure<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>>(UnsupportedOperationException())

                    override suspend fun importLocalYamlProfile(
                        nameInput: String,
                        yamlText: String,
                    ) = Result.failure<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>>(UnsupportedOperationException())

                    override suspend fun updateProfile(profileId: String): Result<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile>> {
                        updateCalls++
                        updateGate.await()
                        val updatedItem = p2.copy(updatedAt = 9_999L)
                        val updatedList = listOf(p1, updatedItem)
                        return Result.success(updatedList to updatedItem)
                    }

                    override suspend fun editProfileInfo(
                        profileId: String,
                        name: String,
                        url: String,
                    ) = Result.success(storedProfiles.toList())

                    override suspend fun deleteProfile(profileId: String): Result<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile?>> {
                        storedProfiles.removeAll { it.id == profileId }
                        return Result.success(storedProfiles.toList() to storedProfiles.firstOrNull())
                    }

                    override suspend fun readProfileYaml(profileId: String) = yaml

                    override suspend fun writeProfileYaml(
                        profileId: String,
                        content: String,
                    ) = Result.success(p1)

                    override suspend fun hasProfileBackup(profileId: String) = false

                    override suspend fun restoreProfileBackup(profileId: String) = Result.success(p1)
                }
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val proxyEnv =
                object : ProxyControlEnvironment {
                    override fun getSelectorChoice(groupName: String): String? = null

                    override fun putSelectorChoice(
                        groupName: String,
                        nodeName: String,
                    ) = Unit

                    override fun patchNativeSelector(
                        groupName: String,
                        nodeName: String,
                    ): Boolean = true

                    override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                    override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                    override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

                    override suspend fun selectControllerProxy(
                        groupName: String,
                        nodeName: String,
                    ): Boolean = true
                }
            val delayEnv =
                object : ProxyDelayEnvironment {
                    override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                    override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                    override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                    override suspend fun measureDirectHttpDelay(): Int = -1

                    override suspend fun measureTcpConnectDelay(
                        host: String,
                        port: Int,
                    ): Int = -1
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() = Unit

                    override suspend fun loadCoreConfig(path: String): Boolean = path != failPath

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
                    override val serviceErrors = MutableStateFlow<String?>(null)
                    override val isVpnRunning: Boolean get() = false

                    override fun clearServiceError() = Unit

                    override fun ensureTotalTrafficLoaded() = Unit

                    override fun startVpn() = Unit

                    override fun stopVpn() = Unit

                    override fun restartVpn() = Unit
                }
            val proxyGroupCoordinator =
                ProxyGroupCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    proxyEnv = proxyEnv,
                    delayEnv = delayEnv,
                    feedbackEnv = feedbackEnv,
                    fileExists = { true },
                    readFileText = { yaml },
                )
            val coordinator =
                ProfileCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    profileStore = profileStore,
                    coreEnv = coreEnv,
                    vpnEnv = vpnEnv,
                    feedbackEnv = feedbackEnv,
                    proxyGroupCoordinator = proxyGroupCoordinator,
                    shouldAutoUpdateProfiles = { false },
                    onCloseAllConnections = {},
                    fileExists = { true },
                    nowMillis = { 1_000L },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            assertEquals(
                "p1",
                coordinator.profiles.value
                    .first { it.isSelected }
                    .id,
            )

            // 1. selectProfile rolls back to p1 when loadCoreConfig fails for p2
            failPath = "/fake/p2.yaml"
            coordinator.selectProfile("p2")
            runCurrent()
            assertEquals(
                "p1",
                coordinator.profiles.value
                    .first { it.isSelected }
                    .id,
            )
            assertEquals("p1", storedProfiles.first { it.isSelected }.id)
            failPath = null

            // 2. Concurrent updateProfile calls on same id execute only once; deleteProfile is blocked while updating
            coordinator.updateProfile("p2")
            coordinator.updateProfile("p2")
            runCurrent()
            assertEquals(1, updateCalls)
            assertTrue("p2" in coordinator.busyProfileIds.value)

            coordinator.deleteProfile("p2")
            runCurrent()
            assertTrue(toasts.any { it.contains("配置正在更新中") })

            // 3. Even if p2 is removed from store/list before update completes, it is not resurrected
            storedProfiles.removeAll { it.id == "p2" }
            // Simulate state already reflecting removal before update finishes
            coordinator.editProfileInfo("p1", "FirstRenamed", p1.url)
            runCurrent()
            assertFalse(coordinator.profiles.value.any { it.id == "p2" })

            updateGate.complete(Unit)
            runCurrent()
            assertFalse("Deleted profile p2 must not be resurrected", coordinator.profiles.value.any { it.id == "p2" })
            assertFalse("p2" in coordinator.busyProfileIds.value)
        }
}
