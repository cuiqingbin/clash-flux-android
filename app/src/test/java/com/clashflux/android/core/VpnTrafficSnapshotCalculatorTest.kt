package com.clashflux.android.core

import com.clashflux.android.model.TrafficStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnTrafficSnapshotCalculatorTest {
    @Test
    fun `computeTrafficSnapshotUpdate advances session total and caps speed history at 25`() {
        val prevHistory = List(25) { i -> TrafficStats(up = i.toLong(), down = i.toLong() * 2) }
        val instant = TrafficStats(up = 30L, down = 40L)

        val result =
            computeTrafficSnapshotUpdate(
                prevSession = TrafficStats(up = 100L, down = 200L),
                prevTotal = TrafficStats(up = 500L, down = 800L),
                prevSpeedHistory = prevHistory,
                baselineUp = 50L,
                baselineDown = 100L,
                instantSpeed = instant,
                includeInstantSpeed = true,
                coreTotalUp = 200L,
                coreTotalDown = 360L,
            )

        assertEquals(50L, result.nextBaselineUp)
        assertEquals(100L, result.nextBaselineDown)
        // coreSession=(150, 260) > prevSession+instant=(130, 240)
        assertEquals(TrafficStats(up = 150L, down = 260L), result.nextSessionTraffic)
        assertEquals(TrafficStats(up = 550L, down = 860L), result.nextTotalTraffic)
        assertTrue(result.trafficChanged)
        assertEquals(25, result.nextSpeedHistory.size)
        assertEquals(prevHistory[1], result.nextSpeedHistory.first())
        assertEquals(instant, result.nextSpeedHistory.last())
    }

    @Test
    fun `computeTrafficSnapshotUpdate resets baseline on core counter wrap while staying monotonic`() {
        val result =
            computeTrafficSnapshotUpdate(
                prevSession = TrafficStats(up = 300L, down = 400L),
                prevTotal = TrafficStats(up = 1000L, down = 2000L),
                prevSpeedHistory = listOf(TrafficStats(1L, 2L)),
                baselineUp = 500L,
                baselineDown = 600L,
                instantSpeed = TrafficStats(up = 25L, down = 10L),
                includeInstantSpeed = true,
                coreTotalUp = 100L,
                coreTotalDown = 450L,
            )

        assertEquals(0L, result.nextBaselineUp)
        assertEquals(0L, result.nextBaselineDown)
        // up 采用 prevSession+instant=325；down 采用重置后的 coreSession=450
        assertEquals(TrafficStats(up = 325L, down = 450L), result.nextSessionTraffic)
        assertEquals(TrafficStats(up = 1025L, down = 2050L), result.nextTotalTraffic)
        assertTrue(result.trafficChanged)
    }

    @Test
    fun `computeTrafficSnapshotUpdate preserves total and history when no delta or instant speed excluded`() {
        val prevHistory = listOf(TrafficStats(10L, 20L), TrafficStats(30L, 40L))
        val prevTotal = TrafficStats(up = 900L, down = 1200L)

        val result =
            computeTrafficSnapshotUpdate(
                prevSession = TrafficStats(up = 100L, down = 200L),
                prevTotal = prevTotal,
                prevSpeedHistory = prevHistory,
                baselineUp = 50L,
                baselineDown = 100L,
                instantSpeed = TrafficStats(up = 99L, down = 99L),
                includeInstantSpeed = false,
                coreTotalUp = 120L,
                coreTotalDown = 250L,
            )

        assertFalse(result.trafficChanged)
        assertEquals(TrafficStats(up = 100L, down = 200L), result.nextSessionTraffic)
        assertEquals(prevTotal, result.nextTotalTraffic)
        assertEquals(prevHistory, result.nextSpeedHistory)
    }
}
