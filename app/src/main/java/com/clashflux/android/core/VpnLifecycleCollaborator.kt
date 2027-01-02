package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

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
    private data class ScheduledTransition(
        val token: Long,
        val previousJob: Job?,
        val nextJob: Job,
    )

    private data class ForegroundPromotionFailureAction(
        val shouldStopSelf: Boolean,
        val effectiveStartId: Int,
        val shouldRequestTileUpdate: Boolean,
    )

    private val lifecycleMutex = Mutex()

    // 锁顺序约定：外层 foregroundLock -> 内层 transitionLock；destroy() 不获取 foregroundLock 以防重入死锁。
    private val foregroundLock = Any()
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

    private fun scheduleTransitionJobLocked(
        kind: ClashVpnService.TransitionKind,
        block: suspend (token: Long, previousJob: Job?) -> Unit,
    ): ScheduledTransition {
        val token = ++transitionToken
        activeTransitionKind = kind
        val prevJob = transitionJob
        val createdJob =
            scope.launch(start = CoroutineStart.LAZY) {
                block(token, prevJob)
            }
        transitionJob = createdJob
        createdJob.invokeOnCompletion {
            synchronized(transitionLock) {
                if (transitionToken == token) {
                    activeTransitionKind = null
                }
            }
        }
        return ScheduledTransition(
            token = token,
            previousJob = prevJob,
            nextJob = createdJob,
        )
    }

    private fun dispatchScheduledTransition(
        scheduled: ScheduledTransition,
        targetState: ConnectionStatus,
        shouldUpdateState: Boolean,
    ) {
        scheduled.previousJob?.cancel()
        if (shouldUpdateState && serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
            val shouldRequestTileUpdate =
                synchronized(transitionLock) {
                    if (transitionToken == scheduled.token && !destroyed.get()) {
                        stateStore.updateState(targetState)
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
            scheduled.nextJob.start()
        }
    }

    fun onUnhandledStartCommand(startId: Int) {
        val shouldStop =
            synchronized(foregroundLock) {
                val (stop, wasPromoted) =
                    synchronized(transitionLock) {
                        if (destroyed.get()) return
                        latestStartId = startId
                        val canStop =
                            ClashVpnService.shouldSelfStopOnUnhandledStartCommand(
                                state = state.value,
                                hasActiveTransitionJob = hasPendingTransitionJobLocked(),
                            )
                        val promoted =
                            if (canStop) {
                                val prev = isForegroundPromoted
                                isForegroundPromoted = false
                                prev
                            } else {
                                false
                            }
                        canStop to promoted
                    }
                if (stop && wasPromoted) {
                    serviceCallbacks.removeForegroundNotification()
                }
                stop
            }
        if (shouldStop) {
            serviceCallbacks.stopSelf(startId)
        }
    }

    private fun prepareStartForegroundLocked(
        restartExisting: Boolean,
        startId: Int,
    ): StartForegroundPlan? {
        if (destroyed.get()) return null
        if (startId > 0) {
            latestStartId = startId
        }
        return buildStartForegroundPlan(
            restartExisting = restartExisting,
            currentState = state.value,
            activeTransitionKind = activeTransitionKind,
            hasActiveTransitionJob = hasPendingTransitionJobLocked(),
        )
    }

    private fun handleForegroundPromotionFailureLocked(
        isDuplicateAtPhase1: Boolean,
        startId: Int,
    ): ForegroundPromotionFailureAction? {
        if (isDuplicateAtPhase1) return null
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
        val shouldRequestTileUpdate =
            if (shouldStopSelf) {
                if (serviceCallbacks.isServiceInstanceActive() && !destroyed.get()) {
                    stateStore.updateState(ConnectionStatus.Disconnected)
                    true
                } else {
                    false
                }
            } else {
                serviceCallbacks.isServiceInstanceActive() && !destroyed.get()
            }
        return ForegroundPromotionFailureAction(
            shouldStopSelf = shouldStopSelf,
            effectiveStartId = effectiveStartId,
            shouldRequestTileUpdate = shouldRequestTileUpdate,
        )
    }

    private fun scheduleStartTransitionLocked(
        restartExisting: Boolean,
        startId: Int,
    ): ScheduledTransition =
        scheduleTransitionJobLocked(ClashVpnService.TransitionKind.START) { token, prevJob ->
            prevJob?.cancelAndJoin()
            if (destroyed.get() || !serviceCallbacks.isServiceInstanceActive() || transitionToken != token) {
                return@scheduleTransitionJobLocked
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
                startupCoordinator.startLocked(ownerToken = token, startId = startId)
            }
        }

    fun enqueueStartOrRestart(
        restartExisting: Boolean,
        startId: Int = 1,
    ): Boolean {
        var failureAction: ForegroundPromotionFailureAction? = null
        var scheduled: ScheduledTransition? = null

        synchronized(foregroundLock) {
            val foregroundPlan =
                synchronized(transitionLock) {
                    prepareStartForegroundLocked(restartExisting = restartExisting, startId = startId)
                } ?: return false

            if (destroyed.get()) return false

            val promoted = serviceCallbacks.promoteForegroundSafely(foregroundPlan.title, foregroundPlan.body)
            if (!promoted) {
                failureAction =
                    handleForegroundPromotionFailureLocked(
                        isDuplicateAtPhase1 = foregroundPlan.isDuplicate,
                        startId = startId,
                    )
                return@synchronized
            }

            var destroyedDuringPromote = false
            synchronized(transitionLock) {
                if (destroyed.get()) {
                    destroyedDuringPromote = true
                } else {
                    isForegroundPromoted = true
                    val duplicate =
                        ClashVpnService.shouldIgnoreDuplicateStart(
                            restartExisting = restartExisting,
                            state = state.value,
                            activeTransitionKind = activeTransitionKind,
                            hasActiveTransitionJob = hasPendingTransitionJobLocked(),
                        )
                    if (!duplicate) {
                        scheduled = scheduleStartTransitionLocked(restartExisting = restartExisting, startId = startId)
                    }
                }
            }

            if (destroyedDuringPromote) {
                serviceCallbacks.removeForegroundNotification()
                return false
            }
        }

        failureAction?.let { action ->
            if (action.shouldRequestTileUpdate) {
                serviceCallbacks.requestTileUpdate()
            }
            if (action.shouldStopSelf) {
                serviceCallbacks.stopSelf(action.effectiveStartId)
            }
            return false
        }

        val transition = scheduled ?: return false

        dispatchScheduledTransition(
            scheduled = transition,
            targetState = ConnectionStatus.Connecting,
            shouldUpdateState = true,
        )
        return true
    }

    fun enqueueStop(stopStartId: Int = 1) {
        var immediateStop = false
        var shouldMarkDisconnecting = false
        var scheduled: ScheduledTransition? = null

        synchronized(foregroundLock) {
            var wasPromoted = false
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
                    shouldMarkDisconnecting = state.value != ConnectionStatus.Disconnected || hasPendingTransitionJobLocked()
                    scheduled =
                        scheduleTransitionJobLocked(ClashVpnService.TransitionKind.STOP) { token, prevJob ->
                            prevJob?.join()
                            lifecycleMutex.withLock {
                                teardownLocked(
                                    stopServiceAfter = true,
                                    targetState = ConnectionStatus.Disconnected,
                                    stopStartId = stopStartId,
                                    ownerToken = token,
                                )
                            }
                        }
                }
            }

            if (immediateStop && wasPromoted) {
                serviceCallbacks.removeForegroundNotification()
            }
        }

        if (immediateStop) {
            serviceCallbacks.stopSelf(stopStartId)
            return
        }

        scheduled?.let { transition ->
            dispatchScheduledTransition(
                scheduled = transition,
                targetState = ConnectionStatus.Disconnecting,
                shouldUpdateState = shouldMarkDisconnecting,
            )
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
                    startupCoordinator.teardownResourcesLocked(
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

    private val startupCoordinator =
        VpnSessionStartupCoordinator(
            stateStore = stateStore,
            serviceCallbacks = serviceCallbacks,
            coreTunBridge = coreTunBridge,
            monitorCallbacks = monitorCallbacks,
            ensureStartCanProceed = ::ensureStartCanProceed,
            abortStartLocked = ::abortStartLocked,
            teardownOnCancelLocked = { ownerToken ->
                teardownLocked(
                    stopServiceAfter = false,
                    targetState = state.value,
                    ownerToken = ownerToken,
                )
            },
            onVpnInterfaceEstablished = { hasVpnInterface = true },
            onTunSessionStarted = { token -> activeTunSessionToken = token },
            onSessionBaselineCaptured = { baseUp, baseDown ->
                sessionBaselineUp = baseUp
                sessionBaselineDown = baseDown
            },
            consumeActiveTunSessionToken = {
                val tokenToStop = activeTunSessionToken
                activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
                tokenToStop
            },
            consumeVpnInterfaceFlag = {
                val hadInterface = hasVpnInterface
                hasVpnInterface = false
                hadInterface
            },
        )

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

        startupCoordinator.teardownResourcesLocked(targetState = targetState, isDestroying = false)

        val (shouldStop, effectiveStartId) =
            synchronized(foregroundLock) {
                val (stop, wasPromoted, stopId) =
                    synchronized(transitionLock) {
                        val canStop =
                            !destroyed.get() &&
                                ClashVpnService.shouldStopServiceAfterTeardown(
                                    stopServiceAfter = stopServiceAfter,
                                    ownerToken = ownerToken,
                                    currentToken = transitionToken,
                                    activeTransitionKind = activeTransitionKind,
                                )
                        val promoted =
                            if (canStop) {
                                val prev = isForegroundPromoted
                                isForegroundPromoted = false
                                prev
                            } else {
                                false
                            }
                        val resolvedStartId = if (latestStartId > 0) latestStartId else (stopStartId ?: 0)
                        Triple(canStop, promoted, resolvedStartId)
                    }
                if (stop && wasPromoted) {
                    serviceCallbacks.removeForegroundNotification()
                }
                stop to stopId
            }
        if (shouldStop) {
            serviceCallbacks.stopSelf(effectiveStartId)
        }
    }
}
