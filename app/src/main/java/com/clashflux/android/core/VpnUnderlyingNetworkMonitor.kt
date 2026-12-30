package com.clashflux.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 底层物理网络回调与系统 DNS 同步监听器，负责跟踪默认物理网络变化、防代际陈旧回调、
 * 净化并去重上报系统 DNS，以及在切换底层网络后触发旧连接清理。
 */
internal class VpnUnderlyingNetworkMonitor(
    private val contextProvider: () -> Context,
    private val serviceScope: CoroutineScope,
    private val setUnderlyingNetworks: (Array<Network>?) -> Unit
) {

    @Volatile
    private var lastNotifiedDnsServers: List<String> = emptyList()

    @Volatile
    private var activeIpv6Enabled: Boolean = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun findInitialPhysicalNetwork(cm: ConnectivityManager): Network? {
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

    fun register(
        initialPhysicalNetwork: Network?,
        ipv6Enabled: Boolean,
        clearGlobalStateOnReset: Boolean
    ) {
        activeIpv6Enabled = ipv6Enabled
        unregister(clearGlobalState = clearGlobalStateOnReset)
        val cm = contextProvider().getSystemService(ConnectivityManager::class.java) ?: return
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
                        currentHandle = VpnServiceStateBus.currentUnderlyingNetwork?.networkHandle,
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
                        VpnServiceStateBus.currentUnderlyingNetwork == null
                }
                val caps = if (needsCapabilityValidation) {
                    cm.getNetworkCapabilities(network)
                } else {
                    null
                }
                synchronized(networkCallbackLock) {
                    if (!isCallbackGenerationActive(callbackToken, activeNetworkCallbackToken.get())) return
                    val current = VpnServiceStateBus.currentUnderlyingNetwork
                    if (current == null) {
                        val valid = caps != null && shouldBindNetworkOnLinkPropertiesChanged(
                            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        )
                        if (!valid) return
                        VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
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
                    val current = VpnServiceStateBus.currentUnderlyingNetwork
                    if (shouldClearUnderlyingNetwork(current?.networkHandle, network.networkHandle)) {
                        val hadDns = shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers)
                        VpnServiceStateBus.setCurrentUnderlyingNetwork(null)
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

    fun unregister(clearGlobalState: Boolean) {
        val cb = synchronized(networkCallbackLock) {
            if (clearGlobalState) {
                activeNetworkCallbackToken.incrementAndGet()
                VpnServiceStateBus.setCurrentUnderlyingNetwork(null)
                lastNotifiedDnsServers = emptyList()
            }
            val existing = networkCallback
            networkCallback = null
            existing
        } ?: return
        val cm = contextProvider().getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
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
        val current = VpnServiceStateBus.currentUnderlyingNetwork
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
        val previous = VpnServiceStateBus.currentUnderlyingNetwork
        val switched = previous != network
        if (switched) {
            VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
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

    companion object {
        private const val TAG = "ClashVpnService"

        private val networkCallbackLock = Any()
        private val activeNetworkCallbackToken = AtomicLong(0L)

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
    }
}
