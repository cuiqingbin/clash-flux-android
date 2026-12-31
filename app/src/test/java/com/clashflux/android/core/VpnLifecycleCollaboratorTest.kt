package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
class VpnLifecycleCollaboratorTest {
    @Test
    fun `onUnhandledStartCommand self-stops when idle and skips stop when transition is active or connected`() =
        runTest {
            val stopSelfIds = Collections.synchronizedList(mutableListOf<Int>())
            var removeForegroundCalls = 0
            val initGate = CompletableDeferred<Unit>()

            val stateMachine =
                VpnTransitionStateMachine(
                    scope = this,
                    serviceCallbacks =
                        object : VpnServiceCallbacks {
                            override fun removeForegroundNotification() {
                                removeForegroundCalls++
                            }

                            override fun stopSelf(startId: Int) {
                                stopSelfIds.add(startId)
                            }
                        },
                    coreTunBridge =
                        object : VpnCoreTunBridge {
                            override suspend fun initCore(): Boolean {
                                initGate.await()
                                return true
                            }

                            override suspend fun resolveProfile(): Pair<String?, String> = "p1" to "/tmp/p1.yaml"

                            override fun duplicateTunFd(): Int = 101

                            override fun startTun(tunFd: Int): Long = 7L
                        },
                )

            // 1. Idle (Disconnected, no active transition job) -> self-stops with provided startId
            stateMachine.onUnhandledStartCommand(startId = 11)
            assertEquals(listOf(11), stopSelfIds)
            assertEquals(0, removeForegroundCalls)

            // 2. Active transition job in-flight -> protected from self-stop
            assertTrue(stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 12))
            stateMachine.onUnhandledStartCommand(startId = 13)
            assertEquals(listOf(11), stopSelfIds)
            assertEquals(13, stateMachine.latestStartId)

            // 3. Connected -> protected from self-stop
            initGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(ConnectionStatus.Connected, stateMachine.state.value)

            stateMachine.onUnhandledStartCommand(startId = 14)
            assertEquals(listOf(11), stopSelfIds)
            assertEquals(0, removeForegroundCalls)
        }

    @Test
    fun `cancellation right after duplicateTunFd closes detached fd and skips startTun`() =
        runTest {
            val closedDetachedFds = Collections.synchronizedList(mutableListOf<Int>())
            var startTunCalls = 0
            var closeVpnInterfaceCalls = 0
            lateinit var stateMachine: VpnTransitionStateMachine

            stateMachine =
                VpnTransitionStateMachine(
                    scope = this,
                    coreTunBridge =
                        object : VpnCoreTunBridge {
                            override suspend fun resolveProfile(): Pair<String?, String> = "p1" to "/tmp/p1.yaml"

                            override fun duplicateTunFd(): Int {
                                // Supersede/cancel transition immediately after duplicating FD, before ensureStartCanProceed
                                stateMachine.enqueueStop(stopStartId = 22)
                                return 77
                            }

                            override fun startTun(tunFd: Int): Long {
                                startTunCalls++
                                return 55L
                            }

                            override fun closeDetachedTunFd(tunFd: Int) {
                                closedDetachedFds.add(tunFd)
                            }

                            override fun closeVpnInterface() {
                                closeVpnInterfaceCalls++
                            }
                        },
                )

            assertTrue(stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 21))
            advanceUntilIdle()

            assertEquals(listOf(77), closedDetachedFds)
            assertEquals(0, startTunCalls)
            assertTrue(closeVpnInterfaceCalls >= 1)
            assertEquals(ConnectionStatus.Disconnected, stateMachine.state.value)
        }

    @Test
    fun `non-cancellation exception in startLocked logs error reports failure and rolls back resources`() =
        runTest {
            val loggedErrors = Collections.synchronizedList(mutableListOf<Exception>())
            val stopSelfIds = Collections.synchronizedList(mutableListOf<Int>())
            var removeForegroundCalls = 0
            var closeVpnInterfaceCalls = 0
            var unregisterMonitorsCalls = 0
            var tileUpdateCalls = 0

            val stateMachine =
                VpnTransitionStateMachine(
                    scope = this,
                    serviceCallbacks =
                        object : VpnServiceCallbacks {
                            override fun removeForegroundNotification() {
                                removeForegroundCalls++
                            }

                            override fun stopSelf(startId: Int) {
                                stopSelfIds.add(startId)
                            }

                            override fun requestTileUpdate() {
                                tileUpdateCalls++
                            }

                            override fun logStartFailure(error: Exception) {
                                loggedErrors.add(error)
                            }
                        },
                    coreTunBridge =
                        object : VpnCoreTunBridge {
                            override suspend fun resolveProfile(): Pair<String?, String> = "p1" to "/tmp/p1.yaml"

                            override fun duplicateTunFd(): Int = 88

                            override fun startTun(tunFd: Int): Long = throw IllegalStateException("tun kernel panic")

                            override fun closeVpnInterface() {
                                closeVpnInterfaceCalls++
                            }
                        },
                    monitorCallbacks =
                        object : VpnMonitorCallbacks {
                            override fun unregisterMonitors(clearGlobalState: Boolean) {
                                unregisterMonitorsCalls++
                            }
                        },
                )

            assertTrue(stateMachine.enqueueStartOrRestart(restartExisting = false, startId = 31))
            advanceUntilIdle()

            assertEquals(1, loggedErrors.size)
            assertEquals("tun kernel panic", loggedErrors.single().message)
            assertEquals("启动失败: tun kernel panic", stateMachine.lastError.value)
            assertEquals(ConnectionStatus.Disconnected, stateMachine.state.value)
            assertFalse(stateMachine.hasVpnInterface)
            assertEquals(1, closeVpnInterfaceCalls)
            assertEquals(1, unregisterMonitorsCalls)
            assertEquals(1, removeForegroundCalls)
            assertEquals(listOf(31), stopSelfIds)
            assertTrue(tileUpdateCalls >= 1)
        }

    @Test
    fun `resolvePerAppProxyPlan applyPerAppProxyPlan and computeTrafficSnapshotUpdate handle core edge cases`() {
        val allowPlan =
            resolvePerAppProxyPlan(
                mode = PerAppMode.PROXY_SELECTED,
                selectedPackages = setOf("com.app.self", "com.app.a", "com.app.b"),
                selfPackageName = "com.app.self",
            )
        assertTrue(allowPlan is PerAppProxyPlan.AllowPackagesWithFallback)

        val disallowed = mutableListOf<String>()
        applyPerAppProxyPlan(
            plan = allowPlan,
            addDisallowed = { pkg ->
                disallowed.add(pkg)
                true
            },
            addAllowed = { false }, // all allowed fail -> fallback to disallow self
        )
        assertEquals(listOf("com.app.self"), disallowed)

        // Core counter reset (coreTotal < baseline) resets effective baseline to 0 and keeps history capped at 25
        val history = List(25) { TrafficStats(it.toLong(), it.toLong()) }
        val update =
            computeTrafficSnapshotUpdate(
                prevSession = TrafficStats(up = 500L, down = 1000L),
                prevTotal = TrafficStats(up = 5000L, down = 10000L),
                prevSpeedHistory = history,
                baselineUp = 2000L,
                baselineDown = 3000L,
                instantSpeed = TrafficStats(up = 100L, down = 200L),
                includeInstantSpeed = true,
                coreTotalUp = 150L,
                coreTotalDown = 300L,
            )
        assertEquals(0L, update.nextBaselineUp)
        assertEquals(0L, update.nextBaselineDown)
        assertEquals(TrafficStats(up = 600L, down = 1200L), update.nextSessionTraffic)
        assertEquals(TrafficStats(up = 5100L, down = 10200L), update.nextTotalTraffic)
        assertTrue(update.trafficChanged)
        assertEquals(25, update.nextSpeedHistory.size)
        assertEquals(TrafficStats(up = 100L, down = 200L), update.nextSpeedHistory.last())
    }
}
