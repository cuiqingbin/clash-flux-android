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
    TrafficTelemetryCardContent(
        currentSpeedFlow = currentSpeedFlow,
        sessionTrafficFlow = sessionTrafficFlow,
        totalTrafficFlow = totalTrafficFlow,
        speedHistoryFlow = speedHistoryFlow,
        fallbackCurrentSpeed = TrafficStats(0, 0),
        fallbackSessionTraffic = TrafficStats(0, 0),
        fallbackTotalTraffic = TrafficStats(0, 0),
        fallbackSpeedHistory = emptyList(),
        isTelemetryPaused = isTelemetryPaused,
        pausedTelemetrySnapshot = pausedTelemetrySnapshot,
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
    TrafficTelemetryCardContent(
        currentSpeedFlow = null,
        sessionTrafficFlow = null,
        totalTrafficFlow = null,
        speedHistoryFlow = null,
        fallbackCurrentSpeed = currentSpeed,
        fallbackSessionTraffic = sessionTraffic,
        fallbackTotalTraffic = totalTraffic,
        fallbackSpeedHistory = speedHistory,
        isTelemetryPaused = isTelemetryPaused,
        pausedTelemetrySnapshot = null,
        onToggleTelemetryPaused = onToggleTelemetryPaused
    )
}

@Composable
private fun TrafficTelemetryCardContent(
    currentSpeedFlow: StateFlow<TrafficStats>?,
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    totalTrafficFlow: StateFlow<TrafficStats>?,
    speedHistoryFlow: StateFlow<List<TrafficStats>>?,
    fallbackCurrentSpeed: TrafficStats,
    fallbackSessionTraffic: TrafficStats,
    fallbackTotalTraffic: TrafficStats,
    fallbackSpeedHistory: List<TrafficStats>,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    onToggleTelemetryPaused: (() -> Unit)?
) {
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
                PeakSpeedBadge(
                    speedHistoryFlow = speedHistoryFlow,
                    fallbackSpeedHistory = fallbackSpeedHistory,
                    isTelemetryPaused = isTelemetryPaused,
                    pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                    mutedTextColor = extendedColors.mutedText
                )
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
                    accentColor = downloadColor,
                    usedContent = {
                        TelemetryUsedBytesText(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = false,
                            accentColor = downloadColor
                        )
                    },
                    speedContent = {
                        TelemetryCurrentSpeedText(
                            currentSpeedFlow = currentSpeedFlow,
                            fallbackCurrentSpeed = fallbackCurrentSpeed,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = false
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_upward,
                    title = "上行速率",
                    accentColor = uploadColor,
                    usedContent = {
                        TelemetryUsedBytesText(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = true,
                            accentColor = uploadColor
                        )
                    },
                    speedContent = {
                        TelemetryCurrentSpeedText(
                            currentSpeedFlow = currentSpeedFlow,
                            fallbackCurrentSpeed = fallbackCurrentSpeed,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = true
                        )
                    },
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
                    accentColor = downloadColor,
                    usedContent = {
                        TelemetryUsedBytesText(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = false,
                            accentColor = downloadColor
                        )
                    },
                    speedContent = {
                        TelemetryCurrentSpeedText(
                            currentSpeedFlow = currentSpeedFlow,
                            fallbackCurrentSpeed = fallbackCurrentSpeed,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = false
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
                TelemetryRateCard(
                    iconRes = R.drawable.ic_arrow_upward,
                    title = "上行速率",
                    accentColor = uploadColor,
                    usedContent = {
                        TelemetryUsedBytesText(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = true,
                            accentColor = uploadColor
                        )
                    },
                    speedContent = {
                        TelemetryCurrentSpeedText(
                            currentSpeedFlow = currentSpeedFlow,
                            fallbackCurrentSpeed = fallbackCurrentSpeed,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            isUpload = true
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (speedHistoryFlow != null) {
            VergeWaveSpeedChart(
                speedHistoryFlow = speedHistoryFlow,
                height = 56.dp,
                isTelemetryPaused = isTelemetryPaused,
                pausedHistory = pausedTelemetrySnapshot?.speedHistory
            )
        } else {
            VergeWaveSpeedChart(
                history = fallbackSpeedHistory,
                height = 56.dp
            )
        }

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
                        HistoricalTotalText(
                            totalTrafficFlow = totalTrafficFlow,
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackTotalTraffic = fallbackTotalTraffic,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            primaryColor = primaryColor
                        )
                    }
                )

                if (isLargeFont) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SessionTotalTile(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            mutedTextColor = extendedColors.mutedText,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SessionDirectionTile(
                            direction = TrafficDirection.DOWNLOAD,
                            label = "下行已用",
                            color = downloadColor,
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SessionDirectionTile(
                            direction = TrafficDirection.UPLOAD,
                            label = "上行已用",
                            color = uploadColor,
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SessionTotalTile(
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            mutedTextColor = extendedColors.mutedText,
                            modifier = Modifier.weight(1f)
                        )
                        SessionDirectionTile(
                            direction = TrafficDirection.DOWNLOAD,
                            label = "下行已用",
                            color = downloadColor,
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            modifier = Modifier.weight(1f)
                        )
                        SessionDirectionTile(
                            direction = TrafficDirection.UPLOAD,
                            label = "上行已用",
                            color = uploadColor,
                            sessionTrafficFlow = sessionTrafficFlow,
                            fallbackSessionTraffic = fallbackSessionTraffic,
                            isTelemetryPaused = isTelemetryPaused,
                            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                LiveTrafficProportionBar(
                    sessionTrafficFlow = sessionTrafficFlow,
                    fallbackSessionTraffic = fallbackSessionTraffic,
                    isTelemetryPaused = isTelemetryPaused,
                    pausedTelemetrySnapshot = pausedTelemetrySnapshot
                )
            }
        }
    }
}

@Composable
private fun PeakSpeedBadge(
    speedHistoryFlow: StateFlow<List<TrafficStats>>?,
    fallbackSpeedHistory: List<TrafficStats>,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    mutedTextColor: Color
) {
    val speedHistory = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.speedHistory
        speedHistoryFlow != null -> speedHistoryFlow.collectAsStateWithLifecycle().value
        else -> fallbackSpeedHistory
    }
    val peakSpeed = remember(speedHistory) { calculatePeakSpeedBytes(speedHistory) }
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
            color = mutedTextColor
        )
    }
}

@Composable
private fun TelemetryUsedBytesText(
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    isUpload: Boolean,
    accentColor: Color
) {
    val sessionTraffic = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.sessionTraffic
        sessionTrafficFlow != null -> sessionTrafficFlow.collectAsStateWithLifecycle().value
        else -> fallbackSessionTraffic
    }
    val bytes = if (isUpload) sessionTraffic.up else sessionTraffic.down
    Text(
        text = "已用 ${TrafficStats.formatBytes(bytes)}",
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.Medium,
        color = accentColor
    )
}

@Composable
private fun TelemetryCurrentSpeedText(
    currentSpeedFlow: StateFlow<TrafficStats>?,
    fallbackCurrentSpeed: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    isUpload: Boolean
) {
    val currentSpeed = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.currentSpeed
        currentSpeedFlow != null -> currentSpeedFlow.collectAsStateWithLifecycle().value
        else -> fallbackCurrentSpeed
    }
    Text(
        text = if (isUpload) currentSpeed.formatUpSpeed() else currentSpeed.formatDownSpeed(),
        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.ExtraBold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun HistoricalTotalText(
    totalTrafficFlow: StateFlow<TrafficStats>?,
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackTotalTraffic: TrafficStats,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    primaryColor: Color
) {
    val totalTraffic = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.totalTraffic
        totalTrafficFlow != null -> totalTrafficFlow.collectAsStateWithLifecycle().value
        else -> fallbackTotalTraffic
    }
    val sessionTraffic = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.sessionTraffic
        sessionTrafficFlow != null -> sessionTrafficFlow.collectAsStateWithLifecycle().value
        else -> fallbackSessionTraffic
    }
    val historicalTotal = maxOf(totalTraffic.totalBytes(), sessionTraffic.totalBytes())
    Text(
        text = "累计总消耗: ${TrafficStats.formatBytes(historicalTotal)}",
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.Bold,
        color = primaryColor
    )
}

private enum class SessionMetricField { TOTAL, DOWNLOAD, UPLOAD }

@Composable
private fun SessionTotalTile(
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    mutedTextColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 9.dp, vertical = 6.dp)
    ) {
        Text(
            text = "本次总消耗",
            style = MaterialTheme.typography.labelSmall,
            color = mutedTextColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        SessionTrafficValueText(
            sessionTrafficFlow = sessionTrafficFlow,
            fallbackSessionTraffic = fallbackSessionTraffic,
            isTelemetryPaused = isTelemetryPaused,
            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
            field = SessionMetricField.TOTAL
        )
    }
}

@Composable
private fun SessionDirectionTile(
    direction: TrafficDirection,
    label: String,
    color: Color,
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 9.dp, vertical = 6.dp)
    ) {
        TrafficDirectionCounter(
            direction = direction,
            valueText = label,
            color = color,
            textStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            iconSize = 12.dp,
            maxLines = 2,
            mergeSemantics = false
        )
        Spacer(modifier = Modifier.height(2.dp))
        SessionTrafficValueText(
            sessionTrafficFlow = sessionTrafficFlow,
            fallbackSessionTraffic = fallbackSessionTraffic,
            isTelemetryPaused = isTelemetryPaused,
            pausedTelemetrySnapshot = pausedTelemetrySnapshot,
            field = if (direction == TrafficDirection.UPLOAD) SessionMetricField.UPLOAD else SessionMetricField.DOWNLOAD
        )
    }
}

@Composable
private fun SessionTrafficValueText(
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?,
    field: SessionMetricField
) {
    val sessionTraffic = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.sessionTraffic
        sessionTrafficFlow != null -> sessionTrafficFlow.collectAsStateWithLifecycle().value
        else -> fallbackSessionTraffic
    }
    val bytes = when (field) {
        SessionMetricField.TOTAL -> sessionTraffic.totalBytes()
        SessionMetricField.DOWNLOAD -> sessionTraffic.down
        SessionMetricField.UPLOAD -> sessionTraffic.up
    }
    Text(
        text = TrafficStats.formatBytes(bytes),
        style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.ExtraBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun LiveTrafficProportionBar(
    sessionTrafficFlow: StateFlow<TrafficStats>?,
    fallbackSessionTraffic: TrafficStats,
    isTelemetryPaused: Boolean,
    pausedTelemetrySnapshot: TelemetrySnapshot?
) {
    val sessionTraffic = when {
        isTelemetryPaused && pausedTelemetrySnapshot != null -> pausedTelemetrySnapshot.sessionTraffic
        sessionTrafficFlow != null -> sessionTrafficFlow.collectAsStateWithLifecycle().value
        else -> fallbackSessionTraffic
    }
    TrafficProportionBar(
        downloadBytes = sessionTraffic.down,
        uploadBytes = sessionTraffic.up
    )
}

@Composable
private fun TelemetryRateCard(
    @DrawableRes iconRes: Int,
    title: String,
    accentColor: Color,
    usedContent: @Composable () -> Unit,
    speedContent: @Composable () -> Unit,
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
                    usedContent()
                }
            )

            Spacer(modifier = Modifier.height(3.dp))

            speedContent()
        }
    }
}

internal fun formatDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
}
