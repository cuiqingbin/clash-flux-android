package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException

/**
 * 承载 VPN 启动阶段的三段式编排（内核与配置初始化 -> TUN 建立与启动 -> 监控/通知/状态落定），
 * 与 [VpnTransitionStateMachine] 协作共享所有权守卫与失败回滚逻辑。
 */
internal class VpnSessionStartupCoordinator(
    private val stateStore: VpnStateStore,
    private val serviceCallbacks: VpnServiceCallbacks,
    private val coreTunBridge: VpnCoreTunBridge,
    private val monitorCallbacks: VpnMonitorCallbacks,
    private val ensureStartCanProceed: suspend (ownerToken: Long) -> Unit,
    private val abortStartLocked: (errorMessage: String, startId: Int, ownerToken: Long) -> Unit,
    private val teardownOnCancelLocked: (ownerToken: Long) -> Unit,
    private val onVpnInterfaceEstablished: () -> Unit,
    private val onTunSessionStarted: (token: Long) -> Unit,
    private val onSessionBaselineCaptured: (baseUp: Long, baseDown: Long) -> Unit,
    private val consumeActiveTunSessionToken: () -> Long,
    private val consumeVpnInterfaceFlag: () -> Boolean,
) {
    fun teardownResourcesLocked(
        targetState: ConnectionStatus,
        isDestroying: Boolean,
    ) {
        val isCurrentActiveInstance = serviceCallbacks.isServiceInstanceActive()
        monitorCallbacks.stopTrafficTicker()
        val tokenToStop = consumeActiveTunSessionToken()
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        if (isCurrentActiveInstance && (stateStore.state.value == ConnectionStatus.Connected || hadActiveTun)) {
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
        if (consumeVpnInterfaceFlag()) {
            coreTunBridge.closeVpnInterface()
        }
    }

    suspend fun startLocked(
        ownerToken: Long,
        startId: Int,
    ) {
        try {
            if (!initializeCoreAndProfileLocked(ownerToken, startId)) return
            if (!establishAndStartTunLocked(ownerToken, startId)) return
            finalizeConnectedSessionLocked(ownerToken)
        } catch (e: CancellationException) {
            teardownOnCancelLocked(ownerToken)
            throw e
        } catch (e: Exception) {
            serviceCallbacks.logStartFailure(e)
            abortStartLocked("启动失败: ${e.message ?: "未知错误"}", startId, ownerToken)
        }
    }

    private suspend fun initializeCoreAndProfileLocked(
        ownerToken: Long,
        startId: Int,
    ): Boolean {
        ensureStartCanProceed(ownerToken)
        monitorCallbacks.ensureTotalTrafficLoaded()
        if (!coreTunBridge.initCore()) {
            abortStartLocked(
                coreTunBridge.lastCoreError() ?: "内核初始化失败",
                startId,
                ownerToken,
            )
            return false
        }
        ensureStartCanProceed(ownerToken)
        coreTunBridge.onCoreInitialized()

        val resolved = coreTunBridge.resolveProfile()
        if (resolved == null) {
            abortStartLocked("未找到可用配置，请先导入订阅", startId, ownerToken)
            return false
        }
        ensureStartCanProceed(ownerToken)
        if (!coreTunBridge.loadConfig(resolved.second)) {
            abortStartLocked("配置加载失败，请检查节点或 YAML 格式", startId, ownerToken)
            return false
        }
        ensureStartCanProceed(ownerToken)
        coreTunBridge.onConfigLoaded(resolved.first, resolved.second)
        return true
    }

    private suspend fun establishAndStartTunLocked(
        ownerToken: Long,
        startId: Int,
    ): Boolean {
        ensureStartCanProceed(ownerToken)
        if (!coreTunBridge.establishTun()) {
            abortStartLocked("VPN 权限未授予或系统拒绝建立隧道", startId, ownerToken)
            return false
        }
        onVpnInterfaceEstablished()

        ensureStartCanProceed(ownerToken)
        val tunFd =
            ClashVpnService.duplicateTunFdOrNull {
                coreTunBridge.duplicateTunFd() ?: throw IllegalStateException("dup failed")
            }
        if (tunFd == null) {
            coreTunBridge.onDuplicateTunFdFailed()
            abortStartLocked(ClashVpnService.DUP_FD_ERROR, startId, ownerToken)
            return false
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
            return false
        }
        onTunSessionStarted(tunToken)
        return true
    }

    private suspend fun finalizeConnectedSessionLocked(ownerToken: Long) {
        val (baseUp, baseDown) = monitorCallbacks.queryBaselineTraffic()
        onSessionBaselineCaptured(baseUp, baseDown)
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
    }
}
