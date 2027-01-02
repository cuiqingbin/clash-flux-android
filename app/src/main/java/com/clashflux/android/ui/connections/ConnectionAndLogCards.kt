package com.clashflux.android.ui.connections

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.accessibleCardLongPressAction

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionItemRow(
    item: ConnectionItem,
    processLabel: String,
    onLongClick: () -> Unit,
    onClose: () -> Unit,
    availableWidth: Dp? = null,
) {
    val extendedColors = ClashFluxTheme.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val hostDisplay =
        remember(item.metadata.host, item.metadata.destinationIP, item.metadata.destinationPort) {
            val host = item.metadata.host.ifEmpty { item.metadata.destinationIP }
            val port = item.metadata.destinationPort
            if (port.isNotEmpty()) "$host:$port" else host
        }
    val finalOutbound = remember(item.chains) { resolveFinalOutbound(item.chains) }
    val chainDisplay = remember(item.chains) { formatConnectionChain(item.chains) }
    val networkLabel = remember(item.metadata.network) { item.metadata.network.uppercase() }
    val middleText =
        remember(processLabel, item.rule, chainDisplay) {
            buildString {
                if (processLabel.isNotBlank()) {
                    append(processLabel)
                    append(" · ")
                }
                append("规则: ")
                append(item.rule)
                append(" ➔ ")
                append(chainDisplay)
            }
        }
    val srcText =
        remember(item.metadata.sourceIP, item.metadata.sourcePort) {
            if (item.metadata.sourceIP.isNotEmpty()) {
                "来源: ${item.metadata.sourceIP}:${item.metadata.sourcePort}"
            } else {
                "TUN 虚拟网卡分流"
            }
        }
    val isReject =
        finalOutbound.equals("REJECT", ignoreCase = true) ||
            finalOutbound.equals("REJECT-DROP", ignoreCase = true)
    val isDirect = finalOutbound.equals("DIRECT", ignoreCase = true)
    val chainColor =
        when {
            isReject -> extendedColors.danger
            isDirect -> extendedColors.trafficDownload
            else -> primaryColor
        }
    val netColor =
        if (item.metadata.network.equals("UDP", ignoreCase = true)) {
            MaterialTheme.colorScheme.secondary
        } else {
            primaryColor
        }
    val copyActionLabel = stringResource(R.string.cd_connection_copy, hostDisplay)
    val closeActionLabel = stringResource(R.string.cd_connection_close, hostDisplay)
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val fallbackContainerWidth =
        with(density) {
            LocalWindowInfo.current.containerSize.width
                .toDp()
        }
    val cardContentWidth = ((availableWidth ?: (fallbackContainerWidth - 32.dp)) - 24.dp).coerceAtLeast(0.dp)
    val stackActions = cardContentWidth < 320.dp || fontScale >= 1.5f
    val infoColumnWidth =
        if (stackActions) {
            cardContentWidth
        } else {
            (cardContentWidth - 100.dp).coerceAtLeast(0.dp)
        }

    VergeCard(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .accessibleCardLongPressAction(
                    actionLabel = copyActionLabel,
                    onAction = onLongClick,
                ),
        contentPadding = PaddingValues(12.dp),
    ) {
        val infoColumn: @Composable (Modifier) -> Unit = { colModifier ->
            Column(modifier = colModifier) {
                ResponsiveHeaderRow(
                    stackThreshold = 240.dp,
                    availableWidth = infoColumnWidth,
                    leading = {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(netColor.copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = networkLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = netColor,
                                )
                            }

                            Box(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(chainColor.copy(alpha = 0.12f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text =
                                        when {
                                            isReject -> "拦截"
                                            isDirect -> "直连"
                                            else -> "代理"
                                        },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = chainColor,
                                )
                            }

                            Text(
                                text = hostDisplay,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    trailing = {
                        if (item.start.isNotEmpty()) {
                            Text(
                                text = item.start,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = extendedColors.mutedText,
                            )
                        }
                    },
                )

                Spacer(modifier = Modifier.height(5.dp))

                Text(
                    text = middleText,
                    style = MaterialTheme.typography.labelSmall,
                    color = extendedColors.mutedText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(modifier = Modifier.height(4.dp))

                ResponsiveHeaderRow(
                    stackThreshold = 240.dp,
                    trailingSpacing = 8.dp,
                    availableWidth = infoColumnWidth,
                    leading = {
                        Text(
                            text = srcText,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = extendedColors.mutedText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailing = {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.DOWNLOAD,
                            valueText = TrafficStats.formatBytes(item.download),
                        )
                        TrafficDirectionCounter(
                            direction = TrafficDirection.UPLOAD,
                            valueText = TrafficStats.formatBytes(item.upload),
                        )
                    },
                )
            }
        }

        val actionButtons: @Composable () -> Unit = {
            IconButton(onClick = onLongClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_content_copy),
                    contentDescription = copyActionLabel,
                    tint = extendedColors.mutedIcon,
                    modifier = Modifier.size(16.dp),
                )
            }
            IconButton(onClick = onClose) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = closeActionLabel,
                    tint = extendedColors.mutedIcon,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        if (stackActions) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                infoColumn(Modifier.fillMaxWidth())
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actionButtons()
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                infoColumn(Modifier.weight(1f))
                Spacer(modifier = Modifier.width(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    actionButtons()
                }
            }
        }
    }
}

@Composable
internal fun LogEntryRow(
    log: LogEntry,
    onLongClick: () -> Unit,
    availableWidth: Dp? = null,
) {
    val extendedColors = ClashFluxTheme.colors
    val levelColor =
        when (log.type.uppercase()) {
            "ERROR" -> extendedColors.danger
            "WARN", "WARNING" -> extendedColors.warning
            "INFO" -> extendedColors.trafficDownload
            else -> MaterialTheme.colorScheme.primary
        }
    val copyActionLabel = stringResource(R.string.cd_log_copy)
    val density = LocalDensity.current
    val fallbackContainerWidth =
        with(density) {
            LocalWindowInfo.current.containerSize.width
                .toDp()
        }
    val cardContentWidth = ((availableWidth ?: (fallbackContainerWidth - 32.dp)) - 22.dp).coerceAtLeast(0.dp)

    VergeCard(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .accessibleCardLongPressAction(
                    actionLabel = copyActionLabel,
                    onAction = onLongClick,
                ),
        contentPadding = PaddingValues(11.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ResponsiveHeaderRow(
                availableWidth = cardContentWidth,
                leading = {
                    Box(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(levelColor.copy(alpha = 0.14f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = log.type.uppercase(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.Bold,
                            color = levelColor,
                        )
                    }
                },
                trailing = {
                    Text(
                        text = log.timeText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = extendedColors.mutedText,
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = onLongClick) {
                        Icon(
                            painter = painterResource(R.drawable.ic_content_copy),
                            contentDescription = copyActionLabel,
                            tint = extendedColors.mutedIcon,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                },
            )

            Text(
                text = log.payload,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

internal fun lookupAppLabelForUid(
    pm: PackageManager,
    uid: Int,
): String {
    if (uid <= 0) return ""
    return runCatching {
        val pkgName = pm.getPackagesForUid(uid)?.firstOrNull()
        if (!pkgName.isNullOrBlank()) {
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(pkgName, PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkgName, 0)
                }
            pm.getApplicationLabel(info).toString()
        } else {
            ""
        }
    }.getOrDefault("")
}

internal fun resolveFinalOutbound(chains: List<String>): String = chains.firstOrNull { it.isNotBlank() }?.trim() ?: "DIRECT"

internal fun formatConnectionChain(chains: List<String>): String {
    val nonBlank = chains.map { it.trim() }.filter { it.isNotEmpty() }
    if (nonBlank.isEmpty()) return "DIRECT"
    return nonBlank.asReversed().joinToString(" ➔ ")
}

internal fun formatProcessLabel(
    metadata: ConnectionMetadata,
    uidAppLabel: String,
): String {
    val processName =
        metadata.process.ifBlank {
            metadata.processPath.substringAfterLast('/')
        }
    return when {
        uidAppLabel.isNotBlank() && processName.isNotBlank() && !uidAppLabel.equals(processName, ignoreCase = true) -> {
            "$uidAppLabel ($processName)"
        }

        uidAppLabel.isNotBlank() -> {
            uidAppLabel
        }

        else -> {
            processName
        }
    }
}
