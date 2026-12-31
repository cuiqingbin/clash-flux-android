package com.clashflux.android.ui.components

import com.clashflux.android.model.TrafficStats
import org.junit.Assert.assertEquals
import org.junit.Test

class VergeWaveSpeedChartMathTest {
    @Test
    fun calculatePeakSpeedBytes_handlesEmptySingleAndMultiPointHistories() {
        assertEquals(0L, calculatePeakSpeedBytes(emptyList()))
        assertEquals(1_024L, calculatePeakSpeedBytes(listOf(TrafficStats(up = 256L, down = 1_024L))))

        val history =
            listOf(
                TrafficStats(up = 10_000L, down = 20_000L),
                TrafficStats(up = 85_000L, down = 40_000L),
                TrafficStats(up = 15_000L, down = 60_000L),
            )
        assertEquals(85_000L, calculatePeakSpeedBytes(history))
    }

    @Test
    fun resolveChartMaxSpeed_enforcesFloorAndReturnsPeakAboveFloor() {
        // Below 32 KB/s floor -> clamped to 32 KB/s
        assertEquals(32_768f, resolveChartMaxSpeed(0L), 0.01f)
        assertEquals(32_768f, resolveChartMaxSpeed(10_000L), 0.01f)
        assertEquals(32_768f, resolveChartMaxSpeed(32_767L), 0.01f)

        // Above floor -> exact peak speed
        assertEquals(100_000f, resolveChartMaxSpeed(100_000L), 0.01f)
    }
}
