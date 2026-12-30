package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-Kotlin per-app VPN rule plan with self-exclusion fallback when whitelist is empty
 * or every allowed package fails to bind.
 */
internal sealed interface PerAppProxyPlan {
    data class DisallowPackages(val packages: List<String>) : PerAppProxyPlan
    data class AllowPackagesWithFallback(
        val allowedPackages: List<String>,
        val fallbackDisallowedSelf: String
    ) : PerAppProxyPlan
}

internal fun resolvePerAppProxyPlan(
    mode: PerAppMode,
    selectedPackages: Set<String>,
    selfPackageName: String
): PerAppProxyPlan {
    return when (mode) {
        PerAppMode.ALL -> PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
        PerAppMode.BYPASS_SELECTED -> PerAppProxyPlan.DisallowPackages(
            buildList {
                add(selfPackageName)
                selectedPackages.filter { it != selfPackageName }.forEach { add(it) }
            }
        )
        PerAppMode.PROXY_SELECTED -> {
            val allowed = selectedPackages.filter { it != selfPackageName }
            if (allowed.isEmpty()) {
                PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
            } else {
                PerAppProxyPlan.AllowPackagesWithFallback(
                    allowedPackages = allowed,
                    fallbackDisallowedSelf = selfPackageName
                )
            }
        }
    }
}

internal fun applyPerAppProxyPlan(
    plan: PerAppProxyPlan,
    addDisallowed: (String) -> Boolean,
    addAllowed: (String) -> Boolean
) {
    when (plan) {
        is PerAppProxyPlan.DisallowPackages -> {
            plan.packages.forEach { addDisallowed(it) }
        }
        is PerAppProxyPlan.AllowPackagesWithFallback -> {
            var addedAny = false
            plan.allowedPackages.forEach { pkg ->
                if (addAllowed(pkg)) {
                    addedAny = true
                }
            }
            if (!addedAny) {
                addDisallowed(plan.fallbackDisallowedSelf)
            }
        }
    }
}

internal data class TrafficSnapshotComputation(
    val nextBaselineUp: Long,
    val nextBaselineDown: Long,
    val nextSessionTraffic: TrafficStats,
    val nextTotalTraffic: TrafficStats,
    val trafficChanged: Boolean,
    val nextSpeedHistory: List<TrafficStats>
)

/**
 * Pure computation for [ClashVpnService.syncTrafficSnapshot] handling Mihomo core counter resets
 * (`coreTotal < baseline`), monotonic session/total accumulation, and the 25-point speed history.
 */
internal fun computeTrafficSnapshotUpdate(
    prevSession: TrafficStats,
    prevTotal: TrafficStats,
    prevSpeedHistory: List<TrafficStats>,
    baselineUp: Long,
    baselineDown: Long,
    instantSpeed: TrafficStats,
    includeInstantSpeed: Boolean,
    coreTotalUp: Long,
    coreTotalDown: Long
): TrafficSnapshotComputation {
    val effectiveBaselineUp = if (coreTotalUp < baselineUp) 0L else baselineUp
    val effectiveBaselineDown = if (coreTotalDown < baselineDown) 0L else baselineDown

    val realUp = if (includeInstantSpeed) instantSpeed.up else 0L
    val realDown = if (includeInstantSpeed) instantSpeed.down else 0L

    val coreSessionUp = (coreTotalUp - effectiveBaselineUp).coerceAtLeast(0L)
    val coreSessionDown = (coreTotalDown - effectiveBaselineDown).coerceAtLeast(0L)
    val newSessionUp = maxOf(prevSession.up + realUp, coreSessionUp)
    val newSessionDown = maxOf(prevSession.down + realDown, coreSessionDown)
    val deltaUp = (newSessionUp - prevSession.up).coerceAtLeast(0L)
    val deltaDown = (newSessionDown - prevSession.down).coerceAtLeast(0L)

    val trafficChanged = deltaUp > 0L || deltaDown > 0L
    val nextTotal = if (trafficChanged) {
        TrafficStats(
            up = maxOf(prevTotal.up + deltaUp, newSessionUp),
            down = maxOf(prevTotal.down + deltaDown, newSessionDown)
        )
    } else {
        prevTotal
    }

    val nextHistory = if (includeInstantSpeed) {
        (prevSpeedHistory.drop(1) + instantSpeed).takeLast(25)
    } else {
        prevSpeedHistory
    }

    return TrafficSnapshotComputation(
        nextBaselineUp = effectiveBaselineUp,
        nextBaselineDown = effectiveBaselineDown,
        nextSessionTraffic = TrafficStats(up = newSessionUp, down = newSessionDown),
        nextTotalTraffic = nextTotal,
        trafficChanged = trafficChanged,
        nextSpeedHistory = nextHistory
    )
}

/**
 * Pure-Kotlin state machine mirroring [ClashVpnService]'s serialized start/restart/stop queue,
 * `ownerToken`/`transitionToken` ownership checks, failure rollback, and `suspendCore` lifecycle.
 */
internal class VpnTransitionStateMachine(
    private val scope: CoroutineScope,
    private val initCore: suspend () -> Boolean,
    private val lastCoreError: () -> String? = { null },
    private val resolveProfile: suspend () -> Pair<String?, String>?,
    private val loadConfig: suspend (String) -> Boolean,
    private val establishTun: suspend () -> Boolean,
    private val duplicateTunFd: () -> Int? = { 42 },
    private val startTun: (Int) -> Long,
    private val stopTun: (Long) -> Boolean = { true },
    private val closeVpnInterface: () -> Unit = {},
    private val queryBaselineTraffic: () -> Pair<Long, Long> = { 0L to 0L },
    private val onSuspendCore: (Boolean) -> Unit = {},
    private val onStopSelf: (Int) -> Unit = {},
    private val onTileUpdate: () -> Unit = {}
) {
    private val lifecycleMutex = Mutex()
    private val _state = MutableStateFlow(ConnectionStatus.Disconnected)
    val state: StateFlow<ConnectionStatus> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    var transitionJob: Job? = null
        private set

    @Volatile
    var transitionToken: Long = 0L
        private set

    @Volatile
    var activeTransitionKind: ClashVpnService.TransitionKind? = null
        private set

    @Volatile
    var hasVpnInterface: Boolean = false
        private set

    @Volatile
    var activeTunSessionToken: Long = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        private set

    @Volatile
    var sessionBaselineUp: Long = 0L
        private set

    @Volatile
    var sessionBaselineDown: Long = 0L
        private set

    fun enqueueStartOrRestart(restartExisting: Boolean, startId: Int = 1): Boolean {
        val currentState = _state.value
        if (ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = restartExisting,
                state = currentState,
                activeTransitionKind = activeTransitionKind,
                hasActiveTransitionJob = transitionJob?.isActive == true
            )
        ) {
            return false
        }

        val token = ++transitionToken
        activeTransitionKind = ClashVpnService.TransitionKind.START
        _state.value = ConnectionStatus.Connecting
        onTileUpdate()

        val previousJob = transitionJob
        val nextJob = scope.launch {
            previousJob?.cancelAndJoin()
            _state.value = ConnectionStatus.Connecting
            lifecycleMutex.withLock {
                if (restartExisting || _state.value == ConnectionStatus.Connected || hasVpnInterface) {
                    teardownLocked(
                        stopServiceAfter = false,
                        targetState = ConnectionStatus.Connecting,
                        ownerToken = token
                    )
                }
                startLocked(ownerToken = token, startId = startId)
            }
        }
        transitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (transitionToken == token && activeTransitionKind == ClashVpnService.TransitionKind.START) {
                activeTransitionKind = null
            }
        }
        return true
    }

    fun enqueueStop(stopStartId: Int = 1) {
        if (ClashVpnService.shouldStopImmediatelyOnStopCommand(
                state = _state.value,
                hasActiveTransitionJob = transitionJob?.isActive == true,
                hasVpnInterface = hasVpnInterface
            )
        ) {
            ++transitionToken
            activeTransitionKind = null
            onStopSelf(stopStartId)
            return
        }

        val token = ++transitionToken
        activeTransitionKind = ClashVpnService.TransitionKind.STOP
        if (_state.value != ConnectionStatus.Disconnected || transitionJob?.isActive == true) {
            _state.value = ConnectionStatus.Disconnecting
            onTileUpdate()
        }

        val previousJob = transitionJob
        previousJob?.cancel()
        val nextJob = scope.launch {
            previousJob?.join()
            lifecycleMutex.withLock {
                teardownLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = stopStartId,
                    ownerToken = token
                )
            }
        }
        transitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (transitionToken == token && activeTransitionKind == ClashVpnService.TransitionKind.STOP) {
                activeTransitionKind = null
            }
        }
    }

    private suspend fun startLocked(ownerToken: Long, startId: Int) {
        try {
            if (!initCore()) {
                _lastError.value = lastCoreError() ?: "内核初始化失败"
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            val resolved = resolveProfile()
            if (resolved == null) {
                _lastError.value = "未找到可用配置，请先导入订阅"
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            if (!loadConfig(resolved.second)) {
                _lastError.value = "配置加载失败，请检查节点或 YAML 格式"
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            if (!establishTun()) {
                _lastError.value = "VPN 权限未授予或系统拒绝建立隧道"
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            hasVpnInterface = true

            val tunFd = ClashVpnService.duplicateTunFdOrNull {
                duplicateTunFd() ?: throw IllegalStateException("dup failed")
            }
            if (tunFd == null) {
                _lastError.value = ClashVpnService.DUP_FD_ERROR
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }

            val tunToken = startTun(tunFd)
            if (tunToken == MihomoCoreManager.INVALID_TUN_SESSION_TOKEN) {
                _lastError.value = "启动内核 TUN 隧道失败"
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            activeTunSessionToken = tunToken
            val (baseUp, baseDown) = queryBaselineTraffic()
            sessionBaselineUp = baseUp
            sessionBaselineDown = baseDown
            _state.value = ConnectionStatus.Connected
            onTileUpdate()
        } catch (e: CancellationException) {
            teardownLocked(
                stopServiceAfter = false,
                targetState = _state.value,
                ownerToken = ownerToken
            )
            throw e
        } catch (e: Exception) {
            _lastError.value = "启动失败: ${e.message ?: "未知错误"}"
            teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
        }
    }

    private fun teardownLocked(
        stopServiceAfter: Boolean,
        targetState: ConnectionStatus,
        stopStartId: Int? = null,
        ownerToken: Long? = null
    ) {
        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        onSuspendCore(false)
        _state.value = targetState
        onTileUpdate()

        if (hadActiveTun) {
            stopTun(tokenToStop)
        }
        if (hasVpnInterface) {
            closeVpnInterface()
            hasVpnInterface = false
        }

        if (ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = stopServiceAfter,
                ownerToken = ownerToken,
                currentToken = transitionToken,
                activeTransitionKind = activeTransitionKind
            )
        ) {
            onStopSelf(stopStartId ?: 0)
        }
    }
}
