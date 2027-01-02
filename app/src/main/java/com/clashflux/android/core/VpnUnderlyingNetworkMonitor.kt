package com.clashflux.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal data class NetworkCapabilitiesSnapshot(
    val hasInternet: Boolean,
    val isNotVpn: Boolean,
    val isValidated: Boolean,
)

internal interface UnderlyingNetworkListener {
    fun onAvailable(network: Network)

    fun onCapabilitiesChanged(
        network: Network,
        capabilities: NetworkCapabilitiesSnapshot,
    )

    fun onLinkPropertiesChanged(
        network: Network,
        dnsAddresses: List<String>,
    )

    fun onLost(network: Network)
}

internal interface UnderlyingNetworkRegistration {
    fun unregister()
}

internal interface UnderlyingNetworkPlatform {
    fun activeNetwork(): Network?

    fun getNetworkCapabilities(network: Network): NetworkCapabilitiesSnapshot?

    fun getDnsServerAddresses(network: Network): List<String>?

    fun networkHandleOf(network: Network): Long = network.networkHandle

    fun isSameNetwork(
        first: Network?,
        second: Network?,
    ): Boolean = first == second

    fun registerDefaultNetworkCallback(listener: UnderlyingNetworkListener): UnderlyingNetworkRegistration

    fun registerFallbackNetworkCallback(listener: UnderlyingNetworkListener): UnderlyingNetworkRegistration
}

private class AndroidUnderlyingNetworkPlatform(
    private val connectivityManager: ConnectivityManager,
) : UnderlyingNetworkPlatform {
    override fun activeNetwork(): Network? = connectivityManager.activeNetwork

    override fun getNetworkCapabilities(network: Network): NetworkCapabilitiesSnapshot? = connectivityManager.getNetworkCapabilities(network)?.toSnapshot()

    override fun getDnsServerAddresses(network: Network): List<String>? = connectivityManager.getLinkProperties(network)?.dnsServers?.mapNotNull { it.hostAddress }

    override fun registerDefaultNetworkCallback(
        listener: UnderlyingNetworkListener,
    ): UnderlyingNetworkRegistration {
        val callback = createNetworkCallback(listener)
        connectivityManager.registerDefaultNetworkCallback(callback)
        return object : UnderlyingNetworkRegistration {
            override fun unregister() {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }

    override fun registerFallbackNetworkCallback(
        listener: UnderlyingNetworkListener,
    ): UnderlyingNetworkRegistration {
        val callback = createNetworkCallback(listener)
        val fallbackRequest =
            NetworkRequest
                .Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
        connectivityManager.registerNetworkCallback(fallbackRequest, callback)
        return object : UnderlyingNetworkRegistration {
            override fun unregister() {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }

    private fun createNetworkCallback(
        listener: UnderlyingNetworkListener,
    ): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                listener.onAvailable(network)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                listener.onCapabilitiesChanged(network, networkCapabilities.toSnapshot())
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) {
                val dnsAddresses = linkProperties.dnsServers.mapNotNull { it.hostAddress }
                listener.onLinkPropertiesChanged(network, dnsAddresses)
            }

            override fun onLost(network: Network) {
                listener.onLost(network)
            }
        }

    private fun NetworkCapabilities.toSnapshot(): NetworkCapabilitiesSnapshot =
        NetworkCapabilitiesSnapshot(
            hasInternet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isNotVpn = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            isValidated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
}

/**
 * 底层物理网络回调与系统 DNS 同步监听器，负责跟踪默认物理网络变化、防代际陈旧回调、
 * 净化并去重上报系统 DNS，以及在切换底层网络后触发旧连接清理。
 */
internal class VpnUnderlyingNetworkMonitor(
    private val contextProvider: () -> Context,
    private val serviceScope: CoroutineScope,
    private val setUnderlyingNetworks: (Array<Network>?) -> Unit,
    private val notifyDnsChanged: (List<String>) -> Unit = { MihomoCoreManager.notifyDnsChanged(it) },
    private val closeAllConnections: suspend () -> Unit = { MihomoControllerClient.closeAllConnections() },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val platformProvider: () -> UnderlyingNetworkPlatform? = {
        contextProvider()
            .getSystemService(ConnectivityManager::class.java)
            ?.let { AndroidUnderlyingNetworkPlatform(it) }
    },
    private val logWarning: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    internal data class PendingNetworkSideEffects(
        val shouldApplyUnderlyingNetworks: Boolean = false,
        val underlyingNetworksToApply: Array<Network>? = null,
        val underlyingNetworkVersion: Long = 0L,
        val dnsServersToNotify: List<String>? = null,
        val dnsUpdateVersion: Long = 0L,
        val shouldCloseStaleConnections: Boolean = false,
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
    private var activeRegistration: UnderlyingNetworkRegistration? = null

    internal fun beginRegistrationTokens(): Pair<Long, Long>? =
        synchronized(networkCallbackLock) {
            if (closed) return@synchronized null
            activeNetworkCallbackToken.incrementAndGet() to instanceGeneration.incrementAndGet()
        }

    internal fun isDualGenerationActive(
        globalToken: Long,
        localToken: Long,
    ): Boolean =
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
        effects: PendingNetworkSideEffects,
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
        onReject: () -> Unit,
    ): Boolean {
        val committed =
            synchronized(networkCallbackLock) {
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

    fun findInitialPhysicalNetwork(cm: ConnectivityManager): Network? = findInitialPhysicalNetwork(AndroidUnderlyingNetworkPlatform(cm))

    internal fun findInitialPhysicalNetwork(platform: UnderlyingNetworkPlatform): Network? = findInitialPhysicalNetwork(platform, caller = "findInitialPhysicalNetwork")

    private fun findInitialPhysicalNetwork(
        platform: UnderlyingNetworkPlatform,
        caller: String,
    ): Network? {
        val active = safeActiveNetwork(platform, caller) ?: return null
        val caps = safeGetNetworkCapabilities(platform, active, caller) ?: return null
        return if (caps.hasInternet && caps.isNotVpn) {
            active
        } else {
            null
        }
    }

    private fun safeActiveNetwork(
        platform: UnderlyingNetworkPlatform,
        caller: String,
    ): Network? =
        runCatching { platform.activeNetwork() }
            .onFailure { error ->
                logWarning("[$caller] 查询 activeNetwork 失败，已降级忽略: ${error.javaClass.simpleName}: ${error.message}")
            }.getOrNull()

    private fun safeGetNetworkCapabilities(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        caller: String,
    ): NetworkCapabilitiesSnapshot? =
        runCatching { platform.getNetworkCapabilities(network) }
            .onFailure { error ->
                logWarning("[$caller] 查询 getNetworkCapabilities 失败，已降级忽略: ${error.javaClass.simpleName}: ${error.message}")
            }.getOrNull()

    fun register(
        initialPhysicalNetwork: Network?,
        ipv6Enabled: Boolean,
        clearGlobalStateOnReset: Boolean,
    ) {
        if (closed) return
        activeIpv6Enabled = ipv6Enabled
        unregister(clearGlobalState = clearGlobalStateOnReset)
        val platform = platformProvider() ?: return
        val (callbackToken, localToken) = beginRegistrationTokens() ?: return
        var isDefaultCallbackMode = true

        initialPhysicalNetwork?.let { network ->
            syncAndApplyUnderlyingNetwork(
                platform = platform,
                network = network,
                callbackToken = callbackToken,
                localToken = localToken,
                closeStaleOnSwitch = false,
            )
        }

        val listener =
            object : UnderlyingNetworkListener {
                override fun onAvailable(network: Network) {
                    if (!isDualGenerationActive(callbackToken, localToken)) return
                    val caps = safeGetNetworkCapabilities(platform, network, caller = "onAvailable") ?: return
                    val accepted =
                        synchronized(networkCallbackLock) {
                            isDualGenerationActive(callbackToken, localToken) &&
                                shouldAcceptNetworkLocked(platform, network, caps, isDefaultCallbackMode)
                        }
                    if (!accepted) return
                    syncAndApplyUnderlyingNetwork(
                        platform = platform,
                        network = network,
                        callbackToken = callbackToken,
                        localToken = localToken,
                        closeStaleOnSwitch = true,
                    )
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilitiesSnapshot,
                ) {
                    if (!isDualGenerationActive(callbackToken, localToken)) return
                    val shouldSwitchAndQuery =
                        synchronized(networkCallbackLock) {
                            if (!isDualGenerationActive(callbackToken, localToken)) {
                                return@synchronized false
                            }
                            if (!shouldAcceptNetworkLocked(platform, network, capabilities, isDefaultCallbackMode)) {
                                return@synchronized false
                            }
                            shouldQueryLinkPropertiesOnCapabilitiesChanged(
                                currentHandle = VpnServiceStateBus.currentUnderlyingNetwork?.let { platform.networkHandleOf(it) },
                                callbackHandle = platform.networkHandleOf(network),
                            )
                        }
                    if (!shouldSwitchAndQuery) return

                    syncAndApplyUnderlyingNetwork(
                        platform = platform,
                        network = network,
                        callbackToken = callbackToken,
                        localToken = localToken,
                        closeStaleOnSwitch = true,
                    )
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    dnsAddresses: List<String>,
                ) {
                    if (!isDualGenerationActive(callbackToken, localToken)) return
                    val needsCapabilityValidation =
                        synchronized(networkCallbackLock) {
                            isDualGenerationActive(callbackToken, localToken) &&
                                VpnServiceStateBus.currentUnderlyingNetwork == null
                        }
                    val caps =
                        if (needsCapabilityValidation) {
                            safeGetNetworkCapabilities(platform, network, caller = "onLinkPropertiesChanged")
                        } else {
                            null
                        }
                    val effects =
                        synchronized(networkCallbackLock) {
                            if (!isDualGenerationActive(callbackToken, localToken)) return@synchronized null
                            val current = VpnServiceStateBus.currentUnderlyingNetwork
                            if (current == null) {
                                val valid =
                                    caps != null &&
                                        shouldBindNetworkOnLinkPropertiesChanged(
                                            hasInternet = caps.hasInternet,
                                            isNotVpn = caps.isNotVpn,
                                        )
                                if (!valid) return@synchronized null
                                VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
                                val netVer = underlyingNetworkVersion.incrementAndGet()
                                val dnsSnapshot = updateUnderlyingDnsLocked(dnsAddresses)
                                PendingNetworkSideEffects(
                                    shouldApplyUnderlyingNetworks = shouldManageUnderlyingNetworksExplicitly(sdkIntProvider()),
                                    underlyingNetworksToApply = arrayOf(network),
                                    underlyingNetworkVersion = netVer,
                                    dnsServersToNotify = dnsSnapshot?.first,
                                    dnsUpdateVersion = dnsSnapshot?.second ?: 0L,
                                )
                            } else if (platform.isSameNetwork(current, network)) {
                                val dnsSnapshot = updateUnderlyingDnsLocked(dnsAddresses) ?: return@synchronized null
                                PendingNetworkSideEffects(
                                    dnsServersToNotify = dnsSnapshot.first,
                                    dnsUpdateVersion = dnsSnapshot.second,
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
                    val lostHandle = platform.networkHandleOf(network)
                    val isCurrentLost =
                        synchronized(networkCallbackLock) {
                            if (!isDualGenerationActive(callbackToken, localToken)) {
                                return@synchronized false
                            }
                            val current = VpnServiceStateBus.currentUnderlyingNetwork
                            shouldClearUnderlyingNetwork(
                                currentHandle = current?.let { platform.networkHandleOf(it) },
                                lostHandle = lostHandle,
                            )
                        }
                    if (!isCurrentLost) return

                    val replacement =
                        findInitialPhysicalNetwork(platform, caller = "onLost")?.takeUnless { candidate ->
                            platform.isSameNetwork(candidate, network) ||
                                platform.networkHandleOf(candidate) == lostHandle
                        }
                    val replacementDns =
                        replacement?.let { candidate ->
                            runCatching { platform.getDnsServerAddresses(candidate) }.getOrNull()
                        }

                    val effects =
                        synchronized(networkCallbackLock) {
                            if (!isDualGenerationActive(callbackToken, localToken)) {
                                return@synchronized null
                            }
                            val current = VpnServiceStateBus.currentUnderlyingNetwork
                            if (!shouldClearUnderlyingNetwork(
                                    currentHandle = current?.let { platform.networkHandleOf(it) },
                                    lostHandle = lostHandle,
                                )
                            ) {
                                return@synchronized null
                            }
                            if (replacement != null) {
                                val synced =
                                    syncUnderlyingNetworkAndDnsLocked(
                                        platform = platform,
                                        network = replacement,
                                        rawDnsAddresses = replacementDns,
                                        closeStaleOnSwitch = true,
                                    )
                                val replacementHasValidDns =
                                    replacementDns != null &&
                                        sanitizeUnderlyingDnsServers(replacementDns, activeIpv6Enabled).isNotEmpty()
                                if (!replacementHasValidDns && shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers)) {
                                    lastNotifiedDnsServers = emptyList()
                                    val dnsVer = dnsUpdateVersion.incrementAndGet()
                                    synced.copy(
                                        dnsServersToNotify = emptyList(),
                                        dnsUpdateVersion = dnsVer,
                                    )
                                } else {
                                    synced
                                }
                            } else {
                                val hadDns = shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers)
                                VpnServiceStateBus.setCurrentUnderlyingNetwork(null)
                                val netVer = underlyingNetworkVersion.incrementAndGet()
                                lastNotifiedDnsServers = emptyList()
                                val dnsVer = if (hadDns) dnsUpdateVersion.incrementAndGet() else 0L
                                PendingNetworkSideEffects(
                                    shouldApplyUnderlyingNetworks = shouldManageUnderlyingNetworksExplicitly(sdkIntProvider()),
                                    underlyingNetworksToApply = null,
                                    underlyingNetworkVersion = netVer,
                                    dnsServersToNotify = if (hadDns) emptyList() else null,
                                    dnsUpdateVersion = dnsVer,
                                    shouldCloseStaleConnections = true,
                                )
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
            val registration = platform.registerDefaultNetworkCallback(listener)
            tryCommitCallbackGeneration(
                globalToken = callbackToken,
                localToken = localToken,
                onCommit = { activeRegistration = registration },
                onReject = { runCatching { registration.unregister() } },
            )
        }.onFailure { e ->
            logWarning("registerDefaultNetworkCallback failed, falling back to non-VPN internet request: ${e.message}")
            isDefaultCallbackMode = false
            runCatching {
                val registration = platform.registerFallbackNetworkCallback(listener)
                tryCommitCallbackGeneration(
                    globalToken = callbackToken,
                    localToken = localToken,
                    onCommit = { activeRegistration = registration },
                    onReject = { runCatching { registration.unregister() } },
                )
            }.onFailure { fallbackErr ->
                logWarning("Fallback registerNetworkCallback failed: ${fallbackErr.message}")
            }
        }
    }

    fun unregister(clearGlobalState: Boolean) {
        releaseRegistration(clearGlobalState = clearGlobalState, markClosed = false)
    }

    fun close(clearGlobalState: Boolean = false) {
        releaseRegistration(clearGlobalState = clearGlobalState, markClosed = true)
    }

    private fun releaseRegistration(
        clearGlobalState: Boolean,
        markClosed: Boolean,
    ) {
        val reg =
            synchronized(networkCallbackLock) {
                if (markClosed) {
                    closed = true
                }
                instanceGeneration.incrementAndGet()
                underlyingNetworkVersion.incrementAndGet()
                dnsUpdateVersion.incrementAndGet()
                if (clearGlobalState) {
                    activeNetworkCallbackToken.incrementAndGet()
                    VpnServiceStateBus.setCurrentUnderlyingNetwork(null)
                    lastNotifiedDnsServers = emptyList()
                }
                val existing = activeRegistration
                activeRegistration = null
                existing
            } ?: return
        runCatching { reg.unregister() }
    }

    private fun syncAndApplyUnderlyingNetwork(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        callbackToken: Long,
        localToken: Long,
        closeStaleOnSwitch: Boolean,
    ) {
        val dnsAddresses = runCatching { platform.getDnsServerAddresses(network) }.getOrNull()
        val effects =
            synchronized(networkCallbackLock) {
                if (!isDualGenerationActive(callbackToken, localToken)) {
                    null
                } else {
                    syncUnderlyingNetworkAndDnsLocked(
                        platform = platform,
                        network = network,
                        rawDnsAddresses = dnsAddresses,
                        closeStaleOnSwitch = closeStaleOnSwitch,
                    )
                }
            }
        if (effects != null) {
            applySideEffectsUnlocked(callbackToken, localToken, effects)
        }
    }

    private fun dispatchCloseAllConnections(
        callbackToken: Long,
        localToken: Long,
    ) {
        if (!isDualGenerationActive(callbackToken, localToken)) return
        serviceScope.launch {
            if (!isDualGenerationActive(callbackToken, localToken)) return@launch
            closeAllConnections()
        }
    }

    private fun shouldAcceptNetworkLocked(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        caps: NetworkCapabilitiesSnapshot,
        isDefaultNetworkCallback: Boolean,
    ): Boolean {
        val current = VpnServiceStateBus.currentUnderlyingNetwork
        return shouldAcceptUnderlyingCandidate(
            hasInternet = caps.hasInternet,
            isNotVpn = caps.isNotVpn,
            isValidated = caps.isValidated,
            hasExistingDifferentNetwork = current != null && !platform.isSameNetwork(current, network),
            isDefaultNetworkCallback = isDefaultNetworkCallback,
        )
    }

    private fun syncUnderlyingNetworkAndDnsLocked(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        rawDnsAddresses: List<String>?,
        closeStaleOnSwitch: Boolean,
    ): PendingNetworkSideEffects {
        val previous = VpnServiceStateBus.currentUnderlyingNetwork
        val switched = !platform.isSameNetwork(previous, network)
        var shouldApplyNetworks = false
        var netVer = 0L
        if (switched) {
            VpnServiceStateBus.setCurrentUnderlyingNetwork(network)
            netVer = underlyingNetworkVersion.incrementAndGet()
            shouldApplyNetworks = shouldManageUnderlyingNetworksExplicitly(sdkIntProvider())
        }
        val dnsSnapshot = rawDnsAddresses?.let { updateUnderlyingDnsLocked(it) }
        return PendingNetworkSideEffects(
            shouldApplyUnderlyingNetworks = shouldApplyNetworks,
            underlyingNetworksToApply = if (shouldApplyNetworks) arrayOf(network) else null,
            underlyingNetworkVersion = netVer,
            dnsServersToNotify = dnsSnapshot?.first,
            dnsUpdateVersion = dnsSnapshot?.second ?: 0L,
            shouldCloseStaleConnections = closeStaleOnSwitch && previous != null && switched,
        )
    }

    private fun updateUnderlyingDnsLocked(rawDnsAddresses: List<String>): Pair<List<String>, Long>? {
        val dnsList =
            sanitizeUnderlyingDnsServers(
                rawAddresses = rawDnsAddresses,
                ipv6Enabled = activeIpv6Enabled,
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

        internal fun resetForTesting() {
            synchronized(networkCallbackLock) {
                activeNetworkCallbackToken.set(0L)
            }
        }

        internal fun isCallbackGenerationActive(
            callbackToken: Long,
            currentToken: Long,
        ): Boolean = callbackToken == currentToken

        internal fun shouldNotifyDnsClearedOnLost(previousDns: List<String>): Boolean = previousDns.isNotEmpty()

        internal fun shouldQueryLinkPropertiesOnCapabilitiesChanged(
            currentHandle: Long?,
            callbackHandle: Long,
        ): Boolean = currentHandle == null || currentHandle != callbackHandle

        internal fun shouldBindNetworkOnLinkPropertiesChanged(
            hasInternet: Boolean,
            isNotVpn: Boolean,
        ): Boolean = hasInternet && isNotVpn

        /**
         * Sanitizes underlying physical-network DNS servers and formats them as `host:53` (IPv4)
         * or `[host]:53` (IPv6), matching `net.SplitHostPort` expected by Mihomo `dns.UpdateSystemDNS`.
         */
        internal fun sanitizeUnderlyingDnsServers(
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
                        // IPv4 with explicit port like "223.5.5.5:53"
                        trimmed.substringBefore(':')
                    }

                    else -> {
                        trimmed
                    }
                }
            return withoutBracketsOrPort.substringBefore('%').trim().takeIf { it.isNotEmpty() }
        }

        internal fun shouldNotifyDnsUpdate(
            previous: List<String>,
            next: List<String>,
        ): Boolean = next.isNotEmpty() && next != previous

        internal fun shouldClearUnderlyingNetwork(
            currentHandle: Long?,
            lostHandle: Long,
        ): Boolean = currentHandle != null && currentHandle == lostHandle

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
            isDefaultNetworkCallback: Boolean = true,
        ): Boolean {
            if (!hasInternet || !isNotVpn) return false
            if (!isDefaultNetworkCallback && hasExistingDifferentNetwork && !isValidated) return false
            return true
        }
    }
}
