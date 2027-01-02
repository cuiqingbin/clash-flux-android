package com.clashflux.android.ui.main

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clashflux.android.R
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.connections.ConnectionsScreen
import com.clashflux.android.ui.dashboard.DashboardScreen
import com.clashflux.android.ui.profiles.ProfilesScreen
import com.clashflux.android.ui.proxies.ProxiesScreen
import com.clashflux.android.ui.settings.PerAppProxyScreen
import com.clashflux.android.ui.settings.SettingsScreen

enum class VergeTab(
    val label: String,
    @param:DrawableRes val icon: Int,
) {
    Dashboard("仪表盘", R.drawable.ic_dashboard),
    Proxies("代理", R.drawable.ic_public),
    Profiles("订阅", R.drawable.ic_dns),
    Connections("连接", R.drawable.ic_sensors),
    Settings("设置", R.drawable.ic_settings),
}

internal const val CONNECTIONS_SUB_TAB_RECORDS = 0
internal const val CONNECTIONS_SUB_TAB_LOGS = 1
private const val MAIN_SCREEN_TAG = "MainScreen"
internal const val VPN_PERMISSION_UNAVAILABLE_MESSAGE = "当前设备或系统策略不支持请求 VPN 权限"

internal enum class PendingVpnPermissionAction {
    START,
    RESTART,
}

internal val PendingVpnPermissionActionSaver: Saver<PendingVpnPermissionAction?, String> =
    Saver(
        save = { action -> action?.name },
        restore = { saved -> PendingVpnPermissionAction.entries.firstOrNull { it.name == saved } },
    )

internal enum class VpnPermissionOutcome {
    START_VPN,
    RESTART_VPN,
    CANCEL_CONNECTING,
    NONE,
}

internal fun resolveVpnPermissionResult(
    isGranted: Boolean,
    pendingAction: PendingVpnPermissionAction?,
): VpnPermissionOutcome =
    when (pendingAction) {
        PendingVpnPermissionAction.START, null -> {
            if (isGranted) VpnPermissionOutcome.START_VPN else VpnPermissionOutcome.CANCEL_CONNECTING
        }

        PendingVpnPermissionAction.RESTART -> {
            if (isGranted) VpnPermissionOutcome.RESTART_VPN else VpnPermissionOutcome.NONE
        }
    }

internal fun <T> dispatchVpnPermissionRequest(
    action: PendingVpnPermissionAction,
    prepareVpnIntent: () -> T?,
    setPendingAction: (PendingVpnPermissionAction?) -> Unit,
    launchPermissionIntent: (T) -> Unit,
    onStartVpn: () -> Unit,
    onRestartVpn: () -> Unit,
    onPermissionRequestFailed: (PendingVpnPermissionAction, Throwable) -> Unit,
) {
    val intent =
        try {
            prepareVpnIntent()
        } catch (e: Throwable) {
            setPendingAction(null)
            onPermissionRequestFailed(action, e)
            return
        }
    if (intent != null) {
        setPendingAction(action)
        try {
            launchPermissionIntent(intent)
        } catch (e: Throwable) {
            setPendingAction(null)
            onPermissionRequestFailed(action, e)
        }
    } else {
        when (action) {
            PendingVpnPermissionAction.START -> onStartVpn()
            PendingVpnPermissionAction.RESTART -> onRestartVpn()
        }
    }
}

internal fun shouldMonitorConnections(
    isLifecycleStarted: Boolean,
    inPerAppProxyScreen: Boolean,
    currentTab: VergeTab,
    connectionsSubTab: Int,
): Boolean =
    isLifecycleStarted &&
        !inPerAppProxyScreen &&
        currentTab == VergeTab.Connections &&
        connectionsSubTab == CONNECTIONS_SUB_TAB_RECORDS

internal fun shouldMonitorLogs(
    isLifecycleStarted: Boolean,
    inPerAppProxyScreen: Boolean,
    currentTab: VergeTab,
    connectionsSubTab: Int,
): Boolean =
    isLifecycleStarted &&
        !inPerAppProxyScreen &&
        currentTab == VergeTab.Connections &&
        connectionsSubTab == CONNECTIONS_SUB_TAB_LOGS

@Composable
fun MainScreen(
    modifier: Modifier = Modifier,
    viewModel: MainViewModel = viewModel(),
) {
    var currentTab by rememberSaveable { mutableStateOf(VergeTab.Dashboard) }
    var inPerAppProxyScreen by rememberSaveable { mutableStateOf(false) }
    var connectionsSubTab by rememberSaveable { mutableIntStateOf(CONNECTIONS_SUB_TAB_RECORDS) }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer =
            LifecycleEventObserver { _, _ ->
                isLifecycleStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setConnectionsMonitoringActive(false)
            viewModel.setLogsMonitoringActive(false)
        }
    }
    LaunchedEffect(isLifecycleStarted, currentTab, inPerAppProxyScreen, connectionsSubTab) {
        val connectionsActive =
            shouldMonitorConnections(
                isLifecycleStarted = isLifecycleStarted,
                inPerAppProxyScreen = inPerAppProxyScreen,
                currentTab = currentTab,
                connectionsSubTab = connectionsSubTab,
            )
        val logsActive =
            shouldMonitorLogs(
                isLifecycleStarted = isLifecycleStarted,
                inPerAppProxyScreen = inPerAppProxyScreen,
                currentTab = currentTab,
                connectionsSubTab = connectionsSubTab,
            )
        viewModel.setConnectionsMonitoringActive(connectionsActive)
        viewModel.setLogsMonitoringActive(logsActive)
    }
    var pendingVpnAction by rememberSaveable(stateSaver = PendingVpnPermissionActionSaver) {
        mutableStateOf<PendingVpnPermissionAction?>(null)
    }
    val vpnPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val action = pendingVpnAction
            pendingVpnAction = null
            when (resolveVpnPermissionResult(result.resultCode == Activity.RESULT_OK, action)) {
                VpnPermissionOutcome.START_VPN -> viewModel.startVpnService()
                VpnPermissionOutcome.RESTART_VPN -> viewModel.restartVpnIfRunning()
                VpnPermissionOutcome.CANCEL_CONNECTING -> viewModel.cancelConnecting()
                VpnPermissionOutcome.NONE -> Unit
            }
        }

    val requestVpnActionWithPermissionCheck = { action: PendingVpnPermissionAction ->
        dispatchVpnPermissionRequest(
            action = action,
            prepareVpnIntent = { VpnService.prepare(context) },
            setPendingAction = { pendingVpnAction = it },
            launchPermissionIntent = { intent -> vpnPermissionLauncher.launch(intent) },
            onStartVpn = { viewModel.startVpnService() },
            onRestartVpn = { viewModel.restartVpnIfRunning() },
            onPermissionRequestFailed = { failedAction, error ->
                runCatching { Log.e(MAIN_SCREEN_TAG, "VPN permission request failed for $failedAction", error) }
                if (failedAction == PendingVpnPermissionAction.START) {
                    viewModel.cancelConnecting()
                }
                runCatching {
                    Toast.makeText(context, VPN_PERMISSION_UNAVAILABLE_MESSAGE, Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    val startWithVpnPermissionCheck = {
        requestVpnActionWithPermissionCheck(PendingVpnPermissionAction.START)
    }

    val restartWithVpnPermissionCheck = {
        if (viewModel.status.value == ConnectionStatus.Connected) {
            requestVpnActionWithPermissionCheck(PendingVpnPermissionAction.RESTART)
        }
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) {
            // Proceed regardless: VPN runs cleanly even if notification is denied, though status notification may be hidden
            startWithVpnPermissionCheck()
        }

    val handleToggleConnection = {
        when (viewModel.status.value) {
            ConnectionStatus.Connected, ConnectionStatus.Connecting -> {
                viewModel.stopVpnService()
            }

            ConnectionStatus.Disconnected -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    startWithVpnPermissionCheck()
                }
            }

            ConnectionStatus.Disconnecting -> {
                Unit
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        bottomBar = {
            if (!inPerAppProxyScreen) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 8.dp,
                ) {
                    VergeTab.entries.forEach { tab ->
                        val isSelected = currentTab == tab
                        NavigationBarItem(
                            selected = isSelected,
                            onClick = { currentTab = tab },
                            icon = {
                                Icon(
                                    painter = painterResource(tab.icon),
                                    contentDescription = null,
                                )
                            },
                            label = {
                                Text(
                                    text = tab.label,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            colors =
                                NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                    unselectedIconColor = ClashFluxTheme.colors.mutedIcon,
                                    unselectedTextColor = ClashFluxTheme.colors.mutedText,
                                ),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            if (inPerAppProxyScreen) {
                PerAppProxyRoute(
                    viewModel = viewModel,
                    onRestartVpn = restartWithVpnPermissionCheck,
                    onNavigateBack = { inPerAppProxyScreen = false },
                )
            } else {
                AnimatedContent(
                    targetState = currentTab,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "tabTransition",
                ) { tab ->
                    when (tab) {
                        VergeTab.Dashboard -> {
                            DashboardRoute(
                                viewModel = viewModel,
                                onToggleConnection = handleToggleConnection,
                                onNavigateToProxies = { currentTab = VergeTab.Proxies },
                                onNavigateToProfiles = { currentTab = VergeTab.Profiles },
                            )
                        }

                        VergeTab.Proxies -> {
                            ProxiesRoute(viewModel = viewModel)
                        }

                        VergeTab.Profiles -> {
                            ProfilesRoute(viewModel = viewModel)
                        }

                        VergeTab.Connections -> {
                            ConnectionsRoute(
                                viewModel = viewModel,
                                selectedTab = connectionsSubTab,
                                onSelectTab = { connectionsSubTab = it },
                            )
                        }

                        VergeTab.Settings -> {
                            SettingsRoute(
                                viewModel = viewModel,
                                onRestartVpn = restartWithVpnPermissionCheck,
                                onNavigateToPerAppProxy = { inPerAppProxyScreen = true },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardRoute(
    viewModel: MainViewModel,
    onToggleConnection: () -> Unit,
    onNavigateToProxies: () -> Unit,
    onNavigateToProfiles: () -> Unit,
) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val isTelemetryPaused by viewModel.isTelemetryPaused.collectAsStateWithLifecycle()
    val pausedTelemetrySnapshot by viewModel.pausedTelemetrySnapshot.collectAsStateWithLifecycle()
    val mode by viewModel.selectedMode.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val groups by viewModel.proxyGroups.collectAsStateWithLifecycle()

    val currentProfileName =
        remember(profiles) {
            profiles.find { it.isSelected }?.name ?: ""
        }
    val primaryGroup =
        remember(groups) {
            YamlProxyGroupParser.selectPrimaryGroup(groups)
        }
    val currentNodeName =
        remember(primaryGroup) {
            primaryGroup?.now ?: ""
        }
    val currentNodeDelay =
        remember(primaryGroup, currentNodeName) {
            primaryGroup?.all?.find { it.name == currentNodeName }?.delay ?: -1
        }

    DashboardScreen(
        status = status,
        currentSpeedFlow = viewModel.currentSpeed,
        speedHistoryFlow = viewModel.speedHistory,
        selectedMode = mode,
        currentProfileName = currentProfileName,
        currentNodeName = currentNodeName,
        onToggleConnection = onToggleConnection,
        onModeSelected = { viewModel.setProxyMode(it) },
        onNavigateToProxies = onNavigateToProxies,
        onNavigateToProfiles = onNavigateToProfiles,
        sessionTrafficFlow = viewModel.sessionTraffic,
        totalTrafficFlow = viewModel.totalTraffic,
        connectedDurationSecondsFlow = viewModel.connectedDurationSeconds,
        currentNodeDelay = currentNodeDelay,
        isTelemetryPaused = isTelemetryPaused,
        pausedTelemetrySnapshot = pausedTelemetrySnapshot,
        onToggleTelemetryPaused = {
            viewModel.toggleTelemetryPaused(
                TelemetrySnapshot(
                    currentSpeed = viewModel.currentSpeed.value,
                    sessionTraffic = viewModel.sessionTraffic.value,
                    totalTraffic = viewModel.totalTraffic.value,
                    speedHistory = viewModel.speedHistory.value,
                ),
            )
        },
    )
}

@Composable
private fun ProxiesRoute(viewModel: MainViewModel) {
    val groups by viewModel.proxyGroups.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()

    val activeProfile =
        remember(profiles) {
            profiles.find { it.isSelected }
        }
    val currentProfileName = activeProfile?.name ?: ""
    val activeProfileId = activeProfile?.id

    ProxiesScreen(
        groups = groups,
        onSelectNode = { groupName, nodeName ->
            viewModel.selectNode(groupName, nodeName)
        },
        onTestGroupDelay = { groupName ->
            viewModel.testGroupDelay(groupName)
        },
        onTestNodeDelay = { groupName, nodeName ->
            viewModel.testNodeDelay(groupName, nodeName)
        },
        currentProfileName = currentProfileName,
        activeProfileId = activeProfileId,
        loadProfileRulesData = { viewModel.loadProfileRulesData(it) },
        onSaveProfileRules = { id, rules -> viewModel.saveProfileRules(id, rules) },
    )
}

@Composable
private fun ProfilesRoute(viewModel: MainViewModel) {
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val busyProfileIds by viewModel.busyProfileIds.collectAsStateWithLifecycle()
    val isAddingProfile by viewModel.isAddingProfile.collectAsStateWithLifecycle()

    ProfilesScreen(
        profiles = profiles,
        onSelectProfile = { viewModel.selectProfile(it) },
        onUpdateProfile = { viewModel.updateProfile(it) },
        onDeleteProfile = { viewModel.deleteProfile(it) },
        onAddProfile = { name, url -> viewModel.addProfile(name, url) },
        onImportLocalProfile = { name, yaml -> viewModel.importLocalProfile(name, yaml) },
        onUpdateAllProfiles = { viewModel.updateAllRemoteProfiles() },
        busyProfileIds = busyProfileIds,
        isAddingProfile = isAddingProfile,
        onEditProfileInfo = { id, name, url -> viewModel.editProfileInfo(id, name, url) },
        loadProfileYaml = { viewModel.loadProfileYaml(it) },
        onSaveProfileYaml = { id, content -> viewModel.saveProfileYaml(id, content) },
        hasProfileBackup = { viewModel.hasProfileBackup(it) },
        onRestoreProfileBackup = { viewModel.restoreProfileBackup(it) },
        loadProfileRulesData = { viewModel.loadProfileRulesData(it) },
        onSaveProfileRules = { id, rules -> viewModel.saveProfileRules(id, rules) },
        loadProfileProxies = { viewModel.loadProfileProxies(it) },
        onSaveProfileProxies = { id, proxiesList -> viewModel.saveProfileProxies(id, proxiesList) },
    )
}

@Composable
private fun ConnectionsRoute(
    viewModel: MainViewModel,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
) {
    val isConnectionsPaused by viewModel.isConnectionsPaused.collectAsStateWithLifecycle()
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()

    ConnectionsScreen(
        connectionsFlow = viewModel.connections,
        logsFlow = viewModel.logs,
        onCloseAll = { viewModel.closeAllConnections() },
        onCloseConnection = { viewModel.closeConnection(it) },
        currentLogLevel = settings.logLevel,
        onLogLevelChange = { viewModel.setLogLevel(it) },
        onClearLogs = { viewModel.clearLogs() },
        selectedTab = selectedTab,
        onSelectTab = onSelectTab,
        isConnectionsPaused = isConnectionsPaused,
        onToggleConnectionsPaused = { viewModel.toggleConnectionsPaused() },
    )
}

@Composable
private fun SettingsRoute(
    viewModel: MainViewModel,
    onRestartVpn: () -> Unit,
    onNavigateToPerAppProxy: () -> Unit,
) {
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val hasPendingVpnRestart by viewModel.hasPendingVpnRestart.collectAsStateWithLifecycle()
    val isUpdatingGeo by viewModel.isUpdatingGeo.collectAsStateWithLifecycle()

    SettingsScreen(
        settings = settings,
        onNavigateToPerAppProxy = onNavigateToPerAppProxy,
        isVpnRunning = status == ConnectionStatus.Connected,
        hasPendingVpnRestart = hasPendingVpnRestart,
        isUpdatingGeo = isUpdatingGeo,
        onStartOnBootChange = { viewModel.setStartOnBoot(it) },
        onBypassLanChange = { viewModel.setBypassLan(it) },
        onAutoUpdateProfilesChange = { viewModel.setAutoUpdateProfiles(it) },
        onAllowLanChange = { viewModel.setAllowLan(it) },
        onIpv6Change = { viewModel.setIpv6Enabled(it) },
        onLogLevelChange = { viewModel.setLogLevel(it) },
        onSaveProxyPorts = { mixed, http, socks ->
            viewModel.setProxyPorts(mixed, http, socks)
        },
        onUpdateGeoDatabase = { viewModel.updateGeoDatabase() },
        onThemeModeChange = { viewModel.setThemeMode(it) },
        onDynamicColorChange = { viewModel.setDynamicColor(it) },
        onRestartVpn = onRestartVpn,
    )
}

@Composable
private fun PerAppProxyRoute(
    viewModel: MainViewModel,
    onRestartVpn: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val appliedRouteSnapshot by viewModel.appliedRouteSnapshot.collectAsStateWithLifecycle()

    PerAppProxyScreen(
        settings = settings,
        isVpnRunning = status == ConnectionStatus.Connected,
        appliedPerAppMode = appliedRouteSnapshot?.perAppMode,
        appliedPerAppPackages = appliedRouteSnapshot?.perAppPackages,
        appsCache = viewModel.perAppAppsCache,
        iconCache = viewModel.perAppIconCache,
        onModeChange = { viewModel.setPerAppMode(it) },
        onTogglePackage = { viewModel.togglePerAppPackage(it) },
        onSetPackages = { viewModel.setPerAppPackages(it) },
        onHideSystemAppsChange = { viewModel.setHideSystemApps(it) },
        onRestartVpn = onRestartVpn,
        onNavigateBack = onNavigateBack,
    )
}
