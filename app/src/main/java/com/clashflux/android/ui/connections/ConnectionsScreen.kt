package com.clashflux.android.ui.connections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.R
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.WarningBanner
import com.clashflux.android.ui.components.copyToClipboard
import com.clashflux.android.ui.components.minTouchTarget
import com.clashflux.android.ui.components.semanticHeading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val MAX_UID_LABEL_CACHE = 256
internal const val CONNECTIONS_FILTER_DEBOUNCE_MS = 150L

internal data class ConnectionsDisplayState(
    val items: List<Pair<ConnectionItem, String>> = emptyList(),
    val totalDownload: Long = 0L,
    val totalUpload: Long = 0L,
    val appliedQuery: String = "",
)

internal data class LogsDisplayState(
    val items: List<LogEntry> = emptyList(),
    val appliedQuery: String = "",
)

private fun <T> currentListSize(flow: StateFlow<List<T>>): Int = flow.value.size

internal fun sumConnectionTraffic(
    connections: List<Pair<ConnectionItem, String>>,
): Pair<Long, Long> {
    var totalDownload = 0L
    var totalUpload = 0L
    for (entry in connections) {
        totalDownload += entry.first.download
        totalUpload += entry.first.upload
    }
    return totalDownload to totalUpload
}

internal fun computeConnectionsDisplayState(
    connections: List<ConnectionItem>,
    uidLabels: Map<Int, String>,
    searchQuery: String,
): ConnectionsDisplayState {
    val query = searchQuery.trim()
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
                val chain = item.chains.joinToString(" ")
                host.contains(query, ignoreCase = true) ||
                    item.rule.contains(query, ignoreCase = true) ||
                    chain.contains(query, ignoreCase = true) ||
                    item.metadata.network.contains(query, ignoreCase = true) ||
                    procLabel.contains(query, ignoreCase = true)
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

internal fun filterLogs(
    logs: List<LogEntry>,
    selectedLogLevel: String,
    searchQuery: String,
): LogsDisplayState {
    val query = searchQuery.trim()
    val filtered =
        logs.filter { log ->
            val levelMatch = selectedLogLevel == "ALL" || log.type.equals(selectedLogLevel, ignoreCase = true)
            val queryMatch =
                query.isEmpty() ||
                    log.payload.contains(query, ignoreCase = true) ||
                    log.type.contains(query, ignoreCase = true)
            levelMatch && queryMatch
        }
    return LogsDisplayState(
        items = filtered,
        appliedQuery = query,
    )
}

@Composable
fun ConnectionsScreen(
    connections: List<ConnectionItem>,
    onCloseAll: () -> Unit,
    onCloseConnection: (String) -> Unit,
    modifier: Modifier = Modifier,
    logs: List<LogEntry> = emptyList(),
    currentLogLevel: String = "info",
    onLogLevelChange: (String) -> Unit = {},
    onClearLogs: () -> Unit = {},
    selectedTab: Int? = null,
    onSelectTab: ((Int) -> Unit)? = null,
    isConnectionsPaused: Boolean = false,
    onToggleConnectionsPaused: (() -> Unit)? = null,
) {
    val connectionsFlow = remember { MutableStateFlow(connections) }
    val logsFlow = remember { MutableStateFlow(logs) }
    SideEffect {
        connectionsFlow.value = connections
        logsFlow.value = logs
    }

    ConnectionsScreen(
        connectionsFlow = connectionsFlow,
        logsFlow = logsFlow,
        onCloseAll = onCloseAll,
        onCloseConnection = onCloseConnection,
        modifier = modifier,
        currentLogLevel = currentLogLevel,
        onLogLevelChange = onLogLevelChange,
        onClearLogs = onClearLogs,
        selectedTab = selectedTab,
        onSelectTab = onSelectTab,
        isConnectionsPaused = isConnectionsPaused,
        onToggleConnectionsPaused = onToggleConnectionsPaused,
    )
}

@Composable
fun ConnectionsScreen(
    connectionsFlow: StateFlow<List<ConnectionItem>>,
    logsFlow: StateFlow<List<LogEntry>>,
    onCloseAll: () -> Unit,
    onCloseConnection: (String) -> Unit,
    modifier: Modifier = Modifier,
    currentLogLevel: String = "info",
    onLogLevelChange: (String) -> Unit = {},
    onClearLogs: () -> Unit = {},
    selectedTab: Int? = null,
    onSelectTab: ((Int) -> Unit)? = null,
    isConnectionsPaused: Boolean = false,
    onToggleConnectionsPaused: (() -> Unit)? = null,
) {
    val uidLabelCache = remember { mutableStateMapOf<Int, String>() }
    val uidLabelOrder = remember { ArrayDeque<Int>() }
    var uidLabelsVersion by remember { mutableIntStateOf(0) }

    var localSelectedTab by rememberSaveable { mutableIntStateOf(0) } // 0 = 连接记录, 1 = 实时日志
    val activeTab = selectedTab ?: localSelectedTab
    val selectTab: (Int) -> Unit = { tab ->
        localSelectedTab = tab
        onSelectTab?.invoke(tab)
    }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedLogLevel by rememberSaveable { mutableStateOf("ALL") }
    var isLogPaused by remember { mutableStateOf(false) }
    var pausedLogsSnapshot by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var localConnectionsPaused by rememberSaveable { mutableStateOf(false) }
    val effectiveConnectionsPaused =
        if (onToggleConnectionsPaused != null) {
            isConnectionsPaused
        } else {
            localConnectionsPaused
        }
    val toggleConnectionsPaused: () -> Unit =
        onToggleConnectionsPaused ?: {
            localConnectionsPaused = !localConnectionsPaused
        }
    var actionAnnouncement by remember { mutableStateOf<String?>(null) }
    var announcementNonce by remember { mutableIntStateOf(0) }
    val closedAllMessage = stringResource(R.string.status_connections_closed_all)
    val clearedLogsMessage = stringResource(R.string.status_logs_cleared)
    val connectionsCountFlow =
        remember(connectionsFlow) {
            connectionsFlow.map { it.size }.distinctUntilChanged()
        }
    val connectionsCountState =
        connectionsCountFlow.collectAsStateWithLifecycle(
            initialValue = remember(connectionsFlow) { currentListSize(connectionsFlow) },
        )
    val liveLogsCountFlow =
        remember(logsFlow) {
            logsFlow.map { it.size }.distinctUntilChanged()
        }
    val liveLogsCountState =
        liveLogsCountFlow.collectAsStateWithLifecycle(
            initialValue = remember(logsFlow) { currentListSize(logsFlow) },
        )
    val connectionsCountProvider: () -> Int = { connectionsCountState.value }
    val logsCountProvider: () -> Int = {
        if (isLogPaused) pausedLogsSnapshot.size else liveLogsCountState.value
    }
    LaunchedEffect(announcementNonce) {
        if (actionAnnouncement != null) {
            delay(3000L)
            actionAnnouncement = null
        }
    }

    val kernelLogLevelOptions =
        remember {
            SettingsRepository.VALID_LOG_LEVELS.map { it to it.uppercase() }
        }
    val displayLogLevelOptions =
        remember {
            listOf(
                "ALL" to "全部",
                "INFO" to "INFO",
                "DEBUG" to "DEBUG",
                "WARN" to "WARN",
                "ERROR" to "ERROR",
            )
        }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val listItemWidth = (maxWidth - 32.dp).coerceAtLeast(0.dp)
        val renderSharedHeader: LazyListScope.() -> Unit = {
            item(key = "header_title") {
                ResponsiveHeaderRow(
                    availableWidth = listItemWidth,
                    leading = {
                        Column {
                            Text(
                                text = "连接详情与日志",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.semanticHeading(),
                            )
                            ConnectionsSubtitleText(
                                connectionsCount = connectionsCountProvider,
                                logsCount = logsCountProvider,
                            )
                        }
                    },
                    trailing = {
                        if (activeTab == 0) {
                            LiveStreamPauseButton(
                                isPaused = effectiveConnectionsPaused,
                                pauseContentDescription = stringResource(R.string.cd_pause_connections),
                                resumeContentDescription = stringResource(R.string.cd_resume_connections),
                                onToggle = toggleConnectionsPaused,
                            )
                        } else {
                            LiveStreamPauseButton(
                                isPaused = isLogPaused,
                                pauseContentDescription = stringResource(R.string.cd_pause_logs),
                                resumeContentDescription = stringResource(R.string.cd_resume_logs),
                                onToggle = {
                                    if (isLogPaused) {
                                        isLogPaused = false
                                    } else {
                                        pausedLogsSnapshot = logsFlow.value
                                        isLogPaused = true
                                    }
                                },
                            )
                        }
                        IconButton(
                            onClick = {
                                if (activeTab == 0) {
                                    onCloseAll()
                                    actionAnnouncement = closedAllMessage
                                    announcementNonce++
                                } else {
                                    pausedLogsSnapshot = emptyList()
                                    onClearLogs()
                                    actionAnnouncement = clearedLogsMessage
                                    announcementNonce++
                                }
                            },
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_sweep),
                                contentDescription =
                                    stringResource(
                                        if (activeTab == 0) R.string.cd_close_all_connections else R.string.cd_clear_logs,
                                    ),
                                tint = ClashFluxTheme.colors.danger,
                            )
                        }
                    },
                )
            }

            actionAnnouncement?.let { message ->
                item(key = "header_announcement") {
                    LiveStatusText(
                        text = message,
                        mode = LiveRegionMode.Polite,
                        style = MaterialTheme.typography.bodySmall,
                        color = ClashFluxTheme.colors.mutedText,
                    )
                }
            }

            item(key = "header_tabs") {
                ConnectionsTabBar(
                    activeTab = activeTab,
                    connectionsCount = connectionsCountProvider,
                    logsCount = logsCountProvider,
                    onSelectTab = selectTab,
                )
            }

            item(key = "header_search") {
                SearchField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = if (activeTab == 0) "搜索连接记录" else "搜索实时日志",
                    placeholder =
                        if (activeTab == 0) {
                            "搜索域名、应用、IP、规则或出站节点..."
                        } else {
                            "搜索日志关键字、域名或规则..."
                        },
                )
            }

            if (activeTab == 1) {
                item(key = "header_log_filters") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LogFilterChipGroup(
                            groupTitle = "内核日志等级",
                            options = kernelLogLevelOptions,
                            isSelected = { level -> currentLogLevel.equals(level, ignoreCase = true) },
                            onSelect = onLogLevelChange,
                        )
                        LogFilterChipGroup(
                            groupTitle = "显示日志筛选",
                            options = displayLogLevelOptions,
                            isSelected = { key -> selectedLogLevel == key },
                            onSelect = { selectedLogLevel = it },
                        )
                    }
                }
            }
        }

        if (activeTab == 0) {
            ConnectionsTabContent(
                connectionsFlow = connectionsFlow,
                searchQuery = searchQuery,
                uidLabelCache = uidLabelCache,
                uidLabelOrder = uidLabelOrder,
                uidLabelsVersion = uidLabelsVersion,
                onUidLabelsUpdated = { uidLabelsVersion++ },
                effectiveConnectionsPaused = effectiveConnectionsPaused,
                onToggleConnectionsPaused = toggleConnectionsPaused,
                onCloseConnection = onCloseConnection,
                listItemWidth = listItemWidth,
                headerContent = renderSharedHeader,
            )
        } else {
            LogsTabContent(
                logsFlow = logsFlow,
                isLogPaused = isLogPaused,
                pausedLogsSnapshot = pausedLogsSnapshot,
                selectedLogLevel = selectedLogLevel,
                searchQuery = searchQuery,
                onResumeLogs = { isLogPaused = false },
                listItemWidth = listItemWidth,
                headerContent = renderSharedHeader,
            )
        }
    }
}

@Composable
private fun LogFilterChipGroup(
    groupTitle: String,
    options: List<Pair<String, String>>,
    isSelected: (String) -> Boolean,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = groupTitle,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = ClashFluxTheme.colors.mutedText,
            modifier = Modifier.semanticHeading(),
        )
        ResponsiveChipGroup(
            horizontalSpacing = 6.dp,
            verticalSpacing = 4.dp,
            selectableGroup = true,
            groupLabel = groupTitle,
        ) {
            options.forEach { (key, label) ->
                val active = isSelected(key)
                AccessibleFilterChip(
                    selected = active,
                    onClick = { onSelect(key) },
                    modifier =
                        Modifier.semantics {
                            contentDescription = "$groupTitle $label"
                        },
                    label = {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectionsSubtitleText(
    connectionsCount: () -> Int,
    logsCount: () -> Int,
) {
    Text(
        text = "活动连接: ${connectionsCount()} 个 · 内核日志: ${logsCount()} 条",
        style = MaterialTheme.typography.bodySmall,
        color = ClashFluxTheme.colors.mutedText,
    )
}

@Composable
private fun ConnectionsTabBar(
    activeTab: Int,
    connectionsCount: () -> Int,
    logsCount: () -> Int,
    onSelectTab: (Int) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                .padding(4.dp)
                .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val tabs =
            listOf(
                "连接记录 (${connectionsCount()})",
                "实时日志 (${logsCount()})",
            )
        tabs.forEachIndexed { index, title ->
            val isSelected = activeTab == index
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                        ).selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { onSelectTab(index) },
                        ).padding(vertical = 8.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isSelected) MaterialTheme.colorScheme.onPrimary else ClashFluxTheme.colors.mutedText,
                )
            }
        }
    }
}

@Composable
private fun ConnectionsTabContent(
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

    LaunchedEffect(connections) {
        val missingUids =
            connections
                .asSequence()
                .map { it.metadata.uid }
                .filter { it > 0 && it !in uidLabelCache }
                .distinct()
                .toList()
        if (missingUids.isEmpty()) return@LaunchedEffect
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
        onUidLabelsUpdated()
    }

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
        val uidLabelsSnapshot = uidLabelCache.toMap()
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

@Composable
private fun LogsTabContent(
    logsFlow: StateFlow<List<LogEntry>>,
    isLogPaused: Boolean,
    pausedLogsSnapshot: List<LogEntry>,
    selectedLogLevel: String,
    searchQuery: String,
    onResumeLogs: () -> Unit,
    listItemWidth: Dp,
    headerContent: LazyListScope.() -> Unit,
) {
    val context = LocalContext.current
    val displayedLogs =
        if (isLogPaused) {
            pausedLogsSnapshot
        } else {
            logsFlow.collectAsStateWithLifecycle().value
        }

    var lastLogsRef by remember { mutableStateOf(displayedLogs) }
    var lastLogLevelRef by remember { mutableStateOf(selectedLogLevel) }
    val logsDisplayState by produceState(
        initialValue = LogsDisplayState(),
        key1 = displayedLogs,
        key2 = selectedLogLevel,
        key3 = searchQuery,
    ) {
        val dataOrLevelChanged = lastLogsRef !== displayedLogs || lastLogLevelRef != selectedLogLevel
        lastLogsRef = displayedLogs
        lastLogLevelRef = selectedLogLevel
        if (!dataOrLevelChanged && searchQuery.isNotBlank()) {
            delay(CONNECTIONS_FILTER_DEBOUNCE_MS)
        }
        value =
            withContext(Dispatchers.Default) {
                filterLogs(
                    logs = displayedLogs,
                    selectedLogLevel = selectedLogLevel,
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

        if (isLogPaused) {
            item(key = "logs_paused_banner") {
                WarningBanner(
                    message = "日志流已暂停 (${displayedLogs.size} 条快照 · 点击复制按钮或长按日志可复制)",
                    actionLabel = "点击恢复",
                    onBannerClick = onResumeLogs,
                )
            }
        }

        if (logsDisplayState.items.isEmpty()) {
            item(key = "logs_empty") {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveStatusText(
                        text =
                            if (logsDisplayState.appliedQuery.isEmpty()) {
                                "暂无内核日志记录"
                            } else {
                                "未匹配到相关日志"
                            },
                        mode = LiveRegionMode.Polite,
                        color = ClashFluxTheme.colors.mutedText,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else {
            items(logsDisplayState.items, key = { it.id }) { log ->
                LogEntryRow(
                    log = log,
                    availableWidth = listItemWidth,
                    onLongClick = {
                        val text = "[${log.timeText}] [${log.type.uppercase()}] ${log.payload}"
                        copyToClipboard(context, "kernel_log", text, "已复制日志内容")
                    },
                )
            }
        }
    }
}
