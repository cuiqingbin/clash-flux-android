package com.clashflux.android.ui.main

import org.junit.Assert.assertFalse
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
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS
            )
        )
    }

    @Test
    fun shouldMonitorConnections_falseForDashboardAndOtherTabs() {
        val nonConnectionsTabs = listOf(
            VergeTab.Dashboard,
            VergeTab.Proxies,
            VergeTab.Profiles,
            VergeTab.Settings
        )
        nonConnectionsTabs.forEach { tab ->
            assertFalse(
                "Expected monitoring disabled on $tab",
                shouldMonitorConnections(
                    isLifecycleStarted = true,
                    inPerAppProxyScreen = false,
                    currentTab = tab,
                    connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS
                )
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
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS
            )
        )
    }

    @Test
    fun shouldMonitorConnections_falseWhenBackgroundedOrInPerAppProxyOverlay() {
        assertFalse(
            shouldMonitorConnections(
                isLifecycleStarted = false,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS
            )
        )
        assertFalse(
            shouldMonitorConnections(
                isLifecycleStarted = true,
                inPerAppProxyScreen = true,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS
            )
        )
    }

    @Test
    fun resolveVpnPermissionResult_routesStartAndRestartActionsCorrectly() {
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.START_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = PendingVpnPermissionAction.START)
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.CANCEL_CONNECTING,
            resolveVpnPermissionResult(isGranted = false, pendingAction = PendingVpnPermissionAction.START)
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.RESTART_VPN,
            resolveVpnPermissionResult(isGranted = true, pendingAction = PendingVpnPermissionAction.RESTART)
        )
        org.junit.Assert.assertEquals(
            VpnPermissionOutcome.NONE,
            resolveVpnPermissionResult(isGranted = false, pendingAction = PendingVpnPermissionAction.RESTART)
        )
    }

    @Test
    fun shouldMonitorLogs_trueOnlyForStartedVisibleConnectionsLogsSubTab() {
        assertTrue(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS
            )
        )
    }

    @Test
    fun shouldMonitorLogs_falseForRecordsSubTabOtherTabsBackgroundAndPerAppOverlay() {
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_RECORDS
            )
        )
        listOf(
            VergeTab.Dashboard,
            VergeTab.Proxies,
            VergeTab.Profiles,
            VergeTab.Settings
        ).forEach { tab ->
            assertFalse(
                "Expected log monitoring disabled on $tab",
                shouldMonitorLogs(
                    isLifecycleStarted = true,
                    inPerAppProxyScreen = false,
                    currentTab = tab,
                    connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS
                )
            )
        }
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = false,
                inPerAppProxyScreen = false,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS
            )
        )
        assertFalse(
            shouldMonitorLogs(
                isLifecycleStarted = true,
                inPerAppProxyScreen = true,
                currentTab = VergeTab.Connections,
                connectionsSubTab = CONNECTIONS_SUB_TAB_LOGS
            )
        )
    }
}
