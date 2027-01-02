package com.clashflux.android.ui.main

import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 负责活跃连接轮询门控、连接关闭与仪表盘遥测暂停快照管理。
 */
internal class ConnectionsTelemetryCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val serviceState: StateFlow<ConnectionStatus>,
    private val connectionEnv: ConnectionControlEnvironment,
) {
    private val _connections = MutableStateFlow<List<ConnectionItem>>(emptyList())
    val connections: StateFlow<List<ConnectionItem>> = _connections.asStateFlow()

    private val _isConnectionsPaused = MutableStateFlow(false)
    val isConnectionsPaused: StateFlow<Boolean> = _isConnectionsPaused.asStateFlow()

    private val _isTelemetryPaused = MutableStateFlow(false)
    val isTelemetryPaused: StateFlow<Boolean> = _isTelemetryPaused.asStateFlow()

    private val _pausedTelemetrySnapshot = MutableStateFlow<TelemetrySnapshot?>(null)
    val pausedTelemetrySnapshot: StateFlow<TelemetrySnapshot?> = _pausedTelemetrySnapshot.asStateFlow()

    private val connectionsMonitoringActive = MutableStateFlow(false)

    fun start() {
        scope.launch(ioDispatcher) {
            combine(
                serviceState,
                connectionsMonitoringActive,
                _isConnectionsPaused,
            ) { state, monitoring, paused ->
                state == ConnectionStatus.Connected && monitoring && !paused
            }.collectLatest { shouldPoll ->
                if (!shouldPoll) return@collectLatest
                while (isActive) {
                    runSuspendCatching {
                        connectionEnv.getLiveConnections()
                    }.getOrNull()?.let { liveList ->
                        _connections.value = liveList
                    }
                    delay(1000)
                }
            }
        }
    }

    fun setConnectionsMonitoringActive(active: Boolean) {
        connectionsMonitoringActive.value = active
    }

    fun setConnectionsPaused(paused: Boolean) {
        _isConnectionsPaused.value = paused
    }

    fun toggleConnectionsPaused() {
        _isConnectionsPaused.update { !it }
    }

    fun setTelemetryPaused(
        paused: Boolean,
        snapshot: TelemetrySnapshot? = null,
    ) {
        _isTelemetryPaused.value = paused
        _pausedTelemetrySnapshot.value = if (paused) snapshot else null
    }

    fun toggleTelemetryPaused(snapshot: TelemetrySnapshot) {
        val nextPaused = !_isTelemetryPaused.value
        setTelemetryPaused(nextPaused, if (nextPaused) snapshot else null)
    }

    fun closeConnection(connectionId: String) {
        _connections.update { it.filterNot { c -> c.id == connectionId } }
        scope.launch(ioDispatcher) {
            runSuspendCatching {
                connectionEnv.closeControllerConnection(connectionId)
            }
        }
    }

    fun closeAllConnections() {
        _connections.value = emptyList()
        scope.launch(ioDispatcher) {
            runSuspendCatching {
                connectionEnv.closeAllControllerConnections()
            }
        }
    }

    suspend fun closeAllConnectionsAndClear() {
        runSuspendCatching {
            connectionEnv.closeAllControllerConnections()
        }
        _connections.value = emptyList()
    }

    fun onDisconnected() {
        _connections.value = emptyList()
        _isConnectionsPaused.value = false
        _isTelemetryPaused.value = false
        _pausedTelemetrySnapshot.value = null
    }
}
