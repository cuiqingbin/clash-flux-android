package com.clashflux.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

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

    internal inline fun <T> withNetworkCallbackLock(block: () -> T): T = synchronized(networkCallbackLock, block)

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

    internal fun findInitialPhysicalNetwork(
        platform: UnderlyingNetworkPlatform,
        caller: String,
    ): Network? = platform.findInitialPhysicalNetwork(caller, logWarning)

    internal fun safeGetNetworkCapabilities(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        caller: String,
    ): NetworkCapabilitiesSnapshot? = platform.safeGetNetworkCapabilities(network, caller, logWarning)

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
            VpnUnderlyingNetworkCallbackCoordinator(
                monitor = this,
                platform = platform,
                callbackToken = callbackToken,
                localToken = localToken,
            )

        runCatching {
            // 由于本应用已排除出 VPN，默认网络回调可准确跟踪 Android 当前唯一物理网络
            val registration = platform.registerDefaultNetworkCallback(listener)
            commitOrReleaseRegistration(callbackToken, localToken, registration)
        }.onFailure { e ->
            logWarning("registerDefaultNetworkCallback failed, falling back to non-VPN internet request: ${e.message}")
            listener.isDefaultCallbackMode = false
            runCatching {
                val registration = platform.registerFallbackNetworkCallback(listener)
                commitOrReleaseRegistration(callbackToken, localToken, registration)
            }.onFailure { fallbackErr ->
                logWarning("Fallback registerNetworkCallback failed: ${fallbackErr.message}")
            }
        }
    }

    private fun commitOrReleaseRegistration(
        callbackToken: Long,
        localToken: Long,
        registration: UnderlyingNetworkRegistration,
    ) {
        tryCommitCallbackGeneration(
            globalToken = callbackToken,
            localToken = localToken,
            onCommit = { activeRegistration = registration },
            onReject = { runCatching { registration.unregister() } },
        )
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

    internal fun syncAndApplyUnderlyingNetwork(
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

    internal fun resolveLinkPropertiesEffectsLocked(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        caps: NetworkCapabilitiesSnapshot?,
        dnsAddresses: List<String>,
    ): PendingNetworkSideEffects? {
        val current = VpnServiceStateBus.currentUnderlyingNetwork
        return when {
            current == null -> {
                val valid =
                    caps != null &&
                        shouldBindNetworkOnLinkPropertiesChanged(
                            hasInternet = caps.hasInternet,
                            isNotVpn = caps.isNotVpn,
                        )
                if (!valid) return null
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
            }

            platform.isSameNetwork(current, network) -> {
                val dnsSnapshot = updateUnderlyingDnsLocked(dnsAddresses) ?: return null
                PendingNetworkSideEffects(
                    dnsServersToNotify = dnsSnapshot.first,
                    dnsUpdateVersion = dnsSnapshot.second,
                )
            }

            else -> {
                null
            }
        }
    }

    internal fun resolveLostNetworkEffectsLocked(
        platform: UnderlyingNetworkPlatform,
        lostHandle: Long,
        replacement: Network?,
        replacementDns: List<String>?,
    ): PendingNetworkSideEffects? {
        val current = VpnServiceStateBus.currentUnderlyingNetwork
        if (!shouldClearUnderlyingNetwork(
                currentHandle = current?.let { platform.networkHandleOf(it) },
                lostHandle = lostHandle,
            )
        ) {
            return null
        }
        return if (replacement != null) {
            syncUnderlyingNetworkAndDnsLocked(
                platform = platform,
                network = replacement,
                rawDnsAddresses = replacementDns,
                closeStaleOnSwitch = true,
            )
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

    internal fun shouldAcceptNetworkLocked(
        platform: UnderlyingNetworkPlatform,
        network: Network,
        caps: NetworkCapabilitiesSnapshot,
        isDefaultNetworkCallback: Boolean,
        canPreemptExistingNetwork: Boolean = true,
    ): Boolean {
        val current = VpnServiceStateBus.currentUnderlyingNetwork
        return shouldAcceptUnderlyingCandidate(
            hasInternet = caps.hasInternet,
            isNotVpn = caps.isNotVpn,
            isValidated = caps.isValidated,
            hasExistingDifferentNetwork = current != null && !platform.isSameNetwork(current, network),
            isDefaultNetworkCallback = isDefaultNetworkCallback,
            canPreemptExistingNetwork = canPreemptExistingNetwork,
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
        val dnsSnapshot =
            updateUnderlyingDnsLocked(
                rawDnsAddresses = rawDnsAddresses,
                clearStaleOnEmpty = switched && previous != null,
            )
        return PendingNetworkSideEffects(
            shouldApplyUnderlyingNetworks = shouldApplyNetworks,
            underlyingNetworksToApply = if (shouldApplyNetworks) arrayOf(network) else null,
            underlyingNetworkVersion = netVer,
            dnsServersToNotify = dnsSnapshot?.first,
            dnsUpdateVersion = dnsSnapshot?.second ?: 0L,
            shouldCloseStaleConnections = closeStaleOnSwitch && previous != null && switched,
        )
    }

    private fun updateUnderlyingDnsLocked(
        rawDnsAddresses: List<String>?,
        clearStaleOnEmpty: Boolean = false,
    ): Pair<List<String>, Long>? {
        val dnsList =
            rawDnsAddresses?.let {
                sanitizeUnderlyingDnsServers(
                    rawAddresses = it,
                    ipv6Enabled = activeIpv6Enabled,
                )
            } ?: emptyList()
        return when {
            shouldNotifyDnsUpdate(lastNotifiedDnsServers, dnsList) -> {
                lastNotifiedDnsServers = dnsList
                val version = dnsUpdateVersion.incrementAndGet()
                dnsList to version
            }

            clearStaleOnEmpty && dnsList.isEmpty() && shouldNotifyDnsClearedOnLost(lastNotifiedDnsServers) -> {
                lastNotifiedDnsServers = emptyList()
                val version = dnsUpdateVersion.incrementAndGet()
                emptyList<String>() to version
            }

            else -> {
                null
            }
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
        ): Boolean = VpnUnderlyingNetworkPolicy.isCallbackGenerationActive(callbackToken, currentToken)

        internal fun shouldNotifyDnsClearedOnLost(previousDns: List<String>): Boolean = VpnUnderlyingNetworkPolicy.shouldNotifyDnsClearedOnLost(previousDns)

        internal fun shouldQueryLinkPropertiesOnCapabilitiesChanged(
            currentHandle: Long?,
            callbackHandle: Long,
        ): Boolean = VpnUnderlyingNetworkPolicy.shouldQueryLinkPropertiesOnCapabilitiesChanged(currentHandle, callbackHandle)

        internal fun shouldBindNetworkOnLinkPropertiesChanged(
            hasInternet: Boolean,
            isNotVpn: Boolean,
        ): Boolean = VpnUnderlyingNetworkPolicy.shouldBindNetworkOnLinkPropertiesChanged(hasInternet, isNotVpn)

        internal fun sanitizeUnderlyingDnsServers(
            rawAddresses: List<String>,
            ipv6Enabled: Boolean,
        ): List<String> = VpnUnderlyingNetworkPolicy.sanitizeUnderlyingDnsServers(rawAddresses, ipv6Enabled)

        internal fun shouldNotifyDnsUpdate(
            previous: List<String>,
            next: List<String>,
        ): Boolean = VpnUnderlyingNetworkPolicy.shouldNotifyDnsUpdate(previous, next)

        internal fun shouldClearUnderlyingNetwork(
            currentHandle: Long?,
            lostHandle: Long,
        ): Boolean = VpnUnderlyingNetworkPolicy.shouldClearUnderlyingNetwork(currentHandle, lostHandle)

        internal fun shouldManageUnderlyingNetworksExplicitly(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = VpnUnderlyingNetworkPolicy.shouldManageUnderlyingNetworksExplicitly(sdkInt)

        internal fun shouldAcceptUnderlyingCandidate(
            hasInternet: Boolean,
            isNotVpn: Boolean,
            isValidated: Boolean,
            hasExistingDifferentNetwork: Boolean,
            isDefaultNetworkCallback: Boolean = true,
            canPreemptExistingNetwork: Boolean = true,
        ): Boolean =
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = hasInternet,
                isNotVpn = isNotVpn,
                isValidated = isValidated,
                hasExistingDifferentNetwork = hasExistingDifferentNetwork,
                isDefaultNetworkCallback = isDefaultNetworkCallback,
                canPreemptExistingNetwork = canPreemptExistingNetwork,
            )
    }
}
