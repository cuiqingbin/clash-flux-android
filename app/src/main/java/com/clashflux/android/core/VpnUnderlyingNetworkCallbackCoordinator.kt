package com.clashflux.android.core

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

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

internal fun UnderlyingNetworkPlatform.safeActiveNetwork(
    caller: String,
    logWarning: (String) -> Unit,
): Network? =
    runCatching { activeNetwork() }
        .onFailure { error ->
            logWarning("[$caller] 查询 activeNetwork 失败，已降级忽略: ${error.javaClass.simpleName}: ${error.message}")
        }.getOrNull()

internal fun UnderlyingNetworkPlatform.safeGetNetworkCapabilities(
    network: Network,
    caller: String,
    logWarning: (String) -> Unit,
): NetworkCapabilitiesSnapshot? =
    runCatching { getNetworkCapabilities(network) }
        .onFailure { error ->
            logWarning("[$caller] 查询 getNetworkCapabilities 失败，已降级忽略: ${error.javaClass.simpleName}: ${error.message}")
        }.getOrNull()

internal fun UnderlyingNetworkPlatform.findInitialPhysicalNetwork(
    caller: String,
    logWarning: (String) -> Unit,
): Network? {
    val active = safeActiveNetwork(caller, logWarning) ?: return null
    val caps = safeGetNetworkCapabilities(active, caller, logWarning) ?: return null
    return if (caps.hasInternet && caps.isNotVpn) active else null
}

internal class AndroidUnderlyingNetworkPlatform(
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
 * 底层物理网络回调协调器：承接 `onAvailable`、`onCapabilitiesChanged`、`onLinkPropertiesChanged` 与 `onLost`
 * 事件分发，保持双代际令牌守卫、锁边界及异常降级语义一致。
 */
internal class VpnUnderlyingNetworkCallbackCoordinator(
    private val monitor: VpnUnderlyingNetworkMonitor,
    private val platform: UnderlyingNetworkPlatform,
    private val callbackToken: Long,
    private val localToken: Long,
) : UnderlyingNetworkListener {
    @Volatile
    var isDefaultCallbackMode: Boolean = true

    private fun canPreemptExistingInFallbackMode(
        candidate: Network,
        caller: String,
    ): Boolean {
        if (isDefaultCallbackMode) return true
        val current =
            monitor.withNetworkCallbackLock {
                if (!monitor.isDualGenerationActive(callbackToken, localToken)) {
                    return false
                }
                VpnServiceStateBus.currentUnderlyingNetwork
            } ?: return true
        if (platform.isSameNetwork(current, candidate)) return true

        val activePhysical = monitor.findInitialPhysicalNetwork(platform, caller = caller)
        if (activePhysical != null) {
            return platform.isSameNetwork(activePhysical, candidate)
        }
        val currentCaps = monitor.safeGetNetworkCapabilities(platform, current, caller = caller)
        return currentCaps == null || !currentCaps.hasInternet || !currentCaps.isNotVpn
    }

    override fun onAvailable(network: Network) {
        if (!monitor.isDualGenerationActive(callbackToken, localToken)) return
        val caps = monitor.safeGetNetworkCapabilities(platform, network, caller = "onAvailable") ?: return
        val canPreemptExisting = canPreemptExistingInFallbackMode(network, caller = "onAvailable")
        val accepted =
            monitor.withNetworkCallbackLock {
                monitor.isDualGenerationActive(callbackToken, localToken) &&
                    monitor.shouldAcceptNetworkLocked(
                        platform = platform,
                        network = network,
                        caps = caps,
                        isDefaultNetworkCallback = isDefaultCallbackMode,
                        canPreemptExistingNetwork = canPreemptExisting,
                    )
            }
        if (!accepted) return
        monitor.syncAndApplyUnderlyingNetwork(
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
        if (!monitor.isDualGenerationActive(callbackToken, localToken)) return
        val canPreemptExisting = canPreemptExistingInFallbackMode(network, caller = "onCapabilitiesChanged")
        val shouldSwitchAndQuery =
            monitor.withNetworkCallbackLock {
                if (!monitor.isDualGenerationActive(callbackToken, localToken)) {
                    return@withNetworkCallbackLock false
                }
                if (!monitor.shouldAcceptNetworkLocked(
                        platform = platform,
                        network = network,
                        caps = capabilities,
                        isDefaultNetworkCallback = isDefaultCallbackMode,
                        canPreemptExistingNetwork = canPreemptExisting,
                    )
                ) {
                    return@withNetworkCallbackLock false
                }
                VpnUnderlyingNetworkMonitor.shouldQueryLinkPropertiesOnCapabilitiesChanged(
                    currentHandle = VpnServiceStateBus.currentUnderlyingNetwork?.let { platform.networkHandleOf(it) },
                    callbackHandle = platform.networkHandleOf(network),
                )
            }
        if (!shouldSwitchAndQuery) return

        monitor.syncAndApplyUnderlyingNetwork(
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
        if (!monitor.isDualGenerationActive(callbackToken, localToken)) return
        val needsCapabilityValidation =
            monitor.withNetworkCallbackLock {
                monitor.isDualGenerationActive(callbackToken, localToken) &&
                    VpnServiceStateBus.currentUnderlyingNetwork == null
            }
        val caps =
            if (needsCapabilityValidation) {
                monitor.safeGetNetworkCapabilities(platform, network, caller = "onLinkPropertiesChanged")
            } else {
                null
            }
        val effects =
            monitor.withNetworkCallbackLock {
                if (!monitor.isDualGenerationActive(callbackToken, localToken)) return@withNetworkCallbackLock null
                monitor.resolveLinkPropertiesEffectsLocked(platform, network, caps, dnsAddresses)
            }
        if (effects != null) {
            monitor.applySideEffectsUnlocked(callbackToken, localToken, effects)
        }
    }

    override fun onLost(network: Network) {
        val lostHandle = platform.networkHandleOf(network)
        val isCurrentLost =
            monitor.withNetworkCallbackLock {
                if (!monitor.isDualGenerationActive(callbackToken, localToken)) {
                    return@withNetworkCallbackLock false
                }
                val current = VpnServiceStateBus.currentUnderlyingNetwork
                VpnUnderlyingNetworkMonitor.shouldClearUnderlyingNetwork(
                    currentHandle = current?.let { platform.networkHandleOf(it) },
                    lostHandle = lostHandle,
                )
            }
        if (!isCurrentLost) return

        val replacement =
            monitor.findInitialPhysicalNetwork(platform, caller = "onLost")?.takeUnless { candidate ->
                platform.isSameNetwork(candidate, network) ||
                    platform.networkHandleOf(candidate) == lostHandle
            }
        val replacementDns =
            replacement?.let { candidate ->
                runCatching { platform.getDnsServerAddresses(candidate) }.getOrNull()
            }

        val effects =
            monitor.withNetworkCallbackLock {
                if (!monitor.isDualGenerationActive(callbackToken, localToken)) {
                    return@withNetworkCallbackLock null
                }
                monitor.resolveLostNetworkEffectsLocked(platform, lostHandle, replacement, replacementDns)
            }
        if (effects != null) {
            monitor.applySideEffectsUnlocked(callbackToken, localToken, effects)
        }
    }
}
