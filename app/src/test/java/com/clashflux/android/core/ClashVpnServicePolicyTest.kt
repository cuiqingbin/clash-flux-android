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
    fun shouldIgnoreDuplicateStart_allowsReconnectDuringStoppingOrFailureCleanup() {
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Disconnecting,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
                hasActiveTransitionJob = true,
            ),
        )
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connecting,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
                hasActiveTransitionJob = true,
            ),
        )
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Disconnected,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
                hasActiveTransitionJob = true,
            ),
        )
    }

    @Test
    fun shouldIgnoreDuplicateStart_suppressesDuplicateWhenConnectedOrStarting() {
        assertTrue(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connected,
                activeTransitionKind = null,
                hasActiveTransitionJob = false,
            ),
        )
        assertTrue(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = false,
                state = ConnectionStatus.Connecting,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
                hasActiveTransitionJob = true,
            ),
        )
        assertFalse(
            ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = true,
                state = ConnectionStatus.Connected,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
                hasActiveTransitionJob = true,
            ),
        )
    }

    @Test
    fun shouldPersistTraffic_throttlesPeriodicWritesUntilIntervalOrForceFlush() {
        assertFalse(
            VpnTrafficTracker.shouldPersistTraffic(
                dirty = false,
                elapsedSinceLastPersistMs = 60_000L,
                forceFlush = true,
            ),
        )
        assertFalse(
            VpnTrafficTracker.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = 5_000L,
                forceFlush = false,
            ),
        )
        assertTrue(
            VpnTrafficTracker.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = VpnTrafficTracker.TRAFFIC_PERSIST_INTERVAL_MS,
                forceFlush = false,
            ),
        )
        assertTrue(
            VpnTrafficTracker.shouldPersistTraffic(
                dirty = true,
                elapsedSinceLastPersistMs = 500L,
                forceFlush = true,
            ),
        )
    }

    @Test
    fun shouldDispatchStopIntent_respectsActiveInstanceOrNonDisconnectedState() {
        assertFalse(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Disconnected,
                hasActiveInstance = false,
            ),
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Disconnected,
                hasActiveInstance = true,
            ),
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Connecting,
                hasActiveInstance = false,
            ),
        )
        assertTrue(
            ClashVpnService.shouldDispatchStopIntent(
                state = ConnectionStatus.Connected,
                hasActiveInstance = false,
            ),
        )
    }

    @Test
    fun vpnRouteSnapshot_differsFrom_detectsRouteSettingDrift() {
        val settings =
            AppSettings(
                perAppMode = PerAppMode.ALL,
                perAppPackages = emptySet(),
                ipv6Enabled = false,
                bypassLan = true,
            )
        val matchingSnapshot =
            VpnRouteSnapshot(
                perAppMode = PerAppMode.ALL,
                perAppPackages = emptySet(),
                ipv6Enabled = false,
                bypassLan = true,
            )

        assertFalse(matchingSnapshot.differsFrom(settings))
        assertTrue(matchingSnapshot.differsFrom(settings.copy(ipv6Enabled = true)))
        assertTrue(matchingSnapshot.differsFrom(settings.copy(bypassLan = false)))
        assertTrue(matchingSnapshot.differsFrom(settings.copy(perAppMode = PerAppMode.BYPASS_SELECTED)))
    }

    @Test
    fun clashTileService_canStartTileProfileCheck_blocksDoubleTapAndActiveStates() {
        assertTrue(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnected,
                checkInFlight = false,
            ),
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnected,
                checkInFlight = true,
            ),
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Connecting,
                checkInFlight = false,
            ),
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Connected,
                checkInFlight = false,
            ),
        )
        assertFalse(
            ClashTileService.canStartTileProfileCheck(
                state = ConnectionStatus.Disconnecting,
                checkInFlight = false,
            ),
        )
    }

    @Test
    fun sanitizeUnderlyingDnsServers_filtersTunLinkLocalFormatsPort53AndRespectsIpv6Setting() {
        val mixed =
            listOf(
                "172.19.0.2",
                "fdfe:dcba:9876::2",
                "fe80::1%wlan0",
                "2409:8000::1%rmnet_data0",
                "223.5.5.5",
                "223.5.5.5:53",
                "119.29.29.29",
            )
        assertEquals(
            listOf("223.5.5.5:53", "119.29.29.29:53"),
            VpnUnderlyingNetworkMonitor.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = false),
        )
        assertEquals(
            listOf("[2409:8000::1]:53", "223.5.5.5:53", "119.29.29.29:53"),
            VpnUnderlyingNetworkMonitor.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = true),
        )
        // IPv6-only cellular DNS still preserved as fallback when no IPv4 DNS exists
        assertEquals(
            listOf("[2409:8000::1]:53"),
            VpnUnderlyingNetworkMonitor.sanitizeUnderlyingDnsServers(
                listOf("[2409:8000::1%rmnet0]:53"),
                ipv6Enabled = false,
            ),
        )
    }

    @Test
    fun tunMtuAndUnderlyingNetworkManagement_matchClashMetaForAndroid() {
        assertEquals(9000, ClashVpnService.TUN_MTU)
        assertTrue(VpnUnderlyingNetworkMonitor.shouldManageUnderlyingNetworksExplicitly(sdkInt = 26))
        assertTrue(VpnUnderlyingNetworkMonitor.shouldManageUnderlyingNetworksExplicitly(sdkInt = 28))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldManageUnderlyingNetworksExplicitly(sdkInt = 29))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldManageUnderlyingNetworksExplicitly(sdkInt = 35))
    }

    @Test
    fun underlyingNetworkPolicies_dedupDnsProtectActiveNetworkAndRequireValidatedSwitch() {
        assertFalse(VpnUnderlyingNetworkMonitor.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), listOf("223.5.5.5:53")))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), emptyList()))
        assertTrue(VpnUnderlyingNetworkMonitor.shouldNotifyDnsUpdate(listOf("223.5.5.5:53"), listOf("119.29.29.29:53")))

        assertFalse(VpnUnderlyingNetworkMonitor.shouldClearUnderlyingNetwork(currentHandle = 100L, lostHandle = 200L))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldClearUnderlyingNetwork(currentHandle = null, lostHandle = 200L))
        assertTrue(VpnUnderlyingNetworkMonitor.shouldClearUnderlyingNetwork(currentHandle = 100L, lostHandle = 100L))

        assertFalse(
            VpnUnderlyingNetworkMonitor.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = false,
                isValidated = true,
                hasExistingDifferentNetwork = false,
                isDefaultNetworkCallback = true,
            ),
        )
        // Fallback NetworkRequest still prefers validated when switching away from an active network
        assertFalse(
            VpnUnderlyingNetworkMonitor.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false,
            ),
        )
        // Default network callback accepts non-validated default network (e.g. captive portal / China mobile)
        assertTrue(
            VpnUnderlyingNetworkMonitor.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = true,
            ),
        )
        assertTrue(
            VpnUnderlyingNetworkMonitor.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = true,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false,
            ),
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
                activeTransitionKind = ClashVpnService.TransitionKind.START,
            ),
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = 4L,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
            ),
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = false,
                ownerToken = 5L,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
            ),
        )
        // When ownerToken is null, only stop if not superseded by a START transition
        assertTrue(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = null,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.STOP,
            ),
        )
        assertFalse(
            ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = true,
                ownerToken = null,
                currentToken = 5L,
                activeTransitionKind = ClashVpnService.TransitionKind.START,
            ),
        )
    }

    @Test
    fun onStartCommandGuards_selfStopUnhandledAndIdleStopActions() {
        assertTrue(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false,
            ),
        )
        assertFalse(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Connected,
                hasActiveTransitionJob = false,
            ),
        )
        assertFalse(
            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = true,
            ),
        )

        assertTrue(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false,
                hasVpnInterface = false,
            ),
        )
        assertFalse(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Disconnected,
                hasActiveTransitionJob = false,
                hasVpnInterface = true,
            ),
        )
        assertFalse(
            ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = ConnectionStatus.Connecting,
                hasActiveTransitionJob = false,
                hasVpnInterface = false,
            ),
        )
    }

    @Test
    fun networkCallbackGenerationAndLinkPropertiesPolicies_preventStaleUpdatesAndIpcSpam() {
        assertTrue(VpnUnderlyingNetworkMonitor.isCallbackGenerationActive(callbackToken = 3L, currentToken = 3L))
        assertFalse(VpnUnderlyingNetworkMonitor.isCallbackGenerationActive(callbackToken = 2L, currentToken = 3L))

        assertTrue(VpnUnderlyingNetworkMonitor.shouldNotifyDnsClearedOnLost(listOf("223.5.5.5:53")))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldNotifyDnsClearedOnLost(emptyList()))

        assertTrue(
            VpnUnderlyingNetworkMonitor.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = null,
                callbackHandle = 100L,
            ),
        )
        assertTrue(
            VpnUnderlyingNetworkMonitor.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = 100L,
                callbackHandle = 200L,
            ),
        )
        assertFalse(
            VpnUnderlyingNetworkMonitor.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                currentHandle = 100L,
                callbackHandle = 100L,
            ),
        )

        assertTrue(VpnUnderlyingNetworkMonitor.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = true))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = false, isNotVpn = true))
        assertFalse(VpnUnderlyingNetworkMonitor.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = false))
    }

    @Test
    fun serviceInstanceIdentityAndTunFdDuplication_enforceSingleOwnership() {
        assertTrue(VpnServiceStateBus.isServiceInstanceActive(instanceId = 2L, currentActiveId = 2L))
        assertFalse(VpnServiceStateBus.isServiceInstanceActive(instanceId = 1L, currentActiveId = 2L))
        assertFalse(VpnServiceStateBus.isServiceInstanceActive(instanceId = 0L, currentActiveId = 0L))

        assertEquals(42, ClashVpnService.duplicateTunFdOrNull { 42 })
        assertEquals(
            null,
            ClashVpnService.duplicateTunFdOrNull { throw IllegalStateException("dup failed") },
        )
        assertTrue(ClashVpnService.REVOKED_PERMISSION_ERROR.isNotBlank())
    }

    @Test
    fun trafficPollingAndCoreSuspendPolicies_gateOnConnectionScreenSubscribersAndDoze() {
        assertTrue(
            VpnTrafficTracker.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = true,
                hasUiSubscribers = true,
            ),
        )
        assertFalse(
            VpnTrafficTracker.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = false,
                hasUiSubscribers = true,
            ),
        )
        assertFalse(
            VpnTrafficTracker.shouldPollTraffic(
                state = ConnectionStatus.Connected,
                isScreenInteractive = true,
                hasUiSubscribers = false,
            ),
        )
        assertFalse(
            VpnTrafficTracker.shouldPollTraffic(
                state = ConnectionStatus.Connecting,
                isScreenInteractive = true,
                hasUiSubscribers = true,
            ),
        )

        assertTrue(
            VpnSystemEventMonitor.shouldSuspendCoreForPowerState(
                isVpnConnected = true,
                isDeviceIdleMode = true,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSuspendCoreForPowerState(
                isVpnConnected = true,
                isDeviceIdleMode = false,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSuspendCoreForPowerState(
                isVpnConnected = false,
                isDeviceIdleMode = true,
            ),
        )
    }

    @Test
    fun schedulePackageSync_dispatchesAsynchronouslyCoalescesBroadcastsAndCancelsOnTeardown() =
        runTest {
            var syncRuns = 0

            // Startup dispatch with delayMs = 0L must not block caller synchronously
            val startupJob =
                VpnSystemEventMonitor.schedulePackageSync(
                    scope = this,
                    previousJob = null,
                    delayMs = 0L,
                ) {
                    syncRuns++
                }
            assertEquals(0, syncRuns)
            runCurrent()
            assertEquals(1, syncRuns)
            assertTrue(startupJob.isCompleted)

            // Rapid package broadcasts coalesce into a single sync after debounce window
            var activeJob =
                VpnSystemEventMonitor.schedulePackageSync(
                    scope = this,
                    previousJob = startupJob,
                    delayMs = VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS,
                ) {
                    syncRuns++
                }
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, syncRuns)

            activeJob =
                VpnSystemEventMonitor.schedulePackageSync(
                    scope = this,
                    previousJob = activeJob,
                    delayMs = VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS,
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
            val teardownJob =
                VpnSystemEventMonitor.schedulePackageSync(
                    scope = this,
                    previousJob = activeJob,
                    delayMs = VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS,
                ) {
                    syncRuns++
                }
            teardownJob.cancel()
            advanceTimeBy(VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS + 500L)
            runCurrent()
            assertEquals(2, syncRuns)
        }

    @Test
    fun shouldSyncTrafficOnDestroy_onlySyncsWhenActiveAndNotSupersededByNewInstance() {
        assertTrue(
            ClashVpnService.shouldSyncTrafficOnDestroy(
                wasActiveOnDestroy = true,
                hasNewActiveServiceInstance = false,
            ),
        )
        assertFalse(
            ClashVpnService.shouldSyncTrafficOnDestroy(
                wasActiveOnDestroy = true,
                hasNewActiveServiceInstance = true,
            ),
        )
        assertFalse(
            ClashVpnService.shouldSyncTrafficOnDestroy(
                wasActiveOnDestroy = false,
                hasNewActiveServiceInstance = false,
            ),
        )
    }
}
