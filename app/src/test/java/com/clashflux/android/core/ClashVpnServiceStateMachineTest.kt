package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class ClashVpnServiceStateMachineTest {
    private class Harness(
        scope: CoroutineScope,
    ) {
        var initCoreResult: Boolean = true
        var lastCoreErrorValue: String? = null
        var resolvedProfile: Pair<String?, String>? = "p1" to "/tmp/fake-config.yaml"
        var loadConfigResult: Boolean = true
        var establishTunResult: Boolean = true
        var dupFdResult: Int? = 99
        var tunTokenToReturn: Long = 100L
        var isActiveInstance: Boolean = true
        var onInitCore: (suspend () -> Unit)? = null
        var onEstablishTun: (suspend () -> Unit)? = null
        var onStartTunHook: ((Int) -> Unit)? = null
        var onTeardownUnregisterHook: (() -> Unit)? = null
        var onPromoteForegroundHook: ((String, String) -> Boolean)? = null
        var onRemoveForegroundNotificationHook: (() -> Unit)? = null
        var recordForegroundEvents: Boolean = false

        var initCoreCalls = 0
        var loadConfigCalls = 0
        var stopTunCalls = 0
        val stoppedTunTokens = Collections.synchronizedList(mutableListOf<Long>())
        val closedDetachedFds = Collections.synchronizedList(mutableListOf<Int>())
        var closeInterfaceCalls = 0
        var registerNetworkCalls = 0
        var registerPowerCalls = 0
        var startTickerCalls = 0
        var ensureTotalTrafficLoadedCalls = 0
        var promoteForegroundCalls = 0
        var removeForegroundNotificationCalls = 0
        val lifecycleOrder = Collections.synchronizedList(mutableListOf<String>())
        val closeCollaboratorsClearGlobal = Collections.synchronizedList(mutableListOf<Boolean>())
        var markDestroyedCalls = 0
        val stopSelfStartIds = Collections.synchronizedList(mutableListOf<Int>())
        val suspendCalls = Collections.synchronizedList(mutableListOf<Boolean>())
        var tileUpdates = 0

        val stateMachine =
            VpnTransitionStateMachine(
                scope = scope,
                serviceCallbacks =
                    object : VpnServiceCallbacks {
                        override fun isServiceInstanceActive(): Boolean = isActiveInstance

                        override fun markInstanceDestroyedIfActive() {
                            markDestroyedCalls++
                        }

                        override fun promoteForeground(
                            title: String,
                            body: String,
                        ): Boolean {
                            promoteForegroundCalls++
                            val result = onPromoteForegroundHook?.invoke(title, body) ?: true
                            if (recordForegroundEvents) {
                                lifecycleOrder.add("promoteForeground")
                            }
                            return result
                        }

                        override fun removeForegroundNotification() {
                            removeForegroundNotificationCalls++
                            onRemoveForegroundNotificationHook?.invoke()
                            if (recordForegroundEvents) {
                                lifecycleOrder.add("removeForegroundNotification")
                            }
                        }

                        override fun stopSelf(startId: Int) {
                            stopSelfStartIds.add(startId)
                        }

                        override fun requestTileUpdate() {
                            tileUpdates++
                        }
                    },
                coreTunBridge =
                    object : VpnCoreTunBridge {
                        override suspend fun initCore(): Boolean {
                            initCoreCalls++
                            onInitCore?.invoke()
                            return initCoreResult
                        }

                        override fun lastCoreError(): String? = lastCoreErrorValue

                        override suspend fun resolveProfile(): Pair<String?, String>? = resolvedProfile

                        override suspend fun loadConfig(configPath: String): Boolean {
                            loadConfigCalls++
                            return loadConfigResult
                        }

                        override suspend fun establishTun(): Boolean {
                            onEstablishTun?.invoke()
                            return establishTunResult
                        }

                        override fun duplicateTunFd(): Int? = dupFdResult

                        override fun startTun(tunFd: Int): Long {
                            onStartTunHook?.invoke(tunFd)
                            return tunTokenToReturn
                        }

                        override fun closeDetachedTunFd(tunFd: Int) {
                            closedDetachedFds.add(tunFd)
                        }

                        override fun stopTun(token: Long): Boolean {
                            stopTunCalls++
                            stoppedTunTokens.add(token)
                            return true
                        }

                        override fun closeVpnInterface() {
                            closeInterfaceCalls++
                        }

                        override fun suspendCore(suspend: Boolean) {
                            suspendCalls.add(suspend)
                        }
                    },
                monitorCallbacks =
                    object : VpnMonitorCallbacks {
                        override fun ensureTotalTrafficLoaded() {
                            ensureTotalTrafficLoadedCalls++
                            lifecycleOrder.add("ensureTotalTrafficLoaded")
                        }

                        override fun queryBaselineTraffic(): Pair<Long, Long> = 10L to 20L

                        override fun registerNetworkMonitor(clearGlobalState: Boolean) {
                            registerNetworkCalls++
                        }

                        override fun registerPowerStateReceiver() {
                            registerPowerCalls++
                        }

                        override fun startTrafficTicker() {
                            startTickerCalls++
                            lifecycleOrder.add("startTrafficTicker")
                        }

                        override fun unregisterMonitors(clearGlobalState: Boolean) {
                            onTeardownUnregisterHook?.invoke()
                        }

                        override fun closeCollaborators(clearGlobalState: Boolean) {
                            closeCollaboratorsClearGlobal.add(clearGlobalState)
                        }
                    },
            )
    }

    @Test
    fun `start connects cleanly and ignores duplicate start while already connected`() =
        runTest {
            val h = Harness(this)

            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertNull(h.stateMachine.lastError.value)
            assertEquals(1, h.initCoreCalls)
            assertEquals(1, h.loadConfigCalls)
            assertEquals(10L, h.stateMachine.sessionBaselineUp)
            assertEquals(20L, h.stateMachine.sessionBaselineDown)

            // Duplicate start while Connected is ignored
            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 2))
            advanceUntilIdle()
            assertEquals(1, h.initCoreCalls)
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
        }

    @Test
    fun `restart tears down previous session and establishes a fresh one without stopSelf`() =
        runTest {
            val h = Harness(this)

            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            advanceUntilIdle()
            val firstToken = h.stateMachine.transitionToken

            h.tunTokenToReturn = 200L
            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = true, startId = 2))
            advanceUntilIdle()

            assertTrue(h.stateMachine.transitionToken > firstToken)
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertEquals(1, h.stopTunCalls)
            assertEquals(1, h.closeInterfaceCalls)
            assertEquals(2, h.loadConfigCalls)
            assertTrue(h.stopSelfStartIds.isEmpty())
        }

    @Test
    fun `stop tears down active session and calls stopSelf with stopStartId`() =
        runTest {
            val h = Harness(this)

            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1)
            advanceUntilIdle()

            h.stateMachine.enqueueStop(stopStartId = 7)
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertEquals(1, h.stopTunCalls)
            assertEquals(1, h.closeInterfaceCalls)
            assertEquals(listOf(7), h.stopSelfStartIds)
            assertTrue(h.suspendCalls.contains(false))
        }

    @Test
    fun `stop while already disconnected calls stopSelf immediately`() =
        runTest {
            val h = Harness(this)

            h.stateMachine.enqueueStop(stopStartId = 9)
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertEquals(listOf(9), h.stopSelfStartIds)
        }

    @Test
    fun `start rolls back to Disconnected and sets lastError on each failure point`() =
        runTest {
            // 1. initCore failure
            run {
                val h =
                    Harness(this).apply {
                        initCoreResult = false
                        lastCoreErrorValue = "JNI error"
                    }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals("JNI error", h.stateMachine.lastError.value)
                assertEquals(listOf(1), h.stopSelfStartIds)
            }

            // 2. Missing config
            run {
                val h = Harness(this).apply { resolvedProfile = null }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 2)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals("未找到可用配置，请先导入订阅", h.stateMachine.lastError.value)
                assertEquals(listOf(2), h.stopSelfStartIds)
            }

            // 3. loadConfig failure
            run {
                val h = Harness(this).apply { loadConfigResult = false }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 3)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals("配置加载失败，请检查节点或 YAML 格式", h.stateMachine.lastError.value)
                assertEquals(listOf(3), h.stopSelfStartIds)
            }

            // 4. establishTun returns false
            run {
                val h = Harness(this).apply { establishTunResult = false }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 4)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals("VPN 权限未授予或系统拒绝建立隧道", h.stateMachine.lastError.value)
                assertEquals(listOf(4), h.stopSelfStartIds)
            }

            // 5. duplicateTunFd returns null
            run {
                val h = Harness(this).apply { dupFdResult = null }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 5)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals(ClashVpnService.DUP_FD_ERROR, h.stateMachine.lastError.value)
                assertEquals(1, h.closeInterfaceCalls)
                assertEquals(listOf(5), h.stopSelfStartIds)
            }

            // 6. startTun returns INVALID_TUN_SESSION_TOKEN -> closes duplicated FD before rollback
            run {
                val h = Harness(this).apply { tunTokenToReturn = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN }
                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 6)
                advanceUntilIdle()
                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals("启动内核 TUN 隧道失败", h.stateMachine.lastError.value)
                assertEquals(listOf(99), h.closedDetachedFds)
                assertEquals(1, h.closeInterfaceCalls)
                assertEquals(listOf(6), h.stopSelfStartIds)
            }
        }

    @Test
    fun `stop during in-flight start cancels start and transitions cleanly without error`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val h =
                Harness(this).apply {
                    onInitCore = { gate.await() }
                }

            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1)
            h.stateMachine.enqueueStop(stopStartId = 2)
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertNull(h.stateMachine.lastError.value)
            assertEquals(listOf(2), h.stopSelfStartIds)
        }

    @Test
    fun `reconnect during failure cleanup window succeeds and old failed task skips stopSelf`() =
        runTest {
            val h = Harness(this)
            h.tunTokenToReturn = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
            var reconnected = false
            h.onTeardownUnregisterHook = {
                if (!reconnected) {
                    reconnected = true
                    h.tunTokenToReturn = 300L
                    assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 2))
                }
            }

            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            advanceUntilIdle()

            assertTrue(reconnected)
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertEquals(300L, h.stateMachine.activeTunSessionToken)
            assertTrue("Old failed task must not call stopSelf after reconnect", h.stopSelfStartIds.isEmpty())
        }

    @Test
    fun `destroy during start tail reclaims live TUN and interface after join without writing Connected`() =
        runTest {
            val h = Harness(this)
            var cleanupCompleted = false
            h.onStartTunHook = {
                // Simulate Android calling onDestroy() right as startTun() finishes on IO thread
                h.stateMachine.destroy(onCleanupComplete = { cleanupCompleted = true })
            }

            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1)
            advanceUntilIdle()

            assertTrue(cleanupCompleted)
            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertEquals(listOf(100L), h.stoppedTunTokens)
            assertEquals(1, h.closeInterfaceCalls)
            assertEquals(0, h.registerNetworkCalls)
            assertEquals(0, h.registerPowerCalls)
            assertEquals(0, h.startTickerCalls)
            assertEquals(listOf(true), h.closeCollaboratorsClearGlobal)
        }

    @Test
    fun `inactive superseded instance destroy closes own TUN and collaborators without touching global state`() =
        runTest {
            val h = Harness(this)
            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1)
            advanceUntilIdle()
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)

            // Simulate a newer ClashVpnService instance taking over global ownership
            h.isActiveInstance = false
            h.suspendCalls.clear()
            var cleanupCompleted = false
            h.stateMachine.destroy(onCleanupComplete = { cleanupCompleted = true })
            advanceUntilIdle()

            assertTrue(cleanupCompleted)
            // Own TUN and interface are still released
            assertEquals(listOf(100L), h.stoppedTunTokens)
            assertEquals(1, h.closeInterfaceCalls)
            // Collaborators closed with clearGlobalState = false
            assertEquals(listOf(false), h.closeCollaboratorsClearGlobal)
            // Global state & suspendCore must NOT be mutated by inactive instance
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertTrue(h.suspendCalls.isEmpty())
            assertEquals(0, h.markDestroyedCalls)
        }

    @Test
    fun `onRevoke sets revoked error and stops service while post-destroy onRevoke is ignored`() =
        runTest {
            val h = Harness(this)
            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 5)
            advanceUntilIdle()

            h.stateMachine.onRevoke()
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertEquals(ClashVpnService.REVOKED_PERMISSION_ERROR, h.stateMachine.lastError.value)
            assertEquals(listOf(5), h.stopSelfStartIds)

            // After destroy, late Binder onRevoke must be ignored
            val tokenBeforeDestroy = h.stateMachine.transitionToken
            h.stateMachine.destroy()
            advanceUntilIdle()
            val tokenAfterDestroy = h.stateMachine.transitionToken
            assertTrue(tokenAfterDestroy > tokenBeforeDestroy)

            h.stateMachine.onRevoke()
            advanceUntilIdle()
            assertEquals(tokenAfterDestroy, h.stateMachine.transitionToken)
            assertEquals(listOf(5), h.stopSelfStartIds)
        }

    @Test
    fun `concurrent enqueueStartOrRestart and enqueueStop maintain monotonic tokens and consistent final state`() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                val h = Harness(scope)
                val executor = Executors.newFixedThreadPool(4)
                val startLatch = CountDownLatch(1)
                val doneLatch = CountDownLatch(4)
                val failed = AtomicBoolean(false)
                val workerError = AtomicReference<Throwable?>(null)

                try {
                    repeat(4) { workerId ->
                        executor.submit {
                            try {
                                startLatch.await(5, TimeUnit.SECONDS)
                                var prevToken = 0L
                                repeat(25) { i ->
                                    if ((workerId + i) % 2 == 0) {
                                        h.stateMachine.enqueueStartOrRestart(restartExisting = true, startId = i + 1)
                                    } else {
                                        h.stateMachine.enqueueStop(stopStartId = i + 1)
                                    }
                                    val current = h.stateMachine.transitionToken
                                    if (current < prevToken) {
                                        failed.set(true)
                                    }
                                    prevToken = current
                                }
                            } catch (t: Throwable) {
                                workerError.compareAndSet(null, t)
                            } finally {
                                doneLatch.countDown()
                            }
                        }
                    }
                    startLatch.countDown()
                    assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                    assertNull("Unexpected exception in concurrent worker: ${workerError.get()}", workerError.get())
                    assertFalse("transitionToken must remain monotonic under concurrent access", failed.get())

                    // Final stop converges cleanly to Disconnected
                    h.stateMachine.enqueueStop(stopStartId = 999)
                    h.stateMachine.transitionJob?.join()
                    assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                    assertFalse(h.stateMachine.hasVpnInterface)
                    assertEquals(MihomoCoreManager.INVALID_TUN_SESSION_TOKEN, h.stateMachine.activeTunSessionToken)
                } finally {
                    executor.shutdownNow()
                }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `resolvePerAppProxyPlan and applyPerAppProxyPlan cover ALL BYPASS_SELECTED and PROXY_SELECTED fallbacks`() {
        val selfPkg = "com.clashflux.android"

        // ALL -> disallow self only
        val allPlan = resolvePerAppProxyPlan(PerAppMode.ALL, setOf("com.a"), selfPkg)
        assertEquals(PerAppProxyPlan.DisallowPackages(listOf(selfPkg)), allPlan)

        // BYPASS_SELECTED -> disallow self + selected (deduped)
        val bypassPlan = resolvePerAppProxyPlan(PerAppMode.BYPASS_SELECTED, setOf("com.a", selfPkg, "com.b"), selfPkg)
        assertEquals(PerAppProxyPlan.DisallowPackages(listOf(selfPkg, "com.a", "com.b")), bypassPlan)

        // PROXY_SELECTED with empty valid set -> fallback to disallow self
        val emptyProxyPlan = resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, setOf(selfPkg), selfPkg)
        assertEquals(PerAppProxyPlan.DisallowPackages(listOf(selfPkg)), emptyProxyPlan)

        // PROXY_SELECTED where all addAllowed fail -> falls back to addDisallowed(selfPkg)
        val proxyPlan = resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, setOf("com.missing"), selfPkg)
        val disallowed = mutableListOf<String>()
        val allowed = mutableListOf<String>()
        applyPerAppProxyPlan(
            plan = proxyPlan,
            addDisallowed = {
                disallowed.add(it)
                true
            },
            addAllowed = { false },
        )
        assertTrue(allowed.isEmpty())
        assertEquals(listOf(selfPkg), disallowed)

        // PROXY_SELECTED with partial success -> keeps allowed without falling back to disallow
        disallowed.clear()
        val partialPlan = resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, setOf("com.missing", "com.ok"), selfPkg)
        applyPerAppProxyPlan(
            plan = partialPlan,
            addDisallowed = {
                disallowed.add(it)
                true
            },
            addAllowed = { pkg ->
                if (pkg == "com.missing") {
                    false
                } else {
                    allowed.add(pkg)
                    true
                }
            },
        )
        assertEquals(listOf("com.ok"), allowed)
        assertTrue(disallowed.isEmpty())
    }

    @Test
    fun `computeTrafficSnapshotUpdate handles baseline reset monotonic accumulation and 25-point history cap`() {
        val initialHistory = List(25) { TrafficStats(0L, 0L) }
        val step1 =
            computeTrafficSnapshotUpdate(
                prevSession = TrafficStats(),
                prevTotal = TrafficStats(up = 1000L, down = 2000L),
                prevSpeedHistory = initialHistory,
                baselineUp = 0L,
                baselineDown = 0L,
                instantSpeed = TrafficStats(up = 10L, down = 20L),
                includeInstantSpeed = true,
                coreTotalUp = 100L,
                coreTotalDown = 200L,
            )
        assertEquals(TrafficStats(up = 100L, down = 200L), step1.nextSessionTraffic)
        assertEquals(TrafficStats(up = 1100L, down = 2200L), step1.nextTotalTraffic)
        assertTrue(step1.trafficChanged)
        assertEquals(25, step1.nextSpeedHistory.size)
        assertEquals(TrafficStats(up = 10L, down = 20L), step1.nextSpeedHistory.last())

        // Core counter reset (coreTotal < baseline): baseline resets to 0 without losing accumulated session traffic
        val step2 =
            computeTrafficSnapshotUpdate(
                prevSession = step1.nextSessionTraffic,
                prevTotal = step1.nextTotalTraffic,
                prevSpeedHistory = step1.nextSpeedHistory,
                baselineUp = 500L,
                baselineDown = 600L,
                instantSpeed = TrafficStats(up = 5L, down = 15L),
                includeInstantSpeed = true,
                coreTotalUp = 40L,
                coreTotalDown = 80L,
            )
        assertEquals(0L, step2.nextBaselineUp)
        assertEquals(0L, step2.nextBaselineDown)
        assertEquals(TrafficStats(up = 105L, down = 215L), step2.nextSessionTraffic)
        assertEquals(TrafficStats(up = 1105L, down = 2215L), step2.nextTotalTraffic)
        assertEquals(25, step2.nextSpeedHistory.size)
        assertEquals(TrafficStats(up = 5L, down = 15L), step2.nextSpeedHistory.last())
    }

    @Test
    fun `foreground promotion failure on cold start keeps state clean stops self and allows retry`() =
        runTest {
            val h = Harness(this)
            h.onPromoteForegroundHook = { _, _ -> false }

            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 11))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertFalse(h.stateMachine.isForegroundPromoted)
            assertEquals(ClashVpnService.FOREGROUND_PROMOTION_ERROR, h.stateMachine.lastError.value)
            assertEquals(1, h.tileUpdates)
            assertEquals(listOf(11), h.stopSelfStartIds)
            assertEquals(0, h.initCoreCalls)
            assertEquals(0L, h.stateMachine.transitionToken)

            // Throwing SecurityException is also caught safely
            h.onPromoteForegroundHook = { _, _ -> throw SecurityException("FGS restricted") }
            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 12))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertFalse(h.stateMachine.isForegroundPromoted)
            assertEquals(listOf(11, 12), h.stopSelfStartIds)
            assertEquals(0, h.initCoreCalls)

            // Subsequent normal start succeeds cleanly
            h.onPromoteForegroundHook = { _, _ -> true }
            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 13))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertTrue(h.stateMachine.isForegroundPromoted)
            assertEquals(1, h.initCoreCalls)
        }

    @Test
    fun `foreground promotion failure on restart or duplicate start preserves existing connected session`() =
        runTest {
            val h = Harness(this)
            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            advanceUntilIdle()
            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            val connectedToken = h.stateMachine.transitionToken

            // Restart fails to promote foreground -> keep Connected, do not tear down TUN or call stopSelf
            h.onPromoteForegroundHook = { _, _ -> false }
            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = true, startId = 2))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertEquals(connectedToken, h.stateMachine.transitionToken)
            assertEquals(ClashVpnService.FOREGROUND_PROMOTION_ERROR, h.stateMachine.lastError.value)
            assertEquals(0, h.stopTunCalls)
            assertEquals(0, h.closeInterfaceCalls)
            assertTrue(h.stopSelfStartIds.isEmpty())

            // Duplicate start while Connected fails to promote foreground -> no crash, no stopSelf
            h.onPromoteForegroundHook = { _, _ -> throw IllegalStateException("blocked") }
            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 3))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
            assertEquals(connectedToken, h.stateMachine.transitionToken)
            assertTrue(h.stopSelfStartIds.isEmpty())
        }

    @Test
    fun `destroy racing during foreground promotion removes notification and aborts start`() =
        runTest {
            val h = Harness(this)
            h.onPromoteForegroundHook = { _, _ ->
                h.stateMachine.destroy()
                true
            }

            assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            advanceUntilIdle()

            assertEquals(1, h.removeForegroundNotificationCalls)
            assertEquals(0, h.initCoreCalls)
            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
        }

    @Test
    fun `start failure uses latestStartId after duplicate start or unhandled command arrives mid-start`() =
        runTest {
            // Case 1: duplicate ACTION_START advances latestStartId to 2 before start fails
            run {
                val gate = CompletableDeferred<Unit>()
                val h =
                    Harness(this).apply {
                        initCoreResult = false
                        onInitCore = { gate.await() }
                    }
                assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                // Advance so startLocked suspends inside onInitCore
                testScheduler.runCurrent()

                assertFalse(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 2))
                gate.complete(Unit)
                advanceUntilIdle()

                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals(listOf(2), h.stopSelfStartIds)
            }

            // Case 2: unhandled command advances latestStartId to 3 before start fails
            run {
                val gate = CompletableDeferred<Unit>()
                val h =
                    Harness(this).apply {
                        initCoreResult = false
                        onInitCore = { gate.await() }
                    }
                assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                testScheduler.runCurrent()

                h.stateMachine.onUnhandledStartCommand(startId = 3)
                gate.complete(Unit)
                advanceUntilIdle()

                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals(listOf(3), h.stopSelfStartIds)
            }

            // Case 3: unhandled command arrives during stop teardown -> uses latestStartId 4
            run {
                val h = Harness(this)
                assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                advanceUntilIdle()

                h.onTeardownUnregisterHook = {
                    h.stateMachine.onUnhandledStartCommand(startId = 4)
                }
                h.stateMachine.enqueueStop(stopStartId = 2)
                advanceUntilIdle()

                assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                assertEquals(listOf(4), h.stopSelfStartIds)
            }
        }

    @Test
    fun `enqueueStartOrRestart defers total traffic load to startLocked coroutine before traffic ticker`() =
        runTest {
            val h = Harness(this)

            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
            // Must NOT load SharedPreferences synchronously on the caller (main) thread
            assertEquals(0, h.ensureTotalTrafficLoadedCalls)

            advanceUntilIdle()
            assertEquals(1, h.ensureTotalTrafficLoadedCalls)
            assertEquals(1, h.startTickerCalls)
            assertEquals(
                listOf("ensureTotalTrafficLoaded", "startTrafficTicker"),
                h.lifecycleOrder,
            )
        }

    @Test
    fun `default no-op callback groups and unexpected start exception rollback cleanly via abortStartLocked`() =
        runTest {
            // Default no-op construction requires only scope
            val minimal = VpnTransitionStateMachine(scope = this)
            minimal.onUnhandledStartCommand(startId = 1)
            minimal.enqueueStop(stopStartId = 2)
            advanceUntilIdle()
            assertEquals(ConnectionStatus.Disconnected, minimal.state.value)
            assertNull(minimal.lastError.value)

            // Unexpected exception during startLocked logs failure and aborts via abortStartLocked
            val loggedErrors = mutableListOf<Exception>()
            val stoppedIds = mutableListOf<Int>()
            val sm =
                VpnTransitionStateMachine(
                    scope = this,
                    serviceCallbacks =
                        object : VpnServiceCallbacks {
                            override fun stopSelf(startId: Int) {
                                stoppedIds.add(startId)
                            }

                            override fun logStartFailure(error: Exception) {
                                loggedErrors.add(error)
                            }
                        },
                    coreTunBridge =
                        object : VpnCoreTunBridge {
                            override suspend fun initCore(): Boolean = throw IllegalStateException("boom")
                        },
                )

            assertTrue(sm.enqueueStartOrRestart(restartExisting = false, startId = 8))
            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, sm.state.value)
            assertEquals("启动失败: boom", sm.lastError.value)
            assertEquals(1, loggedErrors.size)
            assertEquals("boom", loggedErrors.single().message)
            assertEquals(listOf(8), stoppedIds)
        }

    @Test
    fun `back-to-back restart followed by stop before coroutine dispatch cancels earlier start jobs and converges to Disconnected`() =
        runTest {
            val h = Harness(this)

            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = true, startId = 1))
            val firstStartJob = h.stateMachine.transitionJob
            assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = true, startId = 2))
            val secondStartJob = h.stateMachine.transitionJob
            h.stateMachine.enqueueStop(stopStartId = 3)

            // Both superseded start jobs must be cancelled synchronously before any coroutine body runs
            assertTrue(firstStartJob?.isCancelled == true)
            assertTrue(secondStartJob?.isCancelled == true)

            advanceUntilIdle()

            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertFalse(h.stateMachine.hasVpnInterface)
            assertEquals(MihomoCoreManager.INVALID_TUN_SESSION_TOKEN, h.stateMachine.activeTunSessionToken)
        }

    @Test
    fun `stop teardown cannot preempt concurrent start during foreground promotion and still stops on promotion failure`() =
        runBlocking {
            // 场景一：新 START(3) 正在执行 promoteForeground 期间，在途 STOP(2) 到达 teardownLocked 尾段时必须等待，
            // 且不得窃取 startId = 3 或调用 stopSelf(3)。
            run {
                val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val h = Harness(scope)
                    assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                    h.stateMachine.transitionJob?.join()
                    assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
                    assertTrue(h.stateMachine.isForegroundPromoted)

                    val startEnteredPromote = CountDownLatch(1)
                    val teardownHookReturned = CountDownLatch(1)
                    val startEnqueued = CountDownLatch(1)
                    val startResult = AtomicBoolean(false)
                    val workerError = AtomicReference<Throwable?>(null)

                    h.onPromoteForegroundHook = { _, _ ->
                        startEnteredPromote.countDown()
                        // 等待 STOP 线程离开 teardownResourcesLocked 并尝试竞争 foregroundLock
                        assertTrue(teardownHookReturned.await(5, TimeUnit.SECONDS))
                        Thread.sleep(50)
                        true
                    }
                    h.onTeardownUnregisterHook = {
                        executor.submit {
                            try {
                                startResult.set(
                                    h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 3),
                                )
                            } catch (t: Throwable) {
                                workerError.compareAndSet(null, t)
                            } finally {
                                startEnqueued.countDown()
                            }
                        }
                        assertTrue(startEnteredPromote.await(5, TimeUnit.SECONDS))
                        teardownHookReturned.countDown()
                    }

                    h.stateMachine.enqueueStop(stopStartId = 2)
                    assertTrue(startEnqueued.await(5, TimeUnit.SECONDS))
                    assertNull("Unexpected worker error: ${workerError.get()}", workerError.get())
                    assertTrue(startResult.get())
                    h.stateMachine.transitionJob?.join()

                    assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
                    assertTrue(h.stateMachine.isForegroundPromoted)
                    assertTrue("在途 STOP 不得误调用 stopSelf: ${h.stopSelfStartIds}", h.stopSelfStartIds.isEmpty())
                } finally {
                    executor.shutdownNow()
                    scope.cancel()
                }
            }

            // 场景二：新 START(3) 的 promoteForeground 返回 false 时，旧 STOP(2) 仍以最新 startId = 3 正常自停。
            run {
                val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val h = Harness(scope)
                    assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                    h.stateMachine.transitionJob?.join()
                    assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)

                    val startEnteredPromote = CountDownLatch(1)
                    val teardownHookReturned = CountDownLatch(1)
                    val startEnqueued = CountDownLatch(1)
                    val startResult = AtomicBoolean(true)
                    val workerError = AtomicReference<Throwable?>(null)

                    h.onPromoteForegroundHook = { _, _ ->
                        startEnteredPromote.countDown()
                        assertTrue(teardownHookReturned.await(5, TimeUnit.SECONDS))
                        Thread.sleep(50)
                        false
                    }
                    h.onTeardownUnregisterHook = {
                        executor.submit {
                            try {
                                startResult.set(
                                    h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 3),
                                )
                            } catch (t: Throwable) {
                                workerError.compareAndSet(null, t)
                            } finally {
                                startEnqueued.countDown()
                            }
                        }
                        assertTrue(startEnteredPromote.await(5, TimeUnit.SECONDS))
                        teardownHookReturned.countDown()
                    }

                    h.stateMachine.enqueueStop(stopStartId = 2)
                    val stopJob = h.stateMachine.transitionJob
                    assertTrue(startEnqueued.await(5, TimeUnit.SECONDS))
                    stopJob?.join()
                    assertNull("Unexpected worker error: ${workerError.get()}", workerError.get())
                    assertFalse(startResult.get())

                    assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
                    assertFalse(h.stateMachine.isForegroundPromoted)
                    assertEquals(listOf(3), h.stopSelfStartIds)
                } finally {
                    executor.shutdownNow()
                    scope.cancel()
                }
            }
        }

    @Test
    fun `stop removeForegroundNotification completes before concurrent start promoteForeground`() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val executor = Executors.newSingleThreadExecutor()
            try {
                val h = Harness(scope)
                assertTrue(h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 1))
                h.stateMachine.transitionJob?.join()
                assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
                assertTrue(h.stateMachine.isForegroundPromoted)

                h.lifecycleOrder.clear()
                h.recordForegroundEvents = true

                val workerStarted = CountDownLatch(1)
                val startEnqueued = CountDownLatch(1)
                val startResult = AtomicBoolean(false)
                val workerError = AtomicReference<Throwable?>(null)

                h.onRemoveForegroundNotificationHook = {
                    executor.submit {
                        try {
                            workerStarted.countDown()
                            startResult.set(
                                h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 3),
                            )
                        } catch (t: Throwable) {
                            workerError.compareAndSet(null, t)
                        } finally {
                            startEnqueued.countDown()
                        }
                    }
                    assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
                    // 给予并发线程进入 foregroundLock 等待队列的时间窗口
                    Thread.sleep(50)
                }

                h.stateMachine.enqueueStop(stopStartId = 2)
                assertTrue(startEnqueued.await(5, TimeUnit.SECONDS))
                assertNull("Unexpected worker error: ${workerError.get()}", workerError.get())
                assertTrue(startResult.get())
                h.stateMachine.transitionJob?.join()

                val removeIdx = h.lifecycleOrder.indexOf("removeForegroundNotification")
                val promoteIdx = h.lifecycleOrder.indexOf("promoteForeground")
                assertTrue("应记录 removeForegroundNotification: ${h.lifecycleOrder}", removeIdx >= 0)
                assertTrue("应记录 promoteForeground: ${h.lifecycleOrder}", promoteIdx >= 0)
                assertTrue(
                    "removeForegroundNotification 必须严格先于 promoteForeground 完成: ${h.lifecycleOrder}",
                    removeIdx < promoteIdx,
                )
                assertEquals(listOf(2), h.stopSelfStartIds)
                assertEquals(ConnectionStatus.Connected, h.stateMachine.state.value)
                assertTrue(h.stateMachine.isForegroundPromoted)
            } finally {
                executor.shutdownNow()
                scope.cancel()
            }
        }
}
