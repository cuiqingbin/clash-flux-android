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
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ClashVpnService : VpnService() {

    internal enum class TransitionKind {
        START,
        STOP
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

    private val stateMachine = VpnTransitionStateMachine(
        scope = serviceScope,
        externalState = VpnServiceStateBus.serviceState,
        externalLastError = VpnServiceStateBus.lastError,
        onStateChanged = { next -> VpnServiceStateBus.updateServiceState(next) },
        onErrorChanged = { err -> VpnServiceStateBus.setLastError(err) },
        isServiceInstanceActive = { VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId) },
        markInstanceDestroyedIfActive = { VpnServiceStateBus.markInstanceDestroyedIfActive(serviceInstanceId) },
        onEnsureTotalTrafficLoaded = { ensureTotalTrafficLoaded(applicationContext) },
        onPromoteForeground = { title, body -> promoteToForeground(title, body) },
        onUpdateConnectedNotification = {
            VpnNotificationHelper.updateForegroundNotification(this@ClashVpnService, "正在运行", "已连接代理服务器")
        },
        onRemoveForegroundNotification = {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        },
        initCore = { MihomoCoreManager.initCore(applicationContext) },
        lastCoreError = { MihomoCoreManager.lastLoadError },
        onCoreInitialized = {
            MihomoCoreManager.syncTimeZone()
            systemEventMonitor.registerPackageChangeReceiver()
            systemEventMonitor.scheduleInstalledAppsSync(delayMs = 0L)
        },
        resolveProfile = {
            resolveActiveProfileConfig(applicationContext)?.let { (profileId, file) ->
                profileId to file.absolutePath
            }
        },
        loadConfig = { configPath -> MihomoCoreManager.loadConfig(applicationContext, configPath) },
        onConfigLoaded = { profileId, configPath ->
            val appContext = applicationContext
            VpnSelectorRestorer.applySavedSelectorsToCore(appContext, profileId, File(configPath))
            val settings = SettingsRepository.getInstance(appContext).getSnapshot()
            pendingStartSettings = settings
            val cm = getSystemService(ConnectivityManager::class.java)
            pendingInitialPhysicalNetwork = cm?.let { networkMonitor.findInitialPhysicalNetwork(it) }
        },
        establishTun = {
            val settings = pendingStartSettings ?: SettingsRepository.getInstance(applicationContext).getSnapshot()
            val pfd = VpnTunnelBuilder.configureBuilder(Builder(), packageName, settings).establish()
            if (pfd == null) {
                Log.e(TAG, "VpnBuilder.establish() returned null")
                false
            } else {
                vpnInterface = pfd
                true
            }
        },
        duplicateTunFd = {
            vpnInterface?.dup()?.detachFd()
        },
        onDuplicateTunFdFailed = {
            Log.e(TAG, "Failed to duplicate TUN file descriptor; aborting VPN start")
        },
        startTun = { tunFd ->
            val ipv6Enabled = pendingStartSettings?.ipv6Enabled ?: false
            MihomoCoreManager.startTun(this@ClashVpnService, tunFd, ipv6Enabled)
        },
        closeDetachedTunFd = { tunFd ->
            runCatching { ParcelFileDescriptor.adoptFd(tunFd).close() }
        },
        stopTun = { token -> MihomoCoreManager.stopTun(expectedToken = token) },
        closeVpnInterface = {
            val current = vpnInterface
            vpnInterface = null
            if (current != null) {
                runCatching { current.close() }
            }
        },
        queryBaselineTraffic = { MihomoCoreManager.queryTotalTraffic() },
        onSessionCountersReset = { baseUp, baseDown ->
            VpnServiceStateBus.resetSessionCounters(
                baseUp = baseUp,
                baseDown = baseDown,
                connectedAtElapsedMs = SystemClock.elapsedRealtime()
            )
        },
        onRegisterNetworkMonitor = { clearGlobalState ->
            val settings = pendingStartSettings ?: AppSettings()
            networkMonitor.register(
                initialPhysicalNetwork = pendingInitialPhysicalNetwork,
                ipv6Enabled = settings.ipv6Enabled,
                clearGlobalStateOnReset = clearGlobalState
            )
        },
        onRegisterPowerStateReceiver = {
            systemEventMonitor.registerPowerStateReceiver()
        },
        onApplyRouteSnapshot = {
            val settings = pendingStartSettings
            if (settings != null) {
                VpnServiceStateBus.setAppliedRouteSnapshot(
                    VpnRouteSnapshot(
                        perAppMode = settings.perAppMode,
                        perAppPackages = settings.perAppPackages,
                        ipv6Enabled = settings.ipv6Enabled,
                        bypassLan = settings.bypassLan
                    )
                )
            }
        },
        onSyncCoreSuspend = {
            systemEventMonitor.syncCoreSuspendWithPowerManager()
        },
        onStartTrafficTicker = {
            trafficTracker.startTicker(
                scope = serviceScope,
                isScreenInteractiveFlow = systemEventMonitor.isScreenInteractiveFlow
            )
        },
        onStopTrafficTicker = {
            trafficTracker.stopTicker()
        },
        onSyncTrafficOnTeardown = {
            runCatching {
                trafficTracker.syncTrafficSnapshot(
                    includeInstantSpeed = false,
                    forceFlush = true,
                    lastPersistElapsedMs = 0L
                )
            }
        },
        onPersistTrafficOnTeardown = {
            if (shouldSyncTrafficOnDestroy(
                    wasActiveOnDestroy = wasActiveOnDestroy,
                    hasNewActiveServiceInstance = VpnServiceStateBus.hasActiveServiceInstance
                )
            ) {
                runCatching {
                    trafficTracker.syncTrafficSnapshot(
                        includeInstantSpeed = false,
                        forceFlush = true,
                        lastPersistElapsedMs = 0L
                    )
                }
            } else {
                runCatching {
                    trafficTracker.persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
                }
            }
        },
        onUnregisterMonitors = { clearGlobalState ->
            pendingStartSettings = null
            pendingInitialPhysicalNetwork = null
            networkMonitor.unregister(clearGlobalState = clearGlobalState)
            systemEventMonitor.unregisterPackageChangeReceiver()
            systemEventMonitor.unregisterPowerStateReceiver()
        },
        onCloseCollaborators = { clearGlobalState ->
            pendingStartSettings = null
            pendingInitialPhysicalNetwork = null
            val effectiveClearGlobal = clearGlobalState || shouldSyncTrafficOnDestroy(
                wasActiveOnDestroy = wasActiveOnDestroy,
                hasNewActiveServiceInstance = VpnServiceStateBus.hasActiveServiceInstance
            )
            runCatching { trafficTracker.close() }
            runCatching { networkMonitor.close(clearGlobalState = effectiveClearGlobal) }
            runCatching { systemEventMonitor.close() }
            if (effectiveClearGlobal && !clearGlobalState) {
                runCatching { MihomoCoreManager.suspendCore(false) }
            }
        },
        onClearAppliedRouteSnapshot = {
            VpnServiceStateBus.setAppliedRouteSnapshot(null)
        },
        onResetDisconnectCounters = {
            VpnServiceStateBus.resetDisconnectCounters()
        },
        onSuspendCore = { suspend -> MihomoCoreManager.suspendCore(suspend) },
        onStopSelf = { effectiveStartId ->
            if (effectiveStartId > 0) {
                stopSelfResult(effectiveStartId)
            } else {
                stopSelf()
            }
        },
        onTileUpdate = { ClashTileService.requestTileUpdate(this@ClashVpnService) },
        onStartFailureLog = { e -> Log.e(TAG, "startVpn failed", e) }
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
            hasNewActiveServiceInstance: Boolean
        ): Boolean = wasActiveOnDestroy && !hasNewActiveServiceInstance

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
            hasActiveTransitionJob: Boolean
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
            hasActiveInstance: Boolean
        ): Boolean = hasActiveInstance || state != ConnectionStatus.Disconnected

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

        internal fun startWithResult(context: Context): Boolean =
            launchForegroundAction(context, ACTION_START)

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

        private fun launchForegroundAction(context: Context, actionName: String): Boolean {
            clearLastError()
            val intent = Intent(context, ClashVpnService::class.java).apply {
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, SERVICE_INTERFACE -> stateMachine.enqueueStartOrRestart(restartExisting = false, startId = startId)
            ACTION_RESTART -> stateMachine.enqueueStartOrRestart(restartExisting = true, startId = startId)
            ACTION_STOP -> stateMachine.enqueueStop(stopStartId = startId)
            else -> stateMachine.onUnhandledStartCommand(startId = startId)
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(title: String, content: String): Boolean {
        return try {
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
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote ClashVpnService to foreground", e)
            false
        }
    }

    override fun onRevoke() {
        stateMachine.onRevoke()
    }

    override fun onDestroy() {
        // 主线程仅同步注销系统 BroadcastReceiver（防止 IntentReceiverLeaked）并记录活跃标记；
        // 流量快照、持久化、suspendCore(false)、unregisterNetworkCallback 与 stopTun 全部在有界后台协程执行。
        wasActiveOnDestroy = VpnServiceStateBus.isServiceInstanceActive(serviceInstanceId)
        systemEventMonitor.close()
        val watchdog = serviceScope.launch {
            delay(DESTROY_CLEANUP_TIMEOUT_MS)
            serviceScope.cancel()
        }
        stateMachine.destroy(
            onCleanupComplete = {
                watchdog.cancel()
                serviceScope.cancel()
            }
        )
        super.onDestroy()
    }
}
