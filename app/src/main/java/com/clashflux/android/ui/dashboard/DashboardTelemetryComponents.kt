package com.clashflux.android.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.TrafficProportionBar
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import com.clashflux.android.ui.components.WarningBanner
import com.clashflux.android.ui.components.calculatePeakSpeedBytes
import com.clashflux.android.ui.components.semanticHeading
import com.clashflux.android.ui.main.TelemetrySnapshot
import java.util.Locale
import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import com.clashflux.android.R
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun TrafficTelemetryCard(
    currentSpeedFlow: StateFlow<TrafficStats>,
    sessionTrafficFlow: StateFlow<TrafficStats>,
    totalTrafficFlow: StateFlow<TrafficStats>,
    speedHistoryFlow: StateFlow<List<TrafficStats>>,
    isTelemetryPaused: Boolean = false,
    pausedTelemetrySnapshot: TelemetrySnapshot? = null,
    onToggleTelemetryPaused: (() -> Unit)? = null
) {
    val displayedSpeed = if (isTelemetryPaused && pausedTelemetrySnapshot != null) {
        pausedTelemetrySnapshot.currentSpeed
    } else {
        currentSpeedFlow.collectAsStateWithLifecycle().value
    }
    val displayedSessionTraffic = if (isTelemetryPaused && pausedTelemetrySnapshot != null) {
        pausedTelemetrySnapshot.sessionTraffic
    } else {
        sessionTrafficFlow.collectAsStateWithLifecycle().value
    }
    val displayedTotalTraffic = if (isTelemetryPaused && pausedTelemetrySnapshot != null) {
        pausedTelemetrySnapshot.totalTraffic
    } else {
        totalTrafficFlow.collectAsStateWithLifecycle().value
    }
    val displayedSpeedHistory = if (isTelemetryPaused && pausedTelemetrySnapshot != null) {
        pausedTelemetrySnapshot.speedHistory
    } else {
        speedHistoryFlow.collectAsStateWithLifecycle().value
    }
    TrafficTelemetryCard(
        currentSpeed = displayedSpeed,
        sessionTraffic = displayedSessionTraffic,
        totalTraffic = displayedTotalTraffic,
        speedHistory = displayedSpeedHistory,
        isTelemetryPaused = isTelemetryPaused,
        onToggleTelemetryPaused = onToggleTelemetryPaused
    )
}

@Composable
internal fun TrafficTelemetryCard(
    currentSpeed: TrafficStats,
    sessionTraffic: TrafficStats,
    totalTraffic: TrafficStats,
    speedHistory: List<TrafficStats>,
    isTelemetryPaused: Boolean = false,
    onToggleTelemetryPaused: (() -> Unit)? = null
) {
    val peakSpeed = remember(speedHistory) { calculatePeakSpeedBytes(speedHistory) }
    val sessionTotal = sessionTraffic.totalBytes()
    val historicalTotal = maxOf(totalTraffic.totalBytes(), sessionTotal)
    val extendedColors = ClashFluxTheme.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val downloadColor = extendedColors.trafficDownload
    val uploadColor = extendedColors.trafficUpload
    val isLargeFont = LocalDensity.current.fontScale >= 1.5f

    VergeCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp)
    ) {
        ResponsiveHeaderRow(
            leading = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(primaryColor.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_speed),
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "实时速率与流量监控",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semanticHeading()
                    )
                }
            },
            trailingSpacing = 4.dp,
            trailing = {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = "峰值 ${TrafficStats.formatBytes(peakSpeed)}/s",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                        color = extendedColors.mutedText
                    )
                }
                if (onToggleTelemetryPaused != null) {
                    LiveStreamPauseButton(
                        isPaused = isTelemetryPaused,
                        pauseContentDescription = stringResource(R.string.cd_pause_telemetry),
                        resumeContentDescription = stringResource(R.string.cd_resume_telemetry),
                        onToggle = onToggleTelemetryPaused
                    )
                }
            }
        )

        if (isTelemetryPaused && onToggleTelemetryPaused != null) {
            Spacer(modifier = Modifier.height(8.dp))
            WarningBanner(
                message = "实时速率与图表已暂停更新（当前展示暂停时快照）",
                actionLabel = "点击恢复",
                onBannerClick = onToggleTelemetryPaused
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (isLargeFont) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_downward,
                    title = "下行速率",
                    usedText = "已用 ${TrafficStats.formatBytes(sessionTraffic.down)}",
                    speedText = currentSpeed.formatDownSpeed(),
                    accentColor = downloadColor,
                    modifier = Modifier.fillMaxWidth()
                )
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_upward,
                    title = "上行速率",
                    usedText = "已用 ${TrafficStats.formatBytes(sessionTraffic.up)}",
                    speedText = currentSpeed.formatUpSpeed(),
                    accentColor = uploadColor,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_downward,
                    title = "下行速率",
                    usedText = "已用 ${TrafficStats.formatBytes(sessionTraffic.down)}",
                    speedText = currentSpeed.formatDownSpeed(),
                    accentColor = downloadColor,
                    modifier = Modifier.weight(1f)
                )
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_upward,
                    title = "上行速率",
                    usedText = "已用 ${TrafficStats.formatBytes(sessionTraffic.up)}",
                    speedText = currentSpeed.formatUpSpeed(),
                    accentColor = uploadColor,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        VergeWaveSpeedChart(
            history = speedHistory,
            height = 56.dp,
            peakSpeedBytes = peakSpeed
        )

        Spacer(modifier = Modifier.height(10.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(12.dp)
                )
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ResponsiveHeaderRow(
                    leading = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(primaryColor)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "流量消耗统计",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.semanticHeading()
                            )
                        }
                    },
                    trailing = {
                        Text(
                            text = "累计总消耗: ${TrafficStats.formatBytes(historicalTotal)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.Bold,
                            color = primaryColor
                        )
                    }
                )

                val sessionTotalTile: @Composable (Modifier) -> Unit = { tileModifier ->
                    Column(
                        modifier = tileModifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .semantics(mergeDescendants = true) {}
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "本次总消耗",
                            style = MaterialTheme.typography.labelSmall,
                            color = extendedColors.mutedText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = TrafficStats.formatBytes(sessionTotal),
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                val sessionDownloadTile: @Composable (Modifier) -> Unit = { tileModifier ->
                    Column(
                        modifier = tileModifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .semantics(mergeDescendants = true) {}
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.DOWNLOAD,
                            valueText = "下行已用",
                            color = downloadColor,
                            textStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            iconSize = 12.dp,
                            maxLines = 2,
                            mergeSemantics = false
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = TrafficStats.formatBytes(sessionTraffic.down),
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                val sessionUploadTile: @Composable (Modifier) -> Unit = { tileModifier ->
                    Column(
                        modifier = tileModifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .semantics(mergeDescendants = true) {}
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.UPLOAD,
                            valueText = "上行已用",
                            color = uploadColor,
                            textStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            iconSize = 12.dp,
                            maxLines = 2,
                            mergeSemantics = false
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = TrafficStats.formatBytes(sessionTraffic.up),
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (isLargeFont) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        sessionTotalTile(Modifier.fillMaxWidth())
                        sessionDownloadTile(Modifier.fillMaxWidth())
                        sessionUploadTile(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        sessionTotalTile(Modifier.weight(1f))
                        sessionDownloadTile(Modifier.weight(1f))
                        sessionUploadTile(Modifier.weight(1f))
                    }
                }

                TrafficProportionBar(
                    downloadBytes = sessionTraffic.down,
                    uploadBytes = sessionTraffic.up
                )
            }
        }
    }
}

@Composable
private fun TelemetryRateCard(
    @DrawableRes iconRes: Int,
    title: String,
    usedText: String,
    speedText: String,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accentColor.copy(alpha = 0.08f))
            .border(
                width = 1.dp,
                color = accentColor.copy(alpha = 0.25f),
                shape = RoundedCornerShape(14.dp)
            )
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 12.dp, vertical = 11.dp)
    ) {
        Column {
            ResponsiveHeaderRow(
                stackThreshold = 130.dp,
                leading = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(iconRes),
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor
                        )
                    }
                },
                trailing = {
                    Text(
                        text = usedText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.Medium,
                        color = accentColor
                    )
                }
            )

            Spacer(modifier = Modifier.height(3.dp))

            Text(
                text = speedText,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

internal fun formatDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
}
