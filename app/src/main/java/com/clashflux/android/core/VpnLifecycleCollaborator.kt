package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin per-app VPN rule plan with self-exclusion fallback when whitelist is empty
 * or every allowed package fails to bind.
 */
internal sealed interface PerAppProxyPlan {
    data class DisallowPackages(
        val packages: List<String>,
    ) : PerAppProxyPlan

    data class AllowPackagesWithFallback(
        val allowedPackages: List<String>,
        val fallbackDisallowedSelf: String,
    ) : PerAppProxyPlan
}

internal fun resolvePerAppProxyPlan(
    mode: PerAppMode,
    selectedPackages: Set<String>,
    selfPackageName: String,
): PerAppProxyPlan =
    when (mode) {
        PerAppMode.ALL -> {
            PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
        }

        PerAppMode.BYPASS_SELECTED -> {
            PerAppProxyPlan.DisallowPackages(
                buildList {
                    add(selfPackageName)
                    selectedPackages.filter { it != selfPackageName }.forEach { add(it) }
                },
            )
        }

        PerAppMode.PROXY_SELECTED -> {
            val allowed = selectedPackages.filter { it != selfPackageName }
            if (allowed.isEmpty()) {
                PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
            } else {
                PerAppProxyPlan.AllowPackagesWithFallback(
                    allowedPackages = allowed,
                    fallbackDisallowedSelf = selfPackageName,
                )
            }
        }
    }

internal fun applyPerAppProxyPlan(
    plan: PerAppProxyPlan,
    addDisallowed: (String) -> Boolean,
    addAllowed: (String) -> Boolean,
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
    val nextSpeedHistory: List<TrafficStats>,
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
    coreTotalDown: Long,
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
    val nextTotal =
        if (trafficChanged) {
            TrafficStats(
                up = maxOf(prevTotal.up + deltaUp, newSessionUp),
                down = maxOf(prevTotal.down + deltaDown, newSessionDown),
            )
        } else {
            prevTotal
        }

    val nextHistory =
        if (includeInstantSpeed) {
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
        nextSpeedHistory = nextHistory,
    )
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

/**
 * 生产级纯 Kotlin VPN 生命周期状态机：统一编排 [ClashVpnService] 的串行启停/重启、
 * `transitionLock` 同步、`ownerToken`/`transitionToken` 所有权守卫、多实例隔离、
 * 启动尾段协作式取消校验、失败回滚与 `onDestroy` 后置活态资源回收。
 */
internal class VpnTransitionStateMachine(
    private val scope: CoroutineScope,
    private val stateStore: VpnStateStore = LocalVpnStateStore(),
    private val serviceCallbacks: VpnServiceCallbacks = VpnServiceCallbacks.NoOp,
    private val coreTunBridge: VpnCoreTunBridge = VpnCoreTunBridge.NoOp,
    private val monitorCallbacks: VpnMonitorCallbacks = VpnMonitorCallbacks.NoOp,
) {
    private val lifecycleMutex = Mutex()
    private val transitionLock = Any()
    private val destroyed = AtomicBoolean(false)

    val state: StateFlow<ConnectionStatus> = stateStore.state
    val lastError: StateFlow<String?> = stateStore.lastError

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

    private fun hasPendingTransitionJobLocked(): Boolean = transitionJob?.isCompleted == false

    fun recordStartId(startId: Int) {
        synchronized(transitionLock) {
            latestStartId = startId
        }
    }

    fun onUnhandledStartCommand(startId: Int) {
        val (shouldStop, wasPromoted) =
            synchronized(transitionLock) {
                if (destroyed.get()) return
                latestStartId = startId
                val stop =
                    ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                        state = state.value,
                        hasActiveTransitionJob = hasPendingTransitionJobLocked(),
                    )
                val promoted =
                    if (stop) {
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
                serviceCallbacks.removeForegroundNotification()
            }
            serviceCallbacks.stopSelf(startId)
        }
    }

    private fun promoteForegroundSafely(
        title: String,
        body: String,
    ): Boolean =
        try {
            serviceCallbacks.promoteForeground(title, body)
        } catch (e: Exception) {
            serviceCallbacks.logStartFailure(e)
            false
        }

    fun enqueueStartOrRestart(
        restartExisting: Boolean,
        startId: Int = 1,
    ): Boolean {
        val (isDuplicateAtPhase1, title, body) =
            synchronized(transitionLock) {
                if (destroyed.get()) return false
                if (startId > 0) {
                    latestStartId = startId
                }
                val currentState = state.value
                val isDuplicate =
                    ClashVpnService.shouldIgnoreDuplicateStart(
                        restartExisting = restartExisting,
                        state = currentState,
                        activeTransitionKind = activeTransitionKind,
                        hasActiveTransitionJob = hasPendingTransitionJobLocked(),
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
            if (serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
                stateStore.updateError(ClashVpnService.FOREGROUND_PROMOTION_ERROR)
            }
            val (shouldStopSelf, effectiveStartId) =
                synchronized(transitionLock) {
                    if (destroyed.get()) {
                        false to 0
                    } else {
                        val isIdle =
                            state.value != ConnectionStatus.Connected &&
                                !hasVpnInterface &&
                                !hasPendingTransitionJobLocked()
                        val stopId = if (latestStartId > 0) latestStartId else startId
                        isIdle to stopId
                    }
                }
            if (shouldStopSelf) {
                if (serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
                    stateStore.updateState(ConnectionStatus.Disconnected)
                    serviceCallbacks.requestTileUpdate()
                }
                serviceCallbacks.stopSelf(effectiveStartId)
            } else if (serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
                serviceCallbacks.requestTileUpdate()
            }
            return false
        }

        var destroyedDuringPromote = false
        var duplicateAfterPromote = false
        var assignedToken = 0L
        var previousJob: Job? = null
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
                        hasActiveTransitionJob = hasPendingTransitionJobLocked(),
                    )
                ) {
                    duplicateAfterPromote = true
                } else {
                    val token = ++transitionToken
                    assignedToken = token
                    activeTransitionKind = ClashVpnService.TransitionKind.START
                    val prevJob = transitionJob
                    previousJob = prevJob
                    val createdJob =
                        scope.launch(start = CoroutineStart.LAZY) {
                            prevJob?.cancelAndJoin()
                            if (destroyed.get() || !serviceCallbacks.isServiceInstanceActive() || transitionToken != token) {
                                return@launch
                            }
                            synchronized(transitionLock) {
                                if (transitionToken == token && !destroyed.get() && serviceCallbacks.isServiceInstanceActive()) {
                                    stateStore.updateState(ConnectionStatus.Connecting)
                                }
                            }
                            lifecycleMutex.withLock {
                                if (destroyed.get() || !serviceCallbacks.isServiceInstanceActive() || transitionToken != token) {
                                    return@withLock
                                }
                                if (restartExisting || state.value == ConnectionStatus.Connected || hasVpnInterface) {
                                    teardownLocked(
                                        stopServiceAfter = false,
                                        targetState = ConnectionStatus.Connecting,
                                        ownerToken = token,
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
            serviceCallbacks.removeForegroundNotification()
            return false
        }
        if (duplicateAfterPromote) {
            return false
        }

        previousJob?.cancel()
        if (serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
            val shouldRequestTileUpdate =
                synchronized(transitionLock) {
                    if (transitionToken == assignedToken && !destroyed.get()) {
                        stateStore.updateState(ConnectionStatus.Connecting)
                        true
                    } else {
                        false
                    }
                }
            if (shouldRequestTileUpdate) {
                serviceCallbacks.requestTileUpdate()
            }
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
        var assignedToken = 0L
        var previousJob: Job? = null
        var nextJob: Job? = null

        synchronized(transitionLock) {
            if (destroyed.get()) return
            if (stopStartId > 0) {
                latestStartId = stopStartId
            }
            if (ClashVpnService.shouldStopImmediatelyOnStopCommand(
                    state = state.value,
                    hasActiveTransitionJob = hasPendingTransitionJobLocked(),
                    hasVpnInterface = hasVpnInterface,
                )
            ) {
                ++transitionToken
                activeTransitionKind = null
                wasPromoted = isForegroundPromoted
                isForegroundPromoted = false
                immediateStop = true
            } else {
                val token = ++transitionToken
                assignedToken = token
                activeTransitionKind = ClashVpnService.TransitionKind.STOP
                shouldMarkDisconnecting = state.value != ConnectionStatus.Disconnected || hasPendingTransitionJobLocked()
                previousJob = transitionJob
                val createdJob =
                    scope.launch(start = CoroutineStart.LAZY) {
                        previousJob?.join()
                        lifecycleMutex.withLock {
                            teardownLocked(
                                stopServiceAfter = true,
                                targetState = ConnectionStatus.Disconnected,
                                stopStartId = stopStartId,
                                ownerToken = token,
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
                serviceCallbacks.removeForegroundNotification()
            }
            serviceCallbacks.stopSelf(stopStartId)
            return
        }

        previousJob?.cancel()
        if (shouldMarkDisconnecting && serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
            val shouldRequestTileUpdate =
                synchronized(transitionLock) {
                    if (transitionToken == assignedToken && !destroyed.get()) {
                        stateStore.updateState(ConnectionStatus.Disconnecting)
                        true
                    } else {
                        false
                    }
                }
            if (shouldRequestTileUpdate) {
                serviceCallbacks.requestTileUpdate()
            }
        }
        if (!destroyed.get()) {
            nextJob?.start()
        }
    }

    fun onRevoke() {
        val currentStartId =
            synchronized(transitionLock) {
                if (destroyed.get()) return
                latestStartId
            }
        if (serviceCallbacks.isServiceInstanceActive()) {
            stateStore.updateError(ClashVpnService.REVOKED_PERMISSION_ERROR)
        }
        enqueueStop(stopStartId = currentStartId)
    }

    fun destroy(onCleanupComplete: () -> Unit = {}) {
        if (!destroyed.compareAndSet(false, true)) return
        val pendingJob =
            synchronized(transitionLock) {
                isForegroundPromoted = false
                ++transitionToken
                activeTransitionKind = null
                val job = transitionJob
                transitionJob = null
                job
            }
        pendingJob?.cancel()
        monitorCallbacks.stopTrafficTicker()

        if (serviceCallbacks.isServiceInstanceActive()) {
            serviceCallbacks.markInstanceDestroyedIfActive()
            stateStore.updateState(ConnectionStatus.Disconnected)
            monitorCallbacks.clearAppliedRouteSnapshot()
            monitorCallbacks.resetDisconnectCounters()
            serviceCallbacks.requestTileUpdate()
        }

        scope.launch {
            try {
                runCatching { pendingJob?.join() }
                lifecycleMutex.withLock {
                    teardownResourcesLocked(
                        targetState = ConnectionStatus.Disconnected,
                        isDestroying = true,
                    )
                }
            } finally {
                onCleanupComplete()
            }
        }
    }

    private suspend fun ensureStartCanProceed(ownerToken: Long) {
        currentCoroutineContext().ensureActive()
        if (destroyed.get() || !serviceCallbacks.isServiceInstanceActive() || transitionToken != ownerToken) {
            throw CancellationException("VPN service destroyed, superseded, or stale transition token")
        }
    }

    private fun abortStartLocked(
        errorMessage: String,
        startId: Int,
        ownerToken: Long,
    ) {
        if (serviceCallbacks.isServiceInstanceActive()) {
            stateStore.updateError(errorMessage)
        }
        teardownLocked(
            stopServiceAfter = true,
            targetState = ConnectionStatus.Disconnected,
            stopStartId = startId,
            ownerToken = ownerToken,
        )
    }

    private suspend fun startLocked(
        ownerToken: Long,
        startId: Int,
    ) {
        try {
            ensureStartCanProceed(ownerToken)
            monitorCallbacks.ensureTotalTrafficLoaded()
            if (!coreTunBridge.initCore()) {
                abortStartLocked(
                    errorMessage = coreTunBridge.lastCoreError() ?: "内核初始化失败",
                    startId = startId,
                    ownerToken = ownerToken,
                )
                return
            }
            ensureStartCanProceed(ownerToken)
            coreTunBridge.onCoreInitialized()

            val resolved = coreTunBridge.resolveProfile()
            if (resolved == null) {
                abortStartLocked("未找到可用配置，请先导入订阅", startId, ownerToken)
                return
            }
            ensureStartCanProceed(ownerToken)
            if (!coreTunBridge.loadConfig(resolved.second)) {
                abortStartLocked("配置加载失败，请检查节点或 YAML 格式", startId, ownerToken)
                return
            }
            ensureStartCanProceed(ownerToken)
            coreTunBridge.onConfigLoaded(resolved.first, resolved.second)

            ensureStartCanProceed(ownerToken)
            if (!coreTunBridge.establishTun()) {
                abortStartLocked("VPN 权限未授予或系统拒绝建立隧道", startId, ownerToken)
                return
            }
            hasVpnInterface = true

            ensureStartCanProceed(ownerToken)
            val tunFd =
                ClashVpnService.duplicateTunFdOrNull {
                    coreTunBridge.duplicateTunFd() ?: throw IllegalStateException("dup failed")
                }
            if (tunFd == null) {
                coreTunBridge.onDuplicateTunFdFailed()
                abortStartLocked(ClashVpnService.DUP_FD_ERROR, startId, ownerToken)
                return
            }

            try {
                ensureStartCanProceed(ownerToken)
            } catch (e: CancellationException) {
                coreTunBridge.closeDetachedTunFd(tunFd)
                throw e
            }

            val tunToken = coreTunBridge.startTun(tunFd)
            if (tunToken == MihomoCoreManager.INVALID_TUN_SESSION_TOKEN) {
                coreTunBridge.closeDetachedTunFd(tunFd)
                abortStartLocked("启动内核 TUN 隧道失败", startId, ownerToken)
                return
            }
            activeTunSessionToken = tunToken

            val (baseUp, baseDown) = monitorCallbacks.queryBaselineTraffic()
            sessionBaselineUp = baseUp
            sessionBaselineDown = baseDown
            if (serviceCallbacks.isServiceInstanceActive()) {
                monitorCallbacks.resetSessionCounters(baseUp, baseDown)
            }

            ensureStartCanProceed(ownerToken)
            monitorCallbacks.registerNetworkMonitor(serviceCallbacks.isServiceInstanceActive())

            ensureStartCanProceed(ownerToken)
            monitorCallbacks.registerPowerStateReceiver()

            ensureStartCanProceed(ownerToken)
            monitorCallbacks.applyRouteSnapshot()
            stateStore.updateState(ConnectionStatus.Connected)
            monitorCallbacks.syncCoreSuspend()
            serviceCallbacks.updateConnectedNotification()
            serviceCallbacks.requestTileUpdate()

            ensureStartCanProceed(ownerToken)
            monitorCallbacks.startTrafficTicker()
        } catch (e: CancellationException) {
            teardownLocked(
                stopServiceAfter = false,
                targetState = state.value,
                ownerToken = ownerToken,
            )
            throw e
        } catch (e: Exception) {
            serviceCallbacks.logStartFailure(e)
            abortStartLocked("启动失败: ${e.message ?: "未知错误"}", startId, ownerToken)
        }
    }

    private fun teardownLocked(
        stopServiceAfter: Boolean,
        targetState: ConnectionStatus,
        stopStartId: Int? = null,
        ownerToken: Long? = null,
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

        val (shouldStop, effectiveStartId) =
            synchronized(transitionLock) {
                val stop =
                    !destroyed.get() &&
                        ClashVpnService.shouldStopServiceAfterTeardown(
                            stopServiceAfter = stopServiceAfter,
                            ownerToken = ownerToken,
                            currentToken = transitionToken,
                            activeTransitionKind = activeTransitionKind,
                        )
                if (stop) {
                    isForegroundPromoted = false
                }
                val effectiveStartId = if (latestStartId > 0) latestStartId else (stopStartId ?: 0)
                stop to effectiveStartId
            }
        if (shouldStop) {
            serviceCallbacks.removeForegroundNotification()
            serviceCallbacks.stopSelf(effectiveStartId)
        }
    }

    private fun teardownResourcesLocked(
        targetState: ConnectionStatus,
        isDestroying: Boolean,
    ) {
        val isCurrentActiveInstance = serviceCallbacks.isServiceInstanceActive()
        monitorCallbacks.stopTrafficTicker()
        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        if (isCurrentActiveInstance && (state.value == ConnectionStatus.Connected || hadActiveTun)) {
            monitorCallbacks.syncTrafficOnTeardown()
        } else {
            monitorCallbacks.persistTrafficOnTeardown()
        }

        if (isDestroying) {
            monitorCallbacks.closeCollaborators(isCurrentActiveInstance)
        } else {
            monitorCallbacks.unregisterMonitors(isCurrentActiveInstance)
        }

        if (isCurrentActiveInstance) {
            if (isDestroying) {
                serviceCallbacks.markInstanceDestroyedIfActive()
            }
            coreTunBridge.suspendCore(false)
            if (targetState == ConnectionStatus.Disconnected) {
                monitorCallbacks.clearAppliedRouteSnapshot()
            }
            stateStore.updateState(targetState)
            monitorCallbacks.resetDisconnectCounters()
            serviceCallbacks.requestTileUpdate()
        }

        if (hadActiveTun) {
            coreTunBridge.stopTun(tokenToStop)
        }
        if (hasVpnInterface) {
            coreTunBridge.closeVpnInterface()
            hasVpnInterface = false
        }
    }
}
