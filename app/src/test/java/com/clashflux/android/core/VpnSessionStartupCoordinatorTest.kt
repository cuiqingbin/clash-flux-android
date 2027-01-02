package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VpnSessionStartupCoordinatorTest {
    private class Fixture {
        val stateStore = LocalVpnStateStore()
        val events = mutableListOf<String>()
        val aborted = mutableListOf<Triple<String, Int, Long>>()
        val cancelledTokens = mutableListOf<Long>()
        val closedDetachedFds = mutableListOf<Int>()
        val stoppedTunTokens = mutableListOf<Long>()
        val loggedErrors = mutableListOf<Exception>()

        var isActiveInstance = true
        var initCoreOk = true
        var lastCoreError: String? = null
        var profile: Pair<String?, String>? = "prof-1" to "/tmp/runtime.yaml"
        var loadConfigOk = true
        var establishTunOk = true
        var dupFd: Int? = 77
        var tunTokenToReturn = 500L
        var activeTunToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        var hasVpnInterface = false
        var cancelAtCheckIndex: Int? = null
        var checkCount = 0

        val coordinator =
            VpnSessionStartupCoordinator(
                stateStore = stateStore,
                serviceCallbacks =
                    object : VpnServiceCallbacks {
                        override fun isServiceInstanceActive(): Boolean = isActiveInstance

                        override fun markInstanceDestroyedIfActive() {
                            events.add("markDestroyed")
                        }

                        override fun updateConnectedNotification() {
                            events.add("updateConnectedNotification")
                        }

                        override fun requestTileUpdate() {
                            events.add("requestTileUpdate")
                        }

                        override fun logStartFailure(error: Exception) {
                            loggedErrors.add(error)
                        }
                    },
                coreTunBridge =
                    object : VpnCoreTunBridge {
                        override suspend fun initCore(): Boolean {
                            events.add("initCore")
                            return initCoreOk
                        }

                        override fun lastCoreError(): String? = lastCoreError

                        override fun onCoreInitialized() {
                            events.add("onCoreInitialized")
                        }

                        override suspend fun resolveProfile(): Pair<String?, String>? {
                            events.add("resolveProfile")
                            return profile
                        }

                        override suspend fun loadConfig(configPath: String): Boolean {
                            events.add("loadConfig:$configPath")
                            return loadConfigOk
                        }

                        override suspend fun onConfigLoaded(
                            profileId: String?,
                            configPath: String,
                        ) {
                            events.add("onConfigLoaded:$profileId")
                        }

                        override suspend fun establishTun(): Boolean {
                            events.add("establishTun")
                            return establishTunOk
                        }

                        override fun duplicateTunFd(): Int? {
                            events.add("duplicateTunFd")
                            return dupFd
                        }

                        override fun onDuplicateTunFdFailed() {
                            events.add("onDuplicateTunFdFailed")
                        }

                        override fun startTun(tunFd: Int): Long {
                            events.add("startTun:$tunFd")
                            return tunTokenToReturn
                        }

                        override fun closeDetachedTunFd(tunFd: Int) {
                            closedDetachedFds.add(tunFd)
                        }

                        override fun stopTun(token: Long): Boolean {
                            stoppedTunTokens.add(token)
                            return true
                        }

                        override fun closeVpnInterface() {
                            events.add("closeVpnInterface")
                        }

                        override fun suspendCore(suspend: Boolean) {
                            events.add("suspendCore:$suspend")
                        }
                    },
                monitorCallbacks =
                    object : VpnMonitorCallbacks {
                        override fun ensureTotalTrafficLoaded() {
                            events.add("ensureTotalTrafficLoaded")
                        }

                        override fun queryBaselineTraffic(): Pair<Long, Long> = 10L to 20L

                        override fun resetSessionCounters(
                            baseUp: Long,
                            baseDown: Long,
                        ) {
                            events.add("resetSessionCounters:$baseUp:$baseDown")
                        }

                        override fun registerNetworkMonitor(clearGlobalState: Boolean) {
                            events.add("registerNetworkMonitor:$clearGlobalState")
                        }

                        override fun registerPowerStateReceiver() {
                            events.add("registerPowerStateReceiver")
                        }

                        override fun applyRouteSnapshot() {
                            events.add("applyRouteSnapshot")
                        }

                        override fun syncCoreSuspend() {
                            events.add("syncCoreSuspend")
                        }

                        override fun startTrafficTicker() {
                            events.add("startTrafficTicker")
                        }

                        override fun stopTrafficTicker() {
                            events.add("stopTrafficTicker")
                        }

                        override fun syncTrafficOnTeardown() {
                            events.add("syncTrafficOnTeardown")
                        }

                        override fun persistTrafficOnTeardown() {
                            events.add("persistTrafficOnTeardown")
                        }

                        override fun unregisterMonitors(clearGlobalState: Boolean) {
                            events.add("unregisterMonitors:$clearGlobalState")
                        }

                        override fun closeCollaborators(clearGlobalState: Boolean) {
                            events.add("closeCollaborators:$clearGlobalState")
                        }

                        override fun clearAppliedRouteSnapshot() {
                            events.add("clearAppliedRouteSnapshot")
                        }

                        override fun resetDisconnectCounters() {
                            events.add("resetDisconnectCounters")
                        }
                    },
                ensureStartCanProceed = { _ ->
                    checkCount++
                    if (cancelAtCheckIndex == checkCount) {
                        throw CancellationException("superseded")
                    }
                },
                abortStartLocked = { message, startId, ownerToken ->
                    aborted.add(Triple(message, startId, ownerToken))
                },
                teardownOnCancelLocked = { ownerToken ->
                    cancelledTokens.add(ownerToken)
                },
                onVpnInterfaceEstablished = {
                    hasVpnInterface = true
                    events.add("onVpnInterfaceEstablished")
                },
                onTunSessionStarted = { token ->
                    activeTunToken = token
                    events.add("onTunSessionStarted:$token")
                },
                onSessionBaselineCaptured = { up, down ->
                    events.add("onSessionBaselineCaptured:$up:$down")
                },
                consumeActiveTunSessionToken = {
                    val token = activeTunToken
                    activeTunToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
                    token
                },
                consumeVpnInterfaceFlag = {
                    val flag = hasVpnInterface
                    hasVpnInterface = false
                    flag
                },
            )
    }

    @Test
    fun `startLocked executes three startup stages and transitions to Connected`() =
        runTest {
            val f = Fixture()
            f.coordinator.startLocked(ownerToken = 1L, startId = 10)

            assertTrue(f.aborted.isEmpty())
            assertEquals(ConnectionStatus.Connected, f.stateStore.state.value)
            assertEquals(500L, f.activeTunToken)
            assertTrue(f.hasVpnInterface)
            assertEquals(
                listOf(
                    "ensureTotalTrafficLoaded",
                    "initCore",
                    "onCoreInitialized",
                    "resolveProfile",
                    "loadConfig:/tmp/runtime.yaml",
                    "onConfigLoaded:prof-1",
                    "establishTun",
                    "onVpnInterfaceEstablished",
                    "duplicateTunFd",
                    "startTun:77",
                    "onTunSessionStarted:500",
                    "onSessionBaselineCaptured:10:20",
                    "resetSessionCounters:10:20",
                    "registerNetworkMonitor:true",
                    "registerPowerStateReceiver",
                    "applyRouteSnapshot",
                    "syncCoreSuspend",
                    "updateConnectedNotification",
                    "requestTileUpdate",
                    "startTrafficTicker",
                ),
                f.events,
            )
        }

    @Test
    fun `startLocked aborts on initCore duplicateTunFd and startTun failures`() =
        runTest {
            val initFail =
                Fixture().apply {
                    initCoreOk = false
                    lastCoreError = "so missing"
                }
            initFail.coordinator.startLocked(ownerToken = 1L, startId = 1)
            assertEquals(listOf(Triple("so missing", 1, 1L)), initFail.aborted)

            val dupFail = Fixture().apply { dupFd = null }
            dupFail.coordinator.startLocked(ownerToken = 2L, startId = 2)
            assertTrue(dupFail.events.contains("onDuplicateTunFdFailed"))
            assertEquals(listOf(Triple(ClashVpnService.DUP_FD_ERROR, 2, 2L)), dupFail.aborted)

            val startTunFail = Fixture().apply { tunTokenToReturn = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN }
            startTunFail.coordinator.startLocked(ownerToken = 3L, startId = 3)
            assertEquals(listOf(77), startTunFail.closedDetachedFds)
            assertEquals(listOf(Triple("启动内核 TUN 隧道失败", 3, 3L)), startTunFail.aborted)
        }

    @Test
    fun `startLocked closes detached fd and invokes cancel teardown when cancelled after dupFd`() =
        runTest {
            // 第 7 次 ensureStartCanProceed 位于 duplicateTunFd 之后、startTun 之前
            val f = Fixture().apply { cancelAtCheckIndex = 7 }
            try {
                f.coordinator.startLocked(ownerToken = 9L, startId = 4)
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // 预期重新抛出取消异常
            }
            assertEquals(listOf(77), f.closedDetachedFds)
            assertEquals(listOf(9L), f.cancelledTokens)
            assertTrue(f.aborted.isEmpty())
        }

    @Test
    fun `teardownResourcesLocked handles active destroy and inactive instance boundaries`() {
        val activeDestroy =
            Fixture().apply {
                stateStore.updateState(ConnectionStatus.Connected)
                activeTunToken = 88L
                hasVpnInterface = true
            }
        activeDestroy.coordinator.teardownResourcesLocked(
            targetState = ConnectionStatus.Disconnected,
            isDestroying = true,
        )
        assertEquals(ConnectionStatus.Disconnected, activeDestroy.stateStore.state.value)
        assertEquals(listOf(88L), activeDestroy.stoppedTunTokens)
        assertTrue(activeDestroy.events.contains("syncTrafficOnTeardown"))
        assertTrue(activeDestroy.events.contains("closeCollaborators:true"))
        assertTrue(activeDestroy.events.contains("markDestroyed"))
        assertTrue(activeDestroy.events.contains("clearAppliedRouteSnapshot"))
        assertTrue(activeDestroy.events.contains("closeVpnInterface"))

        // 非活跃实例不覆盖共享状态与通知，但仍释放本地 TUN 与接口
        val inactive =
            Fixture().apply {
                isActiveInstance = false
                stateStore.updateState(ConnectionStatus.Connecting)
                activeTunToken = 99L
                hasVpnInterface = true
            }
        inactive.coordinator.teardownResourcesLocked(
            targetState = ConnectionStatus.Disconnecting,
            isDestroying = false,
        )
        assertEquals(ConnectionStatus.Connecting, inactive.stateStore.state.value)
        assertEquals(listOf(99L), inactive.stoppedTunTokens)
        assertTrue(inactive.events.contains("persistTrafficOnTeardown"))
        assertTrue(inactive.events.contains("unregisterMonitors:false"))
        assertFalse(inactive.events.contains("clearAppliedRouteSnapshot"))
        assertTrue(inactive.events.contains("closeVpnInterface"))
    }
}
