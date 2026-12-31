package com.clashflux.android.core

import android.os.Build
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class VpnTunnelBuilderTest {
    private class FakeVpnBuilderAdapter(
        private val failOnIpv6Address: Boolean = false,
        private val failingDisallowedPackages: Set<String> = emptySet(),
        private val failingAllowedPackages: Set<String> = emptySet(),
    ) : VpnBuilderAdapter {
        var recordedSession: String? = null
        var recordedBlocking: Boolean? = null
        var recordedMtu: Int? = null
        var allowBypassCalled: Boolean = false
        var meteredValue: Boolean? = null
        val addresses = mutableListOf<Pair<String, Int>>()
        val dnsServers = mutableListOf<String>()
        val stringRoutes = mutableListOf<Pair<String, Int>>()
        val inetRoutes = mutableListOf<VpnRouteCalculator.CidrRoute>()
        val excludedRoutes = mutableListOf<VpnRouteCalculator.CidrRoute>()
        val disallowedApps = mutableListOf<String>()
        val allowedApps = mutableListOf<String>()

        override fun setSession(session: String) {
            this.recordedSession = session
        }

        override fun setBlocking(blocking: Boolean) {
            this.recordedBlocking = blocking
        }

        override fun setMtu(mtu: Int) {
            this.recordedMtu = mtu
        }

        override fun addAddress(
            address: String,
            prefixLength: Int,
        ) {
            if (failOnIpv6Address && address.contains(':')) {
                throw IllegalArgumentException("IPv6 unsupported")
            }
            addresses.add(address to prefixLength)
        }

        override fun addDnsServer(address: String) {
            dnsServers.add(address)
        }

        override fun allowBypass() {
            allowBypassCalled = true
        }

        override fun setMetered(isMetered: Boolean) {
            meteredValue = isMetered
        }

        override fun addRoute(
            address: String,
            prefixLength: Int,
        ) {
            stringRoutes.add(address to prefixLength)
        }

        override fun addRoute(
            address: InetAddress,
            prefixLength: Int,
        ) {
            inetRoutes.add(VpnRouteCalculator.CidrRoute(address, prefixLength))
        }

        override fun excludeRoute(
            address: InetAddress,
            prefixLength: Int,
        ) {
            excludedRoutes.add(VpnRouteCalculator.CidrRoute(address, prefixLength))
        }

        override fun addDisallowedApplication(packageName: String) {
            if (packageName in failingDisallowedPackages) {
                throw IllegalStateException("Package not found: $packageName")
            }
            disallowedApps.add(packageName)
        }

        override fun addAllowedApplication(packageName: String) {
            if (packageName in failingAllowedPackages) {
                throw IllegalStateException("Package not found: $packageName")
            }
            allowedApps.add(packageName)
        }
    }

    @Test
    fun `configureBuilder sets core IPv4 parameters and gates setMetered on API 29`() {
        val settings = AppSettings(bypassLan = false, ipv6Enabled = false, perAppMode = PerAppMode.ALL)

        val api28Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api28Builder,
            packageName = "com.clashflux.android",
            settings = settings,
            sdkInt = Build.VERSION_CODES.P,
            logWarning = {},
        )
        assertEquals("ClashFlux", api28Builder.recordedSession)
        assertEquals(false, api28Builder.recordedBlocking)
        assertEquals(ClashVpnService.TUN_MTU, api28Builder.recordedMtu)
        assertEquals(
            listOf(TunNetworkConfig.IPV4_ADDRESS to TunNetworkConfig.IPV4_PREFIX_LENGTH),
            api28Builder.addresses,
        )
        assertEquals(listOf(TunNetworkConfig.IPV4_PORTAL), api28Builder.dnsServers)
        assertTrue(api28Builder.allowBypassCalled)
        assertNull(api28Builder.meteredValue)
        assertEquals(listOf("0.0.0.0" to 0), api28Builder.stringRoutes)
        assertEquals(listOf("com.clashflux.android"), api28Builder.disallowedApps)

        val api29Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api29Builder,
            packageName = "com.clashflux.android",
            settings = settings,
            sdkInt = Build.VERSION_CODES.Q,
            logWarning = {},
        )
        assertEquals(false, api29Builder.meteredValue)
    }

    @Test
    fun `configureBuilder uses legacy complement routes on API 32 and excludeRoute on API 33+ for bypassLan`() {
        val settings = AppSettings(bypassLan = true, ipv6Enabled = false)

        val api32Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api32Builder,
            packageName = "com.clashflux.android",
            settings = settings,
            sdkInt = Build.VERSION_CODES.S_V2,
            logWarning = {},
        )
        assertTrue(api32Builder.stringRoutes.isEmpty())
        assertTrue(api32Builder.excludedRoutes.isEmpty())
        assertEquals(VpnRouteCalculator.ipv4IncludeRoutesForLegacyBypass(), api32Builder.inetRoutes)

        val api33Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api33Builder,
            packageName = "com.clashflux.android",
            settings = settings,
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = {},
        )
        assertEquals(listOf("0.0.0.0" to 0), api33Builder.stringRoutes)
        assertTrue(api33Builder.inetRoutes.isEmpty())
        assertEquals(VpnRouteCalculator.ipv4ExcludeRoutesForBypass(), api33Builder.excludedRoutes)
    }

    @Test
    fun `configureBuilder adds IPv6 routes per API level and degrades gracefully when IPv6 throws`() {
        val settingsBypass = AppSettings(bypassLan = true, ipv6Enabled = true)

        // API 33+ with IPv6 + bypassLan
        val api33Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api33Builder,
            packageName = "com.clashflux.android",
            settings = settingsBypass,
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = {},
        )
        assertEquals(
            listOf(
                TunNetworkConfig.IPV4_ADDRESS to TunNetworkConfig.IPV4_PREFIX_LENGTH,
                TunNetworkConfig.IPV6_ADDRESS to TunNetworkConfig.IPV6_PREFIX_LENGTH,
            ),
            api33Builder.addresses,
        )
        assertEquals(listOf(TunNetworkConfig.IPV4_PORTAL, TunNetworkConfig.IPV6_PORTAL), api33Builder.dnsServers)
        assertEquals(listOf("0.0.0.0" to 0, "::" to 0), api33Builder.stringRoutes)
        assertEquals(
            VpnRouteCalculator.ipv4ExcludeRoutesForBypass() + VpnRouteCalculator.ipv6ExcludeRoutesForBypass(),
            api33Builder.excludedRoutes,
        )

        // API 32 with IPv6 + bypassLan
        val api32Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = api32Builder,
            packageName = "com.clashflux.android",
            settings = settingsBypass,
            sdkInt = Build.VERSION_CODES.S_V2,
            logWarning = {},
        )
        assertEquals(
            VpnRouteCalculator.ipv4IncludeRoutesForLegacyBypass() + VpnRouteCalculator.ipv6IncludeRoutesForLegacyBypass(),
            api32Builder.inetRoutes,
        )

        // IPv6 enabled without bypassLan -> adds "::/0"
        val fullIpv6Builder = FakeVpnBuilderAdapter()
        VpnTunnelBuilder.configureBuilder(
            builder = fullIpv6Builder,
            packageName = "com.clashflux.android",
            settings = AppSettings(bypassLan = false, ipv6Enabled = true),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = {},
        )
        assertEquals(listOf("0.0.0.0" to 0, "::" to 0), fullIpv6Builder.stringRoutes)

        // IPv6 failure must log warning and NOT break IPv4 or per-app rules
        val warnings = mutableListOf<String>()
        val failingIpv6Builder = FakeVpnBuilderAdapter(failOnIpv6Address = true)
        VpnTunnelBuilder.configureBuilder(
            builder = failingIpv6Builder,
            packageName = "com.clashflux.android",
            settings =
                AppSettings(
                    bypassLan = false,
                    ipv6Enabled = true,
                    perAppMode = PerAppMode.BYPASS_SELECTED,
                    perAppPackages = setOf("com.example.bypass"),
                ),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = { warnings.add(it) },
        )
        assertEquals(1, warnings.size)
        assertEquals(listOf("0.0.0.0" to 0), failingIpv6Builder.stringRoutes)
        assertEquals(listOf(TunNetworkConfig.IPV4_PORTAL), failingIpv6Builder.dnsServers)
        assertTrue(failingIpv6Builder.disallowedApps.contains("com.clashflux.android"))
        assertTrue(failingIpv6Builder.disallowedApps.contains("com.example.bypass"))
    }

    @Test
    fun `configureBuilder applies blacklist and whitelist per-app rules and isolates per-package failures`() {
        // Blacklist mode with one invalid package throwing
        val blacklistBuilder =
            FakeVpnBuilderAdapter(
                failingDisallowedPackages = setOf("com.missing.app"),
            )
        VpnTunnelBuilder.configureBuilder(
            builder = blacklistBuilder,
            packageName = "com.clashflux.android",
            settings =
                AppSettings(
                    perAppMode = PerAppMode.BYPASS_SELECTED,
                    perAppPackages = setOf("com.missing.app", "com.valid.bypass"),
                ),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = {},
        )
        assertTrue(blacklistBuilder.allowedApps.isEmpty())
        assertTrue(blacklistBuilder.disallowedApps.contains("com.clashflux.android"))
        assertTrue(blacklistBuilder.disallowedApps.contains("com.valid.bypass"))
        assertFalse(blacklistBuilder.disallowedApps.contains("com.missing.app"))

        // Whitelist mode with one invalid package throwing (and self package excluded)
        val whitelistBuilder =
            FakeVpnBuilderAdapter(
                failingAllowedPackages = setOf("com.missing.allowed"),
            )
        VpnTunnelBuilder.configureBuilder(
            builder = whitelistBuilder,
            packageName = "com.clashflux.android",
            settings =
                AppSettings(
                    perAppMode = PerAppMode.PROXY_SELECTED,
                    perAppPackages = setOf("com.clashflux.android", "com.missing.allowed", "com.valid.proxy"),
                ),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            logWarning = {},
        )
        assertTrue(whitelistBuilder.disallowedApps.isEmpty())
        assertEquals(listOf("com.valid.proxy"), whitelistBuilder.allowedApps)
    }
}
