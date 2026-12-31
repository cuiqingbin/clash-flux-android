package com.clashflux.android.ui.settings

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.AppInfo
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.WarningBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val PER_APP_FILTER_DEBOUNCE_MS = 150L

internal fun hasPendingPerAppVpnChanges(
    isVpnRunning: Boolean,
    currentMode: PerAppMode,
    currentPackages: Set<String>,
    baselineMode: PerAppMode,
    baselinePackages: Set<String>,
): Boolean = isVpnRunning && (currentMode != baselineMode || currentPackages != baselinePackages)

internal fun sortInstalledApps(apps: List<AppInfo>): List<AppInfo> = apps.sortedWith(compareBy({ it.isSystemApp }, { it.normalizedAppName }))

internal fun filterInstalledApps(
    apps: List<AppInfo>,
    searchQuery: String,
    hideSystemApps: Boolean,
): List<AppInfo> {
    val query = searchQuery.trim().lowercase()
    return apps.filter { app ->
        val systemOk = !hideSystemApps || !app.isSystemApp
        val queryOk =
            query.isEmpty() ||
                app.normalizedAppName.contains(query) ||
                app.normalizedPackageName.contains(query)
        systemOk && queryOk
    }
}

internal fun <T> buildInstalledApps(
    candidates: List<T>,
    packageNameOf: (T) -> String,
    isSystemAppOf: (T) -> Boolean,
    selfPackageName: String,
    includeSystemApps: Boolean,
    onlySystemApps: Boolean = false,
    resolveLabel: (T) -> String,
): List<AppInfo> {
    val unsorted =
        candidates.mapNotNull { candidate ->
            val pkgName = packageNameOf(candidate)
            if (pkgName == selfPackageName) return@mapNotNull null
            val isSystem = isSystemAppOf(candidate)
            if (onlySystemApps) {
                if (!isSystem) return@mapNotNull null
            } else if (!includeSystemApps && isSystem) {
                return@mapNotNull null
            }
            val name = resolveLabel(candidate)
            AppInfo(
                packageName = pkgName,
                appName = name,
                isSystemApp = isSystem,
            )
        }
    return sortInstalledApps(unsorted)
}

internal fun mergeInstalledApps(
    existing: List<AppInfo>,
    additional: List<AppInfo>,
): List<AppInfo> {
    if (additional.isEmpty()) return existing
    if (existing.isEmpty()) return sortInstalledApps(additional)
    val merged = LinkedHashMap<String, AppInfo>(existing.size + additional.size)
    existing.forEach { merged[it.packageName] = it }
    additional.forEach { merged[it.packageName] = it }
    return sortInstalledApps(merged.values.toList())
}

@Composable
fun PerAppProxyScreen(
    settings: AppSettings,
    onModeChange: (PerAppMode) -> Unit,
    onTogglePackage: (String) -> Unit,
    onSetPackages: (Set<String>) -> Unit,
    onHideSystemAppsChange: (Boolean) -> Unit,
    onRestartVpn: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    isVpnRunning: Boolean = false,
    appliedPerAppMode: PerAppMode? = null,
    appliedPerAppPackages: Set<String>? = null,
) {
    val context = LocalContext.current
    var localAppliedMode by remember { mutableStateOf(appliedPerAppMode ?: settings.perAppMode) }
    var localAppliedPackages by remember { mutableStateOf(appliedPerAppPackages ?: settings.perAppPackages) }
    val baselineMode = appliedPerAppMode ?: localAppliedMode
    val baselinePackages = appliedPerAppPackages ?: localAppliedPackages
    val markRulesApplied = {
        localAppliedMode = settings.perAppMode
        localAppliedPackages = settings.perAppPackages
    }
    LaunchedEffect(isVpnRunning) {
        if (!isVpnRunning) {
            markRulesApplied()
        }
    }
    val triggerVpnRestart = {
        markRulesApplied()
        onRestartVpn()
    }
    val hasPendingVpnChanges =
        hasPendingPerAppVpnChanges(
            isVpnRunning = isVpnRunning,
            currentMode = settings.perAppMode,
            currentPackages = settings.perAppPackages,
            baselineMode = baselineMode,
            baselinePackages = baselinePackages,
        )
    var showReconnectDialog by rememberSaveable { mutableStateOf(false) }

    val handleBackNavigation = {
        if (hasPendingVpnChanges) {
            showReconnectDialog = true
        } else {
            onNavigateBack()
        }
    }

    BackHandler(onBack = handleBackNavigation)

    val iconCache = remember { LruCache<String, ImageBitmap>(120) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<AppInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var systemAppsLoaded by remember { mutableStateOf(false) }
    var isLoadingSystemApps by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val includeSystemOnStart = !settings.hideSystemApps
        val loaded =
            loadInstalledAppsSafely {
                withContext(Dispatchers.IO) {
                    val pm = context.packageManager
                    val selfPkg = context.packageName
                    val installed =
                        pm.getInstalledPackagesCompat().mapNotNull { pkg ->
                            val ai = pkg.applicationInfo ?: return@mapNotNull null
                            pkg.packageName to ai
                        }
                    buildInstalledApps(
                        candidates = installed,
                        packageNameOf = { it.first },
                        isSystemAppOf = { (_, ai) -> (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 },
                        selfPackageName = selfPkg,
                        includeSystemApps = includeSystemOnStart,
                        onlySystemApps = false,
                        resolveLabel = { (_, ai) -> pm.getApplicationLabel(ai).toString() },
                    )
                }
            }
        apps = loaded
        systemAppsLoaded = includeSystemOnStart
        isLoading = false
    }

    LaunchedEffect(settings.hideSystemApps, isLoading) {
        if (!isLoading && !settings.hideSystemApps && !systemAppsLoaded) {
            isLoadingSystemApps = true
            try {
                val systemApps =
                    loadInstalledAppsSafely {
                        withContext(Dispatchers.IO) {
                            val pm = context.packageManager
                            val selfPkg = context.packageName
                            val installed =
                                pm.getInstalledPackagesCompat().mapNotNull { pkg ->
                                    val ai = pkg.applicationInfo ?: return@mapNotNull null
                                    pkg.packageName to ai
                                }
                            buildInstalledApps(
                                candidates = installed,
                                packageNameOf = { it.first },
                                isSystemAppOf = { (_, ai) -> (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 },
                                selfPackageName = selfPkg,
                                includeSystemApps = true,
                                onlySystemApps = true,
                                resolveLabel = { (_, ai) -> pm.getApplicationLabel(ai).toString() },
                            )
                        }
                    }
                apps = mergeInstalledApps(apps, systemApps)
                systemAppsLoaded = true
            } finally {
                isLoadingSystemApps = false
            }
        }
    }

    var lastFilteredAppsRef by remember { mutableStateOf(apps) }
    var lastHideSystemRef by remember { mutableStateOf(settings.hideSystemApps) }
    val filteredApps by produceState(
        initialValue = emptyList<AppInfo>(),
        key1 = apps,
        key2 = searchQuery,
        key3 = settings.hideSystemApps,
    ) {
        val listOrToggleChanged = lastFilteredAppsRef !== apps || lastHideSystemRef != settings.hideSystemApps
        lastFilteredAppsRef = apps
        lastHideSystemRef = settings.hideSystemApps
        if (!listOrToggleChanged && searchQuery.isNotBlank()) {
            delay(PER_APP_FILTER_DEBOUNCE_MS)
        }
        value =
            withContext(Dispatchers.Default) {
                filterInstalledApps(
                    apps = apps,
                    searchQuery = searchQuery,
                    hideSystemApps = settings.hideSystemApps,
                )
            }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "header_top") {
            PerAppProxyTopHeader(
                isLoading = isLoading,
                isLoadingSystemApps = isLoadingSystemApps,
                selectedCount = settings.perAppPackages.size,
                visibleCount = filteredApps.size,
                isVpnRunning = isVpnRunning,
                onNavigateBack = handleBackNavigation,
                onTriggerVpnRestart = triggerVpnRestart,
            )
        }

        if (hasPendingVpnChanges) {
            item(key = "header_warning") {
                WarningBanner(
                    message = "分应用规则已修改，重连 VPN 后对隧道生效",
                    actionLabel = "立即重连",
                    onActionClick = triggerVpnRestart,
                )
            }
        }

        item(key = "header_mode") {
            PerAppProxyModeSelector(
                currentMode = settings.perAppMode,
                onModeChange = onModeChange,
            )
        }

        item(key = "header_search") {
            SearchField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = "搜索应用",
                placeholder = "搜索应用名称或包名",
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item(key = "header_controls") {
            PerAppProxyFilterControls(
                hideSystemApps = settings.hideSystemApps,
                showBatchActions = settings.perAppMode != PerAppMode.ALL,
                onHideSystemAppsChange = onHideSystemAppsChange,
                onSelectAllVisible = {
                    val visiblePkgs = filteredApps.map { it.packageName }.toSet()
                    onSetPackages(settings.perAppPackages + visiblePkgs)
                },
                onClearSelection = { onSetPackages(emptySet()) },
            )
        }

        if (isLoading) {
            item(key = "loading_state") {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveProgressIndicator(
                        stateDescriptionText = stringResource(R.string.cd_loading_apps),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        } else if (filteredApps.isEmpty()) {
            item(key = "empty_state") {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveStatusText(
                        text = if (searchQuery.isEmpty()) "未检测到已安装应用" else "未匹配到相关应用",
                        mode = LiveRegionMode.Polite,
                        color = ClashFluxTheme.colors.mutedText,
                        fontSize = 14.sp,
                    )
                }
            }
        } else {
            items(filteredApps, key = { it.packageName }) { app ->
                val isChecked =
                    when (settings.perAppMode) {
                        PerAppMode.ALL -> {
                            true
                        }

                        PerAppMode.BYPASS_SELECTED, PerAppMode.PROXY_SELECTED -> {
                            app.packageName in settings.perAppPackages
                        }
                    }
                PerAppProxyAppCard(
                    app = app,
                    isChecked = isChecked,
                    enabled = settings.perAppMode != PerAppMode.ALL,
                    iconCache = iconCache,
                    onToggle = { onTogglePackage(app.packageName) },
                )
            }
        }
    }

    if (showReconnectDialog) {
        PerAppProxyReconnectDialog(
            onDismiss = { showReconnectDialog = false },
            onReconnectAndExit = {
                showReconnectDialog = false
                markRulesApplied()
                onRestartVpn()
                onNavigateBack()
            },
            onExitWithoutReconnect = {
                showReconnectDialog = false
                onNavigateBack()
            },
        )
    }
}

private fun PackageManager.getInstalledPackagesCompat() =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        getInstalledPackages(0)
    }

internal suspend fun loadInstalledAppsSafely(
    loader: suspend () -> List<AppInfo>,
): List<AppInfo> = runSuspendCatching { loader() }.getOrDefault(emptyList())

internal suspend fun <T> loadAppIconSafely(
    loader: suspend () -> T,
): T? = runSuspendCatching { loader() }.getOrNull()
