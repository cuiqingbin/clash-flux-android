package com.clashflux.android.core

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ClashVpnService : VpnService() {

    internal enum class TransitionKind {
        START,
        STOP
    }

    private val serviceInstanceId: Long = VpnServiceStateBus.allocateServiceInstanceId()
    private var vpnInterface: ParcelFileDescriptor? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleMutex = Mutex()
    @Volatile
    private var transitionJob: Job? = null
    @Volatile
    private var transitionToken: Long = 0L
    @Volatile
    private var activeTransitionKind: TransitionKind? = null
    @Volatile
    private var latestStartId: Int = 0
    @Volatile
    private var isForegroundPromoted: Boolean = false
    @Volatile
    private var activeTunSessionToken: Long = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

    private val networkMonitor = VpnUnderlyingNetworkMonitor(
        contextProvider = { this },
        serviceScope = serviceScope,
        setUnderlyingNetworks = { networks -> setUnderlyingNetworks(networks) }
    )
    private val systemEventMonitor = VpnSystemEventMonitor(
        contextProvider = { this },
        serviceScope = serviceScope
    )
    private val trafficTracker = VpnTrafficTracker(
        appContextProvider = { applicationContext }
    )

    companion object {
        private const val TAG = "ClashVpnService"
        const val ACTION_START = "com.clashflux.android.START_VPN"
        const val ACTION_STOP = "com.clashflux.android.STOP_VPN"
        const val ACTION_RESTART = "com.clashflux.android.RESTART_VPN"
        const val CHANNEL_ID = "clash_flux_vpn_channel"
        const val NOTIFICATION_ID = 1001
        const val PREFS_SELECTORS = "clash_flux_selectors"
        internal const val TRAFFIC_PERSIST_INTERVAL_MS = VpnTrafficTracker.TRAFFIC_PERSIST_INTERVAL_MS
        internal const val PACKAGE_CHANGE_SYNC_DEBOUNCE_MS = VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS
        /** Must match `MTU: 9000` hardcoded in embedded `libclash.so` (`cfa/native/tun/tun.go`). */
        internal const val TUN_MTU = 9000
        internal const val REVOKED_PERMISSION_ERROR = "VPN 权限已被系统或其他应用回收，连接已断开"
        internal const val DUP_FD_ERROR = "复制 TUN 文件描述符失败，已中止启动"

        internal fun isServiceInstanceActive(
            instanceId: Long,
            currentActiveId: Long
        ): Boolean = VpnServiceStateBus.isServiceInstanceActive(instanceId, currentActiveId)

        internal fun shouldStopServiceAfterTeardown(
            stopServiceAfter: Boolean,
            ownerToken: Long?,
            currentToken: Long,
            activeTransitionKind: TransitionKind?
        ): Boolean {
            if (!stopServiceAfter) return false
            return if (ownerToken != null) {
                ownerToken == currentToken
            } else {
                activeTransitionKind != TransitionKind.START
            }
        }

        internal fun shouldSelfStopOnUnhandledStartCommand(
            state: ConnectionStatus,
            hasActiveTransitionJob: Boolean
        ): Boolean = state == ConnectionStatus.Disconnected && !hasActiveTransitionJob

        internal fun shouldStopImmediatelyOnStopCommand(
            state: ConnectionStatus,
            hasActiveTransitionJob: Boolean,
            hasVpnInterface: Boolean
        ): Boolean = state == ConnectionStatus.Disconnected && !hasActiveTransitionJob && !hasVpnInterface

        internal fun isCallbackGenerationActive(
            callbackToken: Long,
            currentToken: Long
        ): Boolean = VpnUnderlyingNetworkMonitor.isCallbackGenerationActive(callbackToken, currentToken)

        internal fun shouldNotifyDnsClearedOnLost(previousDns: List<String>): Boolean =
            VpnUnderlyingNetworkMonitor.shouldNotifyDnsClearedOnLost(previousDns)

        internal fun shouldQueryLinkPropertiesOnCapabilitiesChanged(
            currentHandle: Long?,
            callbackHandle: Long
        ): Boolean = VpnUnderlyingNetworkMonitor.shouldQueryLinkPropertiesOnCapabilitiesChanged(
            currentHandle = currentHandle,
            callbackHandle = callbackHandle
        )

        internal fun shouldBindNetworkOnLinkPropertiesChanged(
            hasInternet: Boolean,
            isNotVpn: Boolean
        ): Boolean = VpnUnderlyingNetworkMonitor.shouldBindNetworkOnLinkPropertiesChanged(
            hasInternet = hasInternet,
            isNotVpn = isNotVpn
        )

        internal fun shouldPollTraffic(
            state: ConnectionStatus,
            isScreenInteractive: Boolean,
            hasUiSubscribers: Boolean
        ): Boolean = VpnTrafficTracker.shouldPollTraffic(state, isScreenInteractive, hasUiSubscribers)

        internal fun shouldSuspendCoreForPowerState(
            isVpnConnected: Boolean,
            isDeviceIdleMode: Boolean
        ): Boolean = VpnSystemEventMonitor.shouldSuspendCoreForPowerState(isVpnConnected, isDeviceIdleMode)

        internal fun duplicateTunFdOrNull(dupAndDetach: () -> Int): Int? =
            try {
                dupAndDetach()
            } catch (_: Exception) {
                null
            }

        internal fun schedulePackageSync(
            scope: CoroutineScope,
            previousJob: Job?,
            delayMs: Long = 0L,
            onSync: () -> Unit
        ): Job = VpnSystemEventMonitor.schedulePackageSync(
            scope = scope,
            previousJob = previousJob,
            delayMs = delayMs,
            onSync = onSync
        )

        internal fun shouldIgnoreDuplicateStart(
            restartExisting: Boolean,
            state: ConnectionStatus,
            activeTransitionKind: TransitionKind?,
            hasActiveTransitionJob: Boolean
        ): Boolean {
            if (restartExisting) return false
            if (activeTransitionKind == TransitionKind.STOP || state == ConnectionStatus.Disconnecting) {
                return false
            }
            return state == ConnectionStatus.Connected ||
                (hasActiveTransitionJob && activeTransitionKind == TransitionKind.START)
        }

        internal fun shouldDispatchStopIntent(
            state: ConnectionStatus,
            hasActiveInstance: Boolean
        ): Boolean = hasActiveInstance || state != ConnectionStatus.Disconnected

        internal fun hasPendingRouteRestart(
            state: ConnectionStatus,
            snapshot: VpnRouteSnapshot?,
            settings: AppSettings
        ): Boolean = state == ConnectionStatus.Connected && snapshot != null && snapshot.differsFrom(settings)

        internal fun shouldPersistTraffic(
            dirty: Boolean,
            elapsedSinceLastPersistMs: Long,
            forceFlush: Boolean,
            intervalMs: Long = TRAFFIC_PERSIST_INTERVAL_MS
        ): Boolean = VpnTrafficTracker.shouldPersistTraffic(
            dirty = dirty,
            elapsedSinceLastPersistMs = elapsedSinceLastPersistMs,
            forceFlush = forceFlush,
            intervalMs = intervalMs
        )

        internal fun sanitizeUnderlyingDnsServers(
            rawAddresses: List<String>,
            ipv6Enabled: Boolean
        ): List<String> = VpnUnderlyingNetworkMonitor.sanitizeUnderlyingDnsServers(rawAddresses, ipv6Enabled)

        internal fun shouldNotifyDnsUpdate(previous: List<String>, next: List<String>): Boolean =
            VpnUnderlyingNetworkMonitor.shouldNotifyDnsUpdate(previous, next)

        internal fun shouldClearUnderlyingNetwork(currentHandle: Long?, lostHandle: Long): Boolean =
            VpnUnderlyingNetworkMonitor.shouldClearUnderlyingNetwork(currentHandle, lostHandle)

        internal fun shouldManageUnderlyingNetworksExplicitly(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            VpnUnderlyingNetworkMonitor.shouldManageUnderlyingNetworksExplicitly(sdkInt)

        internal fun shouldAcceptUnderlyingCandidate(
            hasInternet: Boolean,
            isNotVpn: Boolean,
            isValidated: Boolean,
            hasExistingDifferentNetwork: Boolean,
            isDefaultNetworkCallback: Boolean = true
        ): Boolean = VpnUnderlyingNetworkMonitor.shouldAcceptUnderlyingCandidate(
            hasInternet = hasInternet,
            isNotVpn = isNotVpn,
            isValidated = isValidated,
            hasExistingDifferentNetwork = hasExistingDifferentNetwork,
            isDefaultNetworkCallback = isDefaultNetworkCallback
        )

        internal val hasActiveServiceInstance: Boolean
            get() = VpnServiceStateBus.hasActiveServiceInstance

        internal val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?>
            get() = VpnServiceStateBus.appliedRouteSnapshot

        val serviceState: StateFlow<ConnectionStatus>
            get() = VpnServiceStateBus.serviceState

        val isRunning: StateFlow<Boolean>
            get() = VpnServiceStateBus.isRunning

        val lastError: StateFlow<String?>
            get() = VpnServiceStateBus.lastError

        val connectedDurationSeconds: StateFlow<Long>
            get() = VpnServiceStateBus.connectedDurationSeconds

        val currentSpeed: StateFlow<TrafficStats>
            get() = VpnServiceStateBus.currentSpeed

        val sessionTraffic: StateFlow<TrafficStats>
            get() = VpnServiceStateBus.sessionTraffic

        val totalTraffic: StateFlow<TrafficStats>
            get() = VpnServiceStateBus.totalTraffic

        val speedHistory: StateFlow<List<TrafficStats>>
            get() = VpnServiceStateBus.speedHistory

        val currentUnderlyingNetwork: Network?
            get() = VpnServiceStateBus.currentUnderlyingNetwork

        fun ensureTotalTrafficLoaded(context: Context) {
            VpnServiceStateBus.ensureTotalTrafficLoaded(context)
        }

        fun clearLastError() {
            VpnServiceStateBus.clearLastError()
        }

        fun start(context: Context) {
            launchForegroundAction(context, ACTION_START)
        }

        fun stop(context: Context) {
            if (!shouldDispatchStopIntent(VpnServiceStateBus.serviceState.value, hasActiveServiceInstance)) {
                return
            }
            val intent = Intent(context, ClashVpnService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stop service skipped from restricted background state: ${e.message}")
                if (VpnServiceStateBus.serviceState.value != ConnectionStatus.Disconnected) {
                    VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
                    ClashTileService.requestTileUpdate(context)
                }
            }
        }

        fun restart(context: Context) {
            launchForegroundAction(context, ACTION_RESTART)
        }

        private fun launchForegroundAction(context: Context, actionName: String) {
            ensureTotalTrafficLoaded(context)
            clearLastError()
            val intent = Intent(context, ClashVpnService::class.java).apply {
                action = actionName
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start foreground VPN service ($actionName)", e)
                VpnServiceStateBus.setLastError("系统限制后台启动前台服务，请打开应用后开启 VPN")
                if (VpnServiceStateBus.serviceState.value != ConnectionStatus.Connected) {
                    VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
                }
                ClashTileService.requestTileUpdate(context)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        VpnServiceStateBus.markInstanceCreated(serviceInstanceId)
        systemEventMonitor.initScreenInteractiveState()
        ensureTotalTrafficLoaded(applicationContext)
        VpnNotificationHelper.createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START, SERVICE_INTERFACE -> enqueueStartOrRestart(restartExisting = false, startId = startId)
            ACTION_RESTART -> enqueueStartOrRestart(restartExisting = true, startId = startId)
            ACTION_STOP -> enqueueStop(stopStartId = startId)
            else -> {
                if (shouldSelfStopOnUnhandledStartCommand(
                        VpnServiceStateBus.serviceState.value,
                        transitionJob?.isActive == true
                    )
                ) {
                    if (isForegroundPromoted) {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        isForegroundPromoted = false
                    }
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(title: String, content: String) {
        val notification = VpnNotificationHelper.buildNotification(this, title, content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForegroundPromoted = true
    }

    private fun enqueueStartOrRestart(restartExisting: Boolean, startId: Int = latestStartId) {
        val currentState = VpnServiceStateBus.serviceState.value
        if (shouldIgnoreDuplicateStart(restartExisting, currentState, activeTransitionKind, transitionJob?.isActive == true)) {
            if (currentState == ConnectionStatus.Connected) {
                promoteToForeground("正在运行", "已连接代理服务器")
            } else {
                promoteToForeground("正在连接", "正在初始化 Mihomo 内核...")
            }
            return
        }

        val token = ++transitionToken
        activeTransitionKind = TransitionKind.START
        VpnServiceStateBus.updateServiceState(ConnectionStatus.Connecting)
        val title = if (restartExisting) "正在重启" else "正在连接"
        val body = if (restartExisting) "正在重建 TUN 隧道并应用最新设置..." else "正在初始化 Mihomo 内核..."
        promoteToForeground(title, body)
        ClashTileService.requestTileUpdate(this)
        ensureTotalTrafficLoaded(applicationContext)

        val previousJob = transitionJob
        val nextJob = serviceScope.launch {
            previousJob?.cancelAndJoin()
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Connecting)
            lifecycleMutex.withLock {
                if (restartExisting || VpnServiceStateBus.isRunning.value || vpnInterface != null) {
                    teardownVpnLocked(
                        stopServiceAfter = false,
                        targetState = ConnectionStatus.Connecting,
                        ownerToken = token
                    )
                }
                startVpnLocked(ownerToken = token, startStartId = startId)
            }
        }
        transitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (transitionToken == token && activeTransitionKind == TransitionKind.START) {
                activeTransitionKind = null
            }
        }
    }

    private fun enqueueStop(stopStartId: Int = latestStartId) {
        if (shouldStopImmediatelyOnStopCommand(
                state = VpnServiceStateBus.serviceState.value,
                hasActiveTransitionJob = transitionJob?.isActive == true,
                hasVpnInterface = vpnInterface != null
            )
        ) {
            ++transitionToken
            activeTransitionKind = null
            if (isForegroundPromoted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isForegroundPromoted = false
            }
            if (stopStartId > 0) {
                stopSelfResult(stopStartId)
            } else {
                stopSelf()
            }
            return
        }

        val token = ++transitionToken
        activeTransitionKind = TransitionKind.STOP
        if (VpnServiceStateBus.serviceState.value != ConnectionStatus.Disconnected || transitionJob?.isActive == true) {
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnecting)
            ClashTileService.requestTileUpdate(this)
        }
        val previousJob = transitionJob
        previousJob?.cancel()
        val nextJob = serviceScope.launch {
            previousJob?.join()
            lifecycleMutex.withLock {
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = stopStartId,
                    ownerToken = token
                )
            }
        }
        transitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (transitionToken == token && activeTransitionKind == TransitionKind.STOP) {
                activeTransitionKind = null
            }
        }
    }

    private suspend fun startVpnLocked(ownerToken: Long, startStartId: Int) {
        try {
            val appContext = applicationContext
            val coreInitialized = MihomoCoreManager.initCore(appContext)
            if (!coreInitialized) {
                VpnServiceStateBus.setLastError(MihomoCoreManager.lastLoadError ?: "内核初始化失败")
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }
            MihomoCoreManager.syncTimeZone()
            systemEventMonitor.registerPackageChangeReceiver()
            systemEventMonitor.scheduleInstalledAppsSync(delayMs = 0L)

            val resolvedProfile = resolveActiveProfileConfig(appContext)
            if (resolvedProfile == null) {
                VpnServiceStateBus.setLastError("未找到可用配置，请先导入订阅")
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }
            val (profileId, configToLoad) = resolvedProfile

            val loaded = MihomoCoreManager.loadConfig(appContext, configToLoad.absolutePath)
            if (!loaded) {
                VpnServiceStateBus.setLastError("配置加载失败，请检查节点或 YAML 格式")
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }

            VpnSelectorRestorer.applySavedSelectorsToCore(appContext, profileId, configToLoad)
            val settings = SettingsRepository.getInstance(appContext).getSnapshot()

            val cm = getSystemService(ConnectivityManager::class.java)
            val initialPhysicalNetwork = cm?.let { networkMonitor.findInitialPhysicalNetwork(it) }

            val pfd = VpnTunnelBuilder.configureBuilder(Builder(), packageName, settings).establish()
            if (pfd == null) {
                VpnServiceStateBus.setLastError("VPN 权限未授予或系统拒绝建立隧道")
                Log.e(TAG, "VpnBuilder.establish() returned null")
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }
            vpnInterface = pfd

            val tunFd = duplicateTunFdOrNull { pfd.dup().detachFd() }
            if (tunFd == null) {
                Log.e(TAG, "Failed to duplicate TUN file descriptor; aborting VPN start")
                VpnServiceStateBus.setLastError(DUP_FD_ERROR)
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }

            val tunToken = MihomoCoreManager.startTun(this@ClashVpnService, tunFd, settings.ipv6Enabled)
            if (tunToken == MihomoCoreManager.INVALID_TUN_SESSION_TOKEN) {
                runCatching { ParcelFileDescriptor.adoptFd(tunFd).close() }
                VpnServiceStateBus.setLastError("启动内核 TUN 隧道失败")
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }
            activeTunSessionToken = tunToken

            val (baseUp, baseDown) = MihomoCoreManager.queryTotalTraffic()
            VpnServiceStateBus.resetSessionCounters(
                baseUp = baseUp,
                baseDown = baseDown,
                connectedAtElapsedMs = SystemClock.elapsedRealtime()
            )

            networkMonitor.register(
                initialPhysicalNetwork = initialPhysicalNetwork,
                ipv6Enabled = settings.ipv6Enabled,
                clearGlobalStateOnReset = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)
            )
            systemEventMonitor.registerPowerStateReceiver()
            VpnServiceStateBus.setAppliedRouteSnapshot(
                VpnRouteSnapshot(
                    perAppMode = settings.perAppMode,
                    perAppPackages = settings.perAppPackages,
                    ipv6Enabled = settings.ipv6Enabled,
                    bypassLan = settings.bypassLan
                )
            )
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
            systemEventMonitor.syncCoreSuspendWithPowerManager()
            VpnNotificationHelper.updateForegroundNotification(this@ClashVpnService, "正在运行", "已连接代理服务器")
            ClashTileService.requestTileUpdate(this@ClashVpnService)
            trafficTracker.startTicker(
                scope = serviceScope,
                isScreenInteractiveFlow = systemEventMonitor.isScreenInteractiveFlow
            )
        } catch (e: CancellationException) {
            teardownVpnLocked(
                stopServiceAfter = false,
                targetState = VpnServiceStateBus.serviceState.value,
                ownerToken = ownerToken
            )
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "startVpn failed", e)
            VpnServiceStateBus.setLastError("启动失败: ${e.message ?: "未知错误"}")
            teardownVpnLocked(
                stopServiceAfter = true,
                targetState = ConnectionStatus.Disconnected,
                stopStartId = startStartId,
                ownerToken = ownerToken
            )
        }
    }

    private fun teardownVpnLocked(
        stopServiceAfter: Boolean,
        targetState: ConnectionStatus = ConnectionStatus.Disconnected,
        stopStartId: Int? = null,
        ownerToken: Long? = null
    ) {
        val isCurrentActiveInstance = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)
        trafficTracker.stopTicker()
        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        if (isCurrentActiveInstance && (VpnServiceStateBus.isRunning.value || hadActiveTun)) {
            trafficTracker.syncTrafficSnapshot(
                includeInstantSpeed = false,
                forceFlush = true,
                lastPersistElapsedMs = 0L
            )
        } else {
            trafficTracker.persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
        }
        networkMonitor.unregister(clearGlobalState = isCurrentActiveInstance)
        systemEventMonitor.unregisterPackageChangeReceiver()
        systemEventMonitor.unregisterPowerStateReceiver()

        if (isCurrentActiveInstance) {
            MihomoCoreManager.suspendCore(false)
            if (targetState == ConnectionStatus.Disconnected) {
                VpnServiceStateBus.setAppliedRouteSnapshot(null)
            }
            VpnServiceStateBus.updateServiceState(targetState)
            VpnServiceStateBus.resetDisconnectCounters()
            ClashTileService.requestTileUpdate(this)
        }

        if (hadActiveTun) {
            MihomoCoreManager.stopTun(expectedToken = tokenToStop)
        }
        if (vpnInterface != null) {
            runCatching { vpnInterface?.close() }
            vpnInterface = null
        }

        if (shouldStopServiceAfterTeardown(
                stopServiceAfter = stopServiceAfter,
                ownerToken = ownerToken,
                currentToken = transitionToken,
                activeTransitionKind = activeTransitionKind
            )
        ) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundPromoted = false
            val effectiveStartId = stopStartId ?: latestStartId
            if (effectiveStartId > 0) {
                stopSelfResult(effectiveStartId)
            } else {
                stopSelf()
            }
        }
    }

    override fun onRevoke() {
        VpnServiceStateBus.setLastError(REVOKED_PERMISSION_ERROR)
        enqueueStop(stopStartId = latestStartId)
    }

    override fun onDestroy() {
        isForegroundPromoted = false
        val isCurrentActiveInstance = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)
        val pendingJob = transitionJob
        pendingJob?.cancel()
        trafficTracker.stopTicker()

        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val lingeringInterface = vpnInterface
        vpnInterface = null

        if (isCurrentActiveInstance && (VpnServiceStateBus.isRunning.value || hadActiveTun)) {
            trafficTracker.syncTrafficSnapshot(
                includeInstantSpeed = false,
                forceFlush = true,
                lastPersistElapsedMs = 0L
            )
        } else {
            trafficTracker.persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
        }

        networkMonitor.unregister(clearGlobalState = isCurrentActiveInstance)
        systemEventMonitor.unregisterPackageChangeReceiver()
        systemEventMonitor.unregisterPowerStateReceiver()

        if (isCurrentActiveInstance) {
            VpnServiceStateBus.markInstanceDestroyedIfActive(serviceInstanceId)
            MihomoCoreManager.suspendCore(false)
            VpnServiceStateBus.setAppliedRouteSnapshot(null)
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
            VpnServiceStateBus.resetDisconnectCounters()
            ClashTileService.requestTileUpdate(this)
        }

        val needsNativeCleanup = hadActiveTun || lingeringInterface != null || pendingJob?.isActive == true
        if (needsNativeCleanup) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { pendingJob?.join() }
                lifecycleMutex.withLock {
                    if (hadActiveTun) {
                        MihomoCoreManager.stopTun(expectedToken = tokenToStop)
                    }
                    runCatching { lingeringInterface?.close() }
                }
                serviceScope.cancel()
            }
        } else {
            serviceScope.cancel()
        }
        super.onDestroy()
    }
}
