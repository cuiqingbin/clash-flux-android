package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test
    fun awaitOptimisticConnectingConfirmation_rollsBackOnAsyncLastErrorAndFastFailRace() =
        runTest {
            // 场景 1：启动后异步写入 lastError，应在超时前立即回滚
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val tileSyncVersion = MutableStateFlow(3L)
            val lastError = MutableStateFlow<String?>(null)
            var rollbackCalls = 0

            val job =
                launch {
                    ClashTileService.awaitOptimisticConnectingConfirmation(
                        serviceState = serviceState,
                        tileSyncVersion = tileSyncVersion,
                        lastError = lastError,
                        baselineSyncVersion = 3L,
                        onRollbackToDisconnected = { rollbackCalls++ },
                    )
                }

            runCurrent()
            assertEquals(0, rollbackCalls)
            assertTrue(job.isActive)

            advanceTimeBy(100L)
            lastError.value = ClashVpnService.FOREGROUND_PROMOTION_ERROR
            runCurrent()

            assertEquals(1, rollbackCalls)
            assertTrue(job.isCompleted)

            // 场景 2：快失败竞态——等待开始前 lastError 已写入，应立即回滚
            var fastFailRollbacks = 0
            ClashTileService.awaitOptimisticConnectingConfirmation(
                serviceState = serviceState,
                tileSyncVersion = tileSyncVersion,
                lastError = MutableStateFlow(ClashVpnService.FOREGROUND_PROMOTION_ERROR),
                baselineSyncVersion = 3L,
                onRollbackToDisconnected = { fastFailRollbacks++ },
            )
            assertEquals(1, fastFailRollbacks)
        }

    @Test
    fun awaitOptimisticConnectingConfirmation_rollsBackOnTileSyncVersionIncrementAndFastFailRace() =
        runTest {
            // 场景 1：异步递增 tileSyncVersion 但状态仍为 Disconnected，应立即回滚
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val tileSyncVersion = MutableStateFlow(10L)
            val lastError = MutableStateFlow<String?>(null)
            var rollbackCalls = 0

            val job =
                launch {
                    ClashTileService.awaitOptimisticConnectingConfirmation(
                        serviceState = serviceState,
                        tileSyncVersion = tileSyncVersion,
                        lastError = lastError,
                        baselineSyncVersion = 10L,
                        onRollbackToDisconnected = { rollbackCalls++ },
                    )
                }

            runCurrent()
            assertEquals(0, rollbackCalls)

            advanceTimeBy(200L)
            tileSyncVersion.value = 11L
            runCurrent()

            assertEquals(1, rollbackCalls)
            assertTrue(job.isCompleted)

            // 场景 2：快失败竞态——等待开始前版本号已超过基线，应立即回滚
            var fastFailRollbacks = 0
            ClashTileService.awaitOptimisticConnectingConfirmation(
                serviceState = serviceState,
                tileSyncVersion = MutableStateFlow(11L),
                lastError = lastError,
                baselineSyncVersion = 10L,
                onRollbackToDisconnected = { fastFailRollbacks++ },
            )
            assertEquals(1, fastFailRollbacks)
        }

    @Test
    fun awaitOptimisticConnectingConfirmation_rollsBackAfterTimeoutWhenStillDisconnected() =
        runTest {
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val tileSyncVersion = MutableStateFlow(1L)
            val lastError = MutableStateFlow<String?>(null)
            var rollbackCalls = 0

            val job =
                launch {
                    ClashTileService.awaitOptimisticConnectingConfirmation(
                        serviceState = serviceState,
                        tileSyncVersion = tileSyncVersion,
                        lastError = lastError,
                        baselineSyncVersion = 1L,
                        onRollbackToDisconnected = { rollbackCalls++ },
                    )
                }

            runCurrent()
            advanceTimeBy(ClashTileService.OPTIMISTIC_CONNECTING_TIMEOUT_MS - 1L)
            runCurrent()
            assertEquals(0, rollbackCalls)
            assertTrue(job.isActive)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, rollbackCalls)
            assertTrue(job.isCompleted)
        }

    @Test
    fun awaitOptimisticConnectingConfirmation_doesNotRollbackWhenStateBecomesConnectingOrConnected() =
        runTest {
            // 场景 1：正常进入 Connecting 且递增版本号，不应误回滚
            val connectingState = MutableStateFlow(ConnectionStatus.Disconnected)
            val connectingSyncVersion = MutableStateFlow(5L)
            val lastError = MutableStateFlow<String?>(null)
            var connectingRollbacks = 0

            val connectingJob =
                launch {
                    ClashTileService.awaitOptimisticConnectingConfirmation(
                        serviceState = connectingState,
                        tileSyncVersion = connectingSyncVersion,
                        lastError = lastError,
                        baselineSyncVersion = 5L,
                        onRollbackToDisconnected = { connectingRollbacks++ },
                    )
                }

            runCurrent()
            advanceTimeBy(500L)
            connectingState.value = ConnectionStatus.Connecting
            connectingSyncVersion.value = 6L
            runCurrent()

            assertTrue(connectingJob.isCompleted)
            advanceTimeBy(ClashTileService.OPTIMISTIC_CONNECTING_TIMEOUT_MS)
            runCurrent()
            assertEquals(0, connectingRollbacks)

            // 场景 2：已直接进入 Connected，不应误回滚
            var connectedRollbacks = 0
            ClashTileService.awaitOptimisticConnectingConfirmation(
                serviceState = MutableStateFlow(ConnectionStatus.Connected),
                tileSyncVersion = MutableStateFlow(7L),
                lastError = lastError,
                baselineSyncVersion = 6L,
                onRollbackToDisconnected = { connectedRollbacks++ },
            )
            assertEquals(0, connectedRollbacks)
        }

    @Test
    fun executeTileProfileCheck_invokesOnStartAcceptedOnlyWhenStartedAndStillDisconnected() =
        runTest {
            var acceptedCalls = 0
            var state = ConnectionStatus.Disconnected

            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { state },
                hasUsableProfile = { true },
                onStartVpn = { true },
                onRollbackToDisconnected = {},
                onOpenMainActivity = {},
                onStartAccepted = { acceptedCalls++ },
            )
            assertEquals(1, acceptedCalls)

            // 若 onStartVpn 期间状态已推进为 Connecting，则无需再启动看门狗
            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { state },
                hasUsableProfile = { true },
                onStartVpn = {
                    state = ConnectionStatus.Connecting
                    true
                },
                onRollbackToDisconnected = {},
                onOpenMainActivity = {},
                onStartAccepted = { acceptedCalls++ },
            )
            assertEquals(1, acceptedCalls)
        }
}
