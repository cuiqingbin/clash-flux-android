package com.clashflux.android.ui.main

import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
