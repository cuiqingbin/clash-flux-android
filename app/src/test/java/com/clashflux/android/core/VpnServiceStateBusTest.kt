package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VpnServiceStateBusTest {
    @Before
    fun setUp() {
        VpnServiceStateBus.resetForTesting()
    }

    @After
    fun tearDown() {
        VpnServiceStateBus.resetForTesting()
    }

    @Test
    fun `updateServiceState keeps serviceState and isRunning synchronized`() {
        assertEquals(ConnectionStatus.Disconnected, VpnServiceStateBus.serviceState.value)
        assertFalse(VpnServiceStateBus.isRunning.value)

        VpnServiceStateBus.updateServiceState(ConnectionStatus.Connecting)
        assertEquals(ConnectionStatus.Connecting, VpnServiceStateBus.serviceState.value)
        assertFalse(VpnServiceStateBus.isRunning.value)

        VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
        assertEquals(ConnectionStatus.Connected, VpnServiceStateBus.serviceState.value)
        assertTrue(VpnServiceStateBus.isRunning.value)

        VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnecting)
        assertFalse(VpnServiceStateBus.isRunning.value)
    }

    @Test
    fun `service instance ownership rejects stale instance destruction`() {
        val firstId = VpnServiceStateBus.allocateServiceInstanceId()
        val secondId = VpnServiceStateBus.allocateServiceInstanceId()
        assertTrue(secondId > firstId)

        VpnServiceStateBus.markInstanceCreated(firstId)
        assertTrue(VpnServiceStateBus.hasActiveServiceInstance)
        assertTrue(VpnServiceStateBus.isServiceInstanceActive(firstId))

        VpnServiceStateBus.markInstanceCreated(secondId)
        assertFalse(VpnServiceStateBus.isServiceInstanceActive(firstId))
        assertTrue(VpnServiceStateBus.isServiceInstanceActive(secondId))

        // Destroying stale first instance must NOT clear active flag for second instance
        VpnServiceStateBus.markInstanceDestroyedIfActive(firstId)
        assertTrue(VpnServiceStateBus.hasActiveServiceInstance)

        // Destroying active second instance clears active flag
        VpnServiceStateBus.markInstanceDestroyedIfActive(secondId)
        assertFalse(VpnServiceStateBus.hasActiveServiceInstance)
    }

    @Test
    fun `error route snapshot and counter resets behave consistently`() {
        VpnServiceStateBus.setLastError("VPN error")
        assertEquals("VPN error", VpnServiceStateBus.lastError.value)
        VpnServiceStateBus.clearLastError()
        assertNull(VpnServiceStateBus.lastError.value)

        val snapshot =
            VpnRouteSnapshot(
                perAppMode = PerAppMode.BYPASS_SELECTED,
                perAppPackages = setOf("com.example"),
                ipv6Enabled = true,
                bypassLan = false,
            )
        VpnServiceStateBus.setAppliedRouteSnapshot(snapshot)
        assertEquals(snapshot, VpnServiceStateBus.appliedRouteSnapshot.value)

        VpnServiceStateBus.resetSessionCounters(baseUp = 10L, baseDown = 20L, connectedAtElapsedMs = 9_999L)
        assertEquals(10L, VpnServiceStateBus.sessionBaselineUp)
        assertEquals(20L, VpnServiceStateBus.sessionBaselineDown)
        assertEquals(9_999L, VpnServiceStateBus.connectedAtRealtime)
        assertEquals(TrafficStats(0, 0), VpnServiceStateBus.sessionTraffic.value)

        VpnServiceStateBus.updateCurrentSpeed(TrafficStats(123, 456))
        VpnServiceStateBus.updateConnectedDurationSeconds(42L)
        VpnServiceStateBus.resetDisconnectCounters()
        assertEquals(TrafficStats(0, 0), VpnServiceStateBus.currentSpeed.value)
        assertEquals(0L, VpnServiceStateBus.connectedDurationSeconds.value)
    }

    @Test
    fun `ensureTotalTrafficLoadedWith merges historical values with concurrent updates and runs once`() {
        // Simulate traffic sampled before background SharedPreferences load finishes
        VpnServiceStateBus.updateTotalTraffic(TrafficStats(up = 50L, down = 120L))

        var loadCalls = 0
        VpnServiceStateBus.ensureTotalTrafficLoadedWith {
            loadCalls++
            1_000L to 2_000L
        }
        assertEquals(1, loadCalls)
        assertEquals(TrafficStats(up = 1_050L, down = 2_120L), VpnServiceStateBus.totalTraffic.value)

        // Subsequent calls are no-ops and do not double-count historical traffic
        VpnServiceStateBus.ensureTotalTrafficLoadedWith {
            loadCalls++
            9_999L to 9_999L
        }
        assertEquals(1, loadCalls)
        assertEquals(TrafficStats(up = 1_050L, down = 2_120L), VpnServiceStateBus.totalTraffic.value)
    }

    @Test
    fun `tileSyncVersion increments on repeated Disconnected updates and notifyTileStateSync and resets to zero`() {
        assertEquals(0L, VpnServiceStateBus.tileSyncVersion.value)

        // 重复写入相同 Disconnected 状态仍递增同步版本号，避免被 StateFlow 去重
        VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
        assertEquals(1L, VpnServiceStateBus.tileSyncVersion.value)
        assertEquals(ConnectionStatus.Disconnected, VpnServiceStateBus.serviceState.value)

        VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
        assertEquals(2L, VpnServiceStateBus.tileSyncVersion.value)

        VpnServiceStateBus.notifyTileStateSync()
        assertEquals(3L, VpnServiceStateBus.tileSyncVersion.value)

        VpnServiceStateBus.resetForTesting()
        assertEquals(0L, VpnServiceStateBus.tileSyncVersion.value)
    }
}
