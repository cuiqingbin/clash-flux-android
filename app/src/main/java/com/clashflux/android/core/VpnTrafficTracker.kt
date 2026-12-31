package com.clashflux.android.core

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * VPN 流量采样、连接时长更新与累计流量节流持久化协作组件。
 */
internal class VpnTrafficTracker(
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val queryTraffic: () -> Pair<Long, Long> = { MihomoCoreManager.queryTraffic() },
    private val queryTotalTraffic: () -> Pair<Long, Long> = { MihomoCoreManager.queryTotalTraffic() },
    private val persistTraffic: (TrafficStats) -> Unit,
) {
    constructor(appContextProvider: () -> Context) : this(
        persistTraffic = { snapshot ->
            val prefs =
                appContextProvider().getSharedPreferences(
                    VpnServiceStateBus.PREFS_TRAFFIC,
                    Context.MODE_PRIVATE,
                )
            prefs.edit {
                putLong("total_up", snapshot.up)
                putLong("total_down", snapshot.down)
            }
        },
    )

    private val snapshotLock = Any()
    private var trafficPersistDirty: Boolean = false

    private val tickerLock = Any()
    private var closed: Boolean = false
    private var tickerJob: Job? = null

    fun persistTotalTraffic(
        forceFlush: Boolean,
        lastPersistElapsedMs: Long,
    ): Long =
        synchronized(snapshotLock) {
            val now = elapsedRealtimeMs()
            if (!shouldPersistTraffic(trafficPersistDirty, now - lastPersistElapsedMs, forceFlush)) {
                return@synchronized lastPersistElapsedMs
            }
            persistTraffic(VpnServiceStateBus.totalTraffic.value)
            trafficPersistDirty = false
            now
        }

    fun syncTrafficSnapshot(
        includeInstantSpeed: Boolean,
        forceFlush: Boolean,
        lastPersistElapsedMs: Long,
    ): Long =
        synchronized(snapshotLock) {
            val connectedAt = VpnServiceStateBus.connectedAtRealtime
            if (connectedAt > 0L) {
                val elapsedSec = ((elapsedRealtimeMs() - connectedAt) / 1000L).coerceAtLeast(0L)
                VpnServiceStateBus.updateConnectedDurationSeconds(elapsedSec)
            }

            val (realUp, realDown) =
                if (includeInstantSpeed) {
                    queryTraffic()
                } else {
                    0L to 0L
                }
            val (coreTotalUp, coreTotalDown) = queryTotalTraffic()
            val stats = TrafficStats(up = realUp, down = realDown)
            if (includeInstantSpeed) {
                VpnServiceStateBus.updateCurrentSpeed(stats)
            }

            val computed =
                computeTrafficSnapshotUpdate(
                    prevSession = VpnServiceStateBus.sessionTraffic.value,
                    prevTotal = VpnServiceStateBus.totalTraffic.value,
                    prevSpeedHistory = VpnServiceStateBus.speedHistory.value,
                    baselineUp = VpnServiceStateBus.sessionBaselineUp,
                    baselineDown = VpnServiceStateBus.sessionBaselineDown,
                    instantSpeed = stats,
                    includeInstantSpeed = includeInstantSpeed,
                    coreTotalUp = coreTotalUp,
                    coreTotalDown = coreTotalDown,
                )
            VpnServiceStateBus.updateSessionBaseline(computed.nextBaselineUp, computed.nextBaselineDown)
            VpnServiceStateBus.updateSessionTraffic(computed.nextSessionTraffic)

            var updatedPersistElapsed = lastPersistElapsedMs
            if (computed.trafficChanged) {
                VpnServiceStateBus.updateTotalTraffic(computed.nextTotalTraffic)
                trafficPersistDirty = true
            }

            if (trafficPersistDirty) {
                updatedPersistElapsed =
                    persistTotalTraffic(
                        forceFlush = forceFlush,
                        lastPersistElapsedMs = updatedPersistElapsed,
                    )
            }

            if (includeInstantSpeed) {
                VpnServiceStateBus.updateSpeedHistory(computed.nextSpeedHistory)
            }
            updatedPersistElapsed
        }

    fun startTicker(
        scope: CoroutineScope,
        isScreenInteractiveFlow: StateFlow<Boolean>,
        hasUiSubscribersFlow: Flow<Boolean> = VpnServiceStateBus.hasTrafficUiSubscribersFlow(),
        pollIntervalMs: Long = 1000L,
    ) {
        synchronized(tickerLock) {
            if (closed) return
            tickerJob?.cancel()
            tickerJob =
                scope.launch {
                    var lastPersistElapsed = elapsedRealtimeMs()
                    combine(
                        VpnServiceStateBus.serviceState,
                        isScreenInteractiveFlow,
                        hasUiSubscribersFlow,
                    ) { state, screenInteractive, hasSubscribers ->
                        shouldPollTraffic(state, screenInteractive, hasSubscribers)
                    }.distinctUntilChanged().collectLatest { shouldPoll ->
                        if (!shouldPoll) {
                            if (VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected) {
                                lastPersistElapsed =
                                    syncTrafficSnapshot(
                                        includeInstantSpeed = false,
                                        forceFlush = true,
                                        lastPersistElapsedMs = lastPersistElapsed,
                                    )
                            }
                            return@collectLatest
                        }

                        lastPersistElapsed =
                            syncTrafficSnapshot(
                                includeInstantSpeed = false,
                                forceFlush = false,
                                lastPersistElapsedMs = lastPersistElapsed,
                            )
                        while (isActive && VpnServiceStateBus.serviceState.value == ConnectionStatus.Connected) {
                            delay(pollIntervalMs)
                            if (VpnServiceStateBus.serviceState.value != ConnectionStatus.Connected) break
                            lastPersistElapsed =
                                syncTrafficSnapshot(
                                    includeInstantSpeed = true,
                                    forceFlush = false,
                                    lastPersistElapsedMs = lastPersistElapsed,
                                )
                        }
                    }
                }
        }
    }

    fun stopTicker() {
        synchronized(tickerLock) {
            tickerJob?.cancel()
            tickerJob = null
        }
    }

    fun close() {
        synchronized(tickerLock) {
            closed = true
            tickerJob?.cancel()
            tickerJob = null
        }
    }

    companion object {
        internal const val TRAFFIC_PERSIST_INTERVAL_MS = 20_000L

        internal fun shouldPollTraffic(
            state: ConnectionStatus,
            isScreenInteractive: Boolean,
            hasUiSubscribers: Boolean,
        ): Boolean = state == ConnectionStatus.Connected && isScreenInteractive && hasUiSubscribers

        internal fun shouldPersistTraffic(
            dirty: Boolean,
            elapsedSinceLastPersistMs: Long,
            forceFlush: Boolean,
            intervalMs: Long = TRAFFIC_PERSIST_INTERVAL_MS,
        ): Boolean = dirty && (forceFlush || elapsedSinceLastPersistMs >= intervalMs)
    }
}
