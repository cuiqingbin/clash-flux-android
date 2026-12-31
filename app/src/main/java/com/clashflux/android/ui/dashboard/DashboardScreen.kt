package com.clashflux.android.ui.dashboard

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SegmentedModeSelector
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.semanticHeading
import com.clashflux.android.ui.main.TelemetrySnapshot
import kotlinx.coroutines.flow.StateFlow

@Composable
fun DashboardScreen(
    status: ConnectionStatus,
    currentSpeedFlow: StateFlow<TrafficStats>,
    speedHistoryFlow: StateFlow<List<TrafficStats>>,
    sessionTrafficFlow: StateFlow<TrafficStats>,
    totalTrafficFlow: StateFlow<TrafficStats>,
    connectedDurationSecondsFlow: StateFlow<Long>,
    selectedMode: ProxyMode,
    currentProfileName: String,
    currentNodeName: String,
    onToggleConnection: () -> Unit,
    onModeSelected: (ProxyMode) -> Unit,
    onNavigateToProxies: () -> Unit,
    onNavigateToProfiles: () -> Unit,
    modifier: Modifier = Modifier,
    currentNodeDelay: Int = -1,
    isTelemetryPaused: Boolean = false,
    pausedTelemetrySnapshot: TelemetrySnapshot? = null,
    onToggleTelemetryPaused: (() -> Unit)? = null,
) {
    DashboardScreenLayout(
        status = status,
        selectedMode = selectedMode,
        currentProfileName = currentProfileName,
        currentNodeName = currentNodeName,
        onToggleConnection = onToggleConnection,
        onModeSelected = onModeSelected,
        onNavigateToProxies = onNavigateToProxies,
        onNavigateToProfiles = onNavigateToProfiles,
        modifier = modifier,
        currentNodeDelay = currentNodeDelay,
        heroCard = { isConnected, isConnecting ->
            HeroConnectionCard(
                status = status,
                isConnected = isConnected,
                isConnecting = isConnecting,
                currentProfileName = currentProfileName,
                currentNodeName = currentNodeName,
                onToggleConnection = onToggleConnection,
                onNavigateToProxies = onNavigateToProxies,
                connectedDurationSecondsFlow = connectedDurationSecondsFlow,
            )
        },
        telemetryCard = {
            TrafficTelemetryCard(
                currentSpeedFlow = currentSpeedFlow,
                sessionTrafficFlow = sessionTrafficFlow,
                totalTrafficFlow = totalTrafficFlow,
                speedHistoryFlow = speedHistoryFlow,
                isTelemetryPaused = isTelemetryPaused,
                pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                onToggleTelemetryPaused = onToggleTelemetryPaused,
            )
        },
    )
}

@Composable
fun DashboardScreen(
    status: ConnectionStatus,
    currentSpeed: TrafficStats,
    speedHistory: List<TrafficStats>,
    selectedMode: ProxyMode,
    currentProfileName: String,
    currentNodeName: String,
    onToggleConnection: () -> Unit,
    onModeSelected: (ProxyMode) -> Unit,
    onNavigateToProxies: () -> Unit,
    onNavigateToProfiles: () -> Unit,
    modifier: Modifier = Modifier,
    sessionTraffic: TrafficStats = TrafficStats(0, 0),
    totalTraffic: TrafficStats = TrafficStats(0, 0),
    connectedDurationSeconds: Long = 0L,
    currentNodeDelay: Int = -1,
    isTelemetryPaused: Boolean = false,
    onToggleTelemetryPaused: (() -> Unit)? = null,
) {
    DashboardScreenLayout(
        status = status,
        selectedMode = selectedMode,
        currentProfileName = currentProfileName,
        currentNodeName = currentNodeName,
        onToggleConnection = onToggleConnection,
        onModeSelected = onModeSelected,
        onNavigateToProxies = onNavigateToProxies,
        onNavigateToProfiles = onNavigateToProfiles,
        modifier = modifier,
        currentNodeDelay = currentNodeDelay,
        heroCard = { isConnected, isConnecting ->
            HeroConnectionCard(
                status = status,
                isConnected = isConnected,
                isConnecting = isConnecting,
                currentProfileName = currentProfileName,
                currentNodeName = currentNodeName,
                connectedDurationSeconds = connectedDurationSeconds,
                onToggleConnection = onToggleConnection,
                onNavigateToProxies = onNavigateToProxies,
            )
        },
        telemetryCard = {
            TrafficTelemetryCard(
                currentSpeed = currentSpeed,
                sessionTraffic = sessionTraffic,
                totalTraffic = totalTraffic,
                speedHistory = speedHistory,
                isTelemetryPaused = isTelemetryPaused,
                onToggleTelemetryPaused = onToggleTelemetryPaused,
            )
        },
    )
}

@Composable
private fun DashboardScreenLayout(
    status: ConnectionStatus,
    selectedMode: ProxyMode,
    currentProfileName: String,
    currentNodeName: String,
    onToggleConnection: () -> Unit,
    onModeSelected: (ProxyMode) -> Unit,
    onNavigateToProxies: () -> Unit,
    onNavigateToProfiles: () -> Unit,
    modifier: Modifier,
    currentNodeDelay: Int,
    heroCard: @Composable (isConnected: Boolean, isConnecting: Boolean) -> Unit,
    telemetryCard: @Composable () -> Unit,
) {
    val scrollState = rememberScrollState()
    val isConnected = status == ConnectionStatus.Connected
    val isConnecting = status == ConnectionStatus.Connecting || status == ConnectionStatus.Disconnecting
    val extendedColors = ClashFluxTheme.colors

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        heroCard(isConnected, isConnecting)

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val isLargeFont = LocalDensity.current.fontScale >= 1.5f
            val modeDesc =
                when (selectedMode) {
                    ProxyMode.Rule -> "按规则智能分流国内外流量"
                    ProxyMode.Global -> "全部流量通过选定节点代理"
                    ProxyMode.Direct -> "全部流量直接连接不走代理"
                }
            if (isLargeFont) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "代理转发模式",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.semanticHeading(),
                    )
                    Text(
                        text = modeDesc,
                        style = MaterialTheme.typography.labelSmall,
                        color = extendedColors.mutedText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                ResponsiveHeaderRow(
                    modifier = Modifier.padding(horizontal = 4.dp),
                    leading = {
                        Text(
                            text = "代理转发模式",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.semanticHeading(),
                        )
                    },
                    trailing = {
                        Text(
                            text = modeDesc,
                            style = MaterialTheme.typography.labelSmall,
                            color = extendedColors.mutedText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }

            SegmentedModeSelector(
                selectedMode = selectedMode,
                onModeSelected = onModeSelected,
            )
        }

        telemetryCard()

        val stackShortcuts = LocalDensity.current.fontScale >= 1.5f
        val profileShortcut: @Composable (Modifier) -> Unit = { cardModifier ->
            DashboardShortcutCard(
                modifier = cardModifier,
                icon = R.drawable.ic_dns,
                accentColor = extendedColors.info,
                label = "当前配置订阅",
                value = currentProfileName.ifEmpty { "未选择配置" },
                actionHint = "点击管理配置与分流规则",
                onClick = onNavigateToProfiles,
            )
        }
        val proxyShortcut: @Composable (Modifier) -> Unit = { cardModifier ->
            DashboardShortcutCard(
                modifier = cardModifier,
                icon = R.drawable.ic_public,
                accentColor = extendedColors.trafficDownload,
                label = "当前出站节点",
                value = currentNodeName.ifEmpty { "未配置节点" },
                actionHint = "点击切换节点或延迟测速",
                onClick = onNavigateToProxies,
                trailingContent = {
                    if (currentNodeDelay > 0) {
                        LatencyBadge(delay = currentNodeDelay)
                    } else {
                        ShortcutChevronIcon()
                    }
                },
            )
        }

        if (stackShortcuts) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                profileShortcut(Modifier.fillMaxWidth())
                proxyShortcut(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                profileShortcut(Modifier.weight(1f))
                proxyShortcut(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DashboardShortcutCard(
    @DrawableRes icon: Int,
    accentColor: Color,
    label: String,
    value: String,
    actionHint: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingContent: @Composable () -> Unit = { ShortcutChevronIcon() },
) {
    val extendedColors = ClashFluxTheme.colors
    VergeCard(
        modifier = modifier,
        contentPadding = PaddingValues(15.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(accentColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(19.dp),
                )
            }

            trailingContent()
        }

        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = extendedColors.mutedText,
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = actionHint,
            style = MaterialTheme.typography.labelSmall,
            color = accentColor,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ShortcutChevronIcon() {
    Box(
        modifier =
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = ClashFluxTheme.colors.mutedIcon,
            modifier = Modifier.size(16.dp),
        )
    }
}
