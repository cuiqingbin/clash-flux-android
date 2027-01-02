package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MobileDnsSnifferMigrator] 独立纯 JVM 单元测试。
 */
class MobileDnsSnifferMigratorTest {
    @Test
    fun buildDefaultMobileDnsSection_isValidYamlWithExpectedKeysAndPolicyOrdering() {
        val yamlText = MobileDnsSnifferMigrator.buildDefaultMobileDnsSection()
        val root = YamlDocumentCodec.createSafeYaml().load<Any>(yamlText) as? Map<*, *>
        assertNotNull(root)
        val dns = root!!["dns"] as? Map<*, *>
        assertNotNull(dns)

        assertEquals(true, dns!!["enable"])
        assertEquals(false, dns["ipv6"])
        assertEquals("fake-ip", dns["enhanced-mode"])
        assertEquals(true, dns["respect-rules"])
        assertFalse(dns.containsKey("listen"))

        val policy = dns["nameserver-policy"] as? Map<*, *>
        assertNotNull(policy)
        val policyKeys = policy!!.keys.map { it.toString() }
        assertEquals(listOf("geosite:google", "geosite:cn,private"), policyKeys)

        // 当前默认模板本身已包含 geosite:google，不应再次触发旧版迁移
        assertFalse(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(dns))
    }

    @Test
    fun buildDefaultMobileSnifferSection_isValidYamlWithExclusionsAndPorts() {
        val yamlText = MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection()
        val root = YamlDocumentCodec.createSafeYaml().load<Any>(yamlText) as? Map<*, *>
        assertNotNull(root)
        val sniffer = root!!["sniffer"] as? Map<*, *>
        assertNotNull(sniffer)

        assertEquals(true, sniffer!!["enable"])
        assertEquals(true, sniffer["force-dns-mapping"])
        assertEquals(true, sniffer["parse-pure-ip"])
        assertEquals(true, sniffer["override-destination"])

        val skipDomain = sniffer["skip-domain"] as? List<*>
        assertNotNull(skipDomain)
        assertTrue("+.qq.com" in skipDomain!!)
        assertTrue("+.weixin.qq.com" in skipDomain)

        val sniff = sniffer["sniff"] as? Map<*, *>
        assertNotNull(sniff)
        assertTrue(sniff!!.containsKey("HTTP"))
        assertTrue(sniff.containsKey("TLS"))
        assertTrue(sniff.containsKey("QUIC"))

        // 默认模板已携带 skip-domain，不应被误判为缺少排除项的旧版 Sniffer
        assertFalse(MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(sniffer))
    }

    @Test
    fun sanitizeDnsMap_removesListenCaseInsensitivelyAndNormalizesValues() {
        val input =
            linkedMapOf<Any?, Any?>(
                "enable" to true,
                "listen" to "0.0.0.0:1053",
                "Listen" to "127.0.0.1:5353",
                "LISTEN" to ":53",
                null to "ignored",
                "enhanced-mode" to "fake-ip",
                "nameserver" to listOf("223.5.5.5"),
            )

        val stripped = DnsSecuritySanitizer.sanitizeDnsMap(input).sanitizedMap
        assertFalse(stripped.keys.any { it.equals("listen", ignoreCase = true) })
        assertEquals(true, stripped["enable"])
        assertEquals("fake-ip", stripped["enhanced-mode"])
        assertEquals(listOf("223.5.5.5"), stripped["nameserver"])
    }

    @Test
    fun shouldUpgradeLegacyClashFluxDns_coversV100ToV103AndGuardBranches() {
        assertFalse(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(null))
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                mapOf("enable" to false, "enhanced-mode" to "fake-ip", "nameserver" to listOf("223.5.5.5")),
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                mapOf("enable" to true, "enhanced-mode" to "redir-host", "nameserver" to listOf("223.5.5.5")),
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                mapOf(
                    "enable" to true,
                    "enhanced-mode" to "fake-ip",
                    "fallback" to listOf("https://1.1.1.1/dns-query"),
                    "nameserver" to listOf("223.5.5.5"),
                ),
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                mapOf("enable" to true, "enhanced-mode" to "fake-ip", "nameserver" to emptyList<String>()),
            ),
        )

        val legacyV103 =
            mapOf(
                "enable" to true,
                "enhanced-mode" to "FAKE-IP",
                "nameserver" to listOf("https://dns.alidns.com/dns-query", "https://doh.pub/dns-query", "119.29.29.29"),
            )
        assertTrue(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(legacyV103))

        val mixedCustom =
            mapOf(
                "enable" to true,
                "enhanced-mode" to "fake-ip",
                "nameserver" to listOf("223.5.5.5", "https://dns.quad9.net/dns-query"),
            )
        assertFalse(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(mixedCustom))
    }

    @Test
    fun shouldUpgradeLegacyClashFluxDns_coversV104RespectRulesMigrationBranches() {
        val baseV104 =
            linkedMapOf<String, Any>(
                "enable" to true,
                "enhanced-mode" to "fake-ip",
                "respect-rules" to true,
                "nameserver" to listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query"),
                "proxy-server-nameserver" to listOf("https://dns.alidns.com/dns-query", "https://doh.pub/dns-query"),
                "direct-nameserver" to listOf("https://dns.alidns.com/dns-query", "https://doh.pub/dns-query"),
                "nameserver-policy" to
                    mapOf(
                        "geosite:cn,private" to
                            listOf(
                                "https://dns.alidns.com/dns-query#DIRECT",
                                "https://doh.pub/dns-query#direct",
                            ),
                    ),
            )
        assertTrue(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(baseV104))

        // respect-rules 非 true 不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply { put("respect-rules", false) },
            ),
        )
        // 海外 nameserver 被用户自定义时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply { put("nameserver", listOf("https://1.1.1.1/dns-query")) },
            ),
        )
        // proxy-server-nameserver 含非默认国内服务器时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply { put("proxy-server-nameserver", listOf("https://dns.quad9.net/dns-query")) },
            ),
        )
        // direct-nameserver 缺失时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply { remove("direct-nameserver") },
            ),
        )
        // nameserver-policy 已含多条策略（如已添加 geosite:google）时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply {
                    put(
                        "nameserver-policy",
                        mapOf(
                            "geosite:google" to listOf("https://1.1.1.1/dns-query"),
                            "geosite:cn,private" to listOf("https://dns.alidns.com/dns-query#DIRECT"),
                        ),
                    )
                },
            ),
        )
        // nameserver-policy key 不是 geosite:cn,private 时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply {
                    put("nameserver-policy", mapOf("geosite:cn" to listOf("https://dns.alidns.com/dns-query#DIRECT")))
                },
            ),
        )
        // nameserver-policy 上游不含 #direct 标签时不升级
        assertFalse(
            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(
                baseV104.toMutableMap().apply {
                    put("nameserver-policy", mapOf("geosite:cn,private" to listOf("https://dns.alidns.com/dns-query")))
                },
            ),
        )
    }

    @Test
    fun isLegacyClashFluxSnifferWithoutExclusions_coversPositiveAndNegativeCases() {
        val legacySniffer =
            linkedMapOf<String, Any>(
                "enable" to true,
                "override-destination" to true,
                "parse-pure-ip" to true,
                "sniff" to
                    mapOf(
                        "HTTP" to mapOf("ports" to listOf(80, "8080-8880")),
                        "TLS" to mapOf("ports" to listOf(443), "override-destination" to true),
                        "QUIC" to mapOf("ports" to listOf(443), "override-destination" to true),
                    ),
            )
        assertTrue(MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(legacySniffer))

        assertFalse(MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(null))
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply { put("enable", false) },
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply { put("parse-pure-ip", false) },
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply { put("skip-domain", listOf("+.qq.com")) },
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply { put("skip-dst-address", listOf("192.168.0.0/16")) },
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply {
                    put(
                        "sniff",
                        mapOf(
                            "HTTP" to mapOf("ports" to listOf(80)),
                            "TLS" to mapOf("override-destination" to true),
                            "QUIC" to mapOf("override-destination" to true),
                        ),
                    )
                },
            ),
        )
        assertFalse(
            MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(
                legacySniffer.toMutableMap().apply {
                    put(
                        "sniff",
                        mapOf(
                            "HTTP" to mapOf("ports" to listOf("8080-8880")),
                            "TLS" to mapOf("override-destination" to false),
                            "QUIC" to mapOf("override-destination" to true),
                        ),
                    )
                },
            ),
        )
    }
}
