package com.clashflux.android.ui.connections

import android.content.pm.PackageManager
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxThemeDefaults
import com.clashflux.android.theme.VergePrimary
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.accessibleCardLongPressAction

@Composable
internal fun ConnectionItemRow(
    item: ConnectionItem,
    processLabel: String,
    onLongClick: () -> Unit,
    onClose: () -> Unit
) {
    val host = item.metadata.host.ifEmpty { item.metadata.destinationIP }
    val port = item.metadata.destinationPort
    val hostDisplay = if (port.isNotEmpty()) "$host:$port" else host
    val finalOutbound = resolveFinalOutbound(item.chains)
    val chainDisplay = formatConnectionChain(item.chains)
    val isReject = finalOutbound.equals("REJECT", ignoreCase = true) ||
        finalOutbound.equals("REJECT-DROP", ignoreCase = true)
    val isDirect = finalOutbound.equals("DIRECT", ignoreCase = true)
    val extendedColors = ClashFluxThemeDefaults.colors
    val chainColor = when {
        isReject -> extendedColors.latencyBad
        isDirect -> extendedColors.trafficDownload
        else -> VergePrimary
    }
    val netColor = if (item.metadata.network.equals("UDP", ignoreCase = true)) {
        Color(0xFF8B5CF6)
    } else {
        VergePrimary
    }
    val copyActionLabel = stringResource(R.string.cd_connection_copy, hostDisplay)
    val closeActionLabel = stringResource(R.string.cd_connection_close, hostDisplay)

    VergeCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .accessibleCardLongPressAction(
                actionLabel = copyActionLabel,
                onAction = onLongClick
            ),
        contentPadding = PaddingValues(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                ResponsiveHeaderRow(
                    leading = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(netColor.copy(alpha = 0.14f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = item.metadata.network.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = netColor
                                )
                            }

                            Spacer(modifier = Modifier.width(6.dp))

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(chainColor.copy(alpha = 0.12f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = when {
                                        isReject -> "拦截"
                                        isDirect -> "直连"
                                        else -> "代理"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = chainColor
                                )
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            Text(
                                text = hostDisplay,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    trailing = {
                        if (item.start.isNotEmpty()) {
                            Text(
                                text = item.start,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            )
                        }
                    }
                )

                Spacer(modifier = Modifier.height(5.dp))

                val middleText = buildString {
                    if (processLabel.isNotBlank()) {
                        append(processLabel)
                        append(" · ")
                    }
                    append("规则: ")
                    append(item.rule)
                    append(" ➔ ")
                    append(chainDisplay)
                }
                Text(
                    text = middleText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(4.dp))

                ResponsiveHeaderRow(
                    leading = {
                        val srcText = if (item.metadata.sourceIP.isNotEmpty()) {
                            "来源: ${item.metadata.sourceIP}:${item.metadata.sourcePort}"
                        } else {
                            "TUN 虚拟网卡分流"
                        }
                        Text(
                            text = srcText,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TrafficDirectionCounter(
                                direction = TrafficDirection.DOWNLOAD,
                                valueText = TrafficStats.formatBytes(item.download)
                            )
                            TrafficDirectionCounter(
                                direction = TrafficDirection.UPLOAD,
                                valueText = TrafficStats.formatBytes(item.upload)
                            )
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onLongClick, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = copyActionLabel,
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = closeActionLabel,
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun LogEntryRow(
    log: LogEntry,
    onLongClick: () -> Unit
) {
    val extendedColors = ClashFluxThemeDefaults.colors
    val levelColor = when (log.type.uppercase()) {
        "ERROR" -> extendedColors.latencyBad
        "WARN", "WARNING" -> extendedColors.latencyMedium
        "INFO" -> extendedColors.trafficDownload
        else -> VergePrimary
    }
    val copyActionLabel = stringResource(R.string.cd_log_copy)

    VergeCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .accessibleCardLongPressAction(
                actionLabel = copyActionLabel,
                onAction = onLongClick
            ),
        contentPadding = PaddingValues(11.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ResponsiveHeaderRow(
                leading = {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(levelColor.copy(alpha = 0.14f))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = log.type.uppercase(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.Bold,
                            color = levelColor
                        )
                    }
                },
                trailing = {
                    Text(
                        text = log.timeText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.52f)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = onLongClick, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = copyActionLabel,
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            )

            Text(
                text = log.payload,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
            )
        }
    }
}

internal fun lookupAppLabelForUid(pm: PackageManager, uid: Int): String {
    if (uid <= 0) return ""
    return runCatching {
        val pkgName = pm.getPackagesForUid(uid)?.firstOrNull()
        if (!pkgName.isNullOrBlank()) {
            val info = pm.getApplicationInfo(pkgName, 0)
            pm.getApplicationLabel(info).toString()
        } else {
            ""
        }
    }.getOrDefault("")
}

internal fun resolveFinalOutbound(chains: List<String>): String {
    return chains.firstOrNull { it.isNotBlank() }?.trim() ?: "DIRECT"
}

internal fun formatConnectionChain(chains: List<String>): String {
    val nonBlank = chains.map { it.trim() }.filter { it.isNotEmpty() }
    if (nonBlank.isEmpty()) return "DIRECT"
    return nonBlank.asReversed().joinToString(" ➔ ")
}

internal fun formatProcessLabel(
    metadata: ConnectionMetadata,
    uidAppLabel: String
): String {
    val processName = metadata.process.ifBlank {
        metadata.processPath.substringAfterLast('/')
    }
    return when {
        uidAppLabel.isNotBlank() && processName.isNotBlank() && !uidAppLabel.equals(processName, ignoreCase = true) ->
            "$uidAppLabel ($processName)"
        uidAppLabel.isNotBlank() -> uidAppLabel
        else -> processName
    }
}
