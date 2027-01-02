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
import com.clashflux.android.data.resolveActiveProfileConfig
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

class ClashVpnService : VpnService() {
    internal enum class TransitionKind {
        START,
        STOP,
    }

    private val serviceInstanceId: Long = VpnServiceStateBus.allocateServiceInstanceId()

    @Volatile
    private var vpnInterface: ParcelFileDescriptor? = null

    @Volatile
    private var pendingStartSettings: AppSettings? = null

    @Volatile
    private var pendingInitialPhysicalNetwork: Network? = null

    @Volatile
    private var wasActiveOnDestroy: Boolean = false

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val networkMonitor =
        VpnUnderlyingNetworkMonitor(
            contextProvider = { this },
            serviceScope = serviceScope,
            setUnderlyingNetworks = { networks -> setUnderlyingNetworks(networks) },
        )
    private val systemEventMonitor =
        VpnSystemEventMonitor(
            contextProvider = { applicationContext },
            serviceScope = serviceScope,
        )
    private val trafficTracker =
        VpnTrafficTracker(
            appContextProvider = { applicationContext },
        )

    private val stateMachine =
        VpnTransitionStateMachine(
            scope = serviceScope,
            stateStore =
                object : VpnStateStore {
                    override val state: StateFlow<ConnectionStatus> = VpnServiceStateBus.serviceState
                    override val lastError: StateFlow<String?> = VpnServiceStateBus.lastError

                    override fun updateState(next: ConnectionStatus) = VpnServiceStateBus.updateServiceState(next)

                    override fun updateError(error: String?) = VpnServiceStateBus.setLastError(error)
                },
            serviceCallbacks =
                object : VpnServiceCallbacks {
                    override fun isServiceInstanceActive(): Boolean = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)

                    override fun markInstanceDestroyedIfActive() = VpnServiceStateBus.markInstanceDestroyedIfActive(serviceInstanceId)

                    override fun promoteForeground(
                        title: String,
                        body: String,
                    ): Boolean = promoteToForeground(title, body)

                    override fun updateConnectedNotification() {
                        VpnNotificationHelper.updateForegroundNotification(this@ClashVpnService, "正在运行", "已连接代理服务器")
                    }

                    override fun removeForegroundNotification() {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    }

                    override fun stopSelf(startId: Int) {
                        if (startId > 0) {
                            stopSelfResult(startId)
                        } else {
                            this@ClashVpnService.stopSelf()
                        }
                    }

                    override fun requestTileUpdate() {
                        ClashTileService.requestTileUpdate(this@ClashVpnService)
                    }

                    override fun logStartFailure(error: Exception) {
                        Log.e(TAG, "startVpn failed", error)
                    }
                },
            coreTunBridge =
                object : VpnCoreTunBridge {
                    override suspend fun initCore(): Boolean = MihomoCoreManager.initCore(applicationContext)

                    override fun lastCoreError(): String? = MihomoCoreManager.lastLoadError

                    override fun onCoreInitialized() {
                        MihomoCoreManager.syncTimeZone()
                        systemEventMonitor.registerPackageChangeReceiver()
                        systemEventMonitor.scheduleInstalledAppsSync(delayMs = 0L)
                    }

                    override suspend fun resolveProfile(): Pair<String?, String>? =
                        resolveActiveProfileConfig(applicationContext)?.let { (profileId, file) ->
                            profileId to file.absolutePath
                        }

                    override suspend fun loadConfig(configPath: String): Boolean = MihomoCoreManager.loadConfig(applicationContext, configPath)

                    override suspend fun onConfigLoaded(
                        profileId: String?,
                        configPath: String,
                    ) {
                        val appContext = applicationContext
                        VpnSelectorRestorer.applySavedSelectorsToCore(appContext, profileId, File(configPath))
                        val settings = SettingsRepository.getInstance(appContext).getSnapshot()
                        pendingStartSettings = settings
                        val cm = getSystemService(ConnectivityManager::class.java)
                        pendingInitialPhysicalNetwork = cm?.let { networkMonitor.findInitialPhysicalNetwork(it) }
                    }

                    override suspend fun establishTun(): Boolean {
                        val settings = pendingStartSettings ?: SettingsRepository.getInstance(applicationContext).getSnapshot()
                        val pfd = VpnTunnelBuilder.configureBuilder(Builder(), packageName, settings).establish()
                        return if (pfd == null) {
                            Log.e(TAG, "VpnBuilder.establish() returned null")
                            false
                        } else {
                            vpnInterface = pfd
                            true
                        }
                    }

                    override fun duplicateTunFd(): Int? = vpnInterface?.dup()?.detachFd()

                    override fun onDuplicateTunFdFailed() {
                        Log.e(TAG, "Failed to duplicate TUN file descriptor; aborting VPN start")
                    }

                    override fun startTun(tunFd: Int): Long {
                        val ipv6Enabled = pendingStartSettings?.ipv6Enabled ?: false
                        return MihomoCoreManager.startTun(this@ClashVpnService, tunFd, ipv6Enabled)
                    }

                    override fun closeDetachedTunFd(tunFd: Int) {
                        runCatching { ParcelFileDescriptor.adoptFd(tunFd).close() }
                    }

                    override fun stopTun(token: Long): Boolean = MihomoCoreManager.stopTun(expectedToken = token)

                    override fun closeVpnInterface() {
                        val current = vpnInterface
                        vpnInterface = null
                        if (current != null) {
                            runCatching { current.close() }
                        }
                    }

                    override fun suspendCore(suspend: Boolean) {
                        MihomoCoreManager.suspendCore(suspend)
                    }
                },
            monitorCallbacks =
                object : VpnMonitorCallbacks {
                    override fun ensureTotalTrafficLoaded() {
                        ensureTotalTrafficLoaded(applicationContext)
                    }

                    override fun queryBaselineTraffic(): Pair<Long, Long> = MihomoCoreManager.queryTotalTraffic()

                    override fun resetSessionCounters(
                        baseUp: Long,
                        baseDown: Long,
                    ) {
                        VpnServiceStateBus.resetSessionCounters(
                            baseUp = baseUp,
                            baseDown = baseDown,
                            connectedAtElapsedMs = SystemClock.elapsedRealtime(),
                        )
                    }

                    override fun registerNetworkMonitor(clearGlobalState: Boolean) {
                        val settings = pendingStartSettings ?: AppSettings()
                        networkMonitor.register(
                            initialPhysicalNetwork = pendingInitialPhysicalNetwork,
                            ipv6Enabled = settings.ipv6Enabled,
                            clearGlobalStateOnReset = clearGlobalState,
                        )
                    }

                    override fun registerPowerStateReceiver() {
                        systemEventMonitor.registerPowerStateReceiver()
                    }

                    override fun applyRouteSnapshot() {
                        val settings = pendingStartSettings
                        if (settings != null) {
                            VpnServiceStateBus.setAppliedRouteSnapshot(
                                VpnRouteSnapshot(
                                    perAppMode = settings.perAppMode,
                                    perAppPackages = settings.perAppPackages,
                                    ipv6Enabled = settings.ipv6Enabled,
                                    bypassLan = settings.bypassLan,
                                ),
                            )
                        }
                    }

                    override fun syncCoreSuspend() {
                        systemEventMonitor.syncCoreSuspendWithPowerManager()
                    }

                    override fun startTrafficTicker() {
                        trafficTracker.startTicker(
                            scope = serviceScope,
                            isScreenInteractiveFlow = systemEventMonitor.isScreenInteractiveFlow,
                        )
                    }

                    override fun stopTrafficTicker() {
                        trafficTracker.stopTicker()
                    }

                    override fun syncTrafficOnTeardown() {
                        runCatching {
                            trafficTracker.syncTrafficSnapshot(
                                includeInstantSpeed = false,
                                forceFlush = true,
                                lastPersistElapsedMs = 0L,
                            )
                        }
                    }

                    override fun persistTrafficOnTeardown() {
                        if (shouldSyncTrafficOnDestroy(
                                wasActiveOnDestroy = wasActiveOnDestroy,
                                hasNewActiveServiceInstance = VpnServiceStateBus.hasActiveServiceInstance,
                            )
                        ) {
                            runCatching {
                                trafficTracker.syncTrafficSnapshot(
                                    includeInstantSpeed = false,
                                    forceFlush = true,
                                    lastPersistElapsedMs = 0L,
                                )
                            }
                        } else {
                            runCatching {
                                trafficTracker.persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
                            }
                        }
                    }

                    override fun unregisterMonitors(clearGlobalState: Boolean) {
                        pendingStartSettings = null
                        pendingInitialPhysicalNetwork = null
                        networkMonitor.unregister(clearGlobalState = clearGlobalState)
                        systemEventMonitor.unregisterPackageChangeReceiver()
                        systemEventMonitor.unregisterPowerStateReceiver()
                    }

                    override fun closeCollaborators(clearGlobalState: Boolean) {
                        pendingStartSettings = null
                        pendingInitialPhysicalNetwork = null
                        val effectiveClearGlobal =
                            clearGlobalState ||
                                shouldSyncTrafficOnDestroy(
                                    wasActiveOnDestroy = wasActiveOnDestroy,
                                    hasNewActiveServiceInstance = VpnServiceStateBus.hasActiveServiceInstance,
                                )
                        runCatching { trafficTracker.close() }
                        runCatching { networkMonitor.close(clearGlobalState = effectiveClearGlobal) }
                        runCatching { systemEventMonitor.close() }
                        if (effectiveClearGlobal && !clearGlobalState) {
                            runCatching { MihomoCoreManager.suspendCore(false) }
                        }
                    }

                    override fun clearAppliedRouteSnapshot() {
                        VpnServiceStateBus.setAppliedRouteSnapshot(null)
                    }

                    override fun resetDisconnectCounters() {
                        VpnServiceStateBus.resetDisconnectCounters()
                    }
                },
        )

    companion object {
        private const val TAG = "ClashVpnService"
        const val ACTION_START = "com.clashflux.android.START_VPN"
        const val ACTION_STOP = "com.clashflux.android.STOP_VPN"
        const val ACTION_RESTART = "com.clashflux.android.RESTART_VPN"
        const val CHANNEL_ID = "clash_flux_vpn_channel"
        const val NOTIFICATION_ID = 1001
        const val PREFS_SELECTORS = "clash_flux_selectors"

        /** Must match `MTU: 9000` hardcoded in embedded `libclash.so` (`cfa/native/tun/tun.go`). */
        internal const val TUN_MTU = 9000
        internal const val REVOKED_PERMISSION_ERROR = "VPN 权限已被系统或其他应用回收，连接已断开"
        internal const val DUP_FD_ERROR = "复制 TUN 文件描述符失败，已中止启动"
        internal const val FOREGROUND_PROMOTION_ERROR = "系统限制后台启动前台服务，请打开应用后开启 VPN"
        internal const val DESTROY_CLEANUP_TIMEOUT_MS = 5_000L

        internal fun shouldSyncTrafficOnDestroy(
            wasActiveOnDestroy: Boolean,
            hasNewActiveServiceInstance: Boolean,
        ): Boolean = wasActiveOnDestroy && !hasNewActiveServiceInstance

        internal fun shouldStopServiceAfterTeardown(
            stopServiceAfter: Boolean,
            ownerToken: Long?,
            currentToken: Long,
            activeTransitionKind: TransitionKind?,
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
            hasActiveTransitionJob: Boolean,
        ): Boolean = state == ConnectionStatus.Disconnected && !hasActiveTransitionJob

        internal fun shouldStopImmediatelyOnStopCommand(
            state: ConnectionStatus,
            hasActiveTransitionJob: Boolean,
            hasVpnInterface: Boolean,
        ): Boolean = state == ConnectionStatus.Disconnected && !hasActiveTransitionJob && !hasVpnInterface

        internal fun duplicateTunFdOrNull(dupAndDetach: () -> Int): Int? =
            try {
                dupAndDetach()
            } catch (_: Exception) {
                null
            }

        internal fun shouldIgnoreDuplicateStart(
            restartExisting: Boolean,
            state: ConnectionStatus,
            activeTransitionKind: TransitionKind?,
            hasActiveTransitionJob: Boolean,
        ): Boolean {
            if (restartExisting) return false
            if (activeTransitionKind == TransitionKind.STOP || state == ConnectionStatus.Disconnecting) {
                return false
            }
            return state == ConnectionStatus.Connected ||
                (state == ConnectionStatus.Connecting && hasActiveTransitionJob && activeTransitionKind == TransitionKind.START)
        }

        internal fun shouldDispatchStopIntent(
            state: ConnectionStatus,
            hasActiveInstance: Boolean,
        ): Boolean = hasActiveInstance || state != ConnectionStatus.Disconnected

        internal val hasActiveServiceInstance: Boolean
            get() = VpnServiceStateBus.hasActiveServiceInstance

        internal val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?>
            get() = VpnServiceStateBus.appliedRouteSnapshot

        val serviceState: StateFlow<ConnectionStatus>
            get() = VpnServiceStateBus.serviceState

        internal val tileSyncVersion: StateFlow<Long>
            get() = VpnServiceStateBus.tileSyncVersion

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

        internal fun startWithResult(context: Context): Boolean = launchForegroundAction(context, ACTION_START)

        fun stop(context: Context) {
            if (!shouldDispatchStopIntent(VpnServiceStateBus.serviceState.value, hasActiveServiceInstance)) {
                return
            }
            val intent =
                Intent(context, ClashVpnService::class.java).apply {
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

        private fun launchForegroundAction(
            context: Context,
            actionName: String,
        ): Boolean {
            clearLastError()
            val intent =
                Intent(context, ClashVpnService::class.java).apply {
                    action = actionName
                }
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start foreground VPN service ($actionName)", e)
                VpnServiceStateBus.setLastError(FOREGROUND_PROMOTION_ERROR)
                if (VpnServiceStateBus.serviceState.value != ConnectionStatus.Connected) {
                    VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
                }
                ClashTileService.requestTileUpdate(context)
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        VpnServiceStateBus.markInstanceCreated(serviceInstanceId)
        systemEventMonitor.initScreenInteractiveState()
        serviceScope.launch {
            ensureTotalTrafficLoaded(applicationContext)
        }
        VpnNotificationHelper.createNotificationChannel(this)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_START, SERVICE_INTERFACE -> stateMachine.enqueueStartOrRestart(restartExisting = false, startId = startId)
            ACTION_RESTART -> stateMachine.enqueueStartOrRestart(restartExisting = true, startId = startId)
            ACTION_STOP -> stateMachine.enqueueStop(stopStartId = startId)
            else -> stateMachine.onUnhandledStartCommand(startId = startId)
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(
        title: String,
        content: String,
    ): Boolean =
        try {
            val notification = VpnNotificationHelper.buildNotification(this, title, content)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote ClashVpnService to foreground", e)
            false
        }

    override fun onRevoke() {
        stateMachine.onRevoke()
    }

    override fun onDestroy() {
        // 主线程仅同步注销系统 BroadcastReceiver（防止 IntentReceiverLeaked）并记录活跃标记；
        // 流量快照、持久化、suspendCore(false)、unregisterNetworkCallback 与 stopTun 全部在有界后台协程执行。
        wasActiveOnDestroy = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)
        systemEventMonitor.close()
        val watchdog =
            serviceScope.launch {
                delay(DESTROY_CLEANUP_TIMEOUT_MS)
                serviceScope.cancel()
            }
        stateMachine.destroy(
            onCleanupComplete = {
                watchdog.cancel()
                serviceScope.cancel()
            },
        )
        super.onDestroy()
    }
}
