package com.clashflux.android.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.clashflux.android.MainActivity
import com.clashflux.android.R
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ClashVpnService : VpnService() {

    internal enum class TransitionKind {
        START,
        STOP
    }

    private val serviceInstanceId: Long = nextServiceInstanceId.incrementAndGet()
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
    @Volatile
    private var trafficPersistDirty: Boolean = false
    @Volatile
    private var lastNotifiedDnsServers: List<String> = emptyList()
    @Volatile
    private var activeIpv6Enabled: Boolean = false
    private val isScreenInteractiveFlow = MutableStateFlow(true)
    private val packageSyncLock = Any()
    private var tickerJob: Job? = null
    private var packageSyncJob: Job? = null
    private var packageChangeReceiver: BroadcastReceiver? = null
    private var powerStateReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    companion object {
        private const val TAG = "ClashVpnService"
        const val ACTION_START = "com.clashflux.android.START_VPN"
        const val ACTION_STOP = "com.clashflux.android.STOP_VPN"
        const val ACTION_RESTART = "com.clashflux.android.RESTART_VPN"
        const val CHANNEL_ID = "clash_flux_vpn_channel"
        const val NOTIFICATION_ID = 1001
        private const val PREFS_TRAFFIC = "clash_flux_traffic"
        const val PREFS_SELECTORS = "clash_flux_selectors"
        internal const val TRAFFIC_PERSIST_INTERVAL_MS = 20_000L
        internal const val PACKAGE_CHANGE_SYNC_DEBOUNCE_MS = 2_000L
        /** Must match `MTU: 9000` hardcoded in embedded `libclash.so` (`cfa/native/tun/tun.go`). */
        internal const val TUN_MTU = 9000
        internal const val REVOKED_PERMISSION_ERROR = "VPN 权限已被系统或其他应用回收，连接已断开"
        internal const val DUP_FD_ERROR = "复制 TUN 文件描述符失败，已中止启动"

        private val nextServiceInstanceId = AtomicLong(0L)
        @Volatile
        private var activeServiceInstanceId: Long = 0L
        private val networkCallbackLock = Any()
        private val activeNetworkCallbackToken = AtomicLong(0L)

        internal fun isServiceInstanceActive(
            instanceId: Long,
            currentActiveId: Long
        ): Boolean = instanceId != 0L && instanceId == currentActiveId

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
        ): Boolean = callbackToken == currentToken

        internal fun shouldNotifyDnsClearedOnLost(previousDns: List<String>): Boolean =
            previousDns.isNotEmpty()

        internal fun shouldQueryLinkPropertiesOnCapabilitiesChanged(
            currentHandle: Long?,
            callbackHandle: Long
        ): Boolean = currentHandle == null || currentHandle != callbackHandle

        internal fun shouldBindNetworkOnLinkPropertiesChanged(
            hasInternet: Boolean,
            isNotVpn: Boolean
        ): Boolean = hasInternet && isNotVpn

        internal fun shouldPollTraffic(
            state: ConnectionStatus,
            isScreenInteractive: Boolean,
            hasUiSubscribers: Boolean
        ): Boolean = state == ConnectionStatus.Connected && isScreenInteractive && hasUiSubscribers

        internal fun shouldSuspendCoreForPowerState(
            isVpnConnected: Boolean,
            isDeviceIdleMode: Boolean
        ): Boolean = isVpnConnected && isDeviceIdleMode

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
        ): Job {
            previousJob?.cancel()
            return scope.launch {
                if (delayMs > 0L) {
                    delay(delayMs)
                }
                onSync()
            }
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
        ): Boolean {
            return dirty && (forceFlush || elapsedSinceLastPersistMs >= intervalMs)
        }

        /**
         * Sanitizes underlying physical-network DNS servers and formats them as `host:53` (IPv4)
         * or `[host]:53` (IPv6), matching `net.SplitHostPort` expected by Mihomo `dns.UpdateSystemDNS`.
         */
        internal fun sanitizeUnderlyingDnsServers(
            rawAddresses: List<String>,
            ipv6Enabled: Boolean
        ): List<String> {
            val cleaned = rawAddresses
                .asSequence()
                .mapNotNull { normalizeDnsHost(it) }
                .filter { host ->
                    host.isNotEmpty() &&
                        !host.startsWith("172.19.") &&
                        !host.startsWith("fdfe:dcba:", ignoreCase = true) &&
                        !host.startsWith("fe80:", ignoreCase = true)
                }
                .distinct()
                .toList()
            val selected = if (ipv6Enabled) {
                cleaned
            } else {
                cleaned.filterNot { it.contains(':') }.ifEmpty { cleaned }
            }
            return selected.map { host ->
                if (host.contains(':')) "[$host]:53" else "$host:53"
            }
        }

        private fun normalizeDnsHost(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withoutBracketsOrPort = when {
                trimmed.startsWith("[") -> {
                    val closeIdx = trimmed.indexOf(']')
                    if (closeIdx <= 1) return null
                    trimmed.substring(1, closeIdx)
                }
                trimmed.count { it == ':' } == 1 -> {
                    // IPv4 with explicit port like "223.5.5.5:53"
                    trimmed.substringBefore(':')
                }
                else -> trimmed
            }
            return withoutBracketsOrPort.substringBefore('%').trim().takeIf { it.isNotEmpty() }
        }

        internal fun shouldNotifyDnsUpdate(previous: List<String>, next: List<String>): Boolean {
            return next.isNotEmpty() && next != previous
        }

        internal fun shouldClearUnderlyingNetwork(currentHandle: Long?, lostHandle: Long): Boolean {
            return currentHandle != null && currentHandle == lostHandle
        }

        internal fun shouldManageUnderlyingNetworksExplicitly(sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
            // Matches ClashMetaForAndroid: Android 10+ (API 29+) tracks the default physical
            // network automatically when underlying networks remain unset, avoiding stale pins
            // or NET_CAPABILITY_VALIDATED drift across dual-SIM 5G / Wi-Fi transitions.
            return sdkInt < Build.VERSION_CODES.Q
        }

        internal fun shouldAcceptUnderlyingCandidate(
            hasInternet: Boolean,
            isNotVpn: Boolean,
            isValidated: Boolean,
            hasExistingDifferentNetwork: Boolean,
            isDefaultNetworkCallback: Boolean = true
        ): Boolean {
            if (!hasInternet || !isNotVpn) return false
            if (!isDefaultNetworkCallback && hasExistingDifferentNetwork && !isValidated) return false
            return true
        }

        @Volatile
        internal var hasActiveServiceInstance: Boolean = false
            private set

        private val _appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
        internal val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = _appliedRouteSnapshot.asStateFlow()

        private val _serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
        val serviceState: StateFlow<ConnectionStatus> = _serviceState.asStateFlow()

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        private fun updateServiceState(state: ConnectionStatus) {
            _serviceState.value = state
            _isRunning.value = state == ConnectionStatus.Connected
        }

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError = _lastError.asStateFlow()

        private val _connectedDurationSeconds = MutableStateFlow(0L)
        val connectedDurationSeconds = _connectedDurationSeconds.asStateFlow()

        private val _currentSpeed = MutableStateFlow(TrafficStats(0, 0))
        val currentSpeed = _currentSpeed.asStateFlow()

        private val _sessionTraffic = MutableStateFlow(TrafficStats(0, 0))
        val sessionTraffic = _sessionTraffic.asStateFlow()

        private val _totalTraffic = MutableStateFlow(TrafficStats(0, 0))
        val totalTraffic = _totalTraffic.asStateFlow()

        private val _speedHistory = MutableStateFlow<List<TrafficStats>>(List(25) { TrafficStats(0, 0) })
        val speedHistory = _speedHistory.asStateFlow()

        @Volatile
        private var totalTrafficLoaded = false

        @Volatile
        private var connectedAtRealtime: Long = 0L

        @Volatile
        private var sessionBaselineUp: Long = 0L

        @Volatile
        private var sessionBaselineDown: Long = 0L

        @Volatile
        var currentUnderlyingNetwork: Network? = null
            private set

        fun ensureTotalTrafficLoaded(context: Context) {
            if (totalTrafficLoaded) return
            synchronized(this) {
                if (totalTrafficLoaded) return
                val prefs = context.applicationContext.getSharedPreferences(PREFS_TRAFFIC, Context.MODE_PRIVATE)
                val savedUp = prefs.getLong("total_up", 0L)
                val savedDown = prefs.getLong("total_down", 0L)
                _totalTraffic.value = TrafficStats(up = savedUp, down = savedDown)
                totalTrafficLoaded = true
            }
        }

        fun clearLastError() {
            _lastError.value = null
        }

        fun start(context: Context) {
            launchForegroundAction(context, ACTION_START)
        }

        fun stop(context: Context) {
            if (!shouldDispatchStopIntent(_serviceState.value, hasActiveServiceInstance)) {
                return
            }
            val intent = Intent(context, ClashVpnService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stop service skipped from restricted background state: ${e.message}")
                if (_serviceState.value != ConnectionStatus.Disconnected) {
                    updateServiceState(ConnectionStatus.Disconnected)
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
                _lastError.value = "系统限制后台启动前台服务，请打开应用后开启 VPN"
                if (_serviceState.value != ConnectionStatus.Connected) {
                    updateServiceState(ConnectionStatus.Disconnected)
                }
                ClashTileService.requestTileUpdate(context)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeServiceInstanceId = serviceInstanceId
        hasActiveServiceInstance = true
        isScreenInteractiveFlow.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        ensureTotalTrafficLoaded(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START, SERVICE_INTERFACE -> enqueueStartOrRestart(restartExisting = false, startId = startId)
            ACTION_RESTART -> enqueueStartOrRestart(restartExisting = true, startId = startId)
            ACTION_STOP -> enqueueStop(stopStartId = startId)
            else -> {
                if (shouldSelfStopOnUnhandledStartCommand(_serviceState.value, transitionJob?.isActive == true)) {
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
        val notification = buildNotification(title, content)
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
        val currentState = _serviceState.value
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
        updateServiceState(ConnectionStatus.Connecting)
        val title = if (restartExisting) "正在重启" else "正在连接"
        val body = if (restartExisting) "正在重建 TUN 隧道并应用最新设置..." else "正在初始化 Mihomo 内核..."
        promoteToForeground(title, body)
        ClashTileService.requestTileUpdate(this)
        ensureTotalTrafficLoaded(applicationContext)

        val previousJob = transitionJob
        val nextJob = serviceScope.launch {
            previousJob?.cancelAndJoin()
            updateServiceState(ConnectionStatus.Connecting)
            lifecycleMutex.withLock {
                if (restartExisting || _isRunning.value || vpnInterface != null) {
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
                state = _serviceState.value,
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
        if (_serviceState.value != ConnectionStatus.Disconnected || transitionJob?.isActive == true) {
            updateServiceState(ConnectionStatus.Disconnecting)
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
                _lastError.value = MihomoCoreManager.lastLoadError ?: "内核初始化失败"
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }
            MihomoCoreManager.syncTimeZone()
            registerPackageChangeReceiver()
            scheduleInstalledAppsSync(delayMs = 0L)

            val resolvedProfile = resolveActiveProfileConfig(appContext)
            if (resolvedProfile == null) {
                _lastError.value = "未找到可用配置，请先导入订阅"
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
                _lastError.value = "配置加载失败，请检查节点或 YAML 格式"
                teardownVpnLocked(
                    stopServiceAfter = true,
                    targetState = ConnectionStatus.Disconnected,
                    stopStartId = startStartId,
                    ownerToken = ownerToken
                )
                return
            }

            applySavedSelectorsToCore(appContext, profileId, configToLoad)
            val settings = SettingsRepository.getInstance(appContext).getSnapshot()
            activeIpv6Enabled = settings.ipv6Enabled

            val cm = getSystemService(ConnectivityManager::class.java)
            val initialPhysicalNetwork = cm?.let { findInitialPhysicalNetwork(it) }

            val pfd = buildVpnInterface(settings).establish()
            if (pfd == null) {
                _lastError.value = "VPN 权限未授予或系统拒绝建立隧道"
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
                _lastError.value = DUP_FD_ERROR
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
                _lastError.value = "启动内核 TUN 隧道失败"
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
            sessionBaselineUp = baseUp
            sessionBaselineDown = baseDown
            connectedAtRealtime = SystemClock.elapsedRealtime()
            _sessionTraffic.value = TrafficStats(0, 0)
            _connectedDurationSeconds.value = 0L
            _currentSpeed.value = TrafficStats(0, 0)

            registerUnderlyingNetworkCallback(initialPhysicalNetwork)
            registerPowerStateReceiver()
            _appliedRouteSnapshot.value = VpnRouteSnapshot(
                perAppMode = settings.perAppMode,
                perAppPackages = settings.perAppPackages,
                ipv6Enabled = settings.ipv6Enabled,
                bypassLan = settings.bypassLan
            )
            updateServiceState(ConnectionStatus.Connected)
            syncCoreSuspendWithPowerManager()
            updateForegroundNotification("正在运行", "已连接代理服务器")
            ClashTileService.requestTileUpdate(this@ClashVpnService)
            startTrafficAndDurationTicker()
        } catch (e: CancellationException) {
            teardownVpnLocked(
                stopServiceAfter = false,
                targetState = _serviceState.value,
                ownerToken = ownerToken
            )
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "startVpn failed", e)
            _lastError.value = "启动失败: ${e.message ?: "未知错误"}"
            teardownVpnLocked(
                stopServiceAfter = true,
                targetState = ConnectionStatus.Disconnected,
                stopStartId = startStartId,
                ownerToken = ownerToken
            )
        }
    }

    private fun buildVpnInterface(settings: AppSettings): Builder {
        val builder = Builder()
            .setSession("ClashFlux")
            .setBlocking(false)
            .setMtu(TUN_MTU)
            .addAddress("172.19.0.1", 30)
            .addDnsServer("172.19.0.2")
            .allowBypass()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (settings.bypassLan) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                builder.addRoute("0.0.0.0", 0)
                VpnRouteCalculator.ipv4ExcludeRoutesForBypass().forEach { route ->
                    runCatching {
                        builder.excludeRoute(IpPrefix(route.address, route.prefixLength))
                    }
                }
            } else {
                // Android 8-12 lacks excludeRoute(): add complement public CIDRs + TUN DNS subnet
                VpnRouteCalculator.ipv4IncludeRoutesForLegacyBypass().forEach { route ->
                    builder.addRoute(route.address, route.prefixLength)
                }
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        if (settings.ipv6Enabled) {
            try {
                builder.addAddress("fdfe:dcba:9876::1", 126)
                builder.addDnsServer("fdfe:dcba:9876::2")
                if (settings.bypassLan) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        builder.addRoute("::", 0)
                        VpnRouteCalculator.ipv6ExcludeRoutesForBypass().forEach { route ->
                            runCatching {
                                builder.excludeRoute(IpPrefix(route.address, route.prefixLength))
                            }
                        }
                    } else {
                        VpnRouteCalculator.ipv6IncludeRoutesForLegacyBypass().forEach { route ->
                            builder.addRoute(route.address, route.prefixLength)
                        }
                    }
                } else {
                    builder.addRoute("::", 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to add IPv6 to VPN: ${e.message}")
            }
        }

        applyPerAppProxyRules(builder, settings)
        return builder
    }

    private fun applyPerAppProxyRules(builder: Builder, settings: AppSettings) {
        when (settings.perAppMode) {
            PerAppMode.ALL -> {
                runCatching { builder.addDisallowedApplication(packageName) }
            }
            PerAppMode.BYPASS_SELECTED -> {
                runCatching { builder.addDisallowedApplication(packageName) }
                settings.perAppPackages
                    .filter { it != packageName }
                    .forEach { pkg -> runCatching { builder.addDisallowedApplication(pkg) } }
            }
            PerAppMode.PROXY_SELECTED -> {
                val allowed = settings.perAppPackages.filter { it != packageName }
                if (allowed.isEmpty()) {
                    // Empty whitelist would otherwise block self-exclusion; fall back safely
                    runCatching { builder.addDisallowedApplication(packageName) }
                } else {
                    var addedAny = false
                    allowed.forEach { pkg ->
                        if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) {
                            addedAny = true
                        }
                    }
                    if (!addedAny) {
                        runCatching { builder.addDisallowedApplication(packageName) }
                    }
                }
            }
        }
    }

    private fun findInitialPhysicalNetwork(cm: ConnectivityManager): Network? {
        val active = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(active) ?: return null
        return if (
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        ) {
            active
        } else {
            null
        }
    }

    private fun registerUnderlyingNetworkCallback(initialPhysicalNetwork: Network?) {
        unregisterUnderlyingNetworkCallback()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callbackToken = synchronized(networkCallbackLock) {
            activeNetworkCallbackToken.incrementAndGet()
        }
        var isDefaultCallbackMode = true

        initialPhysicalNetwork?.let { network ->
            val initialLinkProperties = runCatching { cm.getLinkProperties(network) }.getOrNull()
            synchronized(networkCallbackLock) {
                if (isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                    syncUnderlyingNetworkAndDnsLocked(
                        network = network,
                        linkProperties = initialLinkProperties,
                        closeStaleOnSwitch = false
                    )
                }
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
                val caps = cm.getNetworkCapabilities(network) ?: return
                val accepted = synchronized(networkCallbackLock) {
                    isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get()) &&
                        shouldAcceptNetworkLocked(network, caps, isDefaultCallbackMode)
                }
                if (!accepted) return
                val linkProperties = runCatching { cm.getLinkProperties(network) }.getOrNull()
                val shouldCloseStale = synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                        false
                    } else {
                        syncUnderlyingNetworkAndDnsLocked(
                            network = network,
                            linkProperties = linkProperties,
                            closeStaleOnSwitch = true
                        )
                    }
                }
                if (shouldCloseStale) {
                    dispatchCloseAllConnections(callbackToken)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
                val shouldSwitchAndQuery = synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                        return@synchronized false
                    }
                    if (!shouldAcceptNetworkLocked(network, networkCapabilities, isDefaultCallbackMode)) {
                        return@synchronized false
                    }
                    shouldQueryLinkPropertiesOnCapabilitiesChanged(
                        currentHandle = currentUnderlyingNetwork?.networkHandle,
                        callbackHandle = network.networkHandle
                    )
                }
                if (!shouldSwitchAndQuery) return

                val linkProperties = runCatching { cm.getLinkProperties(network) }.getOrNull()
                val shouldCloseStale = synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                        false
                    } else {
                        syncUnderlyingNetworkAndDnsLocked(
                            network = network,
                            linkProperties = linkProperties,
                            closeStaleOnSwitch = true
                        )
                    }
                }
                if (shouldCloseStale) {
                    dispatchCloseAllConnections(callbackToken)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
                val needsCapabilityValidation = synchronized(networkCallbackLock) {
                    isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get()) &&
                        currentUnderlyingNetwork == null
                }
                val caps = if (needsCapabilityValidation) {
                    cm.getNetworkCapabilities(network)
                } else {
                    null
                }
                synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
                    val current = currentUnderlyingNetwork
                    if (current == null) {
                        val valid = caps != null && shouldBindNetworkOnLinkPropertiesChanged(
                            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        )
                        if (!valid) return
                        currentUnderlyingNetwork = network
                        if (shouldManageUnderlyingNetworksExplicitly()) {
                            runCatching { setUnderlyingNetworks(arrayOf(network)) }
                        }
                        updateUnderlyingDnsLocked(linkProperties)
                    } else if (current == network) {
                        updateUnderlyingDnsLocked(linkProperties)
                    }
                }
            }

            override fun onLost(network: Network) {
                val shouldCloseStale = synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                        return@synchronized false
                    }
                    val current = currentUnderlyingNetwork
                    if (shouldClearUnderlyingNetwork(current?.networkHandle, network.networkHandle)) {
                        val hadDns = shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers)
                        currentUnderlyingNetwork = null
                        lastNotifiedDnsServers = emptyList()
                        if (shouldManageUnderlyingNetworksExplicitly()) {
                            runCatching { setUnderlyingNetworks(null) }
                        }
                        if (hadDns) {
                            MihomoCoreManager.notifyDnsChanged(emptyList())
                        }
                        true
                    } else {
                        false
                    }
                }
                if (shouldCloseStale) {
                    dispatchCloseAllConnections(callbackToken)
                }
            }
        }

        runCatching {
            // Because this app is excluded from the VPN, the default network callback tracks
            // Android's single active physical network (Wi-Fi / primary 5G SIM) even in restricted
            // environments where NET_CAPABILITY_VALIDATED may be absent.
            cm.registerDefaultNetworkCallback(callback)
            synchronized(networkCallbackLock) {
                if (isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                    networkCallback = callback
                } else {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "registerDefaultNetworkCallback failed, falling back to non-VPN internet request: ${e.message}")
            isDefaultCallbackMode = false
            val fallbackRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching {
                cm.registerNetworkCallback(fallbackRequest, callback)
                synchronized(networkCallbackLock) {
                    if (isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) {
                        networkCallback = callback
                    } else {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                }
            }.onFailure { fallbackErr ->
                Log.w(TAG, "Fallback registerNetworkCallback failed: ${fallbackErr.message}")
            }
        }
    }

    private fun dispatchCloseAllConnections(callbackToken: Long) {
        if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
        serviceScope.launch {
            if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return@launch
            MihomoControllerClient.closeAllConnections()
        }
    }

    private fun shouldAcceptNetworkLocked(
        network: Network,
        caps: NetworkCapabilities,
        isDefaultNetworkCallback: Boolean
    ): Boolean {
        val current = currentUnderlyingNetwork
        return shouldAcceptUnderlyingCandidate(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            hasExistingDifferentNetwork = current != null && current != network,
            isDefaultNetworkCallback = isDefaultNetworkCallback
        )
    }

    private fun syncUnderlyingNetworkAndDnsLocked(
        network: Network,
        linkProperties: LinkProperties?,
        closeStaleOnSwitch: Boolean
    ): Boolean {
        val previous = currentUnderlyingNetwork
        val switched = previous != network
        if (switched) {
            currentUnderlyingNetwork = network
            if (shouldManageUnderlyingNetworksExplicitly()) {
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
            }
        }
        linkProperties?.let { updateUnderlyingDnsLocked(it) }
        return closeStaleOnSwitch && previous != null && switched
    }

    private fun updateUnderlyingDnsLocked(linkProperties: LinkProperties) {
        val dnsList = sanitizeUnderlyingDnsServers(
            rawAddresses = linkProperties.dnsServers.mapNotNull { it.hostAddress },
            ipv6Enabled = activeIpv6Enabled
        )
        if (shouldNotifyDnsUpdate(lastNotifiedDnsServers, dnsList)) {
            lastNotifiedDnsServers = dnsList
            MihomoCoreManager.notifyDnsChanged(dnsList)
        }
    }

    private fun unregisterUnderlyingNetworkCallback(
        clearGlobalState: Boolean = isServiceInstanceActive(serviceInstanceId, activeServiceInstanceId)
    ) {
        val cb = synchronized(networkCallbackLock) {
            if (clearGlobalState) {
                activeNetworkCallbackToken.incrementAndGet()
                currentUnderlyingNetwork = null
                lastNotifiedDnsServers = emptyList()
            }
            val existing = networkCallback
            networkCallback = null
            existing
        } ?: return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun registerPowerStateReceiver() {
        if (powerStateReceiver != null) return
        val pm = getSystemService(PowerManager::class.java)
        isScreenInteractiveFlow.value = pm?.isInteractive ?: true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenInteractiveFlow.value = false
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenInteractiveFlow.value = true
                        val isIdle = getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
                        if (!isIdle && _serviceState.value == ConnectionStatus.Connected) {
                            MihomoCoreManager.suspendCore(false)
                        }
                    }
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        syncCoreSuspendWithPowerManager()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            powerStateReceiver = receiver
        }.onFailure { e ->
            Log.w(TAG, "registerPowerStateReceiver failed: ${e.message}")
        }
    }

    private fun unregisterPowerStateReceiver() {
        val receiver = powerStateReceiver ?: return
        powerStateReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private fun syncCoreSuspendWithPowerManager() {
        val isIdle = getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
        val shouldSuspend = shouldSuspendCoreForPowerState(
            isVpnConnected = _serviceState.value == ConnectionStatus.Connected,
            isDeviceIdleMode = isIdle
        )
        MihomoCoreManager.suspendCore(shouldSuspend)
    }

    private fun scheduleInstalledAppsSync(delayMs: Long = 0L) {
        synchronized(packageSyncLock) {
            packageSyncJob = schedulePackageSync(
                scope = serviceScope,
                previousJob = packageSyncJob,
                delayMs = delayMs
            ) {
                MihomoCoreManager.syncInstalledApps(applicationContext)
            }
        }
    }

    private fun registerPackageChangeReceiver() {
        if (packageChangeReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REMOVED) return
                scheduleInstalledAppsSync(delayMs = PACKAGE_CHANGE_SYNC_DEBOUNCE_MS)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            packageChangeReceiver = receiver
        }.onFailure { e ->
            Log.w(TAG, "registerPackageChangeReceiver failed: ${e.message}")
        }
    }

    private fun unregisterPackageChangeReceiver() {
        synchronized(packageSyncLock) {
            packageSyncJob?.cancel()
            packageSyncJob = null
        }
        val receiver = packageChangeReceiver ?: return
        packageChangeReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private suspend fun resolveActiveProfileConfig(context: Context): Pair<String?, File>? {
        val profiles = ProfileRepository.getInstance(context).loadProfiles()
        val selected = profiles.find { it.isSelected } ?: profiles.firstOrNull()
        if (selected != null) {
            val f = File(selected.filePath)
            if (f.exists() && f.length() > 0L) return selected.id to f
        }

        val activeConfig = File(File(context.filesDir, "clash"), "config.yaml")
        if (activeConfig.exists() && activeConfig.length() > 0L) {
            return null to activeConfig
        }

        val profilesDir = File(context.filesDir, "profiles")
        val fallbackFile = profilesDir.listFiles()?.firstOrNull { it.extension == "yaml" && it.length() > 0L }
        return fallbackFile?.let { null to it }
    }

    private fun applySavedSelectorsToCore(context: Context, profileId: String?, configFile: File) {
        try {
            val prefs = context.getSharedPreferences(PREFS_SELECTORS, Context.MODE_PRIVATE)
            val parsed = YamlProxyGroupParser.parseFile(
                file = configFile,
                readText = { runCatching { configFile.readText() }.getOrDefault("") }
            ) { groupName ->
                val scopedKey = YamlProxyGroupParser.scopedSelectorKey(profileId, groupName)
                prefs.getString(scopedKey, null) ?: if (scopedKey != groupName) {
                    prefs.getString(groupName, null)?.takeUnless {
                        it.equals("DIRECT", ignoreCase = true) || it.equals("REJECT", ignoreCase = true)
                    }
                } else {
                    null
                }
            }

            if (parsed.groups.isNotEmpty()) {
                for (group in parsed.groups) {
                    if (YamlProxyGroupParser.isManualSelectorType(group.type) && group.now.isNotBlank()) {
                        runCatching {
                            com.github.kr328.clash.core.bridge.Bridge.nativePatchSelector(group.name, group.now)
                        }
                    }
                }
                val globalTarget = YamlProxyGroupParser.resolveGlobalTarget(parsed.groups)
                if (!globalTarget.isNullOrBlank()) {
                    val patched = runCatching {
                        com.github.kr328.clash.core.bridge.Bridge.nativePatchSelector(
                            YamlProxyGroupParser.GLOBAL_GROUP_NAME,
                            globalTarget
                        )
                    }.getOrDefault(false)
                    if (!patched) {
                        val primaryName = YamlProxyGroupParser.selectPrimaryGroup(parsed.groups)?.name
                        if (!primaryName.isNullOrBlank() && primaryName != globalTarget) {
                            runCatching {
                                com.github.kr328.clash.core.bridge.Bridge.nativePatchSelector(
                                    YamlProxyGroupParser.GLOBAL_GROUP_NAME,
                                    primaryName
                                )
                            }
                        }
                    }
                }
                return
            }

            // Fallback for configs without parseable groups (e.g. proxy-providers-only YAML)
            for ((key, nodeNameObj) in prefs.all) {
                val nodeName = nodeNameObj as? String ?: continue
                if (key.isNullOrBlank() || nodeName.isBlank()) continue
                val groupName = when {
                    !profileId.isNullOrBlank() && key.startsWith("profile:$profileId:") ->
                        key.removePrefix("profile:$profileId:")
                    !key.startsWith("profile:") -> key
                    else -> continue
                }
                runCatching {
                    com.github.kr328.clash.core.bridge.Bridge.nativePatchSelector(groupName, nodeName)
                }
            }
        } catch (_: Exception) {}
    }

    private fun persistTotalTraffic(forceFlush: Boolean, lastPersistElapsedMs: Long): Long {
        val now = SystemClock.elapsedRealtime()
        if (!shouldPersistTraffic(trafficPersistDirty, now - lastPersistElapsedMs, forceFlush)) {
            return lastPersistElapsedMs
        }
        val snapshot = _totalTraffic.value
        val prefs = applicationContext.getSharedPreferences(PREFS_TRAFFIC, Context.MODE_PRIVATE)
        prefs.edit {
            putLong("total_up", snapshot.up)
            putLong("total_down", snapshot.down)
        }
        trafficPersistDirty = false
        return now
    }

    private fun syncTrafficSnapshot(
        includeInstantSpeed: Boolean,
        forceFlush: Boolean,
        lastPersistElapsedMs: Long
    ): Long {
        if (connectedAtRealtime > 0L) {
            val elapsedSec = ((SystemClock.elapsedRealtime() - connectedAtRealtime) / 1000L).coerceAtLeast(0L)
            _connectedDurationSeconds.value = elapsedSec
        }

        val (realUp, realDown) = if (includeInstantSpeed) {
            MihomoCoreManager.queryTraffic()
        } else {
            0L to 0L
        }
        val (coreTotalUp, coreTotalDown) = MihomoCoreManager.queryTotalTraffic()
        val stats = TrafficStats(up = realUp, down = realDown)
        if (includeInstantSpeed) {
            _currentSpeed.value = stats
        }

        if (coreTotalUp < sessionBaselineUp) sessionBaselineUp = 0L
        if (coreTotalDown < sessionBaselineDown) sessionBaselineDown = 0L

        val prevSession = _sessionTraffic.value
        val coreSessionUp = (coreTotalUp - sessionBaselineUp).coerceAtLeast(0L)
        val coreSessionDown = (coreTotalDown - sessionBaselineDown).coerceAtLeast(0L)
        val newSessionUp = maxOf(prevSession.up + realUp, coreSessionUp)
        val newSessionDown = maxOf(prevSession.down + realDown, coreSessionDown)
        val deltaUp = (newSessionUp - prevSession.up).coerceAtLeast(0L)
        val deltaDown = (newSessionDown - prevSession.down).coerceAtLeast(0L)

        _sessionTraffic.value = TrafficStats(up = newSessionUp, down = newSessionDown)

        var updatedPersistElapsed = lastPersistElapsedMs
        if (deltaUp > 0L || deltaDown > 0L) {
            _totalTraffic.update { oldTotal ->
                TrafficStats(
                    up = maxOf(oldTotal.up + deltaUp, newSessionUp),
                    down = maxOf(oldTotal.down + deltaDown, newSessionDown)
                )
            }
            trafficPersistDirty = true
        }

        if (trafficPersistDirty) {
            updatedPersistElapsed = persistTotalTraffic(
                forceFlush = forceFlush,
                lastPersistElapsedMs = updatedPersistElapsed
            )
        }

        if (includeInstantSpeed) {
            _speedHistory.update { old ->
                (old.drop(1) + stats).takeLast(25)
            }
        }
        return updatedPersistElapsed
    }

    private fun startTrafficAndDurationTicker() {
        tickerJob?.cancel()
        val hasTrafficUiSubscribers = combine(
            _currentSpeed.subscriptionCount,
            _sessionTraffic.subscriptionCount,
            _totalTraffic.subscriptionCount,
            _connectedDurationSeconds.subscriptionCount,
            _speedHistory.subscriptionCount
        ) { counts ->
            counts.any { it > 0 }
        }.distinctUntilChanged()

        tickerJob = serviceScope.launch {
            var lastPersistElapsed = SystemClock.elapsedRealtime()
            combine(
                _serviceState,
                isScreenInteractiveFlow,
                hasTrafficUiSubscribers
            ) { state, screenInteractive, hasSubscribers ->
                shouldPollTraffic(state, screenInteractive, hasSubscribers)
            }.distinctUntilChanged().collectLatest { shouldPoll ->
                if (!shouldPoll) {
                    if (_serviceState.value == ConnectionStatus.Connected) {
                        lastPersistElapsed = syncTrafficSnapshot(
                            includeInstantSpeed = false,
                            forceFlush = true,
                            lastPersistElapsedMs = lastPersistElapsed
                        )
                    }
                    return@collectLatest
                }

                lastPersistElapsed = syncTrafficSnapshot(
                    includeInstantSpeed = false,
                    forceFlush = false,
                    lastPersistElapsedMs = lastPersistElapsed
                )
                while (isActive && _serviceState.value == ConnectionStatus.Connected) {
                    delay(1000)
                    if (_serviceState.value != ConnectionStatus.Connected) break
                    lastPersistElapsed = syncTrafficSnapshot(
                        includeInstantSpeed = true,
                        forceFlush = false,
                        lastPersistElapsedMs = lastPersistElapsed
                    )
                }
            }
        }
    }

    private fun teardownVpnLocked(
        stopServiceAfter: Boolean,
        targetState: ConnectionStatus = ConnectionStatus.Disconnected,
        stopStartId: Int? = null,
        ownerToken: Long? = null
    ) {
        val isCurrentActiveInstance = isServiceInstanceActive(serviceInstanceId, activeServiceInstanceId)
        tickerJob?.cancel()
        tickerJob = null
        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN

        if (isCurrentActiveInstance && (_isRunning.value || hadActiveTun)) {
            syncTrafficSnapshot(
                includeInstantSpeed = false,
                forceFlush = true,
                lastPersistElapsedMs = 0L
            )
        } else {
            persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
        }
        unregisterUnderlyingNetworkCallback(clearGlobalState = isCurrentActiveInstance)
        unregisterPackageChangeReceiver()
        unregisterPowerStateReceiver()

        if (isCurrentActiveInstance) {
            MihomoCoreManager.suspendCore(false)
            if (targetState == ConnectionStatus.Disconnected) {
                _appliedRouteSnapshot.value = null
            }
            updateServiceState(targetState)
            val zero = TrafficStats(0, 0)
            _currentSpeed.value = zero
            _connectedDurationSeconds.value = 0L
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

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ClashFlux VPN 服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示当前代理连接状态与流量"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun updateForegroundNotification(title: String, content: String) {
        val manager = getSystemService(NotificationManager::class.java)
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(title, content)) }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClashVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ClashFlux: $title")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开连接", stopIntent)
            .setOngoing(true)
            .build()
    }

    override fun onRevoke() {
        _lastError.value = REVOKED_PERMISSION_ERROR
        enqueueStop(stopStartId = latestStartId)
    }

    override fun onDestroy() {
        isForegroundPromoted = false
        val isCurrentActiveInstance = isServiceInstanceActive(serviceInstanceId, activeServiceInstanceId)
        val pendingJob = transitionJob
        pendingJob?.cancel()
        tickerJob?.cancel()
        tickerJob = null

        val tokenToStop = activeTunSessionToken
        activeTunSessionToken = MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val hadActiveTun = tokenToStop != MihomoCoreManager.INVALID_TUN_SESSION_TOKEN
        val lingeringInterface = vpnInterface
        vpnInterface = null

        if (isCurrentActiveInstance && (_isRunning.value || hadActiveTun)) {
            syncTrafficSnapshot(
                includeInstantSpeed = false,
                forceFlush = true,
                lastPersistElapsedMs = 0L
            )
        } else {
            persistTotalTraffic(forceFlush = true, lastPersistElapsedMs = 0L)
        }

        unregisterUnderlyingNetworkCallback(clearGlobalState = isCurrentActiveInstance)
        unregisterPackageChangeReceiver()
        unregisterPowerStateReceiver()

        if (isCurrentActiveInstance) {
            hasActiveServiceInstance = false
            MihomoCoreManager.suspendCore(false)
            _appliedRouteSnapshot.value = null
            updateServiceState(ConnectionStatus.Disconnected)
            _currentSpeed.value = TrafficStats(0, 0)
            _connectedDurationSeconds.value = 0L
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
