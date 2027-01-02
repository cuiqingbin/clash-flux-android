package com.clashflux.android.ui.main

import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnLifecycleCoordinatorTrafficTest {
    @Test
    fun `start dispatches ensureTotalTrafficLoaded asynchronously on ioDispatcher rather than caller thread`() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val appliedSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
            val serviceErrors = MutableStateFlow<String?>(null)
            val settingsState = MutableStateFlow(AppSettings())

            var trafficLoadedCalls = 0
            var initCoreCalls = 0

            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
                    override val serviceErrors: StateFlow<String?> = serviceErrors
                    override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected

                    override fun clearServiceError() {
                        serviceErrors.value = null
                    }

                    override fun ensureTotalTrafficLoaded() {
                        trafficLoadedCalls++
                    }

                    override fun startVpn() = Unit

                    override fun stopVpn() = Unit

                    override fun restartVpn() = Unit
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() {
                        initCoreCalls++
                    }

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) = Unit
                }

            val coordinator =
                VpnLifecycleCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = ioDispatcher,
                    vpnEnv = vpnEnv,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    settingsState = settingsState,
                    onConnected = {},
                    onDisconnected = {},
                )

            coordinator.start()
            // Before ioDispatcher executes pending coroutines, neither disk traffic load nor initCore ran synchronously
            assertEquals(0, trafficLoadedCalls)
            assertEquals(0, initCoreCalls)

            runCurrent()
            assertEquals(1, trafficLoadedCalls)
            assertEquals(1, initCoreCalls)
        }

    @Test
    fun `start isolates non-cancellation failures in startup callbacks and watchdog without killing state collector`() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val appliedSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
            val serviceErrors = MutableStateFlow<String?>(null)
            val settingsState = MutableStateFlow(AppSettings())

            var stopCalls = 0
            var connectedCalls = 0
            var disconnectedCalls = 0
            val toasts = mutableListOf<String>()

            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
                    override val serviceErrors: StateFlow<String?> = serviceErrors
                    override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected

                    override fun clearServiceError() {
                        serviceErrors.value = null
                    }

                    override fun ensureTotalTrafficLoaded(): Unit = throw IllegalStateException("traffic store corrupted")

                    override fun startVpn() = Unit

                    override fun stopVpn() {
                        stopCalls++
                        throw IllegalStateException("stopVpn failed")
                    }

                    override fun restartVpn() = Unit
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore(): Unit = throw IllegalStateException("initCore failed")

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) {
                        toasts.add(message)
                    }
                }

            val coordinator =
                VpnLifecycleCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = ioDispatcher,
                    vpnEnv = vpnEnv,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    settingsState = settingsState,
                    connectTimeoutMs = 500L,
                    onConnected = {
                        connectedCalls++
                        if (connectedCalls == 1) {
                            throw IllegalStateException("onConnected boom")
                        }
                    },
                    onDisconnected = {
                        disconnectedCalls++
                        if (disconnectedCalls == 1) {
                            throw IllegalStateException("onDisconnected boom")
                        }
                    },
                )

            coordinator.start()
            runCurrent()
            assertEquals(1, disconnectedCalls)

            // 看门狗触发 stopVpn 抛异常时不应杀死状态监听协程
            serviceState.value = ConnectionStatus.Connecting
            runCurrent()
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(1, stopCalls)

            // 第一次 Connected 回调抛异常，但监听协程保持存活
            serviceState.value = ConnectionStatus.Connected
            runCurrent()
            assertEquals(1, connectedCalls)

            // 后续 Disconnected -> Connected 仍可正常触发
            serviceState.value = ConnectionStatus.Disconnected
            runCurrent()
            assertEquals(2, disconnectedCalls)

            serviceState.value = ConnectionStatus.Connected
            runCurrent()
            assertEquals(2, connectedCalls)
        }

    @Test
    fun `start propagates CancellationException from onConnected child without killing state collector`() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
            val appliedSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
            val serviceErrors = MutableStateFlow<String?>(null)
            val settingsState = MutableStateFlow(AppSettings())

            var connectedCalls = 0
            val vpnEnv =
                object : VpnServiceEnvironment {
                    override val serviceState: StateFlow<ConnectionStatus> = serviceState
                    override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedSnapshot
                    override val serviceErrors: StateFlow<String?> = serviceErrors
                    override val isVpnRunning: Boolean get() = serviceState.value == ConnectionStatus.Connected

                    override fun clearServiceError() = Unit

                    override fun ensureTotalTrafficLoaded() = Unit

                    override fun startVpn() = Unit

                    override fun stopVpn() = Unit

                    override fun restartVpn() = Unit
                }
            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() = Unit

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                    override suspend fun updateGeoDatabase(): Boolean = true
                }
            val feedbackEnv =
                object : UiFeedbackEnvironment {
                    override suspend fun showToast(
                        message: String,
                        long: Boolean,
                    ) = Unit
                }

            val coordinator =
                VpnLifecycleCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = ioDispatcher,
                    vpnEnv = vpnEnv,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    settingsState = settingsState,
                    onConnected = {
                        connectedCalls++
                        if (connectedCalls == 1) {
                            throw CancellationException("onConnected cancelled")
                        }
                    },
                    onDisconnected = {},
                )

            coordinator.start()
            runCurrent()

            serviceState.value = ConnectionStatus.Connected
            runCurrent()
            assertEquals(1, connectedCalls)

            // 再次连接仍能正常回调，证明独立子协程取消不会中断状态收集
            serviceState.value = ConnectionStatus.Disconnected
            runCurrent()
            serviceState.value = ConnectionStatus.Connected
            runCurrent()
            assertTrue(connectedCalls >= 2)
        }
}
