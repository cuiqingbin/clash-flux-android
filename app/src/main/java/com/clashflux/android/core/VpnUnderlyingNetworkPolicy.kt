package com.clashflux.android.core

import android.os.Build

/**
 * 底层物理网络候选判定、DNS 净化与副作用决策纯函数集合。
 */
internal object VpnUnderlyingNetworkPolicy {
    fun isCallbackGenerationActive(
        callbackToken: Long,
        currentToken: Long,
    ): Boolean = callbackToken == currentToken

    fun shouldNotifyDnsClearedOnLost(previousDns: List<String>): Boolean = previousDns.isNotEmpty()

    fun shouldQueryLinkPropertiesOnCapabilitiesChanged(
        currentHandle: Long?,
        callbackHandle: Long,
    ): Boolean = currentHandle == null || currentHandle != callbackHandle

    fun shouldBindNetworkOnLinkPropertiesChanged(
        hasInternet: Boolean,
        isNotVpn: Boolean,
    ): Boolean = hasInternet && isNotVpn

    /**
     * 净化物理网络 DNS 服务器并格式化为 `host:53`（IPv4）或 `[host]:53`（IPv6），
     * 以匹配 Mihomo `dns.UpdateSystemDNS` 所需的 `net.SplitHostPort` 格式。
     */
    fun sanitizeUnderlyingDnsServers(
        rawAddresses: List<String>,
        ipv6Enabled: Boolean,
    ): List<String> {
        val cleaned =
            rawAddresses
                .asSequence()
                .mapNotNull { normalizeDnsHost(it) }
                .filter { host ->
                    host.isNotEmpty() &&
                        !host.startsWith("172.19.") &&
                        !host.startsWith("fdfe:dcba:", ignoreCase = true) &&
                        !host.startsWith("fe80:", ignoreCase = true)
                }.distinct()
                .toList()
        val selected =
            if (ipv6Enabled) {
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
        val withoutBracketsOrPort =
            when {
                trimmed.startsWith("[") -> {
                    val closeIdx = trimmed.indexOf(']')
                    if (closeIdx <= 1) return null
                    trimmed.substring(1, closeIdx)
                }

                trimmed.count { it == ':' } == 1 -> {
                    trimmed.substringBefore(':')
                }

                else -> {
                    trimmed
                }
            }
        return withoutBracketsOrPort.substringBefore('%').trim().takeIf { it.isNotEmpty() }
    }

    fun shouldNotifyDnsUpdate(
        previous: List<String>,
        next: List<String>,
    ): Boolean = next.isNotEmpty() && next != previous

    fun shouldClearUnderlyingNetwork(
        currentHandle: Long?,
        lostHandle: Long,
    ): Boolean = currentHandle != null && currentHandle == lostHandle

    fun shouldManageUnderlyingNetworksExplicitly(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt < Build.VERSION_CODES.Q

    fun shouldAcceptUnderlyingCandidate(
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isValidated: Boolean,
        hasExistingDifferentNetwork: Boolean,
        isDefaultNetworkCallback: Boolean = true,
        canPreemptExistingNetwork: Boolean = true,
    ): Boolean {
        if (!hasInternet || !isNotVpn) return false
        if (!isDefaultNetworkCallback && hasExistingDifferentNetwork && (!isValidated || !canPreemptExistingNetwork)) {
            return false
        }
        return true
    }
}
