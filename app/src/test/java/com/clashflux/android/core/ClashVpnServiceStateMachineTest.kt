package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ClashVpnServiceStateMachineTest {

    private class Harness(scope: CoroutineScope) {
        var initCoreResult: Boolean = true
        var lastCoreErrorValue: String? = null
        var resolvedProfile: Pair<String?, String>? = "p1" to "/tmp/fake-config.yaml"
        var loadConfigResult: Boolean = true
        var establishTunResult: Boolean = true
        var dupFdResult: Int? = 99
        var tunTokenToReturn: Long = 100L
        var onInitCore: (suspend () -> Unit)? = null

        var initCoreCalls = 0
        var loadConfigCalls = 0
        var stopTunCalls = 0
        var closeInterfaceCalls = 0
        val stopSelfStartIds = mutableListOf<Int>()
        val suspendCalls = mutableListOf<Boolean>()
        var tileUpdates = 0

        val stateMachine = VpnTransitionStateMachine(
            scope = scope,
            initCore = {
                initCoreCalls++
                onInitCore?.invoke()
                initCoreResult
            },
            lastCoreError = { lastCoreErrorValue },
            resolveProfile = { resolvedProfile },
            loadConfig = {
                loadConfigCalls++
                loadConfigResult
            },
            establishTun = { establishTunResult },
            duplicateTunFd = { dupFdResult },
            startTun = { tunTokenToReturn },
            stopTun = {
                stopTunCalls++
                true
            },
            closeVpnInterface = { closeInterfaceCalls++ },
            queryBaselineTraffic = { 10L to 20L },
            onSuspendCore = { suspendCalls.add(it) },
            onStopSelf = { stopSelfStartIds.add(it) },
            onTileUpdate = { tileUpdates++ }
        )
    }

    @Test
    fun `start connects cleanly and ignores duplicate start while already connected`() = runTest {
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
    fun `restart tears down previous session and establishes a fresh one without stopSelf`() = runTest {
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
    fun `stop tears down active session and calls stopSelf with stopStartId`() = runTest {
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
    fun `stop while already disconnected calls stopSelf immediately`() = runTest {
        val h = Harness(this)

        h.stateMachine.enqueueStop(stopStartId = 9)
        advanceUntilIdle()

        assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
        assertEquals(listOf(9), h.stopSelfStartIds)
    }

    @Test
    fun `start rolls back to Disconnected and sets lastError on each failure point`() = runTest {
        // 1. initCore failure
        run {
            val h = Harness(this).apply {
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

        // 6. startTun returns INVALID_TUN_SESSION_TOKEN
        run {
            val h = Harness(this).apply { tunTokenToReturn = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN }
            h.stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 6)
            advanceUntilIdle()
            assertEquals(ConnectionStatus.Disconnected, h.stateMachine.state.value)
            assertEquals("启动内核 TUN 隧道失败", h.stateMachine.lastError.value)
            assertEquals(1, h.closeInterfaceCalls)
            assertEquals(listOf(6), h.stopSelfStartIds)
        }
    }

    @Test
    fun `stop during in-flight start cancels start and transitions cleanly without error`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = Harness(this).apply {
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
            addDisallowed = { disallowed.add(it); true },
            addAllowed = { false }
        )
        assertTrue(allowed.isEmpty())
        assertEquals(listOf(selfPkg), disallowed)

        // PROXY_SELECTED with partial success -> keeps allowed without falling back to disallow
        disallowed.clear()
        val partialPlan = resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, setOf("com.missing", "com.ok"), selfPkg)
        applyPerAppProxyPlan(
            plan = partialPlan,
            addDisallowed = { disallowed.add(it); true },
            addAllowed = { pkg ->
                if (pkg == "com.missing") {
                    false
                } else {
                    allowed.add(pkg)
                    true
                }
            }
        )
        assertEquals(listOf("com.ok"), allowed)
        assertTrue(disallowed.isEmpty())
    }

    @Test
    fun `computeTrafficSnapshotUpdate handles baseline reset monotonic accumulation and 25-point history cap`() {
        val initialHistory = List(25) { TrafficStats(0L, 0L) }
        val step1 = computeTrafficSnapshotUpdate(
            prevSession = TrafficStats(),
            prevTotal = TrafficStats(up = 1000L, down = 2000L),
            prevSpeedHistory = initialHistory,
            baselineUp = 0L,
            baselineDown = 0L,
            instantSpeed = TrafficStats(up = 10L, down = 20L),
            includeInstantSpeed = true,
            coreTotalUp = 100L,
            coreTotalDown = 200L
        )
        assertEquals(TrafficStats(up = 100L, down = 200L), step1.nextSessionTraffic)
        assertEquals(TrafficStats(up = 1100L, down = 2200L), step1.nextTotalTraffic)
        assertTrue(step1.trafficChanged)
        assertEquals(25, step1.nextSpeedHistory.size)
        assertEquals(TrafficStats(up = 10L, down = 20L), step1.nextSpeedHistory.last())

        // Core counter reset (coreTotal < baseline): baseline resets to 0 without losing accumulated session traffic
        val step2 = computeTrafficSnapshotUpdate(
            prevSession = step1.nextSessionTraffic,
            prevTotal = step1.nextTotalTraffic,
            prevSpeedHistory = step1.nextSpeedHistory,
            baselineUp = 500L,
            baselineDown = 600L,
            instantSpeed = TrafficStats(up = 5L, down = 15L),
            includeInstantSpeed = true,
            coreTotalUp = 40L,
            coreTotalDown = 80L
        )
        assertEquals(0L, step2.nextBaselineUp)
        assertEquals(0L, step2.nextBaselineDown)
        assertEquals(TrafficStats(up = 105L, down = 215L), step2.nextSessionTraffic)
        assertEquals(TrafficStats(up = 1105L, down = 2215L), step2.nextTotalTraffic)
        assertEquals(25, step2.nextSpeedHistory.size)
        assertEquals(TrafficStats(up = 5L, down = 15L), step2.nextSpeedHistory.last())
    }
}
