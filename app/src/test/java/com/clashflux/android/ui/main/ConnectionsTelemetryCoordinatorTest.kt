package com.clashflux.android.ui.main

import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ConnectionsTelemetryCoordinator] 独立纯 JVM 单元测试。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsTelemetryCoordinatorTest {
    private fun sampleConnection(
        id: String,
        host: String = "example.com",
    ): ConnectionItem =
        ConnectionItem(
            id = id,
            metadata = ConnectionMetadata(host = host, destinationPort = "443"),
            chains = listOf("Proxy"),
        )

    private fun sampleSnapshot(): TelemetrySnapshot =
        TelemetrySnapshot(
            currentSpeed = TrafficStats(up = 100L, down = 200L),
            sessionTraffic = TrafficStats(up = 1000L, down = 2000L),
            totalTraffic = TrafficStats(up = 5000L, down = 9000L),
            speedHistory = listOf(TrafficStats(up = 50L, down = 150L)),
        )

    @Test
    fun polling_preservesPreviousListOnExceptionOrNullAndContinuesNextTicks() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            val c1 = sampleConnection("c-1")
            val c2 = sampleConnection("c-2")
            var pollAttempt = 0

            val env =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem>? {
                        pollAttempt++
                        return when (pollAttempt) {
                            1 -> listOf(c1)
                            2 -> throw IllegalStateException("transient controller error")
                            3 -> null
                            else -> listOf(c1, c2)
                        }
                    }

                    override suspend fun closeControllerConnection(id: String): Boolean = true

                    override suspend fun closeAllControllerConnections(): Boolean = true
                }

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = env,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, pollAttempt)
            assertEquals(listOf("c-1"), coordinator.connections.value.map { it.id })

            // 第 2 轮抛异常 -> 保留旧列表
            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(2, pollAttempt)
            assertEquals(listOf("c-1"), coordinator.connections.value.map { it.id })

            // 第 3 轮返回 null -> 仍保留旧列表
            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(3, pollAttempt)
            assertEquals(listOf("c-1"), coordinator.connections.value.map { it.id })

            // 第 4 轮恢复正常 -> 更新为最新列表
            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(4, pollAttempt)
            assertEquals(listOf("c-1", "c-2"), coordinator.connections.value.map { it.id })
        }

    @Test
    fun toggleConnectionsPausedAndDisconnect_stopAndResumePolling() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            var pollCount = 0

            val env =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem> {
                        pollCount++
                        return listOf(sampleConnection("c-$pollCount"))
                    }

                    override suspend fun closeControllerConnection(id: String): Boolean = true

                    override suspend fun closeAllControllerConnections(): Boolean = true
                }

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = env,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, pollCount)

            // toggleConnectionsPaused 暂停后停止轮询
            coordinator.toggleConnectionsPaused()
            assertTrue(coordinator.isConnectionsPaused.value)
            runCurrent()
            advanceTimeBy(3000L)
            runCurrent()
            assertEquals(1, pollCount)

            // 再次切换恢复轮询
            coordinator.toggleConnectionsPaused()
            assertFalse(coordinator.isConnectionsPaused.value)
            runCurrent()
            assertEquals(2, pollCount)

            // 断开连接停止轮询
            serviceState.value = ConnectionStatus.Disconnected
            runCurrent()
            advanceTimeBy(3000L)
            runCurrent()
            assertEquals(2, pollCount)
        }

    @Test
    fun closeAllConnectionsAndTelemetryPauseLifecycle_workAsExpected() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            var closeAllCalls = 0
            var shouldThrowCancellation = false

            val env =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem> = listOf(sampleConnection("c-1"), sampleConnection("c-2"))

                    override suspend fun closeControllerConnection(id: String): Boolean = true

                    override suspend fun closeAllControllerConnections(): Boolean {
                        closeAllCalls++
                        if (shouldThrowCancellation) throw CancellationException("cancelled")
                        return true
                    }
                }

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = env,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(2, coordinator.connections.value.size)

            // closeAllConnections 立即清空 UI 列表并异步触发控制器关闭
            coordinator.closeAllConnections()
            assertTrue(coordinator.connections.value.isEmpty())
            runCurrent()
            assertEquals(1, closeAllCalls)

            // setTelemetryPaused(true, snapshot) 与 setTelemetryPaused(false) 清理快照
            val snapshot = sampleSnapshot()
            coordinator.setTelemetryPaused(paused = true, snapshot = snapshot)
            assertTrue(coordinator.isTelemetryPaused.value)
            assertEquals(snapshot, coordinator.pausedTelemetrySnapshot.value)

            coordinator.setTelemetryPaused(paused = false, snapshot = snapshot)
            assertFalse(coordinator.isTelemetryPaused.value)
            assertNull(coordinator.pausedTelemetrySnapshot.value)

            // toggleTelemetryPaused 切换暂停与恢复
            coordinator.toggleTelemetryPaused(snapshot)
            assertTrue(coordinator.isTelemetryPaused.value)
            assertEquals(snapshot, coordinator.pausedTelemetrySnapshot.value)

            coordinator.toggleTelemetryPaused(snapshot)
            assertFalse(coordinator.isTelemetryPaused.value)
            assertNull(coordinator.pausedTelemetrySnapshot.value)

            // onDisconnected 重置所有状态
            coordinator.toggleTelemetryPaused(snapshot)
            coordinator.setConnectionsPaused(true)
            coordinator.onDisconnected()
            assertTrue(coordinator.connections.value.isEmpty())
            assertFalse(coordinator.isConnectionsPaused.value)
            assertFalse(coordinator.isTelemetryPaused.value)
            assertNull(coordinator.pausedTelemetrySnapshot.value)

            // closeAllConnectionsAndClear 透传 CancellationException
            shouldThrowCancellation = true
            val thrown = runCatching { coordinator.closeAllConnectionsAndClear() }.exceptionOrNull()
            assertTrue(thrown is CancellationException)
        }

    @Test
    fun closeAllConnections_clearsImmediatelyAndIsolatesAsyncControllerFailureOrHang() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Connected)
            val hangGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
            var shouldFail = false

            val env =
                object : ConnectionControlEnvironment {
                    override suspend fun getLiveConnections(): List<ConnectionItem> = listOf(sampleConnection("c-1"))

                    override suspend fun closeControllerConnection(id: String): Boolean = true

                    override suspend fun closeAllControllerConnections(): Boolean {
                        if (shouldFail) throw IllegalStateException("controller 500")
                        return hangGate.await()
                    }
                }

            val coordinator =
                ConnectionsTelemetryCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    serviceState = serviceState,
                    connectionEnv = env,
                )

            coordinator.start()
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, coordinator.connections.value.size)

            // 控制器关闭挂起时仍立即清空 UI 连接且不阻塞调用方
            coordinator.closeAllConnections()
            assertTrue(coordinator.connections.value.isEmpty())
            runCurrent()
            assertFalse(hangGate.isCompleted)
            hangGate.complete(true)
            runCurrent()

            // 控制器关闭抛出非取消异常时不影响后续操作与协程作用域
            shouldFail = true
            coordinator.closeAllConnections()
            runCurrent()
            assertTrue(coordinator.connections.value.isEmpty())
        }
}
