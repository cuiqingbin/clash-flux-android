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

@OptIn(ExperimentalCoroutinesApi::class)
class VpnUnderlyingNetworkCallbackCoordinatorTest {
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

    private class FakePlatform : UnderlyingNetworkPlatform {
        var active: Network? = null
        var activeError: Throwable? = null
        var capsError: Throwable? = null
        val capsMap = IdentityHashMap<Network, NetworkCapabilitiesSnapshot>()
        val dnsMap = IdentityHashMap<Network, List<String>>()
        val handleMap = IdentityHashMap<Network, Long>()

        fun registerNetwork(
            network: Network,
            handle: Long,
            caps: NetworkCapabilitiesSnapshot?,
            dns: List<String>? = null,
        ) {
            handleMap[network] = handle
            if (caps != null) capsMap[network] = caps
            if (dns != null) dnsMap[network] = dns
        }

        override fun activeNetwork(): Network? {
            activeError?.let { throw it }
            return active
        }

        override fun getNetworkCapabilities(network: Network): NetworkCapabilitiesSnapshot? {
            capsError?.let { throw it }
            return capsMap[network]
        }

        override fun getDnsServerAddresses(network: Network): List<String>? = dnsMap[network]

        override fun networkHandleOf(network: Network): Long = handleMap[network] ?: error("Missing fake handle")

        override fun isSameNetwork(
            first: Network?,
            second: Network?,
        ): Boolean = first === second

        override fun registerDefaultNetworkCallback(
            listener: UnderlyingNetworkListener,
        ): UnderlyingNetworkRegistration =
            object : UnderlyingNetworkRegistration {
                override fun unregister() = Unit
            }

        override fun registerFallbackNetworkCallback(
            listener: UnderlyingNetworkListener,
        ): UnderlyingNetworkRegistration =
            object : UnderlyingNetworkRegistration {
                override fun unregister() = Unit
            }
    }

    @Test
    fun `platform safe helpers degrade exceptions and filter non-physical networks`() {
        val platform = FakePlatform()
        val warnings = mutableListOf<String>()
        val net = allocateFakeNetwork()

        platform.activeError = SecurityException("denied")
        assertNull(platform.safeActiveNetwork("test") { warnings.add(it) })
        assertEquals(1, warnings.size)
        assertTrue(warnings.first().contains("activeNetwork"))

        platform.activeError = null
        platform.active = net
        platform.capsError = IllegalStateException("broken")
        assertNull(platform.safeGetNetworkCapabilities(net, "test") { warnings.add(it) })
        assertEquals(2, warnings.size)

        // VPN 或无互联网能力网络应被忽略
        platform.capsError = null
        platform.registerNetwork(
            net,
            handle = 1L,
            caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = false, isValidated = true),
        )
        assertNull(platform.findInitialPhysicalNetwork("test") { warnings.add(it) })

        platform.registerNetwork(
            net,
            handle = 1L,
            caps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true),
        )
        assertSame(net, platform.findInitialPhysicalNetwork("test") { warnings.add(it) })
    }

    @Test
    fun `coordinator guards stale generation tokens and forwards accepted onAvailable and onCapabilitiesChanged`() =
        runTest {
            val platform = FakePlatform()
            val notifiedDns = mutableListOf<List<String>>()
            var closeConnectionsCalls = 0
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = { closeConnectionsCalls++ },
                    sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                    platformProvider = { platform },
                    logWarning = {},
                )

            val (cbToken, localToken) = monitor.beginRegistrationTokens()!!
            val coordinator = VpnUnderlyingNetworkCallbackCoordinator(monitor, platform, cbToken, localToken)

            val net1 = allocateFakeNetwork()
            val net2 = allocateFakeNetwork()
            val validCaps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true)
            platform.registerNetwork(net1, handle = 101L, caps = validCaps, dns = listOf("1.1.1.1"))
            platform.registerNetwork(net2, handle = 102L, caps = validCaps, dns = listOf("8.8.8.8"))

            // 陈旧令牌不触发任何状态更新
            val staleCoordinator =
                VpnUnderlyingNetworkCallbackCoordinator(monitor, platform, cbToken - 1L, localToken)
            staleCoordinator.onAvailable(net1)
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)

            // 合法令牌触发网络与 DNS 同步
            coordinator.onAvailable(net1)
            runCurrent()
            assertSame(net1, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("1.1.1.1:53")), notifiedDns)

            // 同 handle 的 onCapabilitiesChanged 不重复切换
            coordinator.onCapabilitiesChanged(net1, validCaps)
            runCurrent()
            assertEquals(0, closeConnectionsCalls)

            // 不同 handle 的 onCapabilitiesChanged 触发切换并清理旧连接
            coordinator.onCapabilitiesChanged(net2, validCaps)
            runCurrent()
            assertSame(net2, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("1.1.1.1:53"), listOf("8.8.8.8:53")), notifiedDns)
            assertEquals(1, closeConnectionsCalls)
        }

    @Test
    fun `coordinator forwards onLinkPropertiesChanged and switches to replacement network onLost`() =
        runTest {
            val platform = FakePlatform()
            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
                    notifyDnsChanged = { notifiedDns.add(it) },
                    closeAllConnections = {},
                    sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                    platformProvider = { platform },
                    logWarning = {},
                )

            val (cbToken, localToken) = monitor.beginRegistrationTokens()!!
            val coordinator = VpnUnderlyingNetworkCallbackCoordinator(monitor, platform, cbToken, localToken)

            val wifi = allocateFakeNetwork()
            val cellular = allocateFakeNetwork()
            val validCaps = NetworkCapabilitiesSnapshot(hasInternet = true, isNotVpn = true, isValidated = true)
            platform.registerNetwork(wifi, handle = 201L, caps = validCaps, dns = listOf("9.9.9.9"))
            platform.registerNetwork(cellular, handle = 202L, caps = validCaps, dns = listOf("223.5.5.5"))

            // 当前网络为空时，onLinkPropertiesChanged 校验能力后绑定网络并更新 DNS
            coordinator.onLinkPropertiesChanged(wifi, listOf("9.9.9.9"))
            assertSame(wifi, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("9.9.9.9:53")), notifiedDns)

            // 非当前网络丢失时忽略
            coordinator.onLost(cellular)
            assertSame(wifi, VpnServiceStateBus.currentUnderlyingNetwork)

            // 当前网络丢失且存在替代物理网络时自动切换
            platform.active = cellular
            coordinator.onLost(wifi)
            runCurrent()
            assertSame(cellular, VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(listOf(listOf("9.9.9.9:53"), listOf("223.5.5.5:53")), notifiedDns)

            // 当前网络丢失且无替代网络时清空底层网络与 DNS
            platform.active = null
            coordinator.onLost(cellular)
            assertNull(VpnServiceStateBus.currentUnderlyingNetwork)
            assertEquals(emptyList<String>(), notifiedDns.last())
        }
}
