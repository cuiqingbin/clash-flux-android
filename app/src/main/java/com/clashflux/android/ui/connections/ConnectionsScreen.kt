package com.clashflux.android.ui.connections

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleTouchTargetBox
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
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
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.painterResource

private const val MAX_UID_LABEL_CACHE = 256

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
    onToggleConnectionsPaused: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val uidLabelCache = remember { mutableStateMapOf<Int, String>() }
    val uidLabelOrder = remember { ArrayDeque<Int>() }
    LaunchedEffect(connections) {
        val missingUids = connections
            .asSequence()
            .map { it.metadata.uid }
            .filter { it > 0 && it !in uidLabelCache }
            .distinct()
            .toList()
        if (missingUids.isEmpty()) return@LaunchedEffect
        val resolved = withContext(Dispatchers.IO) {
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
    }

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
    val effectiveConnectionsPaused = if (onToggleConnectionsPaused != null) {
        isConnectionsPaused
    } else {
        localConnectionsPaused
    }
    val toggleConnectionsPaused: () -> Unit = onToggleConnectionsPaused ?: {
        localConnectionsPaused = !localConnectionsPaused
    }
    var actionAnnouncement by remember { mutableStateOf<String?>(null) }
    var announcementNonce by remember { mutableIntStateOf(0) }
    val closedAllMessage = stringResource(R.string.status_connections_closed_all)
    val clearedLogsMessage = stringResource(R.string.status_logs_cleared)
    LaunchedEffect(announcementNonce) {
        if (actionAnnouncement != null) {
            delay(3000L)
            actionAnnouncement = null
        }
    }

    val displayedLogs = if (isLogPaused) pausedLogsSnapshot else logs

    val uidLabelsVersion = uidLabelCache.size
    val filteredConnections = remember(connections, searchQuery, uidLabelsVersion) {
        val query = searchQuery.trim()
        val mapped = connections.map { item ->
            item to formatProcessLabel(item.metadata, uidLabelCache[item.metadata.uid].orEmpty())
        }
        if (query.isEmpty()) {
            mapped
        } else {
            mapped.filter { (item, procLabel) ->
                val host = item.metadata.host.ifEmpty { item.metadata.destinationIP }
                val chain = item.chains.joinToString(" ")
                host.contains(query, ignoreCase = true) ||
                    item.rule.contains(query, ignoreCase = true) ||
                    chain.contains(query, ignoreCase = true) ||
                    item.metadata.network.contains(query, ignoreCase = true) ||
                    procLabel.contains(query, ignoreCase = true)
            }
        }
    }

    val filteredLogs = remember(displayedLogs, selectedLogLevel, searchQuery) {
        val query = searchQuery.trim()
        displayedLogs.filter { log ->
            val levelMatch = selectedLogLevel == "ALL" || log.type.equals(selectedLogLevel, ignoreCase = true)
            val queryMatch = query.isEmpty() ||
                log.payload.contains(query, ignoreCase = true) ||
                log.type.contains(query, ignoreCase = true)
            levelMatch && queryMatch
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        ResponsiveHeaderRow(
            leading = {
                Column {
                    Text(
                        text = "连接详情与日志",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.semanticHeading()
                    )
                    Text(
                        text = "活动连接: ${connections.size} 个 · 内核日志: ${logs.size} 条",
                        style = MaterialTheme.typography.bodySmall,
                        color = ClashFluxTheme.colors.mutedText
                    )
                }
            },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (activeTab == 0) {
                        LiveStreamPauseButton(
                            isPaused = effectiveConnectionsPaused,
                            pauseContentDescription = stringResource(R.string.cd_pause_connections),
                            resumeContentDescription = stringResource(R.string.cd_resume_connections),
                            onToggle = toggleConnectionsPaused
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
                                    pausedLogsSnapshot = logs
                                    isLogPaused = true
                                }
                            }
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
                        }
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete_sweep),
                            contentDescription = stringResource(
                                if (activeTab == 0) R.string.cd_close_all_connections else R.string.cd_clear_logs
                            ),
                            tint = ClashFluxTheme.colors.danger
                        )
                    }
                }
            }
        )

        actionAnnouncement?.let { message ->
            LiveStatusText(
                text = message,
                mode = LiveRegionMode.Polite,
                style = MaterialTheme.typography.bodySmall,
                color = ClashFluxTheme.colors.mutedText,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val tabs = listOf(
                "连接记录 (${connections.size})",
                "实时日志 (${logs.size})"
            )
            tabs.forEachIndexed { index, title ->
                val isSelected = activeTab == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { selectTab(index) }
                        )
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary else ClashFluxTheme.colors.mutedText
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        SearchField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = if (activeTab == 0) "搜索连接记录" else "搜索实时日志",
            placeholder = if (activeTab == 0) {
                "搜索域名、应用、IP、规则或出站节点..."
            } else {
                "搜索日志关键字、域名或规则..."
            }
        )

        if (activeTab == 1) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "内核日志:",
                    style = MaterialTheme.typography.labelSmall,
                    color = ClashFluxTheme.colors.mutedText
                )
                Row(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SettingsRepository.VALID_LOG_LEVELS.forEach { level ->
                        val active = currentLogLevel.equals(level, ignoreCase = true)
                        AccessibleTouchTargetBox(
                            modifier = Modifier.selectable(
                                selected = active,
                                role = Role.RadioButton,
                                onClick = { onLogLevelChange(level) }
                            )
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                    )
                                    .border(
                                        width = 1.dp,
                                        color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = level.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) MaterialTheme.colorScheme.primary else ClashFluxTheme.colors.mutedText
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val levels = listOf(
                    "ALL" to "全部",
                    "INFO" to "INFO",
                    "DEBUG" to "DEBUG",
                    "WARN" to "WARN",
                    "ERROR" to "ERROR"
                )
                levels.forEach { (key, label) ->
                    val active = selectedLogLevel == key
                    AccessibleTouchTargetBox(
                        modifier = Modifier.selectable(
                            selected = active,
                            role = Role.Tab,
                            onClick = { selectedLogLevel = key }
                        )
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                )
                                .border(
                                    width = 1.dp,
                                    color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) MaterialTheme.colorScheme.primary else ClashFluxTheme.colors.mutedText
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (activeTab == 0) {
            if (effectiveConnectionsPaused) {
                WarningBanner(
                    message = "连接列表实时刷新已暂停 (${connections.size} 条快照 · 仍可关闭单条或全部连接)",
                    actionLabel = "点击恢复",
                    onBannerClick = toggleConnectionsPaused
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            if (filteredConnections.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    LiveStatusText(
                        text = if (searchQuery.isEmpty()) "暂无连接记录（访问网页后将实时显示）" else "未匹配到相关连接",
                        mode = LiveRegionMode.Polite,
                        color = ClashFluxTheme.colors.mutedText,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                val activeDown = filteredConnections.sumOf { it.first.download }
                val activeUp = filteredConnections.sumOf { it.first.upload }
                ResponsiveHeaderRow(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    leading = {
                        Text(
                            text = "当前 ${filteredConnections.size} 条 · 点击复制或长按",
                            style = MaterialTheme.typography.labelSmall,
                            color = ClashFluxTheme.colors.mutedText
                        )
                    },
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TrafficDirectionCounter(
                                direction = TrafficDirection.DOWNLOAD,
                                valueText = TrafficStats.formatBytes(activeDown)
                            )
                            TrafficDirectionCounter(
                                direction = TrafficDirection.UPLOAD,
                                valueText = TrafficStats.formatBytes(activeUp)
                            )
                        }
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredConnections, key = { it.first.id }) { (item, processLabel) ->
                        ConnectionItemRow(
                            item = item,
                            processLabel = processLabel,
                            onLongClick = {
                                val target = item.metadata.host.ifEmpty { item.metadata.destinationIP }
                                val addr = if (item.metadata.destinationPort.isNotEmpty()) {
                                    "$target:${item.metadata.destinationPort}"
                                } else {
                                    target
                                }
                                val outboundPath = formatConnectionChain(item.chains)
                                val summary = buildString {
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
                            onClose = { onCloseConnection(item.id) }
                        )
                    }
                }
            }
        } else {
            if (isLogPaused) {
                WarningBanner(
                    message = "日志流已暂停 (${displayedLogs.size} 条快照 · 点击复制按钮或长按日志可复制)",
                    actionLabel = "点击恢复",
                    onBannerClick = { isLogPaused = false }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            if (filteredLogs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    LiveStatusText(
                        text = if (searchQuery.isEmpty()) "暂无内核日志记录" else "未匹配到相关日志",
                        mode = LiveRegionMode.Polite,
                        color = ClashFluxTheme.colors.mutedText,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredLogs, key = { it.id }) { log ->
                        LogEntryRow(
                            log = log,
                            onLongClick = {
                                val text = "[${log.timeText}] [${log.type.uppercase()}] ${log.payload}"
                                copyToClipboard(context, "kernel_log", text, "已复制日志内容")
                            }
                        )
                    }
                }
            }
        }
    }
}
