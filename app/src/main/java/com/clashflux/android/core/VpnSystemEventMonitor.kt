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

/**
 * 系统电源/Doze 状态与应用安装变更广播监听组件，负责按需挂起/恢复内核以及防抖同步已安装应用 UID 映射。
 */
internal class VpnSystemEventMonitor(
    private val contextProvider: () -> Context,
    private val serviceScope: CoroutineScope
) {

    private val _isScreenInteractiveFlow = MutableStateFlow(true)
    val isScreenInteractiveFlow: StateFlow<Boolean> = _isScreenInteractiveFlow.asStateFlow()

    private val packageSyncLock = Any()
    private var packageSyncJob: Job? = null
    private var packageChangeReceiver: BroadcastReceiver? = null
    private var powerStateReceiver: BroadcastReceiver? = null

    fun initScreenInteractiveState() {
        _isScreenInteractiveFlow.value =
            contextProvider().getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }

    fun registerPowerStateReceiver() {
        if (powerStateReceiver != null) return
        val context = contextProvider()
        val pm = context.getSystemService(PowerManager::class.java)
        _isScreenInteractiveFlow.value = pm?.isInteractive ?: true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(recvContext: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        _isScreenInteractiveFlow.value = false
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        _isScreenInteractiveFlow.value = true
                        val isIdle = context.getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
                        if (!isIdle && VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected) {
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
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            powerStateReceiver = receiver
        }.onFailure { e ->
            Log.w(TAG, "registerPowerStateReceiver failed: ${e.message}")
        }
    }

    fun unregisterPowerStateReceiver() {
        val receiver = powerStateReceiver ?: return
        powerStateReceiver = null
        runCatching { contextProvider().unregisterReceiver(receiver) }
    }

    fun syncCoreSuspendWithPowerManager() {
        val isIdle = contextProvider().getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false
        val shouldSuspend = shouldSuspendCoreForPowerState(
            isVpnConnected = VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected,
            isDeviceIdleMode = isIdle
        )
        MihomoCoreManager.suspendCore(shouldSuspend)
    }

    fun scheduleInstalledAppsSync(delayMs: Long = 0L) {
        synchronized(packageSyncLock) {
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
        if (packageChangeReceiver != null) return
        val context = contextProvider()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(recvContext: Context?, intent: Intent?) {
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
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            packageChangeReceiver = receiver
        }.onFailure { e ->
            Log.w(TAG, "registerPackageChangeReceiver failed: ${e.message}")
        }
    }

    fun unregisterPackageChangeReceiver() {
        synchronized(packageSyncLock) {
            packageSyncJob?.cancel()
            packageSyncJob = null
        }
        val receiver = packageChangeReceiver ?: return
        packageChangeReceiver = null
        runCatching { contextProvider().unregisterReceiver(receiver) }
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
