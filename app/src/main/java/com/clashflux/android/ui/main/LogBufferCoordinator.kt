package com.clashflux.android.ui.main

import com.clashflux.android.model.LogEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 负责日志流可见性门控、环形缓冲裁剪与节流批量刷新。
 */
internal class LogBufferCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val logEnv: LogStreamEnvironment,
    private val logFlushWindowMs: Long = MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS,
    private val maxLogEntries: Int = MainCoordinator.MAX_LOG_ENTRIES,
) {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val logsMonitoringActive = MutableStateFlow(false)
    private val logBufferLock = Any()
    private val logBuffer = ArrayDeque<LogEntry>(maxLogEntries)
    private var logFlushJob: Job? = null

    fun start() {
        scope.launch(ioDispatcher) {
            logsMonitoringActive.collectLatest { active ->
                if (!active) {
                    cancelPendingLogFlush()
                    return@collectLatest
                }
                flushBufferedLogsIfNeeded()
                logEnv.logEvents.collect { entry ->
                    enqueueLogEntry(entry)
                }
            }
        }
    }

    fun setLogsMonitoringActive(active: Boolean) {
        logsMonitoringActive.value = active
        if (!active) {
            cancelPendingLogFlush()
        }
    }

    fun clearLogs() {
        synchronized(logBufferLock) {
            logFlushJob?.cancel()
            logFlushJob = null
            logBuffer.clear()
            _logs.value = emptyList()
        }
    }

    private fun cancelPendingLogFlush() {
        synchronized(logBufferLock) {
            logFlushJob?.cancel()
            logFlushJob = null
        }
    }

    private fun flushBufferedLogsIfNeeded() {
        synchronized(logBufferLock) {
            if (logBuffer.isNotEmpty()) {
                logFlushJob?.cancel()
                logFlushJob = null
                val snapshot = logBuffer.toList()
                if (_logs.value != snapshot) {
                    _logs.value = snapshot
                }
            }
        }
    }

    private fun enqueueLogEntry(entry: LogEntry) {
        synchronized(logBufferLock) {
            logBuffer.addFirst(entry)
            while (logBuffer.size > maxLogEntries) {
                logBuffer.removeLast()
            }
            if (logFlushWindowMs <= 0L) {
                _logs.value = logBuffer.toList()
            } else if (logFlushJob?.isActive != true) {
                logFlushJob =
                    scope.launch(ioDispatcher) {
                        delay(logFlushWindowMs)
                        synchronized(logBufferLock) {
                            if (!isActive) return@synchronized
                            logFlushJob = null
                            _logs.value = logBuffer.toList()
                        }
                    }
            }
        }
    }
}
