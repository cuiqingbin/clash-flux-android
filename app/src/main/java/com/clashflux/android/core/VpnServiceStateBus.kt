package com.clashflux.android.core

import android.content.Context
import android.net.Network
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级 VPN 状态总线与错误通道，集中维护连接状态、路由快照、流量指标及当前活跃实例标识。
 */
internal object VpnServiceStateBus {
    internal const val PREFS_TRAFFIC = "clash_flux_traffic"

    private val nextServiceInstanceId = AtomicLong(0L)

    @Volatile
    private var activeServiceInstanceId: Long = 0L

    @Volatile
    var hasActiveServiceInstance: Boolean = false
        private set

    private val _appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
    val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = _appliedRouteSnapshot.asStateFlow()

    private val _serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
    val serviceState: StateFlow<ConnectionStatus> = _serviceState.asStateFlow()

    private val _tileSyncVersion = MutableStateFlow(0L)
    val tileSyncVersion: StateFlow<Long> = _tileSyncVersion.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _connectedDurationSeconds = MutableStateFlow(0L)
    val connectedDurationSeconds: StateFlow<Long> = _connectedDurationSeconds.asStateFlow()

    private val _currentSpeed = MutableStateFlow(TrafficStats(0, 0))
    val currentSpeed: StateFlow<TrafficStats> = _currentSpeed.asStateFlow()

    private val _sessionTraffic = MutableStateFlow(TrafficStats(0, 0))
    val sessionTraffic: StateFlow<TrafficStats> = _sessionTraffic.asStateFlow()

    private val _totalTraffic = MutableStateFlow(TrafficStats(0, 0))
    val totalTraffic: StateFlow<TrafficStats> = _totalTraffic.asStateFlow()

    private val _speedHistory = MutableStateFlow<List<TrafficStats>>(List(25) { TrafficStats(0, 0) })
    val speedHistory: StateFlow<List<TrafficStats>> = _speedHistory.asStateFlow()

    private val trafficLoadLock = Any()

    @Volatile
    private var totalTrafficLoaded = false

    @Volatile
    var connectedAtRealtime: Long = 0L
        private set

    @Volatile
    var sessionBaselineUp: Long = 0L
        private set

    @Volatile
    var sessionBaselineDown: Long = 0L
        private set

    @Volatile
    var currentUnderlyingNetwork: Network? = null
        private set

    fun allocateServiceInstanceId(): Long = nextServiceInstanceId.incrementAndGet()

    fun markInstanceCreated(instanceId: Long) {
        activeServiceInstanceId = instanceId
        hasActiveServiceInstance = true
    }

    fun isServiceInstanceActive(instanceId: Long): Boolean = isServiceInstanceActive(instanceId, activeServiceInstanceId)

    fun isServiceInstanceActive(
        instanceId: Long,
        currentActiveId: Long,
    ): Boolean = instanceId != 0L && instanceId == currentActiveId

    fun markInstanceDestroyedIfActive(instanceId: Long) {
        if (isServiceInstanceActive(instanceId)) {
            hasActiveServiceInstance = false
        }
    }

    fun updateServiceState(state: ConnectionStatus) {
        _serviceState.value = state
        _isRunning.value = state == ConnectionStatus.Connected
        notifyTileStateSync()
    }

    /** 递增磁贴状态同步版本号，确保相同状态回写也能唤醒快捷设置磁贴刷新。 */
    fun notifyTileStateSync() {
        _tileSyncVersion.update { it + 1L }
    }

    fun setLastError(error: String?) {
        _lastError.value = error
    }

    fun clearLastError() {
        _lastError.value = null
    }

    fun setAppliedRouteSnapshot(snapshot: VpnRouteSnapshot?) {
        _appliedRouteSnapshot.value = snapshot
    }

    fun setCurrentUnderlyingNetwork(network: Network?) {
        currentUnderlyingNetwork = network
    }

    fun resetSessionCounters(
        baseUp: Long,
        baseDown: Long,
        connectedAtElapsedMs: Long,
    ) {
        sessionBaselineUp = baseUp
        sessionBaselineDown = baseDown
        connectedAtRealtime = connectedAtElapsedMs
        _sessionTraffic.value = TrafficStats(0, 0)
        _connectedDurationSeconds.value = 0L
        _currentSpeed.value = TrafficStats(0, 0)
    }

    fun resetDisconnectCounters() {
        _currentSpeed.value = TrafficStats(0, 0)
        _connectedDurationSeconds.value = 0L
    }

    fun updateConnectedDurationSeconds(seconds: Long) {
        _connectedDurationSeconds.value = seconds
    }

    fun updateCurrentSpeed(speed: TrafficStats) {
        _currentSpeed.value = speed
    }

    fun updateSessionBaseline(
        up: Long,
        down: Long,
    ) {
        sessionBaselineUp = up
        sessionBaselineDown = down
    }

    fun updateSessionTraffic(stats: TrafficStats) {
        _sessionTraffic.value = stats
    }

    fun updateTotalTraffic(stats: TrafficStats) {
        _totalTraffic.value = stats
    }

    fun updateSpeedHistory(history: List<TrafficStats>) {
        _speedHistory.value = history
    }

    fun hasTrafficUiSubscribersFlow(): Flow<Boolean> =
        combine(
            _currentSpeed.subscriptionCount,
            _sessionTraffic.subscriptionCount,
            _totalTraffic.subscriptionCount,
            _connectedDurationSeconds.subscriptionCount,
            _speedHistory.subscriptionCount,
        ) { counts ->
            counts.any { it > 0 }
        }.distinctUntilChanged()

    fun ensureTotalTrafficLoaded(context: Context) {
        ensureTotalTrafficLoadedWith {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_TRAFFIC, Context.MODE_PRIVATE)
            prefs.getLong("total_up", 0L) to prefs.getLong("total_down", 0L)
        }
    }

    internal fun ensureTotalTrafficLoadedWith(loader: () -> Pair<Long, Long>) {
        if (totalTrafficLoaded) return
        synchronized(trafficLoadLock) {
            if (totalTrafficLoaded) return
            val (rawUp, rawDown) = loader()
            val savedUp = rawUp.coerceAtLeast(0L)
            val savedDown = rawDown.coerceAtLeast(0L)
            _totalTraffic.update { current ->
                TrafficStats(
                    up = current.up + savedUp,
                    down = current.down + savedDown,
                )
            }
            totalTrafficLoaded = true
        }
    }

    internal fun resetForTesting() {
        activeServiceInstanceId = 0L
        hasActiveServiceInstance = false
        _appliedRouteSnapshot.value = null
        _serviceState.value = ConnectionStatus.Disconnected
        _tileSyncVersion.value = 0L
        _isRunning.value = false
        _lastError.value = null
        _connectedDurationSeconds.value = 0L
        _currentSpeed.value = TrafficStats(0, 0)
        _sessionTraffic.value = TrafficStats(0, 0)
        _totalTraffic.value = TrafficStats(0, 0)
        _speedHistory.value = List(25) { TrafficStats(0, 0) }
        totalTrafficLoaded = false
        connectedAtRealtime = 0L
        sessionBaselineUp = 0L
        sessionBaselineDown = 0L
        currentUnderlyingNetwork = null
    }
}
