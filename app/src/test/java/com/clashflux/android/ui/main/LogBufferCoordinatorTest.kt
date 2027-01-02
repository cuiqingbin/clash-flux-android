package com.clashflux.android.ui.main

import com.clashflux.android.model.LogEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LogBufferCoordinator] 独立纯 JVM 单元测试。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogBufferCoordinatorTest {
    @Test
    fun beforeStart_operationsAreSafeAndLogsRemainEmpty() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 8)
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv =
                        object : LogStreamEnvironment {
                            override val logEvents: Flow<LogEntry> = upstream
                        },
                    logFlushWindowMs = 200L,
                    maxLogEntries = 5,
                )

            assertTrue(coordinator.logs.value.isEmpty())
            coordinator.setLogsMonitoringActive(true)
            coordinator.clearLogs()
            coordinator.setLogsMonitoringActive(false)
            assertTrue(coordinator.logs.value.isEmpty())
        }

    @Test
    fun nonPositiveFlushWindow_flushesImmediatelyAndTrimsToCapacity() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 16)
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv =
                        object : LogStreamEnvironment {
                            override val logEvents: Flow<LogEntry> = upstream
                        },
                    logFlushWindowMs = 0L,
                    maxLogEntries = 2,
                )

            coordinator.start()
            coordinator.setLogsMonitoringActive(true)
            runCurrent()

            upstream.tryEmit(LogEntry(type = "INFO", payload = "m1"))
            upstream.tryEmit(LogEntry(type = "WARN", payload = "m2"))
            upstream.tryEmit(LogEntry(type = "ERROR", payload = "m3"))
            runCurrent()

            // 无需推进虚拟时间即刻可见，且按最新在前裁剪至 maxLogEntries = 2
            assertEquals(listOf("m3", "m2"), coordinator.logs.value.map { it.payload })
        }

    @Test
    fun reEnablingMonitoring_flushesUnflushedBufferedLogsImmediately() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 16)
            var activeCollectors = 0
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv =
                        object : LogStreamEnvironment {
                            override val logEvents: Flow<LogEntry> =
                                upstream
                                    .onStart { activeCollectors++ }
                                    .onCompletion { activeCollectors-- }
                        },
                    logFlushWindowMs = 300L,
                    maxLogEntries = 10,
                )

            coordinator.start()
            coordinator.setLogsMonitoringActive(true)
            runCurrent()
            assertEquals(1, activeCollectors)

            // 写入日志但在节流窗口到期前停用监听：缓冲保留，待刷任务取消
            upstream.tryEmit(LogEntry(type = "INFO", payload = "buffered-1"))
            upstream.tryEmit(LogEntry(type = "INFO", payload = "buffered-2"))
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())

            coordinator.setLogsMonitoringActive(false)
            runCurrent()
            assertEquals(0, activeCollectors)

            // 推进时间超过原节流窗口，已取消的任务不得刷新
            advanceTimeBy(400L)
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())

            // 重新开启监听后，flushBufferedLogsIfNeeded 立即将历史缓冲补刷到 logs StateFlow
            coordinator.setLogsMonitoringActive(true)
            runCurrent()
            assertEquals(1, activeCollectors)
            assertEquals(listOf("buffered-2", "buffered-1"), coordinator.logs.value.map { it.payload })
        }

    @Test
    fun clearLogsDuringThrottleWindow_cancelsPendingFlushAndPreventsResurrection() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val upstream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 16)
            val coordinator =
                LogBufferCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    logEnv =
                        object : LogStreamEnvironment {
                            override val logEvents: Flow<LogEntry> = upstream
                        },
                    logFlushWindowMs = 250L,
                    maxLogEntries = 10,
                )

            coordinator.start()
            coordinator.setLogsMonitoringActive(true)
            runCurrent()

            upstream.tryEmit(LogEntry(type = "INFO", payload = "ephemeral-log"))
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())

            // 在节流窗口内清空日志
            advanceTimeBy(100L)
            coordinator.clearLogs()
            assertTrue(coordinator.logs.value.isEmpty())

            // 超过剩余窗口时间后，被取消的待刷任务不会把旧日志写回
            advanceTimeBy(300L)
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())

            // 清空后后续新日志仍能正常按窗口刷新
            upstream.tryEmit(LogEntry(type = "INFO", payload = "after-clear"))
            runCurrent()
            advanceTimeBy(250L)
            runCurrent()
            assertEquals(listOf("after-clear"), coordinator.logs.value.map { it.payload })
        }
}
