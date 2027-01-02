package com.clashflux.android.core

import com.clashflux.android.model.TrafficStats

internal data class TrafficSnapshotComputation(
    val nextBaselineUp: Long,
    val nextBaselineDown: Long,
    val nextSessionTraffic: TrafficStats,
    val nextTotalTraffic: TrafficStats,
    val trafficChanged: Boolean,
    val nextSpeedHistory: List<TrafficStats>,
)

/**
 * [ClashVpnService.syncTrafficSnapshot] 的纯计算逻辑：处理 Mihomo 内核计数器重置
 *（`coreTotal < baseline`）、会话与累计流量单调递增，以及 25 点速率历史队列维护。
 */
internal fun computeTrafficSnapshotUpdate(
    prevSession: TrafficStats,
    prevTotal: TrafficStats,
    prevSpeedHistory: List<TrafficStats>,
    baselineUp: Long,
    baselineDown: Long,
    instantSpeed: TrafficStats,
    includeInstantSpeed: Boolean,
    coreTotalUp: Long,
    coreTotalDown: Long,
): TrafficSnapshotComputation {
    val effectiveBaselineUp = if (coreTotalUp < baselineUp) 0L else baselineUp
    val effectiveBaselineDown = if (coreTotalDown < baselineDown) 0L else baselineDown

    val realUp = if (includeInstantSpeed) instantSpeed.up else 0L
    val realDown = if (includeInstantSpeed) instantSpeed.down else 0L

    val coreSessionUp = (coreTotalUp - effectiveBaselineUp).coerceAtLeast(0L)
    val coreSessionDown = (coreTotalDown - effectiveBaselineDown).coerceAtLeast(0L)
    val newSessionUp = maxOf(prevSession.up + realUp, coreSessionUp)
    val newSessionDown = maxOf(prevSession.down + realDown, coreSessionDown)
    val deltaUp = (newSessionUp - prevSession.up).coerceAtLeast(0L)
    val deltaDown = (newSessionDown - prevSession.down).coerceAtLeast(0L)

    val trafficChanged = deltaUp > 0L || deltaDown > 0L
    val nextTotal =
        if (trafficChanged) {
            TrafficStats(
                up = maxOf(prevTotal.up + deltaUp, newSessionUp),
                down = maxOf(prevTotal.down + deltaDown, newSessionDown),
            )
        } else {
            prevTotal
        }

    val nextHistory =
        if (includeInstantSpeed) {
            (prevSpeedHistory.drop(1) + instantSpeed).takeLast(25)
        } else {
            prevSpeedHistory
        }

    return TrafficSnapshotComputation(
        nextBaselineUp = effectiveBaselineUp,
        nextBaselineDown = effectiveBaselineDown,
        nextSessionTraffic = TrafficStats(up = newSessionUp, down = newSessionDown),
        nextTotalTraffic = nextTotal,
        trafficChanged = trafficChanged,
        nextSpeedHistory = nextHistory,
    )
}
