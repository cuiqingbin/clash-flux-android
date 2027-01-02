package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ProxyDelayCoordinatorTest {
    private class StubDelayEnv : MainRuntimeEnvironment {
        val serviceStateFlow = MutableStateFlow(ConnectionStatus.Disconnected)
        override val serviceState = serviceStateFlow
        override val appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
        override val serviceErrors = MutableStateFlow<String?>(null)
        override val logEvents = MutableSharedFlow<LogEntry>()
        override val isVpnRunning: Boolean get() = serviceStateFlow.value == ConnectionStatus.Connected

        var controllerReachableHandler: suspend () -> Boolean = { false }
        var controllerGroupDelayHandler: suspend (String) -> Map<String, Int>? = { null }
        var nativeHealthCheckHandler: suspend (String) -> Map<String, Int> = { emptyMap() }
        var directHttpDelayHandler: suspend () -> Int = { -1 }
        var proxyDelayHandler: suspend (String) -> MihomoControllerClient.ProxyDelayResult = {
            MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
        }
        var tcpDelayHandler: suspend (String, Int) -> Int = { _, _ -> -1 }
        var liveProxies: Map<String, MihomoControllerClient.LiveProxyInfo>? = null
        val liveProxiesCalls = AtomicInteger(0)
        val reachabilityCalls = AtomicInteger(0)
        val toasts = mutableListOf<String>()

        override fun clearServiceError() = Unit

        override fun ensureTotalTrafficLoaded() = Unit

        override fun startVpn() = Unit

        override fun stopVpn() = Unit

        override fun restartVpn() = Unit

        override suspend fun initCore() = Unit

        override suspend fun loadCoreConfig(path: String): Boolean = true

        override fun lastCoreLoadError(): String? = null

        override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

        override suspend fun updateGeoDatabase(): Boolean = true

        override fun getSelectorChoice(groupName: String): String? = null

        override fun putSelectorChoice(
            groupName: String,
            nodeName: String,
        ) = Unit

        override fun patchNativeSelector(
            groupName: String,
            nodeName: String,
        ): Boolean = true

        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? {
            liveProxiesCalls.incrementAndGet()
            return liveProxies
        }

        override suspend fun queryNativeGroupNames(): List<String> = emptyList()

        override suspend fun queryNativeGroupSnapshot(groupName: String) = null

        override suspend fun selectControllerProxy(
            groupName: String,
            nodeName: String,
        ): Boolean = true

        override suspend fun isControllerReachable(): Boolean {
            reachabilityCalls.incrementAndGet()
            return controllerReachableHandler()
        }

        override suspend fun testControllerGroupDelay(groupName: String) = controllerGroupDelayHandler(groupName)

        override suspend fun testControllerProxyDelay(proxyName: String) = proxyDelayHandler(proxyName)

        override suspend fun nativeHealthCheckGroup(groupName: String) = nativeHealthCheckHandler(groupName)

        override suspend fun measureDirectHttpDelay(): Int = directHttpDelayHandler()

        override suspend fun measureTcpConnectDelay(
            host: String,
            port: Int,
        ): Int = tcpDelayHandler(host, port)

        override suspend fun getLiveConnections(): List<ConnectionItem>? = emptyList()

        override suspend fun closeControllerConnection(id: String): Boolean = true

        override suspend fun closeAllControllerConnections(): Boolean = true

        override suspend fun showToast(
            message: String,
            long: Boolean,
        ) {
            toasts.add(message)
        }
    }

    @Test
    fun `scheduleWarmUpPrimaryGroupDelays falls back to native health check measures DIRECT rolls up sub-groups and guards epoch`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env =
                StubDelayEnv().apply {
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { mapOf("HK-01" to 45, "JP-02" to 90) }
                    directHttpDelayHandler = { 18 }
                }
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "Auto",
                            all =
                                listOf(
                                    ProxyNode("Auto", "url-test"),
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("DIRECT", "direct"),
                                ),
                        ),
                        ProxyGroup(
                            name = "Auto",
                            type = "url-test",
                            now = "JP-02",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("JP-02", "trojan"),
                                ),
                        ),
                    ),
                )
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.scheduleWarmUpPrimaryGroupDelays()
            advanceUntilIdle()

            val proxyGroup = groups.value.first { it.name == "Proxy" }
            assertEquals(45, proxyGroup.all.first { it.name == "HK-01" }.delay)
            assertEquals(18, proxyGroup.all.first { it.name == "DIRECT" }.delay)
            // Auto's `now` is JP-02 (90ms), rolled up onto Auto node inside Proxy
            assertEquals(90, proxyGroup.all.first { it.name == "Auto" }.delay)

            // Epoch change mid-warmup discards stale results
            val gate = CompletableDeferred<Unit>()
            env.nativeHealthCheckHandler = {
                gate.await()
                mapOf("HK-01" to 777)
            }
            coordinator.resetForConfigChange()
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            runCurrent()
            coordinator.resetForConfigChange()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                45,
                groups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )
        }

    @Test
    fun `testGroupDelay enforces Semaphore(6) concurrency skips REJECT uses raw TCP fallback and syncs non-target groups`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val tcpProbedHosts = ConcurrentHashMap.newKeySet<String>()

            val nodes = (1..12).map { i -> ProxyNode("Node-$i", "vless") } + ProxyNode("REJECT", "reject")
            val hostPorts =
                ConcurrentHashMap<String, Pair<String, Int>>().apply {
                    (1..12).forEach { i -> put("Node-$i", "node$i.example.com" to 443) }
                }
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(name = "Main", type = "select", now = "Node-1", all = nodes),
                        ProxyGroup(name = "Backup", type = "select", now = "Node-1", all = listOf(ProxyNode("Node-1", "vless"))),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Disconnected
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { emptyMap() }
                    liveProxies = null
                    proxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.ControllerUnreachable }
                    tcpDelayHandler = { host, _ ->
                        tcpProbedHosts.add(host)
                        val now = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(now, ::maxOf)
                        delay(50)
                        inFlight.decrementAndGet()
                        33
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, hostPorts)

            coordinator.testGroupDelay("Main")
            advanceUntilIdle()

            assertTrue("Max concurrent probes must be <= 6, was ${maxConcurrent.get()}", maxConcurrent.get() in 1..6)
            assertEquals(12, tcpProbedHosts.size)

            val mainGroup = groups.value.first { it.name == "Main" }
            assertEquals(33, mainGroup.all.first { it.name == "Node-1" }.delay)
            assertEquals(-1, mainGroup.all.first { it.name == "REJECT" }.delay)
            assertTrue(mainGroup.all.none { it.isTesting })

            // Non-target group should also receive Node-1's updated delay
            val backupGroup = groups.value.first { it.name == "Backup" }
            assertEquals(33, backupGroup.all.first { it.name == "Node-1" }.delay)
        }

    @Test
    fun `testNodeDelay deduplicates concurrent probes on the same node`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val probeGate = CompletableDeferred<Unit>()
            val probeCalls = AtomicInteger(0)

            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all = listOf(ProxyNode("HK-01", "vless")),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    proxyDelayHandler = {
                        probeCalls.incrementAndGet()
                        probeGate.await()
                        MihomoControllerClient.ProxyDelayResult.Success(64)
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.testNodeDelay("Proxy", "HK-01")
            coordinator.testNodeDelay("Proxy", "HK-01")
            runCurrent()
            assertEquals(1, probeCalls.get())
            assertTrue(
                groups.value
                    .single()
                    .all
                    .single()
                    .isTesting,
            )

            probeGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                64,
                groups.value
                    .single()
                    .all
                    .single()
                    .delay,
            )
            assertFalse(
                groups.value
                    .single()
                    .all
                    .single()
                    .isTesting,
            )
        }

    @Test
    fun `testGroupDelay trusts controller batch result without per-node retry or trailing full sync`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeCalls = AtomicInteger(0)
            val validNodes = (1..10).map { ProxyNode("Valid-$it", "vless") }
            val failedNodes = (1..30).map { ProxyNode("Failed-$it", "vless") }
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "Valid-1",
                            all =
                                validNodes + failedNodes +
                                    listOf(
                                        ProxyNode("Auto", "url-test"),
                                        ProxyNode("DIRECT", "direct"),
                                    ),
                        ),
                        ProxyGroup(
                            name = "Auto",
                            type = "url-test",
                            now = "Valid-1",
                            all = listOf(ProxyNode("Valid-1", "vless")),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = {
                        delay(120)
                        validNodes.mapIndexed { idx, node -> node.name to (30 + idx) }.toMap()
                    }
                    proxyDelayHandler = {
                        perNodeCalls.incrementAndGet()
                        delay(5_000)
                        MihomoControllerClient.ProxyDelayResult.ProbeFailed
                    }
                    directHttpDelayHandler = { 15 }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            val startVirtualMs = testScheduler.currentTime
            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()
            val elapsedVirtualMs = testScheduler.currentTime - startVirtualMs

            assertEquals("Normal failed nodes must not be retried per-node", 0, perNodeCalls.get())
            assertEquals("Elapsed virtual time should equal the single batch delay", 120L, elapsedVirtualMs)

            val proxyGroup = groups.value.first { it.name == "Proxy" }
            assertEquals(30, proxyGroup.all.first { it.name == "Valid-1" }.delay)
            assertEquals(15, proxyGroup.all.first { it.name == "DIRECT" }.delay)
            assertEquals(30, proxyGroup.all.first { it.name == "Auto" }.delay)
            failedNodes.forEach { failed ->
                val node = proxyGroup.all.first { it.name == failed.name }
                assertEquals(-1, node.delay)
                assertFalse(node.isTesting)
            }
            assertTrue(proxyGroup.all.none { it.isTesting })
        }

    @Test
    fun `testGroupDelay trusts empty map from controller without per-node retry`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeCalls = AtomicInteger(0)
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "Timeout-1",
                            all = listOf(ProxyNode("Timeout-1", "vless"), ProxyNode("Timeout-2", "vless")),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = { emptyMap() }
                    proxyDelayHandler = {
                        perNodeCalls.incrementAndGet()
                        MihomoControllerClient.ProxyDelayResult.ProbeFailed
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()

            assertEquals(0, perNodeCalls.get())
            val nodes = groups.value.single().all
            assertTrue(nodes.all { it.delay == -1 && !it.isTesting })
        }

    @Test
    fun `testGroupDelay preserves unchanged group references while updating target and shared groups`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val mainBefore =
                ProxyGroup(
                    name = "Main",
                    type = "select",
                    now = "HK-01",
                    all =
                        listOf(
                            ProxyNode("HK-01", "vless"),
                            ProxyNode("US-01", "vmess"),
                        ),
                )
            val sharedBefore =
                ProxyGroup(
                    name = "Shared",
                    type = "select",
                    now = "HK-01",
                    all = listOf(ProxyNode("HK-01", "vless")),
                )
            val unrelatedBefore =
                ProxyGroup(
                    name = "Unrelated",
                    type = "select",
                    now = "JP-01",
                    all = listOf(ProxyNode("JP-01", "trojan", delay = 55, isTesting = false)),
                )
            val groups = MutableStateFlow(listOf(mainBefore, sharedBefore, unrelatedBefore))
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = { mapOf("HK-01" to 42) }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.testGroupDelay("Main")
            advanceUntilIdle()

            val mainAfter = groups.value.first { it.name == "Main" }
            val sharedAfter = groups.value.first { it.name == "Shared" }
            val unrelatedAfter = groups.value.first { it.name == "Unrelated" }

            assertNotSame(mainBefore, mainAfter)
            assertNotSame(sharedBefore, sharedAfter)
            assertSame(unrelatedBefore, unrelatedAfter)
            assertEquals(42, mainAfter.all.first { it.name == "HK-01" }.delay)
            assertEquals(-1, mainAfter.all.first { it.name == "US-01" }.delay)
            assertTrue(mainAfter.all.none { it.isTesting })
            assertEquals(42, sharedAfter.all.first { it.name == "HK-01" }.delay)
            assertFalse(sharedAfter.all.first { it.name == "HK-01" }.isTesting)
        }

    @Test
    fun `scheduleWarmUpPrimaryGroupDelays reuses unchanged groups and original list when no delays change`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val primaryBefore =
                ProxyGroup(
                    name = "Proxy",
                    type = "select",
                    now = "HK-01",
                    all = listOf(ProxyNode("HK-01", "vless", delay = null, isTesting = false)),
                )
            val unrelatedBefore =
                ProxyGroup(
                    name = "Unrelated",
                    type = "select",
                    now = "JP-01",
                    all = listOf(ProxyNode("JP-01", "trojan", delay = 80, isTesting = false)),
                )
            val groups = MutableStateFlow(listOf(primaryBefore, unrelatedBefore))
            val env =
                StubDelayEnv().apply {
                    controllerGroupDelayHandler = { mapOf("HK-01" to 45) }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.scheduleWarmUpPrimaryGroupDelays()
            advanceUntilIdle()

            val afterFirstWarmup = groups.value
            assertNotSame(primaryBefore, afterFirstWarmup.first { it.name == "Proxy" })
            assertEquals(
                45,
                afterFirstWarmup
                    .first { it.name == "Proxy" }
                    .all
                    .single()
                    .delay,
            )
            assertSame(unrelatedBefore, afterFirstWarmup.first { it.name == "Unrelated" })

            coordinator.resetForConfigChange()
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            advanceUntilIdle()

            assertSame(afterFirstWarmup, groups.value)
        }

    @Test
    fun `testGroupDelay fallback skips queryLiveProxies and per-node controller probes when controller is unreachable offline`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeControllerCalls = AtomicInteger(0)
            val tcpCalls = AtomicInteger(0)

            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "SubAuto",
                            all =
                                listOf(
                                    ProxyNode("SubAuto", "url-test"),
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("DIRECT", "direct"),
                                    ProxyNode("REJECT", "reject"),
                                ),
                        ),
                        ProxyGroup(
                            name = "SubAuto",
                            type = "url-test",
                            now = "HK-01",
                            all = listOf(ProxyNode("HK-01", "vless")),
                        ),
                    ),
                )
            val hostPorts =
                ConcurrentHashMap<String, Pair<String, Int>>().apply {
                    put("HK-01", "hk.example.com" to 443)
                }
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Disconnected
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { emptyMap() }
                    controllerReachableHandler = { false }
                    proxyDelayHandler = {
                        perNodeControllerCalls.incrementAndGet()
                        MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
                    }
                    directHttpDelayHandler = { 21 }
                    tcpDelayHandler = { _, _ ->
                        tcpCalls.incrementAndGet()
                        48
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, hostPorts)

            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()

            assertEquals(1, env.reachabilityCalls.get())
            assertEquals("queryLiveProxies must not be called in delay fallback", 0, env.liveProxiesCalls.get())
            assertEquals("Per-node controller probes must be skipped when unreachable", 0, perNodeControllerCalls.get())
            assertTrue(tcpCalls.get() >= 1)

            val proxyGroup = groups.value.first { it.name == "Proxy" }
            assertEquals(48, proxyGroup.all.first { it.name == "HK-01" }.delay)
            assertEquals(48, proxyGroup.all.first { it.name == "SubAuto" }.delay)
            assertEquals(21, proxyGroup.all.first { it.name == "DIRECT" }.delay)
            assertEquals(-1, proxyGroup.all.first { it.name == "REJECT" }.delay)
        }

    @Test
    fun `testGroupDelay fallback skips raw TCP when connected and controller is unreachable`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeControllerCalls = AtomicInteger(0)
            val tcpCalls = AtomicInteger(0)

            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("DIRECT", "direct"),
                                ),
                        ),
                    ),
                )
            val hostPorts =
                ConcurrentHashMap<String, Pair<String, Int>>().apply {
                    put("HK-01", "hk.example.com" to 443)
                }
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { emptyMap() }
                    controllerReachableHandler = { false }
                    proxyDelayHandler = {
                        perNodeControllerCalls.incrementAndGet()
                        MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
                    }
                    directHttpDelayHandler = { 19 }
                    tcpDelayHandler = { _, _ ->
                        tcpCalls.incrementAndGet()
                        50
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, hostPorts)

            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()

            assertEquals(0, env.liveProxiesCalls.get())
            assertEquals(0, perNodeControllerCalls.get())
            assertEquals("Connected VPN must never bypass via raw TCP fallback", 0, tcpCalls.get())
            val proxyGroup = groups.value.single()
            assertEquals(-1, proxyGroup.all.first { it.name == "HK-01" }.delay)
            assertEquals(19, proxyGroup.all.first { it.name == "DIRECT" }.delay)
        }

    @Test
    fun `testGroupDelay fallback still probes per node via controller when controller is reachable`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeControllerCalls = AtomicInteger(0)

            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("JP-02", "trojan"),
                                ),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { emptyMap() }
                    controllerReachableHandler = { true }
                    proxyDelayHandler = { nodeName ->
                        perNodeControllerCalls.incrementAndGet()
                        if (nodeName == "HK-01") {
                            MihomoControllerClient.ProxyDelayResult.Success(37)
                        } else {
                            MihomoControllerClient.ProxyDelayResult.ProbeFailed
                        }
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()

            assertEquals(0, env.liveProxiesCalls.get())
            assertEquals(2, perNodeControllerCalls.get())
            val proxyGroup = groups.value.single()
            assertEquals(37, proxyGroup.all.first { it.name == "HK-01" }.delay)
            assertEquals(-1, proxyGroup.all.first { it.name == "JP-02" }.delay)
        }

    @Test
    fun `testGroupDelay large subscription fallback avoids queryLiveProxies and per-node controller probes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val perNodeControllerCalls = AtomicInteger(0)
            val nodeCount = 500
            val groupCount = 30
            val leafNodes = (1..nodeCount).map { ProxyNode("Node-$it", "vless") }
            val hostPorts =
                ConcurrentHashMap<String, Pair<String, Int>>().apply {
                    (1..nodeCount).forEach { put("Node-$it", "n$it.example.com" to 443) }
                }
            val subGroups =
                (1 until groupCount).map { g ->
                    ProxyGroup(
                        name = "SubGroup-$g",
                        type = "url-test",
                        now = "Node-$g",
                        all = listOf(ProxyNode("Node-$g", "vless")),
                    )
                }
            val mainGroup =
                ProxyGroup(
                    name = "Main",
                    type = "select",
                    now = "Node-1",
                    all = leafNodes + subGroups.map { ProxyNode(it.name, "url-test") },
                )
            val groups = MutableStateFlow(listOf(mainGroup) + subGroups)
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Disconnected
                    controllerGroupDelayHandler = { null }
                    nativeHealthCheckHandler = { emptyMap() }
                    controllerReachableHandler = { false }
                    proxyDelayHandler = {
                        perNodeControllerCalls.incrementAndGet()
                        MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
                    }
                    tcpDelayHandler = { _, _ -> 40 }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, hostPorts)

            coordinator.testGroupDelay("Main")
            advanceUntilIdle()

            assertEquals(1, env.reachabilityCalls.get())
            assertEquals(0, env.liveProxiesCalls.get())
            assertEquals(0, perNodeControllerCalls.get())
            val updatedMain = groups.value.first { it.name == "Main" }
            assertEquals(40, updatedMain.all.first { it.name == "Node-500" }.delay)
            assertEquals(40, updatedMain.all.first { it.name == "SubGroup-29" }.delay)
            assertTrue(updatedMain.all.none { it.isTesting })
        }

    @Test
    fun `scheduleWarmUpPrimaryGroupDelays deduplicates same epoch upgrades on connect and cancels on config change`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val probeCalls = AtomicInteger(0)
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            var firstCancelled = false

            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("DIRECT", "direct"),
                                ),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Disconnected
                    controllerGroupDelayHandler = {
                        val call = probeCalls.incrementAndGet()
                        when (call) {
                            1 -> {
                                try {
                                    firstGate.await()
                                    mapOf("HK-01" to 999)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    firstCancelled = true
                                    throw e
                                }
                            }

                            2 -> {
                                secondGate.await()
                                mapOf("HK-01" to 52)
                            }

                            else -> {
                                mapOf("HK-01" to 31)
                            }
                        }
                    }
                    directHttpDelayHandler = { 14 }
                }
            val coordinator = ProxyDelayCoordinator(backgroundScope, dispatcher, env, groups, ConcurrentHashMap())

            // 1. Schedule twice in same disconnected epoch -> deduplicated to 1 in-flight probe
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            runCurrent()
            assertEquals(1, probeCalls.get())

            // 2. Upgrade to Connected in same epoch -> cancels previous disconnected warmup and starts new one
            env.serviceStateFlow.value = ConnectionStatus.Connected
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            runCurrent()
            assertTrue("Previous disconnected warmup must be cancelled on upgrade", firstCancelled)
            assertEquals(2, probeCalls.get())

            // 3. Complete connected warmup -> populates delays and deduplicates subsequent connected schedule
            secondGate.complete(Unit)
            runCurrent()
            assertEquals(
                52,
                groups.value
                    .single()
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )
            assertEquals(
                14,
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
                    .delay,
            )
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            runCurrent()
            assertEquals(2, probeCalls.get())

            // 4. Config change cancels in-flight warmup and prevents stale overwrite
            val thirdGate = CompletableDeferred<Unit>()
            var thirdCancelled = false
            env.controllerGroupDelayHandler = {
                probeCalls.incrementAndGet()
                try {
                    thirdGate.await()
                    mapOf("HK-01" to 888)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    thirdCancelled = true
                    throw e
                }
            }
            coordinator.resetForConfigChange()
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            runCurrent()
            assertEquals(3, probeCalls.get())

            coordinator.resetForConfigChange()
            runCurrent()
            assertTrue("In-flight warmup must be cancelled by resetForConfigChange", thirdCancelled)
            assertEquals(
                52,
                groups.value
                    .single()
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )
        }

    @Test
    fun `scheduleWarmUpPrimaryGroupDelays and testGroupDelay skip measureDirectHttpDelay when no DIRECT node exists`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val directCalls = AtomicInteger(0)
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("JP-02", "trojan"),
                                ),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = { mapOf("HK-01" to 41, "JP-02" to 63) }
                    directHttpDelayHandler = {
                        directCalls.incrementAndGet()
                        15
                    }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.scheduleWarmUpPrimaryGroupDelays()
            advanceUntilIdle()
            assertEquals("不含 DIRECT 节点时预热不得调用 measureDirectHttpDelay", 0, directCalls.get())
            assertEquals(
                41,
                groups.value
                    .single()
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )

            coordinator.testGroupDelay("Proxy")
            advanceUntilIdle()
            assertEquals("不含 DIRECT 节点时手动组测速不得调用 measureDirectHttpDelay", 0, directCalls.get())
            assertEquals(
                63,
                groups.value
                    .single()
                    .all
                    .first { it.name == "JP-02" }
                    .delay,
            )
        }

    @Test
    fun `scheduleWarmUpPrimaryGroupDelays and testGroupDelay publish proxy delays immediately while DIRECT probe is suspended and backfill later`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val warmUpDirectGate = CompletableDeferred<Int>()
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("JP-02", "trojan"),
                                    ProxyNode("DIRECT", "direct"),
                                ),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = {
                        delay(150)
                        mapOf("HK-01" to 48, "JP-02" to 72)
                    }
                    directHttpDelayHandler = { warmUpDirectGate.await() }
                }
            val coordinator = ProxyDelayCoordinator(this, dispatcher, env, groups, ConcurrentHashMap())

            // 1. 预热阶段：批量测速 150ms 返回后立即发布代理节点延迟，不等待挂起的直连探测
            coordinator.scheduleWarmUpPrimaryGroupDelays()
            testScheduler.advanceTimeBy(150)
            runCurrent()
            assertEquals(
                48,
                groups.value
                    .single()
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )
            assertEquals(
                72,
                groups.value
                    .single()
                    .all
                    .first { it.name == "JP-02" }
                    .delay,
            )
            assertEquals(
                null,
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
                    .delay,
            )

            // 释放直连探测后单独补全 DIRECT 延迟
            warmUpDirectGate.complete(22)
            advanceUntilIdle()
            assertEquals(
                22,
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
                    .delay,
            )

            // 2. 手动组测速：代理批量测速完成后立即发布代理结果并清除非 DIRECT 节点的 isTesting，仅保留 DIRECT 处于测速态
            val groupDirectGate = CompletableDeferred<Int>()
            env.controllerGroupDelayHandler = {
                delay(150)
                mapOf("HK-01" to 35, "JP-02" to 59)
            }
            env.directHttpDelayHandler = { groupDirectGate.await() }

            val startVirtualMs = testScheduler.currentTime
            coordinator.testGroupDelay("Proxy")
            testScheduler.advanceTimeBy(150)
            runCurrent()
            val firstPaintElapsedMs = testScheduler.currentTime - startVirtualMs
            assertEquals("代理延迟首屏展示耗时应仅等于批量测速耗时 150ms", 150L, firstPaintElapsedMs)

            val nodesAfterBatch = groups.value.single().all
            assertEquals(35, nodesAfterBatch.first { it.name == "HK-01" }.delay)
            assertFalse(nodesAfterBatch.first { it.name == "HK-01" }.isTesting)
            assertEquals(59, nodesAfterBatch.first { it.name == "JP-02" }.delay)
            assertFalse(nodesAfterBatch.first { it.name == "JP-02" }.isTesting)
            assertTrue("直连仍在途时仅 DIRECT 保持 isTesting", nodesAfterBatch.first { it.name == "DIRECT" }.isTesting)
            assertTrue("测速完成提示应在代理结果发布后立即触发", env.toasts.contains("测速完成"))

            // 释放直连探测，验证 DIRECT 更新为 22ms 并清除 isTesting
            groupDirectGate.complete(22)
            runCurrent()
            advanceUntilIdle()
            val directAfterBackfill =
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
            assertEquals(22, directAfterBackfill.delay)
            assertFalse(directAfterBackfill.isTesting)
        }

    @Test
    fun `resetForConfigChange cancels suspended direct probe and prevents stale DIRECT overwrite`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val directGate = CompletableDeferred<Int>()
            val groups =
                MutableStateFlow(
                    listOf(
                        ProxyGroup(
                            name = "Proxy",
                            type = "select",
                            now = "HK-01",
                            all =
                                listOf(
                                    ProxyNode("HK-01", "vless"),
                                    ProxyNode("DIRECT", "direct"),
                                ),
                        ),
                    ),
                )
            val env =
                StubDelayEnv().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    controllerGroupDelayHandler = {
                        delay(100)
                        mapOf("HK-01" to 40)
                    }
                    directHttpDelayHandler = { directGate.await() }
                }
            val coordinator = ProxyDelayCoordinator(backgroundScope, dispatcher, env, groups, ConcurrentHashMap())

            coordinator.testGroupDelay("Proxy")
            testScheduler.advanceTimeBy(100)
            runCurrent()
            assertEquals(
                40,
                groups.value
                    .single()
                    .all
                    .first { it.name == "HK-01" }
                    .delay,
            )
            assertTrue(
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
                    .isTesting,
            )

            // 切换配置并替换新策略组，即使旧直连探针随后返回旧值也不得覆盖新组
            coordinator.resetForConfigChange()
            groups.value =
                listOf(
                    ProxyGroup(
                        name = "Proxy",
                        type = "select",
                        now = "SG-01",
                        all =
                            listOf(
                                ProxyNode("SG-01", "vless"),
                                ProxyNode("DIRECT", "direct", delay = null, isTesting = false),
                            ),
                    ),
                )
            directGate.complete(999)
            advanceUntilIdle()

            val newDirect =
                groups.value
                    .single()
                    .all
                    .first { it.name == "DIRECT" }
            assertEquals("陈旧直连探测结果不得覆盖新配置策略组", null, newDirect.delay)
            assertFalse(newDirect.isTesting)
        }
}
