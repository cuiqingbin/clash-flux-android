package com.clashflux.android.ui.connections

import android.content.pm.PackageManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.VergeCard

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConnectionItemRow(
    item: ConnectionItem,
    processLabel: String,
    onLongClick: () -> Unit,
    onClose: () -> Unit
) {
    val extendedColors = ClashFluxTheme.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val host = item.metadata.host.ifEmpty { item.metadata.destinationIP }
    val port = item.metadata.destinationPort
    val finalOutbound = resolveFinalOutbound(item.chains)
    val chainDisplay = formatConnectionChain(item.chains)
    val isReject = finalOutbound.equals("REJECT", ignoreCase = true) ||
        finalOutbound.equals("REJECT-DROP", ignoreCase = true)
    val isDirect = finalOutbound.equals("DIRECT", ignoreCase = true)
    val chainColor = when {
        isReject -> extendedColors.danger
        isDirect -> extendedColors.success
        else -> primaryColor
    }
    val netColor = if (item.metadata.network.equals("UDP", ignoreCase = true)) {
        MaterialTheme.colorScheme.secondary
    } else {
        primaryColor
    }

    VergeCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = {},
                onLongClick = onLongClick
            ),
        contentPadding = PaddingValues(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(netColor.copy(alpha = 0.14f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = item.metadata.network.uppercase(),
                                fontSize = 10.sp,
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
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = chainColor
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        Text(
                            text = if (port.isNotEmpty()) "$host:$port" else host,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (item.start.isNotEmpty()) {
                        Text(
                            text = item.start,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = extendedColors.mutedText
                        )
                    }
                }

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
                    fontSize = 11.sp,
                    color = extendedColors.mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val srcText = if (item.metadata.sourceIP.isNotEmpty()) {
                        "来源: ${item.metadata.sourceIP}:${item.metadata.sourcePort}"
                    } else {
                        "TUN 虚拟网卡分流"
                    }
                    Text(
                        text = srcText,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = extendedColors.mutedText
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "↓ ${TrafficStats.formatBytes(item.download)}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = extendedColors.success,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "↑ ${TrafficStats.formatBytes(item.upload)}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = extendedColors.warning,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(4.dp))

            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = extendedColors.mutedIcon,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LogEntryRow(
    log: LogEntry,
    onLongClick: () -> Unit
) {
    val extendedColors = ClashFluxTheme.colors
    val levelColor = when (log.type.uppercase()) {
        "ERROR" -> extendedColors.danger
        "WARN", "WARNING" -> extendedColors.warning
        "INFO" -> extendedColors.success
        else -> MaterialTheme.colorScheme.primary
    }

    VergeCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = {},
                onLongClick = onLongClick
            ),
        contentPadding = PaddingValues(11.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(levelColor.copy(alpha = 0.14f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = log.type.uppercase(),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = levelColor
                    )
                }

                Text(
                    text = log.timeText,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = extendedColors.mutedText
                )
            }

            Text(
                text = log.payload,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
                lineHeight = 16.sp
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
