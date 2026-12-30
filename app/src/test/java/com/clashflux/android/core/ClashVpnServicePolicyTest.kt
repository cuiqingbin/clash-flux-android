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
                hasExistingDifferentNetwork = false,
                isDefaultNetworkCallback = true
            )
        )
        // Fallback NetworkRequest still prefers validated when switching away from an active network
        assertFalse(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false
            )
        )
        // Default network callback accepts non-validated default network (e.g. captive portal / China mobile)
        assertTrue(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = true
            )
        )
        assertTrue(
            ClashVpnService.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = true,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false
            )
        )
    }

    @Test
    fun shouldStopServiceAfterTeardown_guardsAgainstStaleStopOverwritingNewStart() {
        // Explicit owner token must match current token
        assertTrue(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = 5L,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.START
            )
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = 4L,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.START
            )
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = false,
                ownerToken = 5L,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP
            )
        )
        // When ownerToken is null, only stop if not superseded by a START transition
        assertTrue(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = null,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP
            )
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = null,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.START
            )
        )
    }

    @Test
    fun onStartCommandGuards_selfStopUnhandledAndIdleStopActions() {
        assertTrue(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false
            )
        )
        assertFalse(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Connected,
                hasActiveTransitionJob = false
            )
        )
        assertFalse(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = true
            )
        )

        assertTrue(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false,
                hasVpnInterface = false
            )
        )
        assertFalse(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false,
                hasVpnInterface = true
            )
        )
        assertFalse(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Connecting,
                hasActiveTransitionJob = false,
                hasVpnInterface = false
            )
        )
    }

    @Test
    fun networkCallbackGenerationAndLinkPropertiesPolicies_preventStaleUpdatesAndIpcSpam() {
        assertTrue(ClashVpnService.isCallbackGenerationActive(callbackToken = 3L, currentToken = 3L))
        assertFalse(ClashVpnService.isCallbackGenerationActive(callbackToken = 2L, currentToken = 3L))

        assertTrue(ClashVpnService.shouldNotifyDnsClearedOnLost(listOf("223.5.5.5:53")))
        assertFalse(ClashVpnService.shouldNotifyDnsClearedOnLost(emptyList()))

        assertTrue(
            ClashVpnService.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = null,
                callbackHandle = 100L
            )
        )
        assertTrue(
            ClashVpnService.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = 100L,
                callbackHandle = 200L
            )
        )
        assertFalse(
            ClashVpnService.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = 100L,
                callbackHandle = 100L
            )
        )

        assertTrue(ClashVpnService.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = true))
        assertFalse(ClashVpnService.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = false, isNotVpn = true))
        assertFalse(ClashVpnService.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = false))
    }

    @Test
    fun serviceInstanceIdentityAndTunFdDuplication_enforceSingleOwnership() {
        assertTrue(ClashVpnService.isServiceInstanceActive(instanceId = 2L, currentActiveId = 2L))
        assertFalse(ClashVpnService.isServiceInstanceActive(instanceId = 1L, currentActiveId = 2L))
        assertFalse(ClashVpnService.isServiceInstanceActive(instanceId = 0L, currentActiveId = 0L))

        assertEquals(42, ClashVpnService.duplicateTunFdOrNull { 42 })
        assertEquals(
            null,
            ClashVpnService.duplicateTunFdOrNull { throw IllegalStateException("dup failed") }
        )
        assertTrue(ClashVpnService.REVOKED_PERMISSION_ERROR.isNotBlank())
    }

    @Test
    fun trafficPollingAndCoreSuspendPolicies_gateOnConnectionScreenSubscribersAndDoze() {
        assertTrue(
            ClashVpnService.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = true,
                hasUiSubscribers = true
            )
        )
        assertFalse(
            ClashVpnService.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = false,
                hasUiSubscribers = true
            )
        )
        assertFalse(
            ClashVpnService.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = true,
                hasUiSubscribers = false
            )
        )
        assertFalse(
            ClashVpnService.shouldPollTraffic(
                state = ConnectionStatus.Connecting,
                isScreenInteractive = true,
                hasUiSubscribers = true
            )
        )

        assertTrue(
            ClashVpnService.shouldSuspendCoreForPowerState(
                isVpnConnected = true,
                isDeviceIdleMode = true
            )
        )
        assertFalse(
            ClashVpnService.shouldSuspendCoreForPowerState(
                isVpnConnected = true,
                isDeviceIdleMode = false
            )
        )
        assertFalse(
            ClashVpnService.shouldSuspendCoreForPowerState(
                isVpnConnected = false,
                isDeviceIdleMode = true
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
