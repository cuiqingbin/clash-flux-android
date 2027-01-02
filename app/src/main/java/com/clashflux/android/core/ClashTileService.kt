package com.clashflux.android.core

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import com.clashflux.android.MainActivity
import com.clashflux.android.data.resolveActiveProfileConfig
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ClashTileService : TileService() {
    private val tileScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var stateCollectorJob: Job? = null

    @Volatile
    private var pendingStartCheckJob: Job? = null

    @Volatile
    private var optimisticStartWatchdogJob: Job? = null

    @Volatile
    private var isListening: Boolean = false

    companion object {
        private const val TAG = "ClashTileService"
        internal const val OPTIMISTIC_CONNECTING_TIMEOUT_MS = 5_000L

        internal fun canStartTileProfileCheck(
            state: ConnectionStatus,
            checkInFlight: Boolean,
        ): Boolean = state == ConnectionStatus.Disconnected && !checkInFlight

        internal fun dispatchTileClick(
            currentState: ConnectionStatus,
            checkInFlight: Boolean,
            hasVpnPermission: () -> Boolean,
            onCancelPendingCheck: () -> Unit,
            onSyncTileState: (ConnectionStatus) -> Unit,
            onStopVpn: () -> Unit,
            onOpenMainActivity: () -> Unit,
            onLaunchProfileCheck: () -> Unit,
            onPermissionCheckFailed: (Throwable) -> Unit = {},
        ) {
            when (currentState) {
                ConnectionStatus.Connected, ConnectionStatus.Connecting -> {
                    onCancelPendingCheck()
                    onSyncTileState(ConnectionStatus.Disconnecting)
                    onStopVpn()
                }

                ConnectionStatus.Disconnected -> {
                    if (!canStartTileProfileCheck(currentState, checkInFlight)) {
                        return
                    }
                    val hasPermission =
                        try {
                            hasVpnPermission()
                        } catch (e: Throwable) {
                            onSyncTileState(ConnectionStatus.Disconnected)
                            onPermissionCheckFailed(e)
                            return
                        }
                    if (!hasPermission) {
                        onOpenMainActivity()
                    } else {
                        onSyncTileState(ConnectionStatus.Connecting)
                        onLaunchProfileCheck()
                    }
                }

                ConnectionStatus.Disconnecting -> {
                    Unit
                }
            }
        }

        internal suspend fun executeTileProfileCheck(
            isListening: () -> Boolean,
            currentState: () -> ConnectionStatus,
            hasUsableProfile: suspend () -> Boolean,
            onStartVpn: suspend () -> Boolean,
            onRollbackToDisconnected: () -> Unit,
            onOpenMainActivity: () -> Unit,
            onStartAccepted: suspend () -> Unit = {},
        ) {
            try {
                val usable = hasUsableProfile()
                if (!currentCoroutineContext().isActive || currentState() != ConnectionStatus.Disconnected) {
                    return
                }
                if (usable) {
                    val started = onStartVpn()
                    if (started) {
                        if (currentCoroutineContext().isActive && currentState() == ConnectionStatus.Disconnected) {
                            onStartAccepted()
                        }
                    } else if (currentState() == ConnectionStatus.Disconnected) {
                        onRollbackToDisconnected()
                    }
                } else {
                    onRollbackToDisconnected()
                    if (isListening()) {
                        onOpenMainActivity()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                runCatching { Log.e(TAG, "Tile profile check failed", e) }
                if (currentState() == ConnectionStatus.Disconnected) {
                    onRollbackToDisconnected()
                }
            }
        }

        /**
         * 等待乐观连接状态得到服务侧确认；若收到异步失败信号或超时仍处于 Disconnected，则回滚磁贴状态。
         */
        internal suspend fun awaitOptimisticConnectingConfirmation(
            serviceState: StateFlow<ConnectionStatus>,
            tileSyncVersion: StateFlow<Long>,
            lastError: StateFlow<String?>,
            baselineSyncVersion: Long,
            timeoutMs: Long = OPTIMISTIC_CONNECTING_TIMEOUT_MS,
            onRollbackToDisconnected: () -> Unit,
        ) {
            val confirmation =
                withTimeoutOrNull(timeoutMs) {
                    combine(serviceState, tileSyncVersion, lastError) { state, syncVersion, error ->
                        Triple(state, syncVersion, error)
                    }.first { (state, syncVersion, error) ->
                        state != ConnectionStatus.Disconnected ||
                            syncVersion > baselineSyncVersion ||
                            error != null
                    }
                }
            if (confirmation == null) {
                if (serviceState.value == ConnectionStatus.Disconnected) {
                    onRollbackToDisconnected()
                }
                return
            }
            val (state, syncVersion, error) = confirmation
            if (state == ConnectionStatus.Disconnected && (syncVersion > baselineSyncVersion || error != null)) {
                onRollbackToDisconnected()
            }
        }

        fun requestTileUpdate(context: Context) {
            VpnServiceStateBus.notifyTileStateSync()
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ClashTileService::class.java),
                )
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        isListening = true
        if (pendingStartCheckJob?.isActive != true) {
            syncTileState(ClashVpnService.serviceState.value)
        }

        stateCollectorJob?.cancel()
        stateCollectorJob =
            tileScope.launch {
                combine(
                    ClashVpnService.serviceState,
                    ClashVpnService.tileSyncVersion,
                ) { _, _ ->
                    ClashVpnService.serviceState.value
                }.collect { status ->
                    if (status == ConnectionStatus.Disconnected && pendingStartCheckJob?.isActive == true) {
                        return@collect
                    }
                    syncTileState(status)
                }
            }
    }

    override fun onStopListening() {
        isListening = false
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        optimisticStartWatchdogJob?.cancel()
        optimisticStartWatchdogJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        dispatchTileClick(
            currentState = ClashVpnService.serviceState.value,
            checkInFlight = pendingStartCheckJob?.isActive == true,
            hasVpnPermission = { VpnService.prepare(applicationContext) == null },
            onCancelPendingCheck = {
                pendingStartCheckJob?.cancel()
                pendingStartCheckJob = null
                optimisticStartWatchdogJob?.cancel()
                optimisticStartWatchdogJob = null
            },
            onSyncTileState = { syncTileState(it) },
            onStopVpn = { ClashVpnService.stop(applicationContext) },
            onOpenMainActivity = { openMainActivity() },
            onLaunchProfileCheck = {
                optimisticStartWatchdogJob?.cancel()
                optimisticStartWatchdogJob = null
                val checkJob =
                    tileScope.launch(Dispatchers.IO) {
                        var baselineSyncVersion = ClashVpnService.tileSyncVersion.value
                        executeTileProfileCheck(
                            isListening = { isListening },
                            currentState = { ClashVpnService.serviceState.value },
                            hasUsableProfile = { resolveActiveProfileConfig(applicationContext) != null },
                            onStartVpn = {
                                withContext(Dispatchers.Main) {
                                    if (ClashVpnService.serviceState.value == ConnectionStatus.Disconnected) {
                                        baselineSyncVersion = ClashVpnService.tileSyncVersion.value
                                        ClashVpnService.startWithResult(applicationContext)
                                    } else {
                                        true
                                    }
                                }
                            },
                            onStartAccepted = {
                                withContext(Dispatchers.Main) {
                                    startOptimisticConnectingWatchdog(baselineSyncVersion)
                                }
                            },
                            onRollbackToDisconnected = {
                                tileScope.launch(Dispatchers.Main) {
                                    syncTileState(ConnectionStatus.Disconnected)
                                    if (!isListening) {
                                        requestTileUpdate(applicationContext)
                                    }
                                }
                            },
                            onOpenMainActivity = {
                                tileScope.launch(Dispatchers.Main) {
                                    if (isListening) {
                                        openMainActivity()
                                    }
                                }
                            },
                        )
                    }
                pendingStartCheckJob = checkJob
                checkJob.invokeOnCompletion {
                    if (pendingStartCheckJob === checkJob) {
                        pendingStartCheckJob = null
                    }
                }
            },
            onPermissionCheckFailed = { error ->
                runCatching { Log.e(TAG, "Failed to check VPN permission from tile", error) }
                runCatching {
                    Toast.makeText(applicationContext, "当前设备或系统策略不支持请求 VPN 权限", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    private fun startOptimisticConnectingWatchdog(baselineSyncVersion: Long) {
        optimisticStartWatchdogJob?.cancel()
        optimisticStartWatchdogJob = null
        if (!isListening || ClashVpnService.serviceState.value != ConnectionStatus.Disconnected) {
            return
        }
        val watchdogJob =
            tileScope.launch(Dispatchers.Main) {
                awaitOptimisticConnectingConfirmation(
                    serviceState = ClashVpnService.serviceState,
                    tileSyncVersion = ClashVpnService.tileSyncVersion,
                    lastError = ClashVpnService.lastError,
                    baselineSyncVersion = baselineSyncVersion,
                    onRollbackToDisconnected = {
                        syncTileState(ConnectionStatus.Disconnected)
                        if (!isListening) {
                            requestTileUpdate(applicationContext)
                        }
                    },
                )
            }
        optimisticStartWatchdogJob = watchdogJob
        watchdogJob.invokeOnCompletion {
            if (optimisticStartWatchdogJob === watchdogJob) {
                optimisticStartWatchdogJob = null
            }
        }
    }

    private fun openMainActivity() {
        val openIntent =
            Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent =
                PendingIntent.getActivity(
                    applicationContext,
                    0,
                    openIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityLegacy(openIntent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun syncTileState(status: ConnectionStatus) {
        val tile = qsTile ?: return
        tile.label = "ClashFlux"
        tile.state =
            when (status) {
                ConnectionStatus.Connected, ConnectionStatus.Connecting -> Tile.STATE_ACTIVE
                ConnectionStatus.Disconnected -> Tile.STATE_INACTIVE
                ConnectionStatus.Disconnecting -> Tile.STATE_UNAVAILABLE
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle =
                when (status) {
                    ConnectionStatus.Connected -> "代理已开启"
                    ConnectionStatus.Connecting -> "正在连接..."
                    ConnectionStatus.Disconnecting -> "正在断开..."
                    ConnectionStatus.Disconnected -> "点击开启"
                }
        }
        try {
            tile.updateTile()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        pendingStartCheckJob?.cancel()
        pendingStartCheckJob = null
        optimisticStartWatchdogJob?.cancel()
        optimisticStartWatchdogJob = null
        tileScope.cancel()
        super.onDestroy()
    }
}
