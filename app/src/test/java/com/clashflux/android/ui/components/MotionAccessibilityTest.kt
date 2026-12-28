package com.clashflux.android.ui.components

import com.clashflux.android.ui.dashboard.HERO_PULSE_CONNECTED_DURATION_MS
import com.clashflux.android.ui.dashboard.HERO_PULSE_CONNECTING_DURATION_MS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionAccessibilityTest {

    @Test
    fun isReducedMotionScale_treatsZeroAndNegativeAsReducedMotion() {
        assertTrue(isReducedMotionScale(0f))
        assertTrue(isReducedMotionScale(-0.01f))
        assertTrue(isReducedMotionScale(-1f))
    }

    @Test
    fun isReducedMotionScale_treatsPositiveAndNaNAsNormalMotion() {
        assertFalse(isReducedMotionScale(0.01f))
        assertFalse(isReducedMotionScale(0.5f))
        assertFalse(isReducedMotionScale(1f))
        assertFalse(isReducedMotionScale(2f))
        assertFalse(isReducedMotionScale(Float.NaN))
    }

    @Test
    fun heroPulseDurations_stayWithinWcagFiveSecondLimit() {
        assertTrue(HERO_PULSE_CONNECTED_DURATION_MS in 1..5000)
        assertTrue(HERO_PULSE_CONNECTING_DURATION_MS in 1..5000)
    }
}
