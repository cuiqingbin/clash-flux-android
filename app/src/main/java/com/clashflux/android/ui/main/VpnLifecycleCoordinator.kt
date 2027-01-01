package com.clashflux.android.ui.main

import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 负责 VPN 生命周期状态观察、连接超时看门狗、服务错误提示与待重启状态计算。
 */
internal class VpnLifecycleCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val vpnEnv: VpnServiceEnvironment,
    private val coreEnv: CoreControlEnvironment,
    private val feedbackEnv: UiFeedbackEnvironment,
    settingsState: StateFlow<AppSettings>,
    private val connectTimeoutMs: Long = MainCoordinator.DEFAULT_CONNECT_TIMEOUT_MS,
    private val onConnected: suspend () -> Unit,
    private val onDisconnected: () -> Unit,
) {
    val status: StateFlow<ConnectionStatus> = vpnEnv.serviceState

    val hasPendingVpnRestart: StateFlow<Boolean> =
        combine(
            vpnEnv.serviceState,
            vpnEnv.appliedRouteSnapshot,
            settingsState,
        ) { state, appliedSnapshot, currentSettings ->
            state == ConnectionStatus.Connected &&
                appliedSnapshot != null &&
                appliedSnapshot.differsFrom(currentSettings)
        }.stateIn(scope, SharingStarted.Eagerly, false)

    private var connectWatchdogJob: Job? = null
    private var onConnectedJob: Job? = null

    fun start() {
        scope.launch(ioDispatcher) {
            runSuspendCatching {
                vpnEnv.ensureTotalTrafficLoaded()
            }
        }

        scope.launch(ioDispatcher) {
            runSuspendCatching {
                coreEnv.initCore()
            }
        }

        scope.launch {
            vpnEnv.serviceState.collect { state ->
                when (state) {
                    ConnectionStatus.Connected -> {
                        connectWatchdogJob?.cancel()
                        connectWatchdogJob = null
                        onConnectedJob?.cancel()
                        // 从受监督作用域启动并包裹 runSuspendCatching，避免回调异常取消状态收集循环
                        val nextJob =
                            scope.launch(ioDispatcher) {
                                runSuspendCatching {
                                    onConnected()
                                }
                            }
                        onConnectedJob = nextJob
                        nextJob.invokeOnCompletion {
                            if (onConnectedJob === nextJob) {
                                onConnectedJob = null
                            }
                        }
                    }

                    ConnectionStatus.Disconnected -> {
                        connectWatchdogJob?.cancel()
                        connectWatchdogJob = null
                        onConnectedJob?.cancel()
                        onConnectedJob = null
                        runSuspendCatching {
                            onDisconnected()
                        }
                    }

                    ConnectionStatus.Connecting -> {
                        onConnectedJob?.cancel()
                        onConnectedJob = null
                        connectWatchdogJob?.cancel()
                        connectWatchdogJob =
                            scope.launch {
                                runSuspendCatching {
                                    delay(connectTimeoutMs)
                                    if (vpnEnv.serviceState.value == ConnectionStatus.Connecting) {
                                        vpnEnv.stopVpn()
                                        feedbackEnv.showToast("连接超时，请检查配置或重试")
                                    }
                                }
                            }
                    }

                    ConnectionStatus.Disconnecting -> {
                        connectWatchdogJob?.cancel()
                        connectWatchdogJob = null
                        onConnectedJob?.cancel()
                        onConnectedJob = null
                    }
                }
            }
        }

        scope.launch {
            vpnEnv.serviceErrors.collect { err ->
                if (!err.isNullOrBlank()) {
                    feedbackEnv.showToast(err, long = true)
                    vpnEnv.clearServiceError()
                }
            }
        }
    }

    fun startVpnService() {
        vpnEnv.startVpn()
    }

    fun stopVpnService() {
        vpnEnv.stopVpn()
    }

    fun restartVpnIfRunning() {
        if (!vpnEnv.isVpnRunning) return
        vpnEnv.restartVpn()
    }

    fun cancelConnecting() {
        if (vpnEnv.serviceState.value == ConnectionStatus.Connecting) {
            vpnEnv.stopVpn()
        }
    }
}
