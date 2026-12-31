package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * 生产级纯 Kotlin VPN 生命周期状态机：统一编排 [ClashVpnService] 的串行启停/重启、
 * `transitionLock` 同步、`ownerToken`/`transitionToken` 所有权守卫、多实例隔离、
 * 启动尾段协作式取消校验、失败回滚与 `onDestroy` 后置活态资源回收。
 */
internal class VpnTransitionStateMachine(
    private val scope: CoroutineScope,
    externalState: StateFlow<ConnectionStatus>? = null,
    externalLastError: StateFlow<String?>? = null,
    private val onStateChanged: ((ConnectionStatus) -> Unit)? = null,
    private val onErrorChanged: ((String?) -> Unit)? = null,
    private val isServiceInstanceActive: () -> Boolean = { true },
    private val markInstanceDestroyedIfActive: () -> Unit = {},
    private val onEnsureTotalTrafficLoaded: () -> Unit = {},
    private val onPromoteForeground: (title: String, body: String) -> Boolean = { _, _ -> true },
    private val onUpdateConnectedNotification: () -> Unit = {},
    private val onRemoveForegroundNotification: () -> Unit = {},
    private val initCore: suspend () -> Boolean,
    private val lastCoreError: () -> String? = { null },
    private val onCoreInitialized: () -> Unit = {},
    private val resolveProfile: suspend () -> Pair<String?, String>?,
    private val loadConfig: suspend (String) -> Boolean,
    private val onConfigLoaded: suspend (profileId: String?, configPath: String) -> Unit = { _, _ -> },
    private val establishTun: suspend () -> Boolean,
    private val duplicateTunFd: () -> Int? = { 42 },
    private val onDuplicateTunFdFailed: () -> Unit = {},
    private val startTun: (Int) -> Long,
    private val closeDetachedTunFd: (Int) -> Unit = {},
    private val stopTun: (Long) -> Boolean = { true },
    private val closeVpnInterface: () -> Unit = {},
    private val queryBaselineTraffic: () -> Pair<Long, Long> = { 0L to 0L },
    private val onSessionCountersReset: (baseUp: Long, baseDown: Long) -> Unit = { _, _ -> },
    private val onRegisterNetworkMonitor: (clearGlobalState: Boolean) -> Unit = {},
    private val onRegisterPowerStateReceiver: () -> Unit = {},
    private val onApplyRouteSnapshot: () -> Unit = {},
    private val onSyncCoreSuspend: () -> Unit = {},
    private val onStartTrafficTicker: () -> Unit = {},
    private val onStopTrafficTicker: () -> Unit = {},
    private val onSyncTrafficOnTeardown: () -> Unit = {},
    private val onPersistTrafficOnTeardown: () -> Unit = {},
    private val onUnregisterMonitors: (clearGlobalState: Boolean) -> Unit = {},
    private val onCloseCollaborators: (clearGlobalState: Boolean) -> Unit = {},
    private val onClearAppliedRouteSnapshot: () -> Unit = {},
    private val onResetDisconnectCounters: () -> Unit = {},
    private val onSuspendCore: (Boolean) -> Unit = {},
    private val onStopSelf: (Int) -> Unit = {},
    private val onTileUpdate: () -> Unit = {},
    private val onStartFailureLog: (Exception) -> Unit = {}
) {
    private val lifecycleMutex = Mutex()
    private val transitionLock = Any()
    private val destroyed = AtomicBoolean(false)

    private val localState = MutableStateFlow(ConnectionStatus.Disconnected)
    val state: StateFlow<ConnectionStatus> = externalState ?: localState.asStateFlow()

    private val localLastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = externalLastError ?: localLastError.asStateFlow()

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
    var latestStartId: Int = 0
        private set

    @Volatile
    var isForegroundPromoted: Boolean = false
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

    private fun updateState(next: ConnectionStatus) {
        if (onStateChanged != null) {
            onStateChanged.invoke(next)
        } else {
            localState.value = next
        }
    }

    private fun updateError(error: String?) {
        if (onErrorChanged != null) {
            onErrorChanged.invoke(error)
        } else {
            localLastError.value = error
        }
    }

    fun recordStartId(startId: Int) {
        synchronized(transitionLock) {
            latestStartId = startId
        }
    }

    fun onUnhandledStartCommand(startId: Int) {
        val (shouldStop, wasPromoted) = synchronized(transitionLock) {
            if (destroyed.get()) return
            latestStartId = startId
            val stop = ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                state = state.value,
                hasActiveTransitionJob = transitionJob?.isActive == true
            )
            val promoted = if (stop) {
                val prev = isForegroundPromoted
                isForegroundPromoted = false
                prev
            } else {
                false
            }
            stop to promoted
        }
        if (shouldStop) {
            if (wasPromoted) {
                onRemoveForegroundNotification()
            }
            onStopSelf(startId)
        }
    }

    private fun promoteForegroundSafely(title: String, body: String): Boolean =
        try {
            onPromoteForeground(title, body)
        } catch (e: Exception) {
            onStartFailureLog(e)
            false
        }

    fun enqueueStartOrRestart(restartExisting: Boolean, startId: Int = 1): Boolean {
        val (isDuplicateAtPhase1, title, body) = synchronized(transitionLock) {
            if (destroyed.get()) return false
            if (startId > 0) {
                latestStartId = startId
            }
            val currentState = state.value
            val isDuplicate = ClashVpnService.shouldIgnoreDuplicateStart(
                restartExisting = restartExisting,
                state = currentState,
                activeTransitionKind = activeTransitionKind,
                hasActiveTransitionJob = transitionJob?.isActive == true
            )
            if (isDuplicate) {
                val dupTitle = if (currentState == ConnectionStatus.Connected) "正在运行" else "正在连接"
                val dupBody = if (currentState == ConnectionStatus.Connected) "已连接代理服务器" else "正在初始化 Mihomo 内核..."
                Triple(true, dupTitle, dupBody)
            } else {
                val startTitle = if (restartExisting) "正在重启" else "正在连接"
                val startBody = if (restartExisting) "正在重建 TUN 隧道并应用最新设置..." else "正在初始化 Mihomo 内核..."
                Triple(false, startTitle, startBody)
            }
        }

        if (destroyed.get()) return false

        val promoted = promoteForegroundSafely(title, body)
        if (!promoted) {
            if (isDuplicateAtPhase1) {
                return false
            }
            if (isServiceInstanceActive() && !destroyed.get()) {
                updateError(ClashVpnService.FOREGROUND_PROMOTION_ERROR)
                onTileUpdate()
            }
            val (shouldStopSelf, effectiveStartId) = synchronized(transitionLock) {
                if (destroyed.get()) {
                    false to 0
                } else {
                    val isIdle = state.value != ConnectionStatus.Connected &&
                        !hasVpnInterface &&
                        transitionJob?.isActive != true
                    val stopId = if (latestStartId > 0) latestStartId else startId
                    isIdle to stopId
                }
            }
            if (shouldStopSelf) {
                if (isServiceInstanceActive() && !destroyed.get()) {
                    updateState(ConnectionStatus.Disconnected)
                }
                onStopSelf(effectiveStartId)
            }
            return false
        }

        var destroyedDuringPromote = false
        var duplicateAfterPromote = false
        var nextJob: Job? = null

        synchronized(transitionLock) {
            if (destroyed.get()) {
                destroyedDuringPromote = true
            } else {
                isForegroundPromoted = true
                val currentState = state.value
                if (ClashVpnService.shouldIgnoreDuplicateStart(
                        restartExisting = restartExisting,
                        state = currentState,
                        activeTransitionKind = activeTransitionKind,
                        hasActiveTransitionJob = transitionJob?.isActive == true
                    )
                ) {
                    duplicateAfterPromote = true
                } else {
                    val token = ++transitionToken
                    activeTransitionKind = ClashVpnService.TransitionKind.START
                    val previousJob = transitionJob
                    val createdJob = scope.launch(start = CoroutineStart.LAZY) {
                        previousJob?.cancelAndJoin()
                        if (destroyed.get() || !isServiceInstanceActive()) return@launch
                        updateState(ConnectionStatus.Connecting)
                        lifecycleMutex.withLock {
                            if (destroyed.get() || !isServiceInstanceActive()) return@withLock
                            if (restartExisting || state.value == ConnectionStatus.Connected || hasVpnInterface) {
                                teardownLocked(
                                    stopServiceAfter = false,
                                    targetState = ConnectionStatus.Connecting,
                                    ownerToken = token
                                )
                            }
                            startLocked(ownerToken = token, startId = startId)
                        }
                    }
                    transitionJob = createdJob
                    createdJob.invokeOnCompletion {
                        synchronized(transitionLock) {
                            if (transitionToken == token) {
                                activeTransitionKind = null
                            }
                        }
                    }
                    nextJob = createdJob
                }
            }
        }

        if (destroyedDuringPromote) {
            onRemoveForegroundNotification()
            return false
        }
        if (duplicateAfterPromote) {
            return false
        }

        if (isServiceInstanceActive() && !destroyed.get()) {
            updateState(ConnectionStatus.Connecting)
            onTileUpdate()
        }
        if (!destroyed.get()) {
            nextJob?.start()
        }
        return true
    }

    fun enqueueStop(stopStartId: Int = 1) {
        var immediateStop = false
        var wasPromoted = false
        var shouldMarkDisconnecting = false
        var previousJob: Job? = null
        var nextJob: Job? = null

        synchronized(transitionLock) {
            if (destroyed.get()) return
            if (stopStartId > 0) {
                latestStartId = stopStartId
            }
            if (ClashVpnService.shouldStopImmediatelyOnStopCommand(
                    state = state.value,
                    hasActiveTransitionJob = transitionJob?.isActive == true,
                    hasVpnInterface = hasVpnInterface
                )
            ) {
                ++transitionToken
                activeTransitionKind = null
                wasPromoted = isForegroundPromoted
                isForegroundPromoted = false
                immediateStop = true
            } else {
                val token = ++transitionToken
                activeTransitionKind = ClashVpnService.TransitionKind.STOP
                shouldMarkDisconnecting = state.value != ConnectionStatus.Disconnected || transitionJob?.isActive == true
                previousJob = transitionJob
                val createdJob = scope.launch(start = CoroutineStart.LAZY) {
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
                transitionJob = createdJob
                createdJob.invokeOnCompletion {
                    synchronized(transitionLock) {
                        if (transitionToken == token) {
                            activeTransitionKind = null
                        }
                    }
                }
                nextJob = createdJob
            }
        }

        if (immediateStop) {
            if (wasPromoted) {
                onRemoveForegroundNotification()
            }
            onStopSelf(stopStartId)
            return
        }

        previousJob?.cancel()
        if (shouldMarkDisconnecting && isServiceInstanceActive() && !destroyed.get()) {
            updateState(ConnectionStatus.Disconnecting)
            onTileUpdate()
        }
        if (!destroyed.get()) {
            nextJob?.start()
        }
    }

    fun onRevoke() {
        val currentStartId = synchronized(transitionLock) {
            if (destroyed.get()) return
            latestStartId
        }
        if (isServiceInstanceActive()) {
            updateError(ClashVpnService.REVOKED_PERMISSION_ERROR)
        }
        enqueueStop(stopStartId = currentStartId)
    }

    fun destroy(onCleanupComplete: () -> Unit = {}) {
        if (!destroyed.compareAndSet(false, true)) return
        val pendingJob = synchronized(transitionLock) {
            isForegroundPromoted = false
            ++transitionToken
            activeTransitionKind = null
            val job = transitionJob
            transitionJob = null
            job
        }
        pendingJob?.cancel()
        onStopTrafficTicker()

        if (isServiceInstanceActive()) {
            markInstanceDestroyedIfActive()
            updateState(ConnectionStatus.Disconnected)
            onClearAppliedRouteSnapshot()
            onResetDisconnectCounters()
            onTileUpdate()
        }

        scope.launch {
            try {
                runCatching { pendingJob?.join() }
                lifecycleMutex.withLock {
                    teardownResourcesLocked(
                        targetState = ConnectionStatus.Disconnected,
                        isDestroying = true
                    )
                }
            } finally {
                onCleanupComplete()
            }
        }
    }

    private suspend fun ensureStartCanProceed() {
        currentCoroutineContext().ensureActive()
        if (destroyed.get() || !isServiceInstanceActive()) {
            throw CancellationException("VPN service destroyed or superseded")
        }
    }

    private suspend fun startLocked(ownerToken: Long, startId: Int) {
        try {
            ensureStartCanProceed()
            onEnsureTotalTrafficLoaded()
            if (!initCore()) {
                if (isServiceInstanceActive()) {
                    updateError(lastCoreError() ?: "内核初始化失败")
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            ensureStartCanProceed()
            onCoreInitialized()

            val resolved = resolveProfile()
            if (resolved == null) {
                if (isServiceInstanceActive()) {
                    updateError("未找到可用配置，请先导入订阅")
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            ensureStartCanProceed()
            if (!loadConfig(resolved.second)) {
                if (isServiceInstanceActive()) {
                    updateError("配置加载失败，请检查节点或 YAML 格式")
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            ensureStartCanProceed()
            onConfigLoaded(resolved.first, resolved.second)

            ensureStartCanProceed()
            if (!establishTun()) {
                if (isServiceInstanceActive()) {
                    updateError("VPN 权限未授予或系统拒绝建立隧道")
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            hasVpnInterface = true

            ensureStartCanProceed()
            val tunFd = ClashVpnService.duplicateTunFdOrNull {
                duplicateTunFd() ?: throw IllegalStateException("dup failed")
            }
            if (tunFd == null) {
                onDuplicateTunFdFailed()
                if (isServiceInstanceActive()) {
                    updateError(ClashVpnService.DUP_FD_ERROR)
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }

            try {
                ensureStartCanProceed()
            } catch (e: CancellationException) {
                closeDetachedTunFd(tunFd)
                throw e
            }

            val tunToken = startTun(tunFd)
            if (tunToken == MihomoCoreManager.INVALID_TUN_SESSION_TOKEN) {
                closeDetachedTunFd(tunFd)
                if (isServiceInstanceActive()) {
                    updateError("启动内核 TUN 隧道失败")
                }
                teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
                return
            }
            activeTunSessionToken = tunToken

            val (baseUp, baseDown) = queryBaselineTraffic()
            sessionBaselineUp = baseUp
            sessionBaselineDown = baseDown
            if (isServiceInstanceActive()) {
                onSessionCountersReset(baseUp, baseDown)
            }

            ensureStartCanProceed()
            onRegisterNetworkMonitor(isServiceInstanceActive())

            ensureStartCanProceed()
            onRegisterPowerStateReceiver()

            ensureStartCanProceed()
            onApplyRouteSnapshot()
            updateState(ConnectionStatus.Connected)
            onSyncCoreSuspend()
            onUpdateConnectedNotification()
            onTileUpdate()

            ensureStartCanProceed()
            onStartTrafficTicker()
        } catch (e: CancellationException) {
            teardownLocked(
                stopServiceAfter = false,
                targetState = state.value,
                ownerToken = ownerToken
            )
            throw e
        } catch (e: Exception) {
            onStartFailureLog(e)
            if (isServiceInstanceActive()) {
                updateError("启动失败: ${e.message ?: "未知错误"}")
            }
            teardownLocked(true, ConnectionStatus.Disconnected, startId, ownerToken)
        }
    }

    private fun teardownLocked(
        stopServiceAfter: Boolean,
        targetState: ConnectionStatus,
        stopStartId: Int? = null,
        ownerToken: Long? = null
    ) {
        if (stopServiceAfter && targetState == ConnectionStatus.Disconnected) {
            synchronized(transitionLock) {
                if (ownerToken != null &&
                    ownerToken == transitionToken &&
                    activeTransitionKind == ClashVpnService.TransitionKind.START
                ) {
                    activeTransitionKind = ClashVpnService.TransitionKind.STOP
                }
            }
        }

        teardownResourcesLocked(targetState = targetState, isDestroying = false)

        val (shouldStop, effectiveStartId) = synchronized(transitionLock) {
            val stop = !destroyed.get() && ClashVpnService.shouldStopServiceAfterTeardown(
                stopServiceAfter = stopServiceAfter,
                ownerToken = ownerToken,
                currentToken = transitionToken,
                activeTransitionKind = activeTransitionKind
            )
            if (stop) {
                isForegroundPromoted = false
            }
            val effectiveStartId = if (latestStartId > 0) latestStartId else (stopStartId ?: 0)
            stop to effectiveStartId
        }
        if (shouldStop) {
            onRemoveForegroundNotification()
            onStopSelf(effectiveStartId)
        }
    }

    private fun teardownResourcesLocked(
        targetState: ConnectionStatus,
        isDestroying: Boolean
    ) {
        val isCurrentActiveInstance = isServiceInstanceActive()
        onStopTrafficTicker()
        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        if (isCurrentActiveInstance && (state.value == ConnectionStatus.Connected || hadActiveTun)) {
            onSyncTrafficOnTeardown()
        } else {
            onPersistTrafficOnTeardown()
        }

        if (isDestroying) {
            onCloseCollaborators(isCurrentActiveInstance)
        } else {
            onUnregisterMonitors(isCurrentActiveInstance)
        }

        if (isCurrentActiveInstance) {
            if (isDestroying) {
                markInstanceDestroyedIfActive()
            }
            onSuspendCore(false)
            if (targetState == ConnectionStatus.Disconnected) {
                onClearAppliedRouteSnapshot()
            }
            updateState(targetState)
            onResetDisconnectCounters()
            onTileUpdate()
        }

        if (hadActiveTun) {
            stopTun(tokenToStop)
        }
        if (hasVpnInterface) {
            closeVpnInterface()
            hasVpnInterface = false
        }
    }
}
