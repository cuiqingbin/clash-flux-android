package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DnsSecuritySanitizer] 的独立纯 JVM 单元测试，覆盖 `sanitizeDnsMap` 与 `isSafeDnsUpstream` 的核心安全净化与边界分支。
 */
class DnsSecuritySanitizerTest {
    @Test
    fun sanitizeDnsMap_stripsListenCaseInsensitivelyAndKeepsSafeEntries() {
        val raw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "LISTEN" to "0.0.0.0:1053",
                "enhanced-mode" to "fake-ip",
                "nameserver" to listOf("https://1.1.1.1/dns-query", "223.5.5.5"),
            )

        val result = DnsSecuritySanitizer.sanitizeDnsMap(raw)

        assertTrue(result.modified)
        assertFalse(result.requiresDefaultFallback)
        assertFalse(result.sanitizedMap.keys.any { it.equals("listen", ignoreCase = true) })
        assertEquals(true, result.sanitizedMap["enable"])
        assertEquals("fake-ip", result.sanitizedMap["enhanced-mode"])
        assertEquals(
            listOf("https://1.1.1.1/dns-query", "223.5.5.5"),
            result.sanitizedMap["nameserver"],
        )
    }

    @Test
    fun sanitizeDnsMap_mergesAndDeduplicatesCaseConflictingUpstreamListKeys() {
        val raw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("223.5.5.5", "http://127.0.0.1/dns-query"),
                "NameServer" to listOf("223.5.5.5", "https://1.1.1.1/dns-query"),
                "Fallback" to listOf("1.1.1.1", "10.0.0.1"),
            )

        val result = DnsSecuritySanitizer.sanitizeDnsMap(raw)

        assertTrue(result.modified)
        assertFalse(result.requiresDefaultFallback)
        assertEquals(
            listOf("223.5.5.5", "https://1.1.1.1/dns-query"),
            result.sanitizedMap["nameserver"],
        )
        assertFalse(result.sanitizedMap.containsKey("NameServer"))
        assertEquals(listOf("1.1.1.1"), result.sanitizedMap["fallback"])
        assertFalse(result.sanitizedMap.containsKey("Fallback"))
    }

    @Test
    fun sanitizeDnsMap_handlesSingleStringUpstreamAndFiltersUnsafeOrBlank() {
        val safeRaw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to "  https://1.1.1.1/dns-query  ",
                "default-nameserver" to "223.5.5.5",
            )
        val safeResult = DnsSecuritySanitizer.sanitizeDnsMap(safeRaw)
        assertFalse(safeResult.modified)
        assertFalse(safeResult.requiresDefaultFallback)
        assertEquals("https://1.1.1.1/dns-query", safeResult.sanitizedMap["nameserver"])
        assertEquals("223.5.5.5", safeResult.sanitizedMap["default-nameserver"])

        val unsafeRaw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to "http://127.0.0.1/dns-query",
                "fallback" to "   ",
            )
        val unsafeResult = DnsSecuritySanitizer.sanitizeDnsMap(unsafeRaw)
        assertTrue(unsafeResult.modified)
        assertTrue(unsafeResult.requiresDefaultFallback)
        assertFalse(unsafeResult.sanitizedMap.containsKey("nameserver"))
        assertFalse(unsafeResult.sanitizedMap.containsKey("fallback"))
    }

    @Test
    fun sanitizeDnsMap_dropsNonListNonStringUpstreamValues() {
        val raw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to 12345,
                "default-nameserver" to true,
                "proxy-server-nameserver" to mapOf("host" to "1.1.1.1"),
                "direct-nameserver" to listOf("192.168.1.1", ""),
            )

        val result = DnsSecuritySanitizer.sanitizeDnsMap(raw)

        assertTrue(result.modified)
        assertTrue(result.requiresDefaultFallback)
        assertFalse(result.sanitizedMap.containsKey("nameserver"))
        assertFalse(result.sanitizedMap.containsKey("default-nameserver"))
        assertFalse(result.sanitizedMap.containsKey("proxy-server-nameserver"))
        assertFalse(result.sanitizedMap.containsKey("direct-nameserver"))
    }

    @Test
    fun sanitizeDnsMap_sanitizesNameserverPolicyStringListAndInvalidBranches() {
        val raw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "Nameserver-Policy" to
                    linkedMapOf<String, Any>(
                        "geosite:cn" to "  https://dns.alidns.com/dns-query#DIRECT  ",
                        "geosite:bad-str" to "http://127.0.0.1/dns-query",
                        "geosite:google" to listOf("https://8.8.8.8/dns-query", "10.0.0.53"),
                        "geosite:all-bad-list" to listOf("127.0.0.1", "dhcp://system"),
                        "geosite:bad-type" to 42,
                    ),
            )

        val result = DnsSecuritySanitizer.sanitizeDnsMap(raw)

        assertTrue(result.modified)
        assertFalse(result.requiresDefaultFallback)
        val policy = result.sanitizedMap["nameserver-policy"] as Map<*, *>
        assertEquals(setOf("geosite:cn", "geosite:google"), policy.keys)
        assertEquals("https://dns.alidns.com/dns-query#DIRECT", policy["geosite:cn"])
        assertEquals(listOf("https://8.8.8.8/dns-query"), policy["geosite:google"])
    }

    @Test
    fun sanitizeDnsMap_removesNameserverPolicyWhenNonMapOrEmptyAfterFiltering() {
        val nonMapPolicy =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "nameserver-policy" to "not-a-map",
            )
        val nonMapResult = DnsSecuritySanitizer.sanitizeDnsMap(nonMapPolicy)
        assertTrue(nonMapResult.modified)
        assertFalse(nonMapResult.sanitizedMap.containsKey("nameserver-policy"))

        val allInvalidPolicy =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "geosite:private" to "127.0.0.1",
                        "geosite:lan" to listOf("192.168.1.1"),
                    ),
            )
        val allInvalidResult = DnsSecuritySanitizer.sanitizeDnsMap(allInvalidPolicy)
        assertTrue(allInvalidResult.modified)
        assertFalse(allInvalidResult.sanitizedMap.containsKey("nameserver-policy"))
    }

    @Test
    fun sanitizeDnsMap_sanitizesProxyServerNameserverPolicyAndMergesCaseVariants() {
        val raw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver" to listOf("https://1.1.1.1/dns-query"),
                "proxy-server-nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "proxy.example.test" to listOf("http://127.0.0.1:9090/configs", "169.254.169.254:53", "https://8.8.8.8/dns-query"),
                        "all-bad.example.test" to listOf("10.0.0.53", "192.168.1.1"),
                        "bad-type.example.test" to 42,
                    ),
                "Proxy-Server-Nameserver-Policy" to
                    linkedMapOf<String, Any>(
                        "second.example.test" to "  223.5.5.5  ",
                        "http-bad.example.test" to "http://1.1.1.1/dns-query",
                    ),
            )

        val result = DnsSecuritySanitizer.sanitizeDnsMap(raw)

        assertTrue(result.modified)
        assertFalse(result.requiresDefaultFallback)
        assertFalse(result.sanitizedMap.containsKey("Proxy-Server-Nameserver-Policy"))
        val policy = result.sanitizedMap["proxy-server-nameserver-policy"] as Map<*, *>
        assertEquals(setOf("proxy.example.test", "second.example.test"), policy.keys)
        assertEquals(listOf("https://8.8.8.8/dns-query"), policy["proxy.example.test"])
        assertEquals("223.5.5.5", policy["second.example.test"])
    }

    @Test
    fun sanitizeDnsMap_removesProxyServerNameserverPolicyWhenNonMapOrAllEntriesFiltered() {
        val nonMapPolicy =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver" to listOf("223.5.5.5"),
                "proxy-server-nameserver-policy" to "not-a-map",
            )
        val nonMapResult = DnsSecuritySanitizer.sanitizeDnsMap(nonMapPolicy)
        assertTrue(nonMapResult.modified)
        assertFalse(nonMapResult.sanitizedMap.containsKey("proxy-server-nameserver-policy"))

        val allInvalidPolicy =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver" to listOf("223.5.5.5"),
                "proxy-server-nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "proxy.example.test" to listOf("http://127.0.0.1:9090/configs", "169.254.169.254:53"),
                    ),
            )
        val allInvalidResult = DnsSecuritySanitizer.sanitizeDnsMap(allInvalidPolicy)
        assertTrue(allInvalidResult.modified)
        assertFalse(allInvalidResult.sanitizedMap.containsKey("proxy-server-nameserver-policy"))
        assertEquals(listOf("223.5.5.5"), allInvalidResult.sanitizedMap["proxy-server-nameserver"])
    }

    @Test
    fun sanitizeDnsMap_removesProxyServerNameserverPolicyWhenProxyServerNameserverMissingOrEmptied() {
        val emptiedUpstreamRaw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver" to listOf("127.0.0.1", "http://169.254.169.254/dns-query"),
                "proxy-server-nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "proxy.example.test" to "https://8.8.8.8/dns-query",
                    ),
            )
        val emptiedUpstreamResult = DnsSecuritySanitizer.sanitizeDnsMap(emptiedUpstreamRaw)
        assertTrue(emptiedUpstreamResult.modified)
        assertFalse(emptiedUpstreamResult.sanitizedMap.containsKey("proxy-server-nameserver"))
        assertFalse(emptiedUpstreamResult.sanitizedMap.containsKey("proxy-server-nameserver-policy"))

        val missingUpstreamRaw =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "proxy.example.test" to "https://8.8.8.8/dns-query",
                    ),
            )
        val missingUpstreamResult = DnsSecuritySanitizer.sanitizeDnsMap(missingUpstreamRaw)
        assertTrue(missingUpstreamResult.modified)
        assertFalse(missingUpstreamResult.sanitizedMap.containsKey("proxy-server-nameserver-policy"))

        val cleanWithSingleStringUpstream =
            linkedMapOf<String, Any>(
                "enable" to true,
                "nameserver" to listOf("1.1.1.1"),
                "proxy-server-nameserver" to "223.5.5.5",
                "proxy-server-nameserver-policy" to
                    linkedMapOf<String, Any>(
                        "proxy.example.test" to "https://8.8.8.8/dns-query",
                    ),
            )
        val cleanResult = DnsSecuritySanitizer.sanitizeDnsMap(cleanWithSingleStringUpstream)
        assertFalse(cleanResult.modified)
        assertEquals(
            mapOf("proxy.example.test" to "https://8.8.8.8/dns-query"),
            cleanResult.sanitizedMap["proxy-server-nameserver-policy"],
        )
    }

    @Test
    fun sanitizeDnsMap_doesNotRequireDefaultFallbackWhenExplicitlyDisabled() {
        val disabledRaw =
            linkedMapOf<String, Any>(
                "enable" to false,
                "nameserver" to listOf("127.0.0.1"),
            )

        val disabledResult = DnsSecuritySanitizer.sanitizeDnsMap(disabledRaw)
        assertTrue(disabledResult.modified)
        assertFalse(disabledResult.requiresDefaultFallback)
        assertEquals(false, disabledResult.sanitizedMap["enable"])
        assertFalse(disabledResult.sanitizedMap.containsKey("nameserver"))

        // 大小写冲突的 enable 键取最后一个值
        val enabledByLastKey =
            linkedMapOf<String, Any>(
                "enable" to false,
                "ENABLE" to true,
            )
        val enabledResult = DnsSecuritySanitizer.sanitizeDnsMap(enabledByLastKey)
        assertTrue(enabledResult.requiresDefaultFallback)
    }

    @Test
    fun isSafeDnsUpstream_acceptsSystemRcodeAndFragmentSuffixes() {
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("system"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("SYSTEM#DIRECT"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("rcode://success"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("RCODE://refused_1-test#DIRECT"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("https://1.1.1.1/dns-query#h3=true&skip-cert-verify=true"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5#DIRECT"))

        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream(""))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("   "))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("#DIRECT"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5 8.8.8.8"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("rcode://"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("rcode://bad/code"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("rcode://bad!code"))
    }

    @Test
    fun isSafeDnsUpstream_enforcesAllowedSchemesAndBlocksUserInfo() {
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("udp://8.8.8.8:53"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("tcp://1.1.1.1:53"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("tls://dns.google:853"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("https://dns.alidns.com/dns-query"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("h3://dns.google/dns-query"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("quic://dns.adguard-dns.com:853"))

        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("http://1.1.1.1/dns-query"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("dhcp://system"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("ftp://dns.google/dns-query"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("https://user:pass@1.1.1.1/dns-query"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("tls://user@dns.google:853"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("https://"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("https://[::1]/dns-query"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("user@1.1.1.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("1.1.1.1/dns-query"))
    }

    @Test
    fun isSafeDnsUpstream_handlesBracketedAndBareIpv6AndPortBounds() {
        // 公网 IPv6（方括号含端口、无端口与裸字面量）
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]:53"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]:65535"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("2606:4700:4700::1111"))

        // 畸形方括号或越界端口
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[]"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]extra"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]:0"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]:65536"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[2606:4700:4700::1111]:abc"))

        // IPv4 / 域名带合法与越界端口
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:1"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:53"))
        assertTrue(DnsSecuritySanitizer.isSafeDnsUpstream("dns.google:65535"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:0"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:65536"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:-1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("223.5.5.5:dns"))
    }

    @Test
    fun isSafeDnsUpstream_blocksNonPublicIpv4Ipv6AndReservedHosts() {
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("127.0.0.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("127.0.0.1:53"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("10.0.0.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("172.16.0.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("192.168.1.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("169.254.169.254"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("100.64.0.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("198.18.0.1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("2130706433"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("0x7f000001"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("::1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("[::1]:53"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("fc00::1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("fe80::1"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("localhost"))
        assertFalse(DnsSecuritySanitizer.isSafeDnsUpstream("dns.local"))
    }
}
