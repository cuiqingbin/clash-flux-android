package com.clashflux.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal interface SystemEventPlatform {
    fun isInteractive(): Boolean

    fun isDeviceIdleMode(): Boolean

    fun registerPowerReceiver(onAction: (String?) -> Unit): () -> Unit

    fun registerPackageReceiver(
        onPackageBroadcast: (action: String?, isReplacing: Boolean) -> Unit,
    ): () -> Unit
}

private class CallbackSystemEventPlatform(
    private val readScreenInteractive: () -> Boolean,
    private val readDeviceIdleMode: () -> Boolean,
    private val registerPower: (BroadcastReceiver) -> Unit,
    private val registerPackage: (BroadcastReceiver) -> Unit,
    private val unregister: (BroadcastReceiver) -> Unit,
) : SystemEventPlatform {
    override fun isInteractive(): Boolean = readScreenInteractive()

    override fun isDeviceIdleMode(): Boolean = readDeviceIdleMode()

    override fun registerPowerReceiver(onAction: (String?) -> Unit): () -> Unit {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    recvContext: Context?,
                    intent: Intent?,
                ) {
                    onAction(intent?.action)
                }
            }
        registerPower(receiver)
        return { unregister(receiver) }
    }

    override fun registerPackageReceiver(
        onPackageBroadcast: (action: String?, isReplacing: Boolean) -> Unit,
    ): () -> Unit {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    recvContext: Context?,
                    intent: Intent?,
                ) {
                    val isReplacing = intent?.getBooleanExtra(Intent.EXTRA_REPLACING, false) == true
                    onPackageBroadcast(intent?.action, isReplacing)
                }
            }
        registerPackage(receiver)
        return { unregister(receiver) }
    }
}

/**
 * 系统电源/Doze 状态与应用安装变更广播监听组件，负责按需挂起/恢复内核以及防抖同步已安装应用 UID 映射。
 */
internal class VpnSystemEventMonitor internal constructor(
    private val serviceScope: CoroutineScope,
    private val platform: SystemEventPlatform,
    private val suspendCore: (Boolean) -> Unit = { suspend -> MihomoCoreManager.suspendCore(suspend) },
    private val syncInstalledApps: () -> Unit = {},
    private val logWarning: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    internal constructor(
        contextProvider: () -> Context,
        serviceScope: CoroutineScope,
        readScreenInteractive: () -> Boolean = {
            resolveAppContext(contextProvider).getSystemService(PowerManager::class.java)?.isInteractive ?: true
        },
        readDeviceIdleMode: () -> Boolean = {
            resolveAppContext(contextProvider).getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
        },
        suspendCore: (Boolean) -> Unit = { suspend ->
            MihomoCoreManager.suspendCore(suspend)
        },
        registerPowerReceiver: (BroadcastReceiver) -> Unit = { receiver ->
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                }
            ContextCompat.registerReceiver(
                resolveAppContext(contextProvider),
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        },
        registerPackageReceiver: (BroadcastReceiver) -> Unit = { receiver ->
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addDataScheme("package")
                }
            ContextCompat.registerReceiver(
                resolveAppContext(contextProvider),
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        },
        unregisterReceiver: (BroadcastReceiver) -> Unit = { receiver ->
            resolveAppContext(contextProvider).unregisterReceiver(receiver)
        },
        syncInstalledApps: () -> Unit = {
            MihomoCoreManager.syncInstalledApps(resolveAppContext(contextProvider))
        },
        logWarning: (String) -> Unit = { message -> Log.w(TAG, message) },
    ) : this(
        serviceScope = serviceScope,
        platform =
            CallbackSystemEventPlatform(
                readScreenInteractive = readScreenInteractive,
                readDeviceIdleMode = readDeviceIdleMode,
                registerPower = registerPowerReceiver,
                registerPackage = registerPackageReceiver,
                unregister = unregisterReceiver,
            ),
        suspendCore = suspendCore,
        syncInstalledApps = syncInstalledApps,
        logWarning = logWarning,
    )

    private val _isScreenInteractiveFlow = MutableStateFlow(true)
    val isScreenInteractiveFlow: StateFlow<Boolean> = _isScreenInteractiveFlow.asStateFlow()

    private val stateLock = Any()
    private val powerSyncSeq = AtomicLong(0L)
    private var closed: Boolean = false
    private var packageSyncJob: Job? = null
    private var powerSyncJob: Job? = null
    private var packageChangeUnregister: (() -> Unit)? = null
    private var powerStateUnregister: (() -> Unit)? = null

    fun initScreenInteractiveState() {
        _isScreenInteractiveFlow.value = platform.isInteractive()
    }

    fun registerPowerStateReceiver() {
        synchronized(stateLock) {
            if (closed || powerStateUnregister != null) return
        }
        _isScreenInteractiveFlow.value = platform.isInteractive()
        runCatching {
            val unregisterHandle =
                platform.registerPowerReceiver { action ->
                    onPowerStateAction(action)
                }
            val shouldUnregister =
                synchronized(stateLock) {
                    if (closed || powerStateUnregister != null) {
                        true
                    } else {
                        powerStateUnregister = unregisterHandle
                        false
                    }
                }
            if (shouldUnregister) {
                runCatching { unregisterHandle() }
            }
        }.onFailure { e ->
            logWarning("registerPowerStateReceiver failed: ${e.message}")
        }
    }

    internal fun onPowerStateAction(action: String?) {
        when (action) {
            Intent.ACTION_SCREEN_OFF -> {
                _isScreenInteractiveFlow.value = false
            }

            Intent.ACTION_SCREEN_ON -> {
                _isScreenInteractiveFlow.value = true
                schedulePowerStateSync(onlyWhenConnected = true)
            }

            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                schedulePowerStateSync(onlyWhenConnected = false)
            }
        }
    }

    private fun schedulePowerStateSync(onlyWhenConnected: Boolean) {
        synchronized(stateLock) {
            if (closed) return
            val seq = powerSyncSeq.incrementAndGet()
            powerSyncJob?.cancel()
            powerSyncJob =
                serviceScope.launch {
                    if (closed || seq != powerSyncSeq.get()) return@launch
                    val isConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected
                    if (onlyWhenConnected && !isConnected) return@launch
                    val isIdle = runCatching { platform.isDeviceIdleMode() }.getOrDefault(false)
                    if (closed || seq != powerSyncSeq.get()) return@launch
                    val shouldSuspend =
                        shouldSuspendCoreForPowerState(
                            isVpnConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected,
                            isDeviceIdleMode = isIdle,
                        )
                    suspendCore(shouldSuspend)
                }
        }
    }

    fun unregisterPowerStateReceiver() {
        val unregisterHandle =
            synchronized(stateLock) {
                powerSyncSeq.incrementAndGet()
                powerSyncJob?.cancel()
                powerSyncJob = null
                val existing = powerStateUnregister
                powerStateUnregister = null
                existing
            } ?: return
        runCatching { unregisterHandle() }
    }

    fun syncCoreSuspendWithPowerManager() {
        val isIdle = runCatching { platform.isDeviceIdleMode() }.getOrDefault(false)
        val shouldSuspend =
            shouldSuspendCoreForPowerState(
                isVpnConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected,
                isDeviceIdleMode = isIdle,
            )
        suspendCore(shouldSuspend)
    }

    fun scheduleInstalledAppsSync(delayMs: Long = 0L) {
        synchronized(stateLock) {
            if (closed) return
            packageSyncJob =
                schedulePackageSync(
                    scope = serviceScope,
                    previousJob = packageSyncJob,
                    delayMs = delayMs,
                ) {
                    syncInstalledApps()
                }
        }
    }

    internal fun onPackageBroadcast(
        action: String?,
        isReplacing: Boolean,
    ) {
        if (!shouldSyncPackagesForBroadcast(action, isReplacing)) return
        scheduleInstalledAppsSync(delayMs = PACKAGE_CHANGE_SYNC_DEBOUNCE_MS)
    }

    fun registerPackageChangeReceiver() {
        synchronized(stateLock) {
            if (closed || packageChangeUnregister != null) return
        }
        runCatching {
            val unregisterHandle =
                platform.registerPackageReceiver { action, isReplacing ->
                    onPackageBroadcast(action, isReplacing)
                }
            val shouldUnregister =
                synchronized(stateLock) {
                    if (closed || packageChangeUnregister != null) {
                        true
                    } else {
                        packageChangeUnregister = unregisterHandle
                        false
                    }
                }
            if (shouldUnregister) {
                runCatching { unregisterHandle() }
            }
        }.onFailure { e ->
            logWarning("registerPackageChangeReceiver failed: ${e.message}")
        }
    }

    fun unregisterPackageChangeReceiver() {
        val unregisterHandle =
            synchronized(stateLock) {
                packageSyncJob?.cancel()
                packageSyncJob = null
                val existing = packageChangeUnregister
                packageChangeUnregister = null
                existing
            } ?: return
        runCatching { unregisterHandle() }
    }

    fun close() {
        val (pkgUnregister, pwrUnregister) =
            synchronized(stateLock) {
                closed = true
                powerSyncSeq.incrementAndGet()
                powerSyncJob?.cancel()
                powerSyncJob = null
                packageSyncJob?.cancel()
                packageSyncJob = null
                val pkg = packageChangeUnregister
                packageChangeUnregister = null
                val pwr = powerStateUnregister
                powerStateUnregister = null
                pkg to pwr
            }
        if (pkgUnregister != null) {
            runCatching { pkgUnregister() }
        }
        if (pwrUnregister != null) {
            runCatching { pwrUnregister() }
        }
    }

    companion object {
        private const val TAG = "ClashVpnService"
        internal const val PACKAGE_CHANGE_SYNC_DEBOUNCE_MS = 2_000L

        internal fun resolveAppContext(contextProvider: () -> Context): Context {
            val context = contextProvider()
            return context.applicationContext ?: context
        }

        internal fun shouldSuspendCoreForPowerState(
            isVpnConnected: Boolean,
            isDeviceIdleMode: Boolean,
        ): Boolean = isVpnConnected && isDeviceIdleMode

        internal fun shouldSyncPackagesForBroadcast(
            action: String?,
            isReplacing: Boolean,
        ): Boolean {
            if (isReplacing) return false
            return action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REMOVED
        }

        internal fun schedulePackageSync(
            scope: CoroutineScope,
            previousJob: Job?,
            delayMs: Long = 0L,
            onSync: () -> Unit,
        ): Job {
            previousJob?.cancel()
            return scope.launch {
                if (delayMs > 0L) {
                    delay(delayMs)
                }
                onSync()
            }
        }
    }
}
