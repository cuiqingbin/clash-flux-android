package com.clashflux.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.clashflux.android.model.ConnectionStatus
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 系统电源/Doze 状态与应用安装变更广播监听组件，负责按需挂起/恢复内核以及防抖同步已安装应用 UID 映射。
 */
internal class VpnSystemEventMonitor(
    private val contextProvider: () -> Context,
    private val serviceScope: CoroutineScope,
    private val readScreenInteractive: () -> Boolean = {
        contextProvider().getSystemService(PowerManager::class.java)?.isInteractive ?: true
    },
    private val readDeviceIdleMode: () -> Boolean = {
        contextProvider().getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
    },
    private val suspendCore: (Boolean) -> Unit = { suspend ->
        MihomoCoreManager.suspendCore(suspend)
    },
    private val registerPowerReceiver: (BroadcastReceiver) -> Unit = { receiver ->
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(contextProvider(), receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    },
    private val registerPackageReceiver: (BroadcastReceiver) -> Unit = { receiver ->
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(contextProvider(), receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    },
    private val unregisterReceiver: (BroadcastReceiver) -> Unit = { receiver ->
        contextProvider().unregisterReceiver(receiver)
    }
) {

    private val _isScreenInteractiveFlow = MutableStateFlow(true)
    val isScreenInteractiveFlow: StateFlow<Boolean> = _isScreenInteractiveFlow.asStateFlow()

    private val stateLock = Any()
    private val powerSyncSeq = AtomicLong(0L)
    private var closed: Boolean = false
    private var packageSyncJob: Job? = null
    private var powerSyncJob: Job? = null
    private var packageChangeReceiver: BroadcastReceiver? = null
    private var powerStateReceiver: BroadcastReceiver? = null

    fun initScreenInteractiveState() {
        _isScreenInteractiveFlow.value = readScreenInteractive()
    }

    fun registerPowerStateReceiver() {
        synchronized(stateLock) {
            if (closed || powerStateReceiver != null) return
        }
        _isScreenInteractiveFlow.value = readScreenInteractive()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(recvContext: Context?, intent: Intent?) {
                onPowerStateAction(intent?.action)
            }
        }
        runCatching {
            registerPowerReceiver(receiver)
            val shouldUnregister = synchronized(stateLock) {
                if (closed || powerStateReceiver != null) {
                    true
                } else {
                    powerStateReceiver = receiver
                    false
                }
            }
            if (shouldUnregister) {
                runCatching { unregisterReceiver(receiver) }
            }
        }.onFailure { e ->
            Log.w(TAG, "registerPowerStateReceiver failed: ${e.message}")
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
            powerSyncJob = serviceScope.launch {
                if (closed || seq != powerSyncSeq.get()) return@launch
                val isConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected
                if (onlyWhenConnected && !isConnected) return@launch
                val isIdle = runCatching { readDeviceIdleMode() }.getOrDefault(false)
                if (closed || seq != powerSyncSeq.get()) return@launch
                val shouldSuspend = shouldSuspendCoreForPowerState(
                    isVpnConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected,
                    isDeviceIdleMode = isIdle
                )
                suspendCore(shouldSuspend)
            }
        }
    }

    fun unregisterPowerStateReceiver() {
        val receiver = synchronized(stateLock) {
            powerSyncSeq.incrementAndGet()
            powerSyncJob?.cancel()
            powerSyncJob = null
            val existing = powerStateReceiver
            powerStateReceiver = null
            existing
        } ?: return
        runCatching { unregisterReceiver(receiver) }
    }

    fun syncCoreSuspendWithPowerManager() {
        val isIdle = runCatching { readDeviceIdleMode() }.getOrDefault(false)
        val shouldSuspend = shouldSuspendCoreForPowerState(
            isVpnConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected,
            isDeviceIdleMode = isIdle
        )
        suspendCore(shouldSuspend)
    }

    fun scheduleInstalledAppsSync(delayMs: Long = 0L) {
        synchronized(stateLock) {
            if (closed) return
            packageSyncJob = schedulePackageSync(
                scope = serviceScope,
                previousJob = packageSyncJob,
                delayMs = delayMs
            ) {
                MihomoCoreManager.syncInstalledApps(contextProvider().applicationContext)
            }
        }
    }

    fun registerPackageChangeReceiver() {
        synchronized(stateLock) {
            if (closed || packageChangeReceiver != null) return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(recvContext: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REMOVED) return
                scheduleInstalledAppsSync(delayMs = PACKAGE_CHANGE_SYNC_DEBOUNCE_MS)
            }
        }
        runCatching {
            registerPackageReceiver(receiver)
            val shouldUnregister = synchronized(stateLock) {
                if (closed || packageChangeReceiver != null) {
                    true
                } else {
                    packageChangeReceiver = receiver
                    false
                }
            }
            if (shouldUnregister) {
                runCatching { unregisterReceiver(receiver) }
            }
        }.onFailure { e ->
            Log.w(TAG, "registerPackageChangeReceiver failed: ${e.message}")
        }
    }

    fun unregisterPackageChangeReceiver() {
        val receiver = synchronized(stateLock) {
            packageSyncJob?.cancel()
            packageSyncJob = null
            val existing = packageChangeReceiver
            packageChangeReceiver = null
            existing
        } ?: return
        runCatching { unregisterReceiver(receiver) }
    }

    fun close() {
        val (pkgReceiver, pwrReceiver) = synchronized(stateLock) {
            closed = true
            powerSyncSeq.incrementAndGet()
            powerSyncJob?.cancel()
            powerSyncJob = null
            packageSyncJob?.cancel()
            packageSyncJob = null
            val pkg = packageChangeReceiver
            packageChangeReceiver = null
            val pwr = powerStateReceiver
            powerStateReceiver = null
            pkg to pwr
        }
        if (pkgReceiver != null) {
            runCatching { unregisterReceiver(pkgReceiver) }
        }
        if (pwrReceiver != null) {
            runCatching { unregisterReceiver(pwrReceiver) }
        }
    }

    companion object {
        private const val TAG = "ClashVpnService"
        internal const val PACKAGE_CHANGE_SYNC_DEBOUNCE_MS = 2_000L

        internal fun shouldSuspendCoreForPowerState(
            isVpnConnected: Boolean,
            isDeviceIdleMode: Boolean
        ): Boolean = isVpnConnected && isDeviceIdleMode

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
    }
}
