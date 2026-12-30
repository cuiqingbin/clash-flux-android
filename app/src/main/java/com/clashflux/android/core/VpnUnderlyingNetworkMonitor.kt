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
    private val setUnderlyingNetworks: (Array<Network>?) -> Unit,
    private val notifyDnsChanged: (List<String>) -> Unit = { MihomoCoreManager.notifyDnsChanged(it) }
) {

    internal data class PendingNetworkSideEffects(
        val shouldApplyUnderlyingNetworks: Boolean = false,
        val underlyingNetworksToApply: Array<Network>? = null,
        val underlyingNetworkVersion: Long = 0L,
        val dnsServersToNotify: List<String>? = null,
        val dnsUpdateVersion: Long = 0L,
        val shouldCloseStaleConnections: Boolean = false
    )

    @Volatile
    private var lastNotifiedDnsServers: List<String> = emptyList()

    @Volatile
    private var activeIpv6Enabled: Boolean = false

    @Volatile
    private var closed: Boolean = false

    private val instanceGeneration = AtomicLong(0L)
    private val underlyingNetworkVersion = AtomicLong(0L)
    private val dnsUpdateVersion = AtomicLong(0L)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    internal fun beginRegistrationTokens(): Pair<Long, Long>? = synchronized(networkCallbackLock) {
        if (closed) return@synchronized null
        activeNetworkCallbackToken.incrementAndGet() to instanceGeneration.incrementAndGet()
    }

    internal fun isDualGenerationActive(globalToken: Long, localToken: Long): Boolean =
        !closed &&
            isCallbackGenerationActive(globalToken, activeNetworkCallbackToken.get()) &&
            isCallbackGenerationActive(localToken, instanceGeneration.get())

    internal fun currentUnderlyingNetworkVersion(): Long = underlyingNetworkVersion.get()

    internal fun currentDnsUpdateVersion(): Long = dnsUpdateVersion.get()

    internal fun bumpSideEffectVersionsForTesting() {
        synchronized(networkCallbackLock) {
            underlyingNetworkVersion.incrementAndGet()
            dnsUpdateVersion.incrementAndGet()
        }
    }

    internal fun applySideEffectsUnlocked(
        globalToken: Long,
        localToken: Long,
        effects: PendingNetworkSideEffects
    ) {
        if (effects.shouldApplyUnderlyingNetworks &&
            isDualGenerationActive(globalToken, localToken) &&
            underlyingNetworkVersion.get() == effects.underlyingNetworkVersion
        ) {
            runCatching { setUnderlyingNetworks(effects.underlyingNetworksToApply) }
        }
        val dnsToNotify = effects.dnsServersToNotify
        if (dnsToNotify != null &&
            isDualGenerationActive(globalToken, localToken) &&
            dnsUpdateVersion.get() == effects.dnsUpdateVersion
        ) {
            notifyDnsChanged(dnsToNotify)
        }
        if (effects.shouldCloseStaleConnections) {
            dispatchCloseAllConnections(globalToken, localToken)
        }
    }

    internal fun tryCommitCallbackGeneration(
        globalToken: Long,
        localToken: Long,
        onCommit: () -> Unit,
        onReject: () -> Unit
    ): Boolean {
        val committed = synchronized(networkCallbackLock) {
            if (isDualGenerationActive(globalToken, localToken)) {
                onCommit()
                true
            } else {
                false
            }
        }
        if (!committed) {
            onReject()
        }
        return committed
    }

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
        if (closed) return
        activeIpv6Enabled = ipv6Enabled
        unregister(clearGlobalState = clearGlobalStateOnReset)
        val cm = contextProvider().getSystemService(ConnectivityManager::class.java) ?: return
        val (callbackToken, localToken) = beginRegistrationTokens() ?: return
        var isDefaultCallbackMode = true

        initialPhysicalNetwork?.let { network ->
            val initialLinkProperties = runCatching { cm.getLinkProperties(network) }.getOrNull()
            val initialEffects = synchronized(networkCallbackLock) {
                if (isDualGenerationActive(callbackToken, localToken)) {
                    syncUnderlyingNetworkAndDnsLocked(
                        network = network,
                        linkProperties = initialLinkProperties,
                        closeStaleOnSwitch = false
                    )
                } else {
                    null
                }
            }
            if (initialEffects != null) {
                applySideEffectsUnlocked(callbackToken, localToken, initialEffects)
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isDualGenerationActive(callbackToken, localToken)) return
                val caps = cm.getNetworkCapabilities(network) ?: return
                val accepted = synchronized(networkCallbackLock) {
                    isDualGenerationActive(callbackToken, localToken) &&
                        shouldAcceptNetworkLocked(network, caps, isDefaultCallbackMode)
                }
                if (!accepted) return
                val linkProperties = runCatching { cm.getLinkProperties(network) }.getOrNull()
                val effects = synchronized(networkCallbackLock) {
                    if (!isDualGenerationActive(callbackToken, localToken)) {
                        null
                    } else {
                        syncUnderlyingNetworkAndDnsLocked(
                            network = network,
                            linkProperties = linkProperties,
                            closeStaleOnSwitch = true
                        )
                    }
                }
                if (effects != null) {
                    applySideEffectsUnlocked(callbackToken, localToken, effects)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isDualGenerationActive(callbackToken, localToken)) return
                val shouldSwitchAndQuery = synchronized(networkCallbackLock) {
                    if (!isDualGenerationActive(callbackToken, localToken)) {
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
                val effects = synchronized(networkCallbackLock) {
                    if (!isDualGenerationActive(callbackToken, localToken)) {
                        null
                    } else {
                        syncUnderlyingNetworkAndDnsLocked(
                            network = network,
                            linkProperties = linkProperties,
                            closeStaleOnSwitch = true
                        )
                    }
                }
                if (effects != null) {
                    applySideEffectsUnlocked(callbackToken, localToken, effects)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (!isDualGenerationActive(callbackToken, localToken)) return
                val needsCapabilityValidation = synchronized(networkCallbackLock) {
                    isDualGenerationActive(callbackToken, localToken) &&
                        VpnServiceStateBus.currentUnderlyingNetwork == null
                }
                val caps = if (needsCapabilityValidation) {
                    cm.getNetworkCapabilities(network)
                } else {
                    null
                }
                val effects = synchronized(networkCallbackLock) {
                    if (!isDualGenerationActive(callbackToken, localToken)) return@synchronized null
                    val current = VpnServiceStateBus.currentUnderlyingNetwork
                    if (current == null) {
                        val valid = caps != null && shouldBindNetworkOnLinkPropertiesChanged(
                            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        )
                        if (!valid) return@synchronized null
                        VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
                        val netVer = underlyingNetworkVersion.incrementAndGet()
                        val dnsSnapshot = updateUnderlyingDnsLocked(linkProperties)
                        PendingNetworkSideEffects(
                            shouldApplyUnderlyingNetworks = shouldManageUnderlyingNetworksExplicitly(),
                            underlyingNetworksToApply = arrayOf(network),
                            underlyingNetworkVersion = netVer,
                            dnsServersToNotify = dnsSnapshot?.first,
                            dnsUpdateVersion = dnsSnapshot?.second ?: 0L
                        )
                    } else if (current == network) {
                        val dnsSnapshot = updateUnderlyingDnsLocked(linkProperties) ?: return@synchronized null
                        PendingNetworkSideEffects(
                            dnsServersToNotify = dnsSnapshot.first,
                            dnsUpdateVersion = dnsSnapshot.second
                        )
                    } else {
                        null
                    }
                }
                if (effects != null) {
                    applySideEffectsUnlocked(callbackToken, localToken, effects)
                }
            }

            override fun onLost(network: Network) {
                val effects = synchronized(networkCallbackLock) {
                    if (!isDualGenerationActive(callbackToken, localToken)) {
                        return@synchronized null
                    }
                    val current = VpnServiceStateBus.currentUnderlyingNetwork
                    if (shouldClearUnderlyingNetwork(current?.networkHandle, network.networkHandle)) {
                        val hadDns = shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers)
                        VpnServiceStateBus.setCurrentUnderlyingNetwork(null)
                        val netVer = underlyingNetworkVersion.incrementAndGet()
                        lastNotifiedDnsServers = emptyList()
                        val dnsVer = if (hadDns) dnsUpdateVersion.incrementAndGet() else 0L
                        PendingNetworkSideEffects(
                            shouldApplyUnderlyingNetworks = shouldManageUnderlyingNetworksExplicitly(),
                            underlyingNetworksToApply = null,
                            underlyingNetworkVersion = netVer,
                            dnsServersToNotify = if (hadDns) emptyList() else null,
                            dnsUpdateVersion = dnsVer,
                            shouldCloseStaleConnections = true
                        )
                    } else {
                        null
                    }
                }
                if (effects != null) {
                    applySideEffectsUnlocked(callbackToken, localToken, effects)
                }
            }
        }

        runCatching {
            // Because this app is excluded from the VPN, the default network callback tracks
            // Android's single active physical network (Wi-Fi / primary 5G SIM) even in restricted
            // environments where NET_CAPABILITY_VALIDATED may be absent.
            cm.registerDefaultNetworkCallback(callback)
            tryCommitCallbackGeneration(
                globalToken = callbackToken,
                localToken = localToken,
                onCommit = { networkCallback = callback },
                onReject = { runCatching { cm.unregisterNetworkCallback(callback) } }
            )
        }.onFailure { e ->
            Log.w(TAG, "registerDefaultNetworkCallback failed, falling back to non-VPN internet request: ${e.message}")
            isDefaultCallbackMode = false
            val fallbackRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching {
                cm.registerNetworkCallback(fallbackRequest, callback)
                tryCommitCallbackGeneration(
                    globalToken = callbackToken,
                    localToken = localToken,
                    onCommit = { networkCallback = callback },
                    onReject = { runCatching { cm.unregisterNetworkCallback(callback) } }
                )
            }.onFailure { fallbackErr ->
                Log.w(TAG, "Fallback registerNetworkCallback failed: ${fallbackErr.message}")
            }
        }
    }

    fun unregister(clearGlobalState: Boolean) {
        val cb = synchronized(networkCallbackLock) {
            instanceGeneration.incrementAndGet()
            underlyingNetworkVersion.incrementAndGet()
            dnsUpdateVersion.incrementAndGet()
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

    fun close(clearGlobalState: Boolean = false) {
        val cb = synchronized(networkCallbackLock) {
            closed = true
            instanceGeneration.incrementAndGet()
            underlyingNetworkVersion.incrementAndGet()
            dnsUpdateVersion.incrementAndGet()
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

    private fun dispatchCloseAllConnections(callbackToken: Long, localToken: Long) {
        if (!isDualGenerationActive(callbackToken, localToken)) return
        serviceScope.launch {
            if (!isDualGenerationActive(callbackToken, localToken)) return@launch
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
    ): PendingNetworkSideEffects {
        val previous = VpnServiceStateBus.currentUnderlyingNetwork
        val switched = previous != network
        var shouldApplyNetworks = false
        var netVer = 0L
        if (switched) {
            VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
            netVer = underlyingNetworkVersion.incrementAndGet()
            shouldApplyNetworks = shouldManageUnderlyingNetworksExplicitly()
        }
        val dnsSnapshot = linkProperties?.let { updateUnderlyingDnsLocked(it) }
        return PendingNetworkSideEffects(
            shouldApplyUnderlyingNetworks = shouldApplyNetworks,
            underlyingNetworksToApply = if (shouldApplyNetworks) arrayOf(network) else null,
            underlyingNetworkVersion = netVer,
            dnsServersToNotify = dnsSnapshot?.first,
            dnsUpdateVersion = dnsSnapshot?.second ?: 0L,
            shouldCloseStaleConnections = closeStaleOnSwitch && previous != null && switched
        )
    }

    private fun updateUnderlyingDnsLocked(linkProperties: LinkProperties): Pair<List<String>, Long>? {
        val dnsList = sanitizeUnderlyingDnsServers(
            rawAddresses = linkProperties.dnsServers.mapNotNull { it.hostAddress },
            ipv6Enabled = activeIpv6Enabled
        )
        return if (shouldNotifyDnsUpdate(lastNotifiedDnsServers, dnsList)) {
            lastNotifiedDnsServers = dnsList
            val version = dnsUpdateVersion.incrementAndGet()
            dnsList to version
        } else {
            null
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
