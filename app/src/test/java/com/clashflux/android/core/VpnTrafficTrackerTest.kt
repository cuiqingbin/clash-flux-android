package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnTrafficTrackerTest {

    @Before
    fun setUp() {
        VpnServiceStateBus.resetForTesting()
    }

    @After
    fun tearDown() {
        VpnServiceStateBus.resetForTesting()
    }

    @Test
    fun `syncTrafficSnapshot updates state bus and throttles persistence until interval or forceFlush`() {
        var nowMs = 1_000L
        var instantSpeed = 100L to 200L
        var coreTotal = 500L to 1_000L
        val persisted = mutableListOf<TrafficStats>()

        VpnServiceStateBus.resetSessionCounters(baseUp = 0L, baseDown = 0L, connectedAtElapsedMs = 1_000L)
        VpnServiceStateBus.updateTotalTraffic(TrafficStats(up = 10_000L, down = 20_000L))

        val tracker = VpnTrafficTracker(
            elapsedRealtimeMs = { nowMs },
            queryTraffic = { instantSpeed },
            queryTotalTraffic = { coreTotal },
            persistTraffic = { persisted.add(it) }
        )

        // Advance 5s (< 20s persist interval): traffic updates in memory but does NOT persist yet
        nowMs = 6_000L
        val lastPersist1 = tracker.syncTrafficSnapshot(
            includeInstantSpeed = true,
            forceFlush = false,
            lastPersistElapsedMs = 1_000L
        )
        assertEquals(1_000L, lastPersist1)
        assertEquals(5L, VpnServiceStateBus.connectedDurationSeconds.value)
        assertEquals(TrafficStats(100L, 200L), VpnServiceStateBus.currentSpeed.value)
        assertEquals(TrafficStats(500L, 1_000L), VpnServiceStateBus.sessionTraffic.value)
        assertEquals(TrafficStats(10_500L, 21_000L), VpnServiceStateBus.totalTraffic.value)
        assertTrue(persisted.isEmpty())

        // Advance to 21_000L (elapsed == 20_000L): triggers throttled persist
        nowMs = 21_000L
        coreTotal = 700L to 1_500L
        val lastPersist2 = tracker.syncTrafficSnapshot(
            includeInstantSpeed = true,
            forceFlush = false,
            lastPersistElapsedMs = lastPersist1
        )
        assertEquals(21_000L, lastPersist2)
        assertEquals(listOf(TrafficStats(10_700L, 21_500L)), persisted)

        // Dirty again with forceFlush = true persists immediately regardless of interval
        nowMs = 22_000L
        coreTotal = 900L to 1_800L
        val lastPersist3 = tracker.syncTrafficSnapshot(
            includeInstantSpeed = false,
            forceFlush = true,
            lastPersistElapsedMs = lastPersist2
        )
        assertEquals(22_000L, lastPersist3)
        assertEquals(2, persisted.size)
        assertEquals(TrafficStats(10_900L, 21_800L), persisted.last())
    }

    @Test
    fun `startTicker gates polling on connection screen interactive and subscribers and flushes on pause`() = runTest {
        var nowMs = 1_000L
        var trafficQueryCount = 0
        var coreTotalUp = 100L
        val persisted = mutableListOf<TrafficStats>()

        VpnServiceStateBus.resetSessionCounters(baseUp = 0L, baseDown = 0L, connectedAtElapsedMs = 1_000L)
        VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)

        val tracker = VpnTrafficTracker(
            elapsedRealtimeMs = { nowMs },
            queryTraffic = {
                trafficQueryCount++
                10L to 20L
            },
            queryTotalTraffic = {
                coreTotalUp += 50L
                coreTotalUp to 0L
            },
            persistTraffic = { persisted.add(it) }
        )

        val screenInteractive = MutableStateFlow(true)
        val hasSubscribers = MutableStateFlow(false)

        tracker.startTicker(
            scope = this,
            isScreenInteractiveFlow = screenInteractive,
            hasUiSubscribersFlow = hasSubscribers,
            pollIntervalMs = 1_000L
        )
        runCurrent()
        // Without UI subscribers, instant traffic polling must not run
        assertEquals(0, trafficQueryCount)
        // Initial non-polling Connected flush persists dirty traffic
        assertEquals(1, persisted.size)

        // Enable subscribers -> polling starts after 1s ticks
        hasSubscribers.value = true
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, trafficQueryCount)

        // Screen turns off -> polling stops and forces a flush of accumulated traffic
        screenInteractive.value = false
        runCurrent()
        val countAfterPause = trafficQueryCount
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(countAfterPause, trafficQueryCount)
        assertTrue(persisted.size >= 2)

        tracker.stopTicker()
    }
}
