package com.clashflux.android.ui.settings

import android.content.pm.ApplicationInfo
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.clashflux.android.R
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.AppInfo
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.AccessibleSwitchRow
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.WarningBanner
import com.clashflux.android.ui.components.semanticHeading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.painterResource

internal fun hasPendingPerAppVpnChanges(
    isVpnRunning: Boolean,
    currentMode: PerAppMode,
    currentPackages: Set<String>,
    baselineMode: PerAppMode,
    baselinePackages: Set<String>
): Boolean = isVpnRunning && (currentMode != baselineMode || currentPackages != baselinePackages)

internal fun sortInstalledApps(apps: List<AppInfo>): List<AppInfo> =
    apps.sortedWith(compareBy({ it.isSystemApp }, { it.appName.lowercase() }))

internal fun filterInstalledApps(
    apps: List<AppInfo>,
    searchQuery: String,
    hideSystemApps: Boolean
): List<AppInfo> {
    val query = searchQuery.trim()
    return apps.filter { app ->
        val systemOk = !hideSystemApps || !app.isSystemApp
        val queryOk = query.isEmpty() ||
            app.appName.contains(query, ignoreCase = true) ||
            app.packageName.contains(query, ignoreCase = true)
        systemOk && queryOk
    }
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
    appliedPerAppPackages: Set<String>? = null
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
    val hasPendingVpnChanges = hasPendingPerAppVpnChanges(
        isVpnRunning = isVpnRunning,
        currentMode = settings.perAppMode,
        currentPackages = settings.perAppPackages,
        baselineMode = baselineMode,
        baselinePackages = baselinePackages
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

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            try {
                val pm = context.packageManager
                val selfPkg = context.packageName
                val unsorted = pm.getInstalledPackages(0).mapNotNull { pkg ->
                    val ai = pkg.applicationInfo ?: return@mapNotNull null
                    if (pkg.packageName == selfPkg) return@mapNotNull null
                    val name = pm.getApplicationLabel(ai).toString()
                    val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    AppInfo(
                        packageName = pkg.packageName,
                        appName = name,
                        isSystemApp = isSystem
                    )
                }
                sortInstalledApps(unsorted)
            } catch (_: Exception) {
                emptyList()
            }
        }
        apps = loaded
        isLoading = false
    }

    val filteredApps = remember(apps, searchQuery, settings.hideSystemApps) {
        filterInstalledApps(
            apps = apps,
            searchQuery = searchQuery,
            hideSystemApps = settings.hideSystemApps
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = handleBackNavigation) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.cd_navigate_back)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "分应用代理",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.semanticHeading()
                )
                LiveStatusText(
                    text = if (isLoading) {
                        "正在扫描已安装应用..."
                    } else {
                        "已选 ${settings.perAppPackages.size} 个应用 · 显示 ${filteredApps.size} 个"
                    },
                    mode = LiveRegionMode.Polite,
                    fontSize = 11.sp,
                    color = ClashFluxTheme.colors.mutedText
                )
            }
            if (isVpnRunning) {
                TextButton(onClick = triggerVpnRestart) {
                    Text(
                        "重连生效",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (hasPendingVpnChanges) {
            WarningBanner(
                message = "分应用规则已修改，重连 VPN 后对隧道生效",
                actionLabel = "立即重连",
                onActionClick = triggerVpnRestart
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Mode selector: All / Blacklist / Whitelist
        ResponsiveChipGroup(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalSpacing = 6.dp,
            verticalSpacing = 6.dp
        ) {
            listOf(
                PerAppMode.ALL to "全部代理",
                PerAppMode.BYPASS_SELECTED to "黑名单直连",
                PerAppMode.PROXY_SELECTED to "白名单代理"
            ).forEach { (mode, label) ->
                val selected = settings.perAppMode == mode
                FilterChip(
                    selected = selected,
                    onClick = { onModeChange(mode) },
                    label = { Text(label, fontSize = 12.sp) },
                    shape = RoundedCornerShape(8.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        selectedLabelColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        SearchField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = "搜索应用",
            placeholder = "搜索应用名称或包名",
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(6.dp))

        ResponsiveHeaderRow(
            modifier = Modifier.fillMaxWidth(),
            leading = {
                AccessibleSwitchRow(
                    checked = settings.hideSystemApps,
                    onCheckedChange = onHideSystemAppsChange
                ) {
                    Text(
                        text = "隐藏系统应用",
                        fontSize = 12.sp,
                        color = ClashFluxTheme.colors.mutedText
                    )
                }
            },
            trailing = {
                if (settings.perAppMode != PerAppMode.ALL) {
                    TextButton(onClick = {
                        val visiblePkgs = filteredApps.map { it.packageName }.toSet()
                        onSetPackages(settings.perAppPackages + visiblePkgs)
                    }) {
                        Text("全选当前", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(onClick = {
                        onSetPackages(emptySet())
                    }) {
                        Text(
                            "清空已选",
                            fontSize = 12.sp,
                            color = ClashFluxTheme.colors.mutedText
                        )
                    }
                }
            }
        )

        Spacer(modifier = Modifier.height(6.dp))

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                LiveProgressIndicator(
                    stateDescriptionText = stringResource(R.string.cd_loading_apps),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        } else if (filteredApps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                LiveStatusText(
                    text = if (searchQuery.isEmpty()) "未检测到已安装应用" else "未匹配到相关应用",
                    mode = LiveRegionMode.Polite,
                    color = ClashFluxTheme.colors.mutedText,
                    fontSize = 14.sp
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredApps, key = { it.packageName }) { app ->
                    val isChecked = when (settings.perAppMode) {
                        PerAppMode.ALL -> true
                        PerAppMode.BYPASS_SELECTED, PerAppMode.PROXY_SELECTED ->
                            app.packageName in settings.perAppPackages
                    }
                    VergeCard(modifier = Modifier.fillMaxWidth()) {
                        AccessibleCheckboxRow(
                            checked = isChecked,
                            onCheckedChange = { onTogglePackage(app.packageName) },
                            enabled = settings.perAppMode != PerAppMode.ALL
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AppIconThumbnail(
                                    packageName = app.packageName,
                                    iconCache = iconCache
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = app.appName,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (app.isSystemApp) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                                            ) {
                                                Text(text = "系统", fontSize = 9.sp)
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = app.packageName,
                                        fontSize = 11.sp,
                                        color = ClashFluxTheme.colors.mutedText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showReconnectDialog) {
        AlertDialog(
            onDismissRequest = { showReconnectDialog = false },
            title = { Text("应用分应用代理变更", fontWeight = FontWeight.Bold) },
            text = { Text("当前 VPN 隧道正在运行，是否立即重连 VPN 使新的分应用规则生效？") },
            confirmButton = {
                Button(
                    onClick = {
                        showReconnectDialog = false
                        markRulesApplied()
                        onRestartVpn()
                        onNavigateBack()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text("重连并退出")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showReconnectDialog = false
                        onNavigateBack()
                    }
                ) {
                    Text("稍后手动重连")
                }
            }
        )
    }
}

@Composable
private fun AppIconThumbnail(
    packageName: String,
    iconCache: LruCache<String, ImageBitmap>
) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = iconCache.get(packageName), key1 = packageName) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val drawable = context.packageManager.getApplicationIcon(packageName)
                    drawable.toBitmap(width = 72, height = 72).asImageBitmap()
                }.getOrNull()?.also { loaded ->
                    iconCache.put(packageName, loaded)
                }
            }
        }
    }

    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = null,
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_android),
                contentDescription = null,
                tint = ClashFluxTheme.colors.mutedIcon,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
