package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class StartForegroundPlan(
    val isDuplicate: Boolean,
    val title: String,
    val body: String,
)

internal fun buildStartForegroundPlan(
    restartExisting: Boolean,
    currentState: ConnectionStatus,
    activeTransitionKind: ClashVpnService.TransitionKind?,
    hasActiveTransitionJob: Boolean,
): StartForegroundPlan {
    val isDuplicate =
        ClashVpnService.shouldIgnoreDuplicateStart(
            restartExisting = restartExisting,
            state = currentState,
            activeTransitionKind = activeTransitionKind,
            hasActiveTransitionJob = hasActiveTransitionJob,
        )
    return if (isDuplicate) {
        StartForegroundPlan(
            isDuplicate = true,
            title = if (currentState == ConnectionStatus.Connected) "正在运行" else "正在连接",
            body = if (currentState == ConnectionStatus.Connected) "已连接代理服务器" else "正在初始化 Mihomo 内核...",
        )
    } else {
        StartForegroundPlan(
            isDuplicate = false,
            title = if (restartExisting) "正在重启" else "正在连接",
            body = if (restartExisting) "正在重建 TUN 隧道并应用最新设置..." else "正在初始化 Mihomo 内核...",
        )
    }
}

internal fun VpnServiceCallbacks.promoteForegroundSafely(
    title: String,
    body: String,
): Boolean =
    try {
        promoteForeground(title, body)
    } catch (e: Exception) {
        logStartFailure(e)
        false
    }

/**
 * VPN 连接状态与最近错误存储接口：生产环境桥接 [VpnServiceStateBus]，测试环境默认使用 [LocalVpnStateStore]。
 */
internal interface VpnStateStore {
    val state: StateFlow<ConnectionStatus>
    val lastError: StateFlow<String?>

    fun updateState(next: ConnectionStatus)

    fun updateError(error: String?)
}

internal class LocalVpnStateStore : VpnStateStore {
    private val _state = MutableStateFlow(ConnectionStatus.Disconnected)
    override val state: StateFlow<ConnectionStatus> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    override fun updateState(next: ConnectionStatus) {
        _state.value = next
    }

    override fun updateError(error: String?) {
        _lastError.value = error
    }
}

/**
 * 服务实例归属、前台通知、磁贴刷新、自停与启动失败日志回调接口。
 */
internal interface VpnServiceCallbacks {
    fun isServiceInstanceActive(): Boolean = true

    fun markInstanceDestroyedIfActive() {}

    fun promoteForeground(
        title: String,
        body: String,
    ): Boolean = true

    fun updateConnectedNotification() {}

    fun removeForegroundNotification() {}

    fun stopSelf(startId: Int) {}

    fun requestTileUpdate() {}

    fun logStartFailure(error: Exception) {}

    companion object {
        val NoOp: VpnServiceCallbacks = object : VpnServiceCallbacks {}
    }
}

/**
 * Mihomo 内核初始化、配置加载与 TUN 文件描述符生命周期桥接接口。
 */
internal interface VpnCoreTunBridge {
    suspend fun initCore(): Boolean = true

    fun lastCoreError(): String? = null

    fun onCoreInitialized() {}

    suspend fun resolveProfile(): Pair<String?, String>? = null

    suspend fun loadConfig(configPath: String): Boolean = true

    suspend fun onConfigLoaded(
        profileId: String?,
        configPath: String,
    ) {}

    suspend fun establishTun(): Boolean = true

    fun duplicateTunFd(): Int? = 42

    fun onDuplicateTunFdFailed() {}

    fun startTun(tunFd: Int): Long = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

    fun closeDetachedTunFd(tunFd: Int) {}

    fun stopTun(token: Long): Boolean = true

    fun closeVpnInterface() {}

    fun suspendCore(suspend: Boolean) {}

    companion object {
        val NoOp: VpnCoreTunBridge = object : VpnCoreTunBridge {}
    }
}

/**
 * 流量统计、路由快照与网络/电源等系统监控协作者回调接口。
 */
internal interface VpnMonitorCallbacks {
    fun ensureTotalTrafficLoaded() {}

    fun queryBaselineTraffic(): Pair<Long, Long> = 0L to 0L

    fun resetSessionCounters(
        baseUp: Long,
        baseDown: Long,
    ) {}

    fun registerNetworkMonitor(clearGlobalState: Boolean) {}

    fun registerPowerStateReceiver() {}

    fun applyRouteSnapshot() {}

    fun syncCoreSuspend() {}

    fun startTrafficTicker() {}

    fun stopTrafficTicker() {}

    fun syncTrafficOnTeardown() {}

    fun persistTrafficOnTeardown() {}

    fun unregisterMonitors(clearGlobalState: Boolean) {}

    fun closeCollaborators(clearGlobalState: Boolean) {}

    fun clearAppliedRouteSnapshot() {}

    fun resetDisconnectCounters() {}

    companion object {
        val NoOp: VpnMonitorCallbacks = object : VpnMonitorCallbacks {}
    }
}
