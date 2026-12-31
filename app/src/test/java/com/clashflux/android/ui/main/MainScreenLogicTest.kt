package com.clashflux.android.ui.main

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenLogicTest {
    @Test
    fun shouldMonitorConnections_trueOnlyForStartedVisibleConnectionsRecordsSubTab() {
        assertTrue(
            shouldMonitorConnections(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS,
            ),
        )
    }

    @Test
    fun shouldMonitorConnections_falseForDashboardAndOtherTabs() {
        val nonConnectionsTabs =
            listOf(
                VergeTab.Dashboard,
                VergeTab.Proxies,
                VergeTab.Profiles,
                VergeTab.Settings,
            )
        nonConnectionsTabs.forEach { tab ->
            assertFalse(
                "Expected monitoring disabled on $tab",
                shouldMonitorConnections(
                    isLifecycleStarted = true,
                    inPerAppProxyScreen = false,
                    currentTab = tab,
                    connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS,
                ),
            )
        }
    }

    @Test
    fun shouldMonitorConnections_falseOnLogsSubTab() {
        assertFalse(
            shouldMonitorConnections(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS,
            ),
        )
    }

    @Test
    fun shouldMonitorConnections_falseWhenBackgroundedOrInPerAppProxyOverlay() {
        assertFalse(
            shouldMonitorConnections(
                isLifecycleStarted = false,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS,
            ),
        )
        assertFalse(
            shouldMonitorConnections(
                isLifecycleStarted = true,
                inPerAppProxyScreen = true,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS,
            ),
        )
    }

    @Test
    fun resolveVpnPermissionResult_routesStartAndRestartActionsCorrectly() {
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.START_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = PendingVpnPermissionAction.START),
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.CANCEL_CONNECTING,
            resolveVpnPermissionResult(isGranted = false, pendingAction = PendingVpnPermissionAction.START),
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.RESTART_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = PendingVpnPermissionAction.RESTART),
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.NONE,
            resolveVpnPermissionResult(isGranted = false, pendingAction = PendingVpnPermissionAction.RESTART),
        )
    }

    @Test
    fun pendingVpnPermissionActionSaver_roundTripsStartRestartNullAndFallsBackSafelyOnUnknownValues() {
        val scope = SaverScope { true }

        val savedStart =
            with(PendingVpnPermissionActionSaver) {
                scope.save(PendingVpnPermissionAction.START)
            }
        assertEquals("START", savedStart)
        assertEquals(
            PendingVpnPermissionAction.START,
            PendingVpnPermissionActionSaver.restore(savedStart!!),
        )

        val savedRestart =
            with(PendingVpnPermissionActionSaver) {
                scope.save(PendingVpnPermissionAction.RESTART)
            }
        assertEquals("RESTART", savedRestart)
        assertEquals(
            PendingVpnPermissionAction.RESTART,
            PendingVpnPermissionActionSaver.restore(savedRestart!!),
        )

        val savedNull =
            with(PendingVpnPermissionActionSaver) {
                scope.save(null)
            }
        assertNull(savedNull)

        assertNull(PendingVpnPermissionActionSaver.restore(""))
        assertNull(PendingVpnPermissionActionSaver.restore("UNKNOWN_ACTION"))
    }

    @Test
    fun resolveVpnPermissionResult_handlesNullFallbackAndRestoredRestartAction() {
        assertEquals(
            VpnPermissionOutcome.START_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = null),
        )
        assertEquals(
            VpnPermissionOutcome.CANCEL_CONNECTING,
            resolveVpnPermissionResult(isGranted = false, pendingAction = null),
        )

        val restoredRestart = PendingVpnPermissionActionSaver.restore("RESTART")
        assertEquals(
            VpnPermissionOutcome.RESTART_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = restoredRestart),
        )
        assertEquals(
            VpnPermissionOutcome.NONE,
            resolveVpnPermissionResult(isGranted = false, pendingAction = restoredRestart),
        )
    }

    @Test
    fun shouldMonitorLogs_trueOnlyForStartedVisibleConnectionsLogsSubTab() {
        assertTrue(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS,
            ),
        )
    }

    @Test
    fun shouldMonitorLogs_falseForRecordsSubTabOtherTabsBackgroundAndPerAppOverlay() {
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS,
            ),
        )
        listOf(
            VergeTab.Dashboard,
            VergeTab.Proxies,
            VergeTab.Profiles,
            VergeTab.Settings,
        ).forEach { tab ->
            assertFalse(
                "Expected log monitoring disabled on $tab",
                shouldMonitorLogs(
                    isLifecycleStarted = true,
                    inPerAppProxyScreen = false,
                    currentTab = tab,
                    connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS,
                ),
            )
        }
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = false,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS,
            ),
        )
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = true,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS,
            ),
        )
    }

    @Test
    fun dispatchVpnPermissionRequest_catchesPrepareExceptionsAndDoesNotStartVpn() {
        var pendingAction: PendingVpnPermissionAction? = PendingVpnPermissionAction.START
        var startCalls = 0
        var restartCalls = 0
        var failedAction: PendingVpnPermissionAction? = null
        var failedError: Throwable? = null

        dispatchVpnPermissionRequest<String>(
            action = PendingVpnPermissionAction.START,
            prepareVpnIntent = { throw SecurityException("DISALLOW_CONFIG_VPN") },
            setPendingAction = { pendingAction = it },
            launchPermissionIntent = { error("should not launch") },
            onStartVpn = { startCalls++ },
            onRestartVpn = { restartCalls++ },
            onPermissionRequestFailed = { action, error ->
                failedAction = action
                failedError = error
            },
        )

        assertNull(pendingAction)
        assertEquals(0, startCalls)
        assertEquals(0, restartCalls)
        assertEquals(PendingVpnPermissionAction.START, failedAction)
        assertTrue(failedError is SecurityException)

        // IllegalStateException during RESTART prepare
        failedAction = null
        failedError = null
        dispatchVpnPermissionRequest<String>(
            action = PendingVpnPermissionAction.RESTART,
            prepareVpnIntent = { throw IllegalStateException("vpn dialog unavailable") },
            setPendingAction = { pendingAction = it },
            launchPermissionIntent = { error("should not launch") },
            onStartVpn = { startCalls++ },
            onRestartVpn = { restartCalls++ },
            onPermissionRequestFailed = { action, error ->
                failedAction = action
                failedError = error
            },
        )

        assertNull(pendingAction)
        assertEquals(0, startCalls)
        assertEquals(0, restartCalls)
        assertEquals(PendingVpnPermissionAction.RESTART, failedAction)
        assertTrue(failedError is IllegalStateException)
    }

    @Test
    fun dispatchVpnPermissionRequest_rollsBackPendingActionWhenLaunchThrows() {
        val pendingHistory = mutableListOf<PendingVpnPermissionAction?>()
        var pendingAction: PendingVpnPermissionAction? = null
        var startCalls = 0
        var failedAction: PendingVpnPermissionAction? = null
        var failedError: Throwable? = null

        dispatchVpnPermissionRequest(
            action = PendingVpnPermissionAction.START,
            prepareVpnIntent = { "fake-vpn-consent-intent" },
            setPendingAction = {
                pendingAction = it
                pendingHistory.add(it)
            },
            launchPermissionIntent = { throw android.content.ActivityNotFoundException("no com.android.vpndialogs") },
            onStartVpn = { startCalls++ },
            onRestartVpn = {},
            onPermissionRequestFailed = { action, error ->
                failedAction = action
                failedError = error
            },
        )

        assertEquals(listOf(PendingVpnPermissionAction.START, null), pendingHistory)
        assertNull(pendingAction)
        assertEquals(0, startCalls)
        assertEquals(PendingVpnPermissionAction.START, failedAction)
        assertTrue(failedError is android.content.ActivityNotFoundException)
    }

    @Test
    fun dispatchVpnPermissionRequest_preservesNormalLaunchAndImmediateStartRestartPaths() {
        var pendingAction: PendingVpnPermissionAction? = null
        val launched = mutableListOf<String>()
        var startCalls = 0
        var restartCalls = 0
        var failureCalls = 0

        // Needs user consent -> records pendingAction and launches intent
        dispatchVpnPermissionRequest(
            action = PendingVpnPermissionAction.RESTART,
            prepareVpnIntent = { "consent-intent" },
            setPendingAction = { pendingAction = it },
            launchPermissionIntent = { launched.add(it) },
            onStartVpn = { startCalls++ },
            onRestartVpn = { restartCalls++ },
            onPermissionRequestFailed = { _, _ -> failureCalls++ },
        )
        assertEquals(PendingVpnPermissionAction.RESTART, pendingAction)
        assertEquals(listOf("consent-intent"), launched)
        assertEquals(0, startCalls)
        assertEquals(0, restartCalls)
        assertEquals(0, failureCalls)

        // Already granted -> runs START / RESTART immediately
        dispatchVpnPermissionRequest<String>(
            action = PendingVpnPermissionAction.START,
            prepareVpnIntent = { null },
            setPendingAction = { pendingAction = it },
            launchPermissionIntent = { launched.add(it) },
            onStartVpn = { startCalls++ },
            onRestartVpn = { restartCalls++ },
            onPermissionRequestFailed = { _, _ -> failureCalls++ },
        )
        dispatchVpnPermissionRequest<String>(
            action = PendingVpnPermissionAction.RESTART,
            prepareVpnIntent = { null },
            setPendingAction = { pendingAction = it },
            launchPermissionIntent = { launched.add(it) },
            onStartVpn = { startCalls++ },
            onRestartVpn = { restartCalls++ },
            onPermissionRequestFailed = { _, _ -> failureCalls++ },
        )
        assertEquals(1, startCalls)
        assertEquals(1, restartCalls)
        assertEquals(0, failureCalls)
    }
}
