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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxThemeDefaults
import com.clashflux.android.theme.VergePrimary
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.TrafficProportionBar
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import java.util.Locale

@Composable
internal fun TrafficTelemetryCard(
    currentSpeed: TrafficStats,
    sessionTraffic: TrafficStats,
    totalTraffic: TrafficStats,
    speedHistory: List<TrafficStats>
) {
    val peakSpeed = (speedHistory.maxOfOrNull { maxOf(it.down, it.up) } ?: 0L)
    val sessionTotal = sessionTraffic.totalBytes()
    val historicalTotal = maxOf(totalTraffic.totalBytes(), sessionTotal)
    val extendedColors = ClashFluxThemeDefaults.colors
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
                            .background(VergePrimary.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Speed,
                            contentDescription = null,
                            tint = VergePrimary,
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
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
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
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f)
                    )
                }
            }
        )

        Spacer(modifier = Modifier.height(12.dp))

        val downloadCard: @Composable (Modifier) -> Unit = { boxModifier ->
            Box(
                modifier = boxModifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(downloadColor.copy(alpha = 0.08f))
                    .border(
                        width = 1.dp,
                        color = downloadColor.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 11.dp)
            ) {
                Column {
                    ResponsiveHeaderRow(
                        leading = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.ArrowDownward,
                                    contentDescription = null,
                                    tint = downloadColor,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "下行速率",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = downloadColor
                                )
                            }
                        },
                        trailing = {
                            Text(
                                text = "已用 ${TrafficStats.formatBytes(sessionTraffic.down)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                fontWeight = FontWeight.Medium,
                                color = downloadColor.copy(alpha = 0.9f)
                            )
                        }
                    )

                    Spacer(modifier = Modifier.height(3.dp))

                    Text(
                        text = currentSpeed.formatDownSpeed(),
                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        val uploadCard: @Composable (Modifier) -> Unit = { boxModifier ->
            Box(
                modifier = boxModifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(uploadColor.copy(alpha = 0.08f))
                    .border(
                        width = 1.dp,
                        color = uploadColor.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 11.dp)
            ) {
                Column {
                    ResponsiveHeaderRow(
                        leading = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.ArrowUpward,
                                    contentDescription = null,
                                    tint = uploadColor,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "上行速率",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = uploadColor
                                )
                            }
                        },
                        trailing = {
                            Text(
                                text = "已用 ${TrafficStats.formatBytes(sessionTraffic.up)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                fontWeight = FontWeight.Medium,
                                color = uploadColor.copy(alpha = 0.9f)
                            )
                        }
                    )

                    Spacer(modifier = Modifier.height(3.dp))

                    Text(
                        text = currentSpeed.formatUpSpeed(),
                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        if (isLargeFont) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                downloadCard(Modifier.fillMaxWidth())
                uploadCard(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                downloadCard(Modifier.weight(1f))
                uploadCard(Modifier.weight(1f))
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        VergeWaveSpeedChart(
            history = speedHistory,
            height = 56.dp
        )

        Spacer(modifier = Modifier.height(10.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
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
                                    .background(VergePrimary)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "流量消耗统计",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            )
                        }
                    },
                    trailing = {
                        Text(
                            text = "累计总消耗: ${TrafficStats.formatBytes(historicalTotal)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.Bold,
                            color = VergePrimary
                        )
                    }
                )

                val sessionTotalTile: @Composable (Modifier) -> Unit = { tileModifier ->
                    Column(
                        modifier = tileModifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "本次总消耗",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.56f),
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
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.DOWNLOAD,
                            valueText = "下行已用",
                            color = downloadColor,
                            textStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            iconSize = 12.dp,
                            maxLines = 2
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
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    ) {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.UPLOAD,
                            valueText = "上行已用",
                            color = uploadColor,
                            textStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            iconSize = 12.dp,
                            maxLines = 2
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

internal fun formatDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
}
