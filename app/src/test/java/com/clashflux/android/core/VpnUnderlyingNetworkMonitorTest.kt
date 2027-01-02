package com.clashflux.android.core

import android.net.Network
import android.os.Build
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class VpnUnderlyingNetworkMonitorTest {
    @Before
    fun setUp() {
        VpnServiceStateBus.resetForTesting()
        VpnUnderlyingNetworkMonitor.resetForTesting()
    }

    @After
    fun tearDown() {
        VpnServiceStateBus.resetForTesting()
        VpnUnderlyingNetworkMonitor.resetForTesting()
    }

    private fun allocateFakeNetwork(): Network {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(Network::class.java) as Network
    }

    private class FakeUnderlyingNetworkPlatform : UnderlyingNetworkPlatform {
        var currentActiveNetwork: Network? = null
        val capabilities = IdentityHashMap<Network, NetworkCapabilitiesSnapshot>()
        val dnsServers = IdentityHashMap<Network, List<String>>()
        val handles = IdentityHashMap<Network, Long>()

        var failDefaultRegistration: Boolean = false
        var failFallbackRegistration: Boolean = false
        var activeNetworkError: Throwable? = null
        var getNetworkCapabilitiesError: Throwable? = null
        var onBeforeDefaultRegisterCommit: (() -> Unit)? = null
        var onActiveNetworkQuery: (() -> Unit)? = null

        var defaultRegisterCount: Int = 0
        var fallbackRegisterCount: Int = 0
        var unregisterCount: Int = 0

        val registeredListeners = mutableListOf<UnderlyingNetworkListener>()
        val activeListeners = mutableListOf<UnderlyingNetworkListener>()

        fun addNetwork(
            network: Network,
            handle: Long,
            caps: NetworkCapabilitiesSnapshot?,
            dns: List<String>? = null,
        ) {
            handles[network] = handle
            if (caps != null) capabilities[network] = caps
            if (dns != null) dnsServers[network] = dns
        }

        override fun activeNetwork(): Network? {
            onActiveNetworkQuery?.invoke()
            activeNetworkError?.let { throw it }
            return currentActiveNetwork
        }

        override fun getNetworkCapabilities(network: Network): NetworkCapabilitiesSnapshot? {
            getNetworkCapabilitiesError?.let { throw it }
            return capabilities[network]
        }

        override fun getDnsServerAddresses(network: Network): List<String>? = dnsServers[network]

        override fun networkHandleOf(network: Network): Long = handles[network] ?: error("Missing handle for fake network")

        override fun isSameNetwork(
            first: Network?,
            second: Network?,
        ): Boolean = first === second

        override fun registerDefaultNetworkCallback(
            listener: UnderlyingNetworkListener,
        ): UnderlyingNetworkRegistration {
            defaultRegisterCount++
            if (failDefaultRegistration) {
                throw SecurityException("default callback unavailable")
            }
            registeredListeners.add(listener)
            activeListeners.add(listener)
            onBeforeDefaultRegisterCommit?.invoke()
            return object : UnderlyingNetworkRegistration {
                override fun unregister() {
                    unregisterCount++
                    activeListeners.remove(listener)
                }
            }
        }

        override fun registerFallbackNetworkCallback(
            listener: UnderlyingNetworkListener,
        ): UnderlyingNetworkRegistration {
            fallbackRegisterCount++
            if (failFallbackRegistration) {
                throw IllegalStateException("fallback callback unavailable")
            }
            registeredListeners.add(listener)
            activeListeners.add(listener)
            return object : UnderlyingNetworkRegistration {
                override fun unregister() {
                    unregisterCount++
                    activeListeners.remove(listener)
                }
            }
        }
    }

    @Test
    fun `findInitialPhysicalNetwork accepts only non-VPN internet network`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    platformProvider = { platform },
                    logWarning = {},
                )

            // No active network
            assertNull(monitor.findInitialPhysicalNetwork(platform))

            // Active network without capabilities
            val netNoCaps = allocateFakeNetwork()
            platform.addNetwork(netNoCaps, handle = 1L, caps = null)
            platform.currentActiveNetwork = netNoCaps
            assertNull(monitor.findInitialPhysicalNetwork(platform))

            // VPN network (isNotVpn = false)
            val vpnNet = allocateFakeNetwork()
            platform.addNetwork(
                vpnNet,
                handle = 2L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = false, isValidated = true),
            )
            platform.currentActiveNetwork = vpnNet
            assertNull(monitor.findInitialPhysicalNetwork(platform))

            // Non-internet network
            val localNet = allocateFakeNetwork()
            platform.addNetwork(
                localNet,
                handle = 3L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = false, isNotVpn = true, isValidated = true),
            )
            platform.currentActiveNetwork = localNet
            assertNull(monitor.findInitialPhysicalNetwork(platform))

            // Valid physical network
            val wifiNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 4L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = false),
            )
            platform.currentActiveNetwork = wifiNet
            assertSame(wifiNet, monitor.findInitialPhysicalNetwork(platform))
        }

    @Test
    fun `register binds initial physical network, sanitizes DNS, and respects API 28 vs 29 explicit underlying networks`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 100L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("172.19.0.2", "fe80::1%wlan0", "223.5.5.5", "223.5.5.5:53", "2400:3200::1"),
            )

            val appliedNetworksApi28 = mutableListOf<Array<Network>?>()
            val notifiedDnsApi28 = mutableListOf<List<String>>()
            val closeCallsApi28 = AtomicInteger(0)

            val monitorApi28 =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworksApi28.add(it) },
                    notifyDnsChanged = { notifiedDnsApi28.add(it) },
                    closeAllConnections = { closeCallsApi28.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.P },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitorApi28.register(
                initialPhysicalNetwork = wifiNet,
                ipv6Enabled = false,
                clearGlobalStateOnReset = true,
            )
            runCurrent()

            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, appliedNetworksApi28.size)
            assertSame(wifiNet, appliedNetworksApi28.single()?.single())
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDnsApi28)
            assertEquals(0, closeCallsApi28.get())

            // API 29+ should NOT call setUnderlyingNetworks explicitly
            val appliedNetworksApi29 = mutableListOf<Array<Network>?>()
            val notifiedDnsApi29 = mutableListOf<List<String>>()
            val monitorApi29 =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworksApi29.add(it) },
                    notifyDnsChanged = { notifiedDnsApi29.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )
            monitorApi29.register(
                initialPhysicalNetwork = wifiNet,
                ipv6Enabled = true,
                clearGlobalStateOnReset = true,
            )
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertTrue(appliedNetworksApi29.isEmpty())
            assertEquals(listOf(listOf("223.5.5.5:53", "[2400:3200::1]:53")), notifiedDnsApi29)
        }

    @Test
    fun `register falls back to NetworkRequest when default callback fails and enforces validated switch in fallback mode`() =
        runTest {
            val platform =
                FakeUnderlyingNetworkPlatform().apply {
                    failDefaultRegistration = true
                }
            val wifiNet = allocateFakeNetwork()
            val unvalidatedCellNet = allocateFakeNetwork()
            val validatedCellNet = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                unvalidatedCellNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = false),
                dns = listOf("119.29.29.29"),
            )
            platform.addNetwork(
                validatedCellNet,
                handle = 30L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("1.1.1.1"),
            )

            val warnings = mutableListOf<String>()
            val closeCalls = AtomicInteger(0)
            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = { warnings.add(it) },
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            assertEquals(1, platform.defaultRegisterCount)
            assertEquals(1, platform.fallbackRegisterCount)
            assertEquals(1, warnings.size)

            val listener = platform.activeListeners.single()
            platform.currentActiveNetwork = wifiNet
            // In fallback mode, switching to a different unvalidated network must be rejected
            listener.onAvailable(unvalidatedCellNet)
            runCurrent()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(0, closeCalls.get())

            // Validated different network is accepted when it becomes activeNetwork and closes stale connections
            platform.currentActiveNetwork = validatedCellNet
            listener.onAvailable(validatedCellNet)
            runCurrent()
            assertSame(validatedCellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, closeCalls.get())
            assertEquals(listOf(listOf("223.5.5.5:53"), listOf("1.1.1.1:53")), notifiedDns)
        }

    @Test
    fun `callbacks coordinate onAvailable, onCapabilitiesChanged, onLinkPropertiesChanged, DNS dedup, and onLost`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            val vpnNet = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 1L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNet,
                handle = 2L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("119.29.29.29"),
            )
            platform.addNetwork(
                vpnNet,
                handle = 3L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = false, isValidated = true),
                dns = listOf("172.19.0.2"),
            )

            val appliedNetworks = mutableListOf<Array<Network>?>()
            val notifiedDns = mutableListOf<List<String>>()
            val closeCalls = AtomicInteger(0)

            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworks.add(it) },
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.P },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitor.register(initialPhysicalNetwork = null, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()

            // onLinkPropertiesChanged with no current network ignores VPN network
            listener.onLinkPropertiesChanged(vpnNet, listOf("8.8.8.8"))
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertTrue(notifiedDns.isEmpty())

            // onLinkPropertiesChanged binds valid physical network when current is null
            listener.onLinkPropertiesChanged(wifiNet, listOf("223.5.5.5", "172.19.0.2"))
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, appliedNetworks.size)
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // Duplicate DNS on same network does NOT re-notify
            listener.onLinkPropertiesChanged(wifiNet, listOf("223.5.5.5"))
            assertEquals(1, notifiedDns.size)

            // Updated DNS on same network notifies
            listener.onLinkPropertiesChanged(wifiNet, listOf("223.5.5.5", "223.6.6.6"))
            assertEquals(listOf(listOf("223.5.5.5:53"), listOf("223.5.5.5:53", "223.6.6.6:53")), notifiedDns)

            // onCapabilitiesChanged for SAME network does NOT re-switch or close connections
            listener.onCapabilitiesChanged(
                wifiNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            runCurrent()
            assertEquals(0, closeCalls.get())

            // onCapabilitiesChanged for DIFFERENT physical network switches, updates DNS, and closes stale connections
            listener.onCapabilitiesChanged(
                cellNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, closeCalls.get())
            assertEquals(listOf("119.29.29.29:53"), notifiedDns.last())

            // onLost for non-current network is ignored
            listener.onLost(wifiNet)
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, closeCalls.get())

            // onLost for current network clears state, notifies empty DNS once, and closes stale connections
            listener.onLost(cellNet)
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertNull(appliedNetworks.last())
            assertEquals(emptyList<String>(), notifiedDns.last())
            assertEquals(2, closeCalls.get())
        }

    @Test
    fun `generation token rejects stale callbacks and unregisters immediately if invalidated during register`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 1L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNet,
                handle = 2L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("8.8.8.8"),
            )

            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            // Race: close() happens while registerDefaultNetworkCallback is in flight -> auto-unregister
            platform.onBeforeDefaultRegisterCommit = {
                monitor.close(clearGlobalState = false)
            }
            monitor.register(initialPhysicalNetwork = null, ipv6Enabled = false, clearGlobalStateOnReset = false)
            assertEquals(1, platform.unregisterCount)
            assertTrue(platform.activeListeners.isEmpty())

            // Stale listener callback after close must be completely ignored
            platform.registeredListeners.first().onAvailable(wifiNet)
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertTrue(notifiedDns.isEmpty())
        }

    @Test
    fun `unregister with clearGlobalState false preserves newer instance global state while true clears it`() =
        runTest {
            val platform1 = FakeUnderlyingNetworkPlatform()
            val platform2 = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()

            platform1.addNetwork(
                wifiNet,
                handle = 1L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform2.addNetwork(
                cellNet,
                handle = 2L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("1.1.1.1"),
            )

            val monitor1 =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = {},
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform1 },
                    logWarning = {},
                )
            val monitor2 =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = {},
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform2 },
                    logWarning = {},
                )

            monitor1.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)

            // Newer monitor2 takes over global state
            monitor2.register(initialPhysicalNetwork = cellNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)

            // Old monitor1 unregisters with clearGlobalState = false -> must NOT wipe monitor2's global state
            monitor1.unregister(clearGlobalState = false)
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, platform1.unregisterCount)

            // Stale callback on monitor1's old listener must not overwrite monitor2's network
            platform1.registeredListeners.single().onAvailable(wifiNet)
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)

            // Active monitor2 unregisters with clearGlobalState = true -> clears global state
            monitor2.unregister(clearGlobalState = true)
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, platform2.unregisterCount)
        }

    @Test
    fun `onLost in fallback mode probes and rebinds unvalidated active physical network`() =
        runTest {
            val platform =
                FakeUnderlyingNetworkPlatform().apply {
                    failDefaultRegistration = true
                }
            val wifiNet = allocateFakeNetwork()
            val unvalidatedCellNet = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                unvalidatedCellNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = false),
                dns = listOf("119.29.29.29"),
            )

            val appliedNetworks = mutableListOf<Array<Network>?>()
            val notifiedDns = mutableListOf<List<String>>()
            val closeCalls = AtomicInteger(0)

            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworks.add(it) },
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.P },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()

            // Unvalidated cellular is rejected while Wi-Fi is active in fallback mode
            listener.onAvailable(unvalidatedCellNet)
            runCurrent()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)

            // Wi-Fi drops while Android's activeNetwork is the unvalidated cellular network
            platform.currentActiveNetwork = unvalidatedCellNet
            listener.onLost(wifiNet)
            runCurrent()

            assertSame(unvalidatedCellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertSame(unvalidatedCellNet, appliedNetworks.last()?.single())
            assertEquals(listOf(listOf("223.5.5.5:53"), listOf("119.29.29.29:53")), notifiedDns)
            assertEquals(1, closeCalls.get())
        }

    @Test
    fun `onLost clears stale DNS when replacement physical network has no valid DNS`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNoDns = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNoDns,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = false),
                dns = listOf("172.19.0.2"), // filtered out -> effectively no valid DNS
            )

            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            platform.currentActiveNetwork = cellNoDns
            listener.onLost(wifiNet)
            runCurrent()

            assertSame(cellNoDns, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53"), emptyList()), notifiedDns)
        }

    @Test
    fun `onLost falls back to clearing when activeNetwork is lost network or VPN and respects concurrent switch`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val wifiSameHandle = allocateFakeNetwork()
            val vpnNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            val fasterNet = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                wifiSameHandle,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                vpnNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = false, isValidated = true),
                dns = listOf("172.19.0.2"),
            )
            platform.addNetwork(
                cellNet,
                handle = 30L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("119.29.29.29"),
            )
            platform.addNetwork(
                fasterNet,
                handle = 40L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("1.1.1.1"),
            )

            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            // 1. activeNetwork still points to lost handle -> clears state
            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener1 = platform.activeListeners.single()
            platform.currentActiveNetwork = wifiSameHandle
            listener1.onLost(wifiNet)
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(emptyList<String>(), notifiedDns.last())

            // 2. activeNetwork is a VPN network -> clears state
            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener2 = platform.activeListeners.single()
            platform.currentActiveNetwork = vpnNet
            listener2.onLost(wifiNet)
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)

            // 3. Concurrent onAvailable switches to fasterNet during unlocked probe -> onLost does not overwrite it
            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener3 = platform.activeListeners.single()
            platform.currentActiveNetwork = cellNet
            var triggeredConcurrentSwitch = false
            platform.onActiveNetworkQuery = {
                if (!triggeredConcurrentSwitch) {
                    triggeredConcurrentSwitch = true
                    listener3.onAvailable(fasterNet)
                }
            }
            listener3.onLost(wifiNet)
            runCurrent()
            assertSame(fasterNet, VpnServiceStateBus.currentUnderlyingNetwork)
        }

    @Test
    fun `findInitialPhysicalNetwork catches activeNetwork and getNetworkCapabilities exceptions and recovers`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 100L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            platform.currentActiveNetwork = wifiNet

            val warnings = mutableListOf<String>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    platformProvider = { platform },
                    logWarning = { warnings.add(it) },
                )

            // activeNetwork() 抛 SecurityException 时降级返回 null 并记录告警
            platform.activeNetworkError = SecurityException("b/175055271 activeNetwork denied")
            assertNull(monitor.findInitialPhysicalNetwork(platform))
            assertEquals(1, warnings.size)
            assertTrue(warnings.last().contains("findInitialPhysicalNetwork"))
            assertTrue(warnings.last().contains("SecurityException"))

            // getNetworkCapabilities() 抛 RuntimeException 时降级返回 null 并记录告警
            platform.activeNetworkError = null
            platform.getNetworkCapabilitiesError = RuntimeException("binder failure")
            assertNull(monitor.findInitialPhysicalNetwork(platform))
            assertEquals(2, warnings.size)
            assertTrue(warnings.last().contains("RuntimeException"))

            // 异常恢复后可正常探测到物理网络
            platform.getNetworkCapabilitiesError = null
            assertSame(wifiNet, monitor.findInitialPhysicalNetwork(platform))
        }

    @Test
    fun `onAvailable and onLinkPropertiesChanged catch getNetworkCapabilities exceptions and recover`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("119.29.29.29"),
            )

            val warnings = mutableListOf<String>()
            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = { warnings.add(it) },
                )

            monitor.register(initialPhysicalNetwork = null, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()

            // onAvailable 查询能力抛 SecurityException 时跳过绑定且不崩溃
            platform.getNetworkCapabilitiesError = SecurityException("OEM capability bug")
            listener.onAvailable(wifiNet)
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(1, warnings.size)
            assertTrue(warnings.last().contains("onAvailable"))

            // onLinkPropertiesChanged 在无当前网络时查询能力抛 RuntimeException 时跳过绑定且不崩溃
            platform.getNetworkCapabilitiesError = RuntimeException("transient IPC error")
            listener.onLinkPropertiesChanged(wifiNet, listOf("223.5.5.5"))
            runCurrent()
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertTrue(notifiedDns.isEmpty())
            assertEquals(2, warnings.size)
            assertTrue(warnings.last().contains("onLinkPropertiesChanged"))

            // 异常恢复后，onAvailable 与 onCapabilitiesChanged 均可正常绑定与切换物理网络
            platform.getNetworkCapabilitiesError = null
            listener.onAvailable(wifiNet)
            runCurrent()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            listener.onCapabilitiesChanged(
                cellNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf("119.29.29.29:53"), notifiedDns.last())
        }

    @Test
    fun `onLost catches replacement probe exceptions, clears state and DNS, closes stale connections, and recovers`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("119.29.29.29"),
            )

            val warnings = mutableListOf<String>()
            val appliedNetworks = mutableListOf<Array<Network>?>()
            val notifiedDns = mutableListOf<List<String>>()
            val closeCalls = AtomicInteger(0)

            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworks.add(it) },
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.P },
                    platformProvider = { platform },
                    logWarning = { warnings.add(it) },
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)

            // onLost 查找替代网络时 activeNetwork() 抛异常 -> 降级为无替代网络，执行既定清空与关闭旧连接
            platform.currentActiveNetwork = cellNet
            platform.activeNetworkError = SecurityException("activeNetwork failed during onLost")
            listener.onLost(wifiNet)
            runCurrent()

            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertNull(appliedNetworks.last())
            assertEquals(emptyList<String>(), notifiedDns.last())
            assertEquals(1, closeCalls.get())
            assertEquals(1, warnings.size)
            assertTrue(warnings.last().contains("onLost"))

            // 异常恢复后可重新绑定物理网络
            platform.activeNetworkError = null
            listener.onAvailable(cellNet)
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf("119.29.29.29:53"), notifiedDns.last())

            // onLost 查找替代网络时 getNetworkCapabilities() 抛异常 -> 同样降级清空并关闭旧连接
            platform.currentActiveNetwork = wifiNet
            platform.getNetworkCapabilitiesError = RuntimeException("capabilities failed during onLost")
            listener.onLost(cellNet)
            runCurrent()

            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertNull(appliedNetworks.last())
            assertEquals(emptyList<String>(), notifiedDns.last())
            assertEquals(2, closeCalls.get())
            assertEquals(2, warnings.size)
            assertTrue(warnings.last().contains("onLost"))
        }

    @Test
    fun `fallback mode blocks secondary validated network preemption and checks current validity when activeNetwork is unavailable`() =
        runTest {
            val platform =
                FakeUnderlyingNetworkPlatform().apply {
                    failDefaultRegistration = true
                }
            val wifiNet = allocateFakeNetwork()
            val cellNet = allocateFakeNetwork()
            val vpnNet = allocateFakeNetwork()
            val unvalidatedWifiNet = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNet,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("119.29.29.29"),
            )
            platform.addNetwork(
                vpnNet,
                handle = 30L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = false, isValidated = true),
                dns = listOf("172.19.0.2"),
            )
            platform.addNetwork(
                unvalidatedWifiNet,
                handle = 40L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = false),
                dns = listOf("223.6.6.6"),
            )

            val notifiedDns = mutableListOf<List<String>>()
            val closeCalls = AtomicInteger(0)
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            // 空态首次绑定：即使在降级模式下仍允许绑定未验证物理网络
            monitor.register(initialPhysicalNetwork = null, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val initialListener = platform.activeListeners.single()
            initialListener.onAvailable(unvalidatedWifiNet)
            runCurrent()
            assertSame(unvalidatedWifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.6.6.6:53")), notifiedDns)
            assertEquals(0, closeCalls.get())

            // 重新注册并绑定 Wi-Fi 为当前活跃网络
            notifiedDns.clear()
            platform.currentActiveNetwork = wifiNet
            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // Wi-Fi 为系统活跃网络时，次要已验证蜂窝网络反复触发 onAvailable / onCapabilitiesChanged 均不得抢占
            repeat(3) {
                listener.onAvailable(cellNet)
                listener.onCapabilitiesChanged(
                    cellNet,
                    NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                )
            }
            runCurrent()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)
            assertEquals(0, closeCalls.get())

            // activeNetwork 为 null、VPN 或抛出异常时，只要当前 Wi-Fi 能力仍有效就拒绝次要网络抢占
            platform.currentActiveNetwork = null
            listener.onCapabilitiesChanged(
                cellNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            platform.currentActiveNetwork = vpnNet
            listener.onAvailable(cellNet)
            platform.activeNetworkError = SecurityException("activeNetwork restricted")
            listener.onCapabilitiesChanged(
                cellNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            runCurrent()
            assertSame(wifiNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(0, closeCalls.get())

            // 当 activeNetwork 为 VPN 且当前 Wi-Fi 失效后，允许已验证蜂窝网络接管并关闭旧连接
            platform.activeNetworkError = null
            platform.currentActiveNetwork = vpnNet
            platform.capabilities[wifiNet] =
                NetworkCapabilitiesSnapshot(hasInternet = false, isNotVpn = true, isValidated = false)
            listener.onCapabilitiesChanged(
                cellNet,
                NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
            )
            runCurrent()
            assertSame(cellNet, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53"), listOf("119.29.29.29:53")), notifiedDns)
            assertEquals(1, closeCalls.get())
        }

    @Test
    fun `direct onAvailable switch clears stale DNS when new network returns null DNS and resumes onLinkPropertiesChanged`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellNullDns = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellNullDns,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = null,
            )

            val notifiedDns = mutableListOf<List<String>>()
            val closeCalls = AtomicInteger(0)
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeCalls.incrementAndGet() },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = false, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // 直接切换至 getDnsServerAddresses 返回 null 的蜂窝网络：清空旧 DNS
            listener.onAvailable(cellNullDns)
            runCurrent()
            assertSame(cellNullDns, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53"), emptyList()), notifiedDns)
            assertEquals(1, closeCalls.get())

            // 同一网络再次触发空 DNS 回调不得重复发送空列表
            listener.onAvailable(cellNullDns)
            listener.onLinkPropertiesChanged(cellNullDns, emptyList())
            runCurrent()
            assertEquals(listOf(listOf("223.5.5.5:53"), emptyList()), notifiedDns)

            // 后续 onLinkPropertiesChanged 收到有效 DNS（即便与旧网相同）应正常恢复下发
            listener.onLinkPropertiesChanged(cellNullDns, listOf("223.5.5.5"))
            runCurrent()
            assertEquals(
                listOf(listOf("223.5.5.5:53"), emptyList(), listOf("223.5.5.5:53")),
                notifiedDns,
            )
        }

    @Test
    fun `direct onAvailable switch clears stale DNS when new network only returns link-local DNS`() =
        runTest {
            val platform = FakeUnderlyingNetworkPlatform()
            val wifiNet = allocateFakeNetwork()
            val cellLinkLocalDns = allocateFakeNetwork()
            val anotherCellNoDns = allocateFakeNetwork()

            platform.addNetwork(
                wifiNet,
                handle = 10L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("223.5.5.5"),
            )
            platform.addNetwork(
                cellLinkLocalDns,
                handle = 20L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("fe80::1%rmnet0"),
            )
            platform.addNetwork(
                anotherCellNoDns,
                handle = 30L,
                caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
                dns = listOf("fe80::2%rmnet1"),
            )

            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    sdkIntProvider = { Build.VERSION_CODES.Q },
                    platformProvider = { platform },
                    logWarning = {},
                )

            monitor.register(initialPhysicalNetwork = wifiNet, ipv6Enabled = true, clearGlobalStateOnReset = true)
            val listener = platform.activeListeners.single()
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // 直接切换到仅含链路本地 DNS 的蜂窝网络：清空旧 DNS
            listener.onAvailable(cellLinkLocalDns)
            runCurrent()
            assertSame(cellLinkLocalDns, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53"), emptyList()), notifiedDns)

            // 再次切换到另一张无有效 DNS 的网络：lastNotifiedDnsServers 已为空，不重复发送空列表
            listener.onAvailable(anotherCellNoDns)
            runCurrent()
            assertSame(anotherCellNoDns, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("223.5.5.5:53"), emptyList()), notifiedDns)

            // 后续 onLinkPropertiesChanged 上报有效 DNS 后恢复下发
            listener.onLinkPropertiesChanged(anotherCellNoDns, listOf("119.29.29.29"))
            runCurrent()
            assertEquals(
                listOf(listOf("223.5.5.5:53"), emptyList(), listOf("119.29.29.29:53")),
                notifiedDns,
            )
        }
}
