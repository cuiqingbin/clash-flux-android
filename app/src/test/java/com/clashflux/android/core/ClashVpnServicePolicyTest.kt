package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ClashVpnServicePolicyTest {

    @Test
    fun shouldIgnoreDuplicateStart_allowsReconnectDuringStoppingTransition() {
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Disconnecting,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
                hasActiveTransitionJob = true
            )
        )
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connecting,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
                hasActiveTransitionJob = true
            )
        )
    }

    @Test
    fun shouldIgnoreDuplicateStart_suppressesDuplicateWhenConnectedOrStarting() {
        assertTrue(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connected,
                activeTransitionKind = null,
                hasActiveTransitionJob = false
            )
        )
        assertTrue(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connecting,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
                hasActiveTransitionJob = true
            )
        )
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = true,
                state = ConnectionStatus.Connected,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
                hasActiveTransitionJob = true
            )
        )
    }

    @Test
    fun shouldPersistTraffic_throttlesPeriodicWritesUntilIntervalOrForceFlush() {
        assertFalse(
            ClashVpnService.shouldPersistTraffic(
                dirty = false,
                elapsedSinceLastPersistMs = 60_000L,
                forceFlush = true
            )
        )
        assertFalse(
            ClashVpnService.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = 5_000L,
                forceFlush = false
            )
        )
        assertTrue(
            ClashVpnService.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = ClashVpnService.TRAFFIC_PERSIST_INTERVAL_MS,
                forceFlush = false
            )
        )
        assertTrue(
            ClashVpnService.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = 500L,
                forceFlush = true
            )
        )
    }

    @Test
    fun shouldDispatchStopIntent_respectsActiveInstanceOrNonDisconnectedState() {
        assertFalse(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Disconnected,
                hasActiveInstance = false
            )
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Disconnected,
                hasActiveInstance = true
            )
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Connecting,
                hasActiveInstance = false
            )
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Connected,
                hasActiveInstance = false
            )
        )
    }

    @Test
    fun hasPendingRouteRestart_detectsSnapshotDriftOnlyWhenConnected() {
        val settings = AppSettings(
            perAppMode = PerAppMode.ALL,
            perAppPackages = emptySet(),
            ipv6Enabled = false,
            bypassLan = true
        )
        val matchingSnapshot = VpnRouteSnapshot(
            perAppMode = PerAppMode.ALL,
            perAppPackages = emptySet(),
            ipv6Enabled = false,
            bypassLan = true
        )

        assertFalse(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Disconnected,
                snapshot = matchingSnapshot,
                settings = settings.copy(ipv6Enabled = true)
            )
        )
        assertFalse(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Connected,
                snapshot = null,
                settings = settings.copy(ipv6Enabled = true)
            )
        )
        assertFalse(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Connected,
                snapshot = matchingSnapshot,
                settings = settings
            )
        )
        assertTrue(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Connected,
                snapshot = matchingSnapshot,
                settings = settings.copy(ipv6Enabled = true)
            )
        )
        assertTrue(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Connected,
                snapshot = matchingSnapshot,
                settings = settings.copy(bypassLan = false)
            )
        )
        assertTrue(
            ClashVpnService.hasPendingRouteRestart(
                state = ConnectionStatus.Connected,
                snapshot = matchingSnapshot,
                settings = settings.copy(perAppMode = PerAppMode.BYPASS_SELECTED)
            )
        )
    }

    @Test
    fun clashTileService_canStartTileProfileCheck_blocksDoubleTapAndActiveStates() {
        assertTrue(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnected,
                checkInFlight = false
            )
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnected,
                checkInFlight = true
            )
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Connecting,
                checkInFlight = false
            )
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Connected,
                checkInFlight = false
            )
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnecting,
                checkInFlight = false
            )
        )
    }

    @Test
    fun sanitizeUnderlyingDnsServers_filtersTunLinkLocalFormatsPort53AndRespectsIpv6Setting() {
        val mixed = listOf(
            "172.19.0.2",
            "fdfe:dcba:9876::2",
            "fe80::1%wlan0",
            "2409:8000::1%rmnet_data0",
            "223.5.5.5",
            "223.5.5.5:53",
            "119.29.29.29"
        )
        org.junit.Assert.assertEquals(
            listOf("223.5.5.5:53", "119.29.29.29:53"),
            ClashVpnService.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = false)
        )
        org.junit.Assert.assertEquals(
            listOf("[2409:8000::1]:53", "223.5.5.5:53", "119.29.29.29:53"),
            ClashVpnService.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = true)
        )
        // IPv6-only cellular DNS still preserved as fallback when no IPv4 DNS exists
        org.junit.Assert.assertEquals(
            listOf("[2409:8000::1]:53"),
            ClashVpnService.sanitizeUnderlyingDnsServers(listOf("[2409:8000::1%rmnet0]:53"), ipv6Enabled = false)
        )
    }

    @Test
    fun tunMtuAndUnderlyingNetworkManagement_matchClashMetaForAndroid() {
        org.junit.Assert.assertEquals(9000, ClashVpnService.TUN_MTU)
        assertTrue(ClashVpnService.shouldManageUnderlyingNetworksExplicitly(sdkInt = 26))
        assertTrue(ClashVpnService.shouldManageUnderlyingNetworksExplicitly(sdkInt = 28))
        assertFalse(ClashVpnService.shouldManageUnderlyingNetworksExplicitly(sdkInt = 29))
        assertFalse(ClashVpnService.shouldManageUnderlyingNetworksExplicitly(sdkInt = 35))
    }

    @Test
    fun underlyingNetworkPolicies_dedupDnsProtectActiveNetworkAndRequireValidatedSwitch() {
        assertFalse(ClashVpnService.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), listOf("223.5.5.5:53")))
        assertFalse(ClashVpnService.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), emptyList()))
        assertTrue(ClashVpnService.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), listOf("119.29.29.29:53")))

        assertFalse(ClashVpnService.shouldClearUnderlyingNetwork(currentHandle = 100L, lostHandle = 200L))
        assertFalse(ClashVpnService.shouldClearUnderlyingNetwork(currentHandle = null, lostHandle = 200L))
        assertTrue(ClashVpnService.shouldClearUnderlyingNetwork(currentHandle = 100L, lostHandle = 100L))

        assertFalse(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = false,
                isValidated = true,
                hasExistingDifferentNetwork = false
            )
        )
        assertFalse(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true
            )
        )
        assertTrue(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = true,
                hasExistingDifferentNetwork = true
            )
        )
    }

    @Test
    fun schedulePackageSync_dispatchesAsynchronouslyCoalescesBroadcastsAndCancelsOnTeardown() = runTest {
        var syncRuns = 0

        // Startup dispatch with delayMs = 0L must not block caller synchronously
        val startupJob = ClashVpnService.schedulePackageSync(
            scope = this,
            previousJob = null,
            delayMs = 0L
        ) {
            syncRuns++
        }
        assertEquals(0, syncRuns)
        runCurrent()
        assertEquals(1, syncRuns)
        assertTrue(startupJob.isCompleted)

        // Rapid package broadcasts coalesce into a single sync after debounce window
        var activeJob = ClashVpnService.schedulePackageSync(
            scope = this,
            previousJob = startupJob,
            delayMs = ClashVpnService.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS
        ) {
            syncRuns++
        }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, syncRuns)

        activeJob = ClashVpnService.schedulePackageSync(
            scope = this,
            previousJob = activeJob,
            delayMs = ClashVpnService.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS
        ) {
            syncRuns++
        }
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(1, syncRuns)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, syncRuns)

        // Cancellation during teardown prevents pending sync from running
        val teardownJob = ClashVpnService.schedulePackageSync(
            scope = this,
            previousJob = activeJob,
            delayMs = ClashVpnService.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS
        ) {
            syncRuns++
        }
        teardownJob.cancel()
        advanceTimeBy(ClashVpnService.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS + 500L)
        runCurrent()
        assertEquals(2, syncRuns)
    }
}
