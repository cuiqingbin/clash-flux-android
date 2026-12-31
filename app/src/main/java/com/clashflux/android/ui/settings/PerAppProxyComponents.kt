package com.clashflux.android.ui.settings

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.clashflux.android.R
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.AppInfo
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.AccessibleSwitchRow
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.semanticHeading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PerAppProxyTopHeader(
    isLoading: Boolean,
    isLoadingSystemApps: Boolean,
    selectedCount: Int,
    visibleCount: Int,
    isVpnRunning: Boolean,
    onNavigateBack: () -> Unit,
    onTriggerVpnRestart: () -> Unit,
) {
    ResponsiveHeaderRow(
        modifier = Modifier.fillMaxWidth(),
        stackThreshold = 320.dp,
        leading = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        painter = painterResource(R.drawable.ic_arrow_back),
                        contentDescription = stringResource(R.string.cd_navigate_back),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "分应用代理",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.semanticHeading(),
                    )
                    LiveStatusText(
                        text =
                            when {
                                isLoading -> "正在扫描已安装应用..."
                                isLoadingSystemApps -> "正在加载系统应用..."
                                else -> "已选 $selectedCount 个应用 · 显示 $visibleCount 个"
                            },
                        mode = LiveRegionMode.Polite,
                        fontSize = 11.sp,
                        color = ClashFluxTheme.colors.mutedText,
                    )
                }
            }
        },
        trailing = {
            if (isVpnRunning) {
                TextButton(onClick = onTriggerVpnRestart) {
                    Text(
                        "重连生效",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        },
    )
}

@Composable
internal fun PerAppProxyModeSelector(
    currentMode: PerAppMode,
    onModeChange: (PerAppMode) -> Unit,
) {
    // Mode selector: All / Blacklist / Whitelist
    ResponsiveChipGroup(
        modifier = Modifier.fillMaxWidth(),
        horizontalSpacing = 6.dp,
        verticalSpacing = 6.dp,
        selectableGroup = true,
    ) {
        listOf(
            PerAppMode.ALL to "全部代理",
            PerAppMode.BYPASS_SELECTED to "黑名单直连",
            PerAppMode.PROXY_SELECTED to "白名单代理",
        ).forEach { (mode, label) ->
            val selected = currentMode == mode
            AccessibleFilterChip(
                selected = selected,
                onClick = { onModeChange(mode) },
                label = { Text(label, fontSize = 12.sp) },
            )
        }
    }
}

@Composable
internal fun PerAppProxyFilterControls(
    hideSystemApps: Boolean,
    showBatchActions: Boolean,
    onHideSystemAppsChange: (Boolean) -> Unit,
    onSelectAllVisible: () -> Unit,
    onClearSelection: () -> Unit,
) {
    ResponsiveHeaderRow(
        modifier = Modifier.fillMaxWidth(),
        leading = {
            AccessibleSwitchRow(
                checked = hideSystemApps,
                onCheckedChange = onHideSystemAppsChange,
            ) {
                Text(
                    text = "隐藏系统应用",
                    fontSize = 12.sp,
                    color = ClashFluxTheme.colors.mutedText,
                )
            }
        },
        trailing = {
            if (showBatchActions) {
                TextButton(onClick = onSelectAllVisible) {
                    Text("全选当前", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                TextButton(onClick = onClearSelection) {
                    Text(
                        "清空已选",
                        fontSize = 12.sp,
                        color = ClashFluxTheme.colors.mutedText,
                    )
                }
            }
        },
    )
}

@Composable
internal fun PerAppProxyAppCard(
    app: AppInfo,
    isChecked: Boolean,
    enabled: Boolean,
    iconCache: LruCache<String, ImageBitmap>,
    onToggle: () -> Unit,
) {
    VergeCard(modifier = Modifier.fillMaxWidth()) {
        AccessibleCheckboxRow(
            checked = isChecked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconThumbnail(
                    packageName = app.packageName,
                    iconCache = iconCache,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = app.appName,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (app.isSystemApp) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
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
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PerAppProxyReconnectDialog(
    onDismiss: () -> Unit,
    onReconnectAndExit: () -> Unit,
    onExitWithoutReconnect: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("应用分应用代理变更", fontWeight = FontWeight.Bold) },
        text = { Text("当前 VPN 隧道正在运行，是否立即重连 VPN 使新的分应用规则生效？") },
        confirmButton = {
            Button(
                onClick = onReconnectAndExit,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
            ) {
                Text("重连并退出")
            }
        },
        dismissButton = {
            TextButton(onClick = onExitWithoutReconnect) {
                Text("稍后手动重连")
            }
        },
    )
}

@Composable
private fun AppIconThumbnail(
    packageName: String,
    iconCache: LruCache<String, ImageBitmap>,
) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = iconCache.get(packageName), key1 = packageName) {
        if (value == null) {
            value =
                withContext(Dispatchers.IO) {
                    loadAppIconSafely {
                        val drawable = context.packageManager.getApplicationIcon(packageName)
                        drawable.toBitmap(width = 72, height = 72).asImageBitmap()
                    }?.also { loaded ->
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
            modifier =
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Box(
            modifier =
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_android),
                contentDescription = null,
                tint = ClashFluxTheme.colors.mutedIcon,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
