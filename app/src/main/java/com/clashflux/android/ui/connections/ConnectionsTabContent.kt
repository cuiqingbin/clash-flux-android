package com.clashflux.android.ui.connections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.WarningBanner
import com.clashflux.android.ui.components.copyToClipboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withContext

private const val MAX_UID_LABEL_CACHE = 256

@Immutable
internal data class ConnectionsDisplayState(
    val items: List<Pair<ConnectionItem, String>> = emptyList(),
    val totalDownload: Long = 0L,
    val totalUpload: Long = 0L,
    val appliedQuery: String = "",
)

internal fun extractMissingUids(
    connections: List<ConnectionItem>,
    cachedUids: Set<Int>,
): List<Int> {
    var missing: MutableList<Int>? = null
    var seen: MutableSet<Int>? = null
    for (item in connections) {
        val uid = item.metadata.uid
        if (uid > 0 && uid !in cachedUids) {
            val seenSet = seen ?: HashSet<Int>().also { seen = it }
            if (seenSet.add(uid)) {
                val list = missing ?: ArrayList<Int>().also { missing = it }
                list.add(uid)
            }
        }
    }
    return missing ?: emptyList()
}

private fun matchesConnectionChains(
    chains: List<String>,
    query: String,
    queryHasWhitespace: Boolean,
): Boolean {
    if (chains.isEmpty()) return false
    if (chains.any { it.contains(query, ignoreCase = true) }) return true
    return queryHasWhitespace && chains.size > 1 && chains.joinToString(" ").contains(query, ignoreCase = true)
}

internal fun computeConnectionsDisplayState(
    connections: List<ConnectionItem>,
    uidLabels: Map<Int, String>,
    searchQuery: String,
): ConnectionsDisplayState {
    val query = searchQuery.trim()
    val queryHasWhitespace = query.any { it.isWhitespace() }
    val filtered = ArrayList<Pair<ConnectionItem, String>>(connections.size)
    var totalDownload = 0L
    var totalUpload = 0L
    for (item in connections) {
        val procLabel = formatProcessLabel(item.metadata, uidLabels[item.metadata.uid].orEmpty())
        val matches =
            if (query.isEmpty()) {
                true
            } else {
                val host = item.metadata.host.ifEmpty { item.metadata.destinationIP }
                host.contains(query, ignoreCase = true) ||
                    item.rule.contains(query, ignoreCase = true) ||
                    item.metadata.network.contains(query, ignoreCase = true) ||
                    procLabel.contains(query, ignoreCase = true) ||
                    matchesConnectionChains(item.chains, query, queryHasWhitespace)
            }
        if (matches) {
            filtered.add(item to procLabel)
            totalDownload += item.download
            totalUpload += item.upload
        }
    }
    return ConnectionsDisplayState(
        items = filtered,
        totalDownload = totalDownload,
        totalUpload = totalUpload,
        appliedQuery = query,
    )
}

@Composable
internal fun ConnectionsTabContent(
    connectionsFlow: StateFlow<List<ConnectionItem>>,
    searchQuery: String,
    uidLabelCache: SnapshotStateMap<Int, String>,
    uidLabelOrder: ArrayDeque<Int>,
    uidLabelsVersion: Int,
    onUidLabelsUpdated: () -> Unit,
    effectiveConnectionsPaused: Boolean,
    onToggleConnectionsPaused: () -> Unit,
    onCloseConnection: (String) -> Unit,
    listItemWidth: Dp,
    headerContent: LazyListScope.() -> Unit,
) {
    val context = LocalContext.current
    val connections by connectionsFlow.collectAsStateWithLifecycle()
    val latestConnections by rememberUpdatedState(connections)
    val latestOnUidLabelsUpdated by rememberUpdatedState(onUidLabelsUpdated)

    // 通过单一常驻协程配合 snapshotFlow 串行消费未缓存 UID，避免高频连接刷新取消进行中的 PackageManager 查询
    LaunchedEffect(context, uidLabelCache) {
        snapshotFlow {
            extractMissingUids(latestConnections, uidLabelCache.keys)
        }.filter { it.isNotEmpty() }
            .collect { missingUids ->
                val resolved =
                    withContext(Dispatchers.IO) {
                        val pm = context.packageManager
                        missingUids.associateWith { uid -> lookupAppLabelForUid(pm, uid) }
                    }
                resolved.forEach { (uid, label) ->
                    uidLabelCache[uid] = label
                    uidLabelOrder.remove(uid)
                    uidLabelOrder.addLast(uid)
                }
                while (uidLabelOrder.size > MAX_UID_LABEL_CACHE) {
                    val oldestUid = uidLabelOrder.removeFirst()
                    uidLabelCache.remove(oldestUid)
                }
                latestOnUidLabelsUpdated()
            }
    }

    val uidLabelsSnapshot = remember(uidLabelCache, uidLabelsVersion) { uidLabelCache.toMap() }
    var lastConnectionsRef by remember { mutableStateOf(connections) }
    var lastUidVersionRef by remember { mutableIntStateOf(uidLabelsVersion) }
    val displayState by produceState(
        initialValue = ConnectionsDisplayState(),
        key1 = connections,
        key2 = searchQuery,
        key3 = uidLabelsVersion,
    ) {
        val dataChanged = lastConnectionsRef !== connections || lastUidVersionRef != uidLabelsVersion
        lastConnectionsRef = connections
        lastUidVersionRef = uidLabelsVersion
        if (!dataChanged && searchQuery.isNotBlank()) {
            delay(CONNECTIONS_FILTER_DEBOUNCE_MS)
        }
        value =
            withContext(Dispatchers.Default) {
                computeConnectionsDisplayState(
                    connections = connections,
                    uidLabels = uidLabelsSnapshot,
                    searchQuery = searchQuery,
                )
            }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        headerContent()

        if (effectiveConnectionsPaused) {
            item(key = "connections_paused_banner") {
                WarningBanner(
                    message = "连接列表实时刷新已暂停 (${connections.size} 条快照 · 仍可关闭单条或全部连接)",
                    actionLabel = "点击恢复",
                    onBannerClick = onToggleConnectionsPaused,
                )
            }
        }

        if (displayState.items.isEmpty()) {
            item(key = "connections_empty") {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveStatusText(
                        text =
                            if (displayState.appliedQuery.isEmpty()) {
                                "暂无连接记录（访问网页后将实时显示）"
                            } else {
                                "未匹配到相关连接"
                            },
                        mode = LiveRegionMode.Polite,
                        color = ClashFluxTheme.colors.mutedText,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else {
            item(key = "connections_summary") {
                ResponsiveHeaderRow(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    availableWidth = (listItemWidth - 24.dp).coerceAtLeast(0.dp),
                    leading = {
                        Text(
                            text = "当前 ${displayState.items.size} 条 · 点击复制或长按",
                            style = MaterialTheme.typography.labelSmall,
                            color = ClashFluxTheme.colors.mutedText,
                        )
                    },
                    trailingSpacing = 10.dp,
                    trailing = {
                        TrafficDirectionCounter(
                            direction = TrafficDirection.DOWNLOAD,
                            valueText = TrafficStats.formatBytes(displayState.totalDownload),
                        )
                        TrafficDirectionCounter(
                            direction = TrafficDirection.UPLOAD,
                            valueText = TrafficStats.formatBytes(displayState.totalUpload),
                        )
                    },
                )
            }

            items(displayState.items, key = { it.first.id }) { (item, processLabel) ->
                ConnectionItemRow(
                    item = item,
                    processLabel = processLabel,
                    availableWidth = listItemWidth,
                    onLongClick = {
                        val target = item.metadata.host.ifEmpty { item.metadata.destinationIP }
                        val addr =
                            if (item.metadata.destinationPort.isNotEmpty()) {
                                "$target:${item.metadata.destinationPort}"
                            } else {
                                target
                            }
                        val outboundPath = formatConnectionChain(item.chains)
                        val summary =
                            buildString {
                                append(addr)
                                append(" | ")
                                append(item.metadata.network.uppercase())
                                if (processLabel.isNotBlank()) {
                                    append(" | ")
                                    append(processLabel)
                                }
                                append(" | 规则: ")
                                append(item.rule)
                                append(" -> ")
                                append(outboundPath)
                            }
                        copyToClipboard(context, "connection_info", summary, "已复制连接信息")
                    },
                    onClose = { onCloseConnection(item.id) },
                )
            }
        }
    }
}
