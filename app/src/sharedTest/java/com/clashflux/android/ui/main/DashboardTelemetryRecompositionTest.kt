package com.clashflux.android.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import com.clashflux.android.ui.dashboard.TrafficTelemetryCard
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DashboardTelemetryRecompositionTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun trafficTelemetryCard_doesNotRecomposeOuterContainerOn1HzFlowTicks() {
        val currentSpeedFlow = MutableStateFlow(TrafficStats(up = 1024L, down = 2048L))
        val sessionTrafficFlow = MutableStateFlow(TrafficStats(up = 1024L * 10L, down = 1024L * 20L))
        val totalTrafficFlow = MutableStateFlow(TrafficStats(up = 1024L * 100L, down = 1024L * 200L))
        val speedHistoryFlow =
            MutableStateFlow(
                listOf(
                    TrafficStats(up = 512L, down = 1024L),
                    TrafficStats(up = 1024L, down = 2048L),
                ),
            )
        var outerRecompositions = 0

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    SideEffect { outerRecompositions++ }
                    TrafficTelemetryCard(
                        currentSpeedFlow = currentSpeedFlow,
                        sessionTrafficFlow = sessionTrafficFlow,
                        totalTrafficFlow = totalTrafficFlow,
                        speedHistoryFlow = speedHistoryFlow,
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        val initialCount = outerRecompositions

        // Simulate multiple 1Hz telemetry ticks
        for (tick in 1..5) {
            val downSpeed = (tick + 2) * 1024L
            val upSpeed = (tick + 1) * 1024L
            currentSpeedFlow.value = TrafficStats(up = upSpeed, down = downSpeed)
            sessionTrafficFlow.value =
                TrafficStats(
                    up = 1024L * (10L + tick),
                    down = 1024L * (20L + tick * 2L),
                )
            totalTrafficFlow.value =
                TrafficStats(
                    up = 1024L * (100L + tick),
                    down = 1024L * (200L + tick * 2L),
                )
            speedHistoryFlow.value = speedHistoryFlow.value + TrafficStats(up = upSpeed, down = downSpeed)
            composeTestRule.waitForIdle()
        }

        assertEquals(
            "Outer container must not recompose during 1Hz telemetry updates",
            initialCount,
            outerRecompositions,
        )
        composeTestRule.onNodeWithText("7.0 KB/s").assertIsDisplayed()
        composeTestRule.onNodeWithText("峰值 7.0 KB/s", substring = true).assertIsDisplayed()
    }

    @Test
    fun vergeWaveSpeedChart_updatesSemanticsWithoutRecomposingOuterHostAndKeepsStaticLegend() {
        val speedHistoryFlow =
            MutableStateFlow(
                listOf(
                    TrafficStats(up = 1024L, down = 2048L),
                    TrafficStats(up = 2048L, down = 4096L),
                ),
            )
        var hostRecompositions = 0

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    SideEffect { hostRecompositions++ }
                    VergeWaveSpeedChart(speedHistoryFlow = speedHistoryFlow)
                }
            }
        }

        composeTestRule.waitForIdle()
        val initialCount = hostRecompositions
        composeTestRule.onNodeWithText("下行（实线）").assertIsDisplayed()
        composeTestRule.onNodeWithText("上行（虚线）").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("4.0 KB/s", substring = true).assertExists()

        // Push new 1Hz history points
        speedHistoryFlow.value = speedHistoryFlow.value + TrafficStats(up = 4096L, down = 8192L)
        composeTestRule.waitForIdle()

        assertEquals(
            "Chart host must not recompose when speedHistoryFlow emits",
            initialCount,
            hostRecompositions,
        )
        composeTestRule.onNodeWithContentDescription("8.0 KB/s", substring = true).assertExists()
        composeTestRule.onNodeWithText("下行（实线）").assertIsDisplayed()
        composeTestRule.onNodeWithText("上行（虚线）").assertIsDisplayed()
    }

    @Test
    fun trafficTelemetryCard_respectsPausedSnapshotAndFallsBackToLiveFlowWhenSnapshotNull() {
        val currentSpeedFlow = MutableStateFlow(TrafficStats(up = 1024L, down = 2048L))
        val sessionTrafficFlow = MutableStateFlow(TrafficStats(up = 1024L, down = 2048L))
        val totalTrafficFlow = MutableStateFlow(TrafficStats(up = 2048L, down = 4096L))
        val speedHistoryFlow = MutableStateFlow(listOf(TrafficStats(up = 1024L, down = 2048L)))

        val frozenSnapshot =
            TelemetrySnapshot(
                currentSpeed = TrafficStats(up = 512L, down = 1024L),
                sessionTraffic = TrafficStats(up = 512L, down = 1024L),
                totalTraffic = TrafficStats(up = 1024L, down = 2048L),
                speedHistory = listOf(TrafficStats(up = 512L, down = 1024L)),
            )

        var paused by mutableStateOf(true)
        var snapshot by mutableStateOf<TelemetrySnapshot?>(frozenSnapshot)

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                TrafficTelemetryCard(
                    currentSpeedFlow = currentSpeedFlow,
                    sessionTrafficFlow = sessionTrafficFlow,
                    totalTrafficFlow = totalTrafficFlow,
                    speedHistoryFlow = speedHistoryFlow,
                    isTelemetryPaused = paused,
                    pausedTelemetrySnapshot = snapshot,
                    onToggleTelemetryPaused = {},
                )
            }
        }

        composeTestRule.waitForIdle()
        // While paused with snapshot, live flow updates do not overwrite frozen values
        currentSpeedFlow.value = TrafficStats(up = 9L * 1024L, down = 16L * 1024L)
        speedHistoryFlow.value = listOf(TrafficStats(up = 9L * 1024L, down = 16L * 1024L))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("峰值 1.0 KB/s", substring = true).assertIsDisplayed()

        // When paused with null snapshot, leaf composables fall back to live flows
        snapshot = null
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("峰值 16.0 KB/s", substring = true).assertIsDisplayed()
    }
}
