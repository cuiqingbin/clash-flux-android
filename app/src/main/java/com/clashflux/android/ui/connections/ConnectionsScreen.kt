package com.clashflux.android.ui.connections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.R
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.LogEntry
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.minTouchTarget
import com.clashflux.android.ui.components.semanticHeading
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal const val CONNECTIONS_FILTER_DEBOUNCE_MS = 150L

private fun <T> currentListSize(flow: StateFlow<List<T>>): Int = flow.value.size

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
