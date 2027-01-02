package com.clashflux.android.ui.connections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.model.LogEntry
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.WarningBanner
import com.clashflux.android.ui.components.copyToClipboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

internal data class LogsDisplayState(
    val items: List<LogEntry> = emptyList(),
    val appliedQuery: String = "",
)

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
internal fun LogsTabContent(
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
    // 在组合树固定位置无条件收集日志流，避免暂停/恢复切换导致底层流订阅被反复卸载重建
    val liveLogs by logsFlow.collectAsStateWithLifecycle()
    val displayedLogs = if (isLogPaused) pausedLogsSnapshot else liveLogs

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
