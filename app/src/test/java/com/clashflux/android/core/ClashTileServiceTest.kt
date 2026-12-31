package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ClashTileServiceTest {
    @Test
    fun executeTileProfileCheck_rollsBackToDisconnectedOnException() =
        runTest {
            var rollbackCalls = 0
            var startCalls = 0
            var openActivityCalls = 0

            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { throw IllegalStateException("corrupt profiles index") },
                onStartVpn = {
                    startCalls++
                    true
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )

            assertEquals(0, startCalls)
            assertEquals(0, openActivityCalls)
            assertEquals(1, rollbackCalls)
        }

    @Test
    fun executeTileProfileCheck_continuesVpnStartAndRollbackWhenPanelCollapsed() =
        runTest {
            var listening = true
            var startCalls = 0
            var rollbackCalls = 0
            var openActivityCalls = 0

            // Panel collapses during profile check -> still starts VPN when profile is usable
            ClashTileService.executeTileProfileCheck(
                isListening = { listening },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = {
                    listening = false
                    true
                },
                onStartVpn = {
                    startCalls++
                    true
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )

            assertEquals(1, startCalls)
            assertEquals(0, rollbackCalls)
            assertEquals(0, openActivityCalls)

            // Panel collapsed and no usable profile -> rolls back to Disconnected without opening MainActivity
            ClashTileService.executeTileProfileCheck(
                isListening = { false },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { false },
                onStartVpn = {
                    startCalls++
                    true
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )

            assertEquals(1, startCalls)
            assertEquals(1, rollbackCalls)
            assertEquals(0, openActivityCalls)

            // Panel collapsed and profile check throws -> still rolls back to Disconnected
            ClashTileService.executeTileProfileCheck(
                isListening = { false },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { throw IllegalStateException("disk error") },
                onStartVpn = { true },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )

            assertEquals(2, rollbackCalls)
            assertEquals(0, openActivityCalls)
        }

    @Test
    fun executeTileProfileCheck_rollsBackWhenStartVpnReturnsFalse() =
        runTest {
            var startCalls = 0
            var rollbackCalls = 0

            ClashTileService.executeTileProfileCheck(
                isListening = { false },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { true },
                onStartVpn = {
                    startCalls++
                    false
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = {},
            )

            assertEquals(1, startCalls)
            assertEquals(1, rollbackCalls)
        }

    @Test
    fun executeTileProfileCheck_rethrowsCancellationException() =
        runTest {
            var rollbackCalls = 0
            try {
                ClashTileService.executeTileProfileCheck(
                    isListening = { true },
                    currentState = { ConnectionStatus.Disconnected },
                    hasUsableProfile = { throw CancellationException("tile closed") },
                    onStartVpn = { true },
                    onRollbackToDisconnected = { rollbackCalls++ },
                    onOpenMainActivity = {},
                )
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
                // Expected
            }
            assertEquals(0, rollbackCalls)
            assertTrue(ClashTileService.canStartTileProfileCheck(ConnectionStatus.Disconnected, checkInFlight = false))
        }

    @Test
    fun dispatchTileClick_handlesAllFourStatesPermissionAndReentrancyGuard() =
        runTest {
            var cancelCheckCalls = 0
            val syncedStates = mutableListOf<ConnectionStatus>()
            var stopCalls = 0
            var openActivityCalls = 0
            var launchProfileCheckCalls = 0

            // Connected -> cancels pending check, syncs Disconnecting, stops VPN
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Connected,
                checkInFlight = false,
                hasVpnPermission = { true },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(1, cancelCheckCalls)
            assertEquals(1, stopCalls)
            assertEquals(listOf(ConnectionStatus.Disconnecting), syncedStates)

            // Connecting -> stops VPN
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Connecting,
                checkInFlight = false,
                hasVpnPermission = { true },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(2, cancelCheckCalls)
            assertEquals(2, stopCalls)

            // Disconnecting -> ignored
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Disconnecting,
                checkInFlight = false,
                hasVpnPermission = { true },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(2, stopCalls)
            assertEquals(0, openActivityCalls)
            assertEquals(0, launchProfileCheckCalls)

            // Disconnected + checkInFlight -> ignored (re-entrancy guard)
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Disconnected,
                checkInFlight = true,
                hasVpnPermission = { true },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(0, openActivityCalls)
            assertEquals(0, launchProfileCheckCalls)

            // Disconnected + no VPN permission -> opens MainActivity
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Disconnected,
                checkInFlight = false,
                hasVpnPermission = { false },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(1, openActivityCalls)
            assertEquals(0, launchProfileCheckCalls)

            // Disconnected + VPN permission granted -> syncs Connecting and launches profile check
            ClashTileService.dispatchTileClick(
                currentState = ConnectionStatus.Disconnected,
                checkInFlight = false,
                hasVpnPermission = { true },
                onCancelPendingCheck = { cancelCheckCalls++ },
                onSyncTileState = { syncedStates.add(it) },
                onStopVpn = { stopCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
                onLaunchProfileCheck = { launchProfileCheckCalls++ },
            )
            assertEquals(1, launchProfileCheckCalls)
            assertEquals(ConnectionStatus.Connecting, syncedStates.last())
        }

    @Test
    fun executeTileProfileCheck_startsVpnWhenUsableAndOpensActivityWhenMissing() =
        runTest {
            var startCalls = 0
            var openActivityCalls = 0
            var rollbackCalls = 0

            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { true },
                onStartVpn = {
                    startCalls++
                    true
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )
            assertEquals(1, startCalls)
            assertEquals(0, openActivityCalls)
            assertEquals(0, rollbackCalls)

            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { false },
                onStartVpn = {
                    startCalls++
                    true
                },
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = { openActivityCalls++ },
            )
            assertEquals(1, startCalls)
            assertEquals(1, openActivityCalls)
            assertEquals(1, rollbackCalls)
        }

    @Test
    fun dispatchTileClick_catchesPermissionCheckExceptionAndSyncsDisconnected() {
        val syncedStates = mutableListOf<ConnectionStatus>()
        var openActivityCalls = 0
        var launchProfileCheckCalls = 0
        var capturedError: Throwable? = null

        ClashTileService.dispatchTileClick(
            currentState = ConnectionStatus.Disconnected,
            checkInFlight = false,
            hasVpnPermission = { throw SecurityException("DISALLOW_CONFIG_VPN") },
            onCancelPendingCheck = {},
            onSyncTileState = { syncedStates.add(it) },
            onStopVpn = {},
            onOpenMainActivity = { openActivityCalls++ },
            onLaunchProfileCheck = { launchProfileCheckCalls++ },
            onPermissionCheckFailed = { capturedError = it },
        )

        assertEquals(listOf(ConnectionStatus.Disconnected), syncedStates)
        assertEquals(0, openActivityCalls)
        assertEquals(0, launchProfileCheckCalls)
        assertTrue(capturedError is SecurityException)
    }
}
