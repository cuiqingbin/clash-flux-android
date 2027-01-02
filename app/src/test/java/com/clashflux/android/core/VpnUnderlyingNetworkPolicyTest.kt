package com.clashflux.android.core

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnUnderlyingNetworkPolicyTest {
    @Test
    fun `generation dns-change and handle predicates satisfy policy invariants`() {
        assertTrue(VpnUnderlyingNetworkPolicy.isCallbackGenerationActive(3L, 3L))
        assertFalse(VpnUnderlyingNetworkPolicy.isCallbackGenerationActive(2L, 3L))

        assertTrue(VpnUnderlyingNetworkPolicy.shouldNotifyDnsClearedOnLost(listOf("1.1.1.1:53")))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldNotifyDnsClearedOnLost(emptyList()))

        assertTrue(VpnUnderlyingNetworkPolicy.shouldQueryLinkPropertiesOnCapabilitiesChanged(null, 10L))
        assertTrue(VpnUnderlyingNetworkPolicy.shouldQueryLinkPropertiesOnCapabilitiesChanged(10L, 11L))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldQueryLinkPropertiesOnCapabilitiesChanged(10L, 10L))

        assertTrue(VpnUnderlyingNetworkPolicy.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = true))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = false, isNotVpn = true))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldBindNetworkOnLinkPropertiesChanged(hasInternet = true, isNotVpn = false))

        assertTrue(VpnUnderlyingNetworkPolicy.shouldNotifyDnsUpdate(listOf("1.1.1.1:53"), listOf("8.8.8.8:53")))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldNotifyDnsUpdate(listOf("1.1.1.1:53"), listOf("1.1.1.1:53")))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldNotifyDnsUpdate(listOf("1.1.1.1:53"), emptyList()))

        assertTrue(VpnUnderlyingNetworkPolicy.shouldClearUnderlyingNetwork(10L, 10L))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldClearUnderlyingNetwork(10L, 11L))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldClearUnderlyingNetwork(null, 10L))
    }

    @Test
    fun `sanitizeUnderlyingDnsServers filters internal addresses normalizes hosts and handles ipv6 fallback`() {
        val mixed =
            listOf(
                " 1.1.1.1:53 ",
                "1.1.1.1",
                "172.19.0.1",
                "fdfe:dcba:9876::1",
                "fe80::1%wlan0",
                "[2606:4700:4700::1111]:53",
                "2001:4860:4860::8888%eth0",
                "[]",
                "   ",
            )

        // IPv6 开启时保留净化后的 IPv4 与 IPv6
        assertEquals(
            listOf("1.1.1.1:53", "[2606:4700:4700::1111]:53", "[2001:4860:4860::8888]:53"),
            VpnUnderlyingNetworkPolicy.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = true),
        )

        // IPv6 关闭且存在 IPv4 时优先仅输出 IPv4
        assertEquals(
            listOf("1.1.1.1:53"),
            VpnUnderlyingNetworkPolicy.sanitizeUnderlyingDnsServers(mixed, ipv6Enabled = false),
        )

        // IPv6 关闭但仅有 IPv6 DNS 时回退保留 IPv6，避免无 DNS 可用
        assertEquals(
            listOf("[2606:4700:4700::1111]:53"),
            VpnUnderlyingNetworkPolicy.sanitizeUnderlyingDnsServers(
                listOf("2606:4700:4700::1111", "fe80::1"),
                ipv6Enabled = false,
            ),
        )
    }

    @Test
    fun `sdk management flag and candidate acceptance enforce validation rules`() {
        assertTrue(VpnUnderlyingNetworkPolicy.shouldManageUnderlyingNetworksExplicitly(Build.VERSION_CODES.P))
        assertFalse(VpnUnderlyingNetworkPolicy.shouldManageUnderlyingNetworksExplicitly(Build.VERSION_CODES.Q))

        assertFalse(
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = false,
                isNotVpn = true,
                isValidated = true,
                hasExistingDifferentNetwork = false,
            ),
        )
        assertFalse(
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = false,
                isValidated = true,
                hasExistingDifferentNetwork = false,
            ),
        )

        // Fallback 回调模式下若已有不同网络且候选未通过 validated，则拒绝抢占
        assertFalse(
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false,
            ),
        )
        assertTrue(
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = true,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = false,
            ),
        )
        // 默认网络回调模式下即使未 validated 也接受系统指定默认网络
        assertTrue(
            VpnUnderlyingNetworkPolicy.shouldAcceptUnderlyingCandidate(
                hasInternet = true,
                isNotVpn = true,
                isValidated = false,
                hasExistingDifferentNetwork = true,
                isDefaultNetworkCallback = true,
            ),
        )
    }
}
