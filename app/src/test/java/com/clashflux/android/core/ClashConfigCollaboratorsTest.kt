package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 针对 [ClashConfigEditor] 拆分出的同包 `internal` 协作对象的纯 JVM 单元测试。
 */
class ClashConfigCollaboratorsTest {
    @Before
    fun setUp() {
        ClashConfigEditor.resetParseCountersForTesting()
    }

    @Test
    fun yamlDocumentCodec_sanitizesControlCharsAndExtractsQuotedTopLevelKeys() {
        val raw = "mode: rule\u0000\u0007\n\"proxies\":\n  - name: NodeA\n'rules':\n  - MATCH,DIRECT"
        val sanitized = YamlDocumentCodec.sanitizeYaml(raw)
        assertFalse(sanitized.contains('\u0000'))
        assertFalse(sanitized.contains('\u0007'))

        assertEquals("proxies", YamlDocumentCodec.extractTopLevelKey("\"proxies\":"))
        assertEquals("rules", YamlDocumentCodec.extractTopLevelKey("'rules':"))
        assertEquals("mixed-port", YamlDocumentCodec.extractTopLevelKey("mixed-port: 7892"))
        assertNull(YamlDocumentCodec.extractTopLevelKey("  indented: true"))

        val proxiesSection = YamlDocumentCodec.extractTopLevelSection(sanitized, "proxies")
        assertNotNull(proxiesSection)
        assertTrue(proxiesSection!!.contains("NodeA"))
        assertFalse(proxiesSection.contains("MATCH,DIRECT"))
    }

    @Test
    fun yamlDocumentCodec_validatesStreamingSecurityLimits() {
        assertNull(YamlDocumentCodec.validateYamlSyntax("mode: rule\nproxies: []"))
        assertNotNull(YamlDocumentCodec.validateYamlSyntax("---\nmode: rule\n---\nmode: global"))
        assertNotNull(YamlDocumentCodec.validateYamlSyntax("payload: !!java.lang.Runtime {}"))
        assertNotNull(YamlDocumentCodec.validateYamlSyntax("ref: *missing_anchor"))
    }

    @Test
    fun providerSecuritySanitizer_enforcesSsrfAndSandboxedPath() {
        assertTrue(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://sub.example.com/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("http://sub.example.com/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://127.0.0.1/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://[::ffff:127.0.0.1]/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://[fc00::1]/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://2130706433/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://user:pass@sub.example.com/list.yaml"))

        val path = ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", "../../evil name!")
        assertTrue(path.startsWith("./providers/"))
        assertTrue(path.endsWith(".yaml"))
        assertFalse(path.contains(".."))

        val sanitized =
            ProviderSecuritySanitizer.sanitizeProvidersMap(
                "proxy-providers",
                mapOf(
                    "good" to
                        mapOf(
                            "type" to "http",
                            "url" to "https://sub.example.com/nodes.yaml",
                            "path" to "/etc/passwd",
                            "health-check" to mapOf("enable" to true, "url" to "http://127.0.0.1/check"),
                        ),
                    "badFile" to
                        mapOf(
                            "type" to "file",
                            "path" to "/data/local/tmp/a.yaml",
                        ),
                ),
            )
        assertNotNull(sanitized)
        assertEquals(setOf("good"), sanitized!!.keys)
        val goodMap = sanitized["good"] as Map<*, *>
        assertTrue(goodMap["path"].toString().startsWith("./providers/good-"))
        assertFalse(goodMap.containsKey("health-check"))
    }

    @Test
    fun mobileDnsSnifferMigrator_detectsLegacyDnsAndStripsListen() {
        val legacyDns =
            mapOf(
                "enable" to true,
                "enhanced-mode" to "fake-ip",
                "nameserver" to listOf("https://dns.alidns.com/dns-query", "223.5.5.5"),
            )
        assertTrue(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(legacyDns))

        val customDns =
            mapOf(
                "enable" to true,
                "listen" to "0.0.0.0:1053",
                "enhanced-mode" to "fake-ip",
                "nameserver" to listOf("https://dns.quad9.net/dns-query"),
            )
        assertFalse(MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(customDns))
        val stripped = MobileDnsSnifferMigrator.stripDnsListen(customDns)
        assertFalse(stripped.containsKey("listen"))
        assertEquals(true, stripped["enable"])
    }

    @Test
    fun clashRulesEditor_deduplicatesGoogleAndInjectsLanRules() {
        val yaml =
            """
            mode: rule
            rules:
              - GEOSITE,google,Proxy
              - DOMAIN-SUFFIX,googleapis.com,Proxy
              - DOMAIN-SUFFIX,google.com,Proxy # custom
              - MATCH,Proxy
            """.trimIndent()

        val prepared = ClashRulesEditor.prepareRuntimeRules(yaml, bypassLan = true)
        val parsed = ClashRulesEditor.parseRules(prepared, generateIds = false)

        assertTrue(parsed.none { !it.isCustom && it.payload == "googleapis.com" })
        assertTrue(parsed.any { it.isCustom && it.payload == "google.com" })
        assertTrue(parsed.any { it.type == "IP-CIDR" && it.payload == "192.168.0.0/16" })
        assertEquals(2, ClashConfigEditor.rulesParseCount.get())
    }

    @Test
    fun clashProxyGroupEditor_reconcilesRenamedAndRemovedProxies() {
        val yaml =
            """
            proxies:
              - name: OldA
                type: ss
                server: 198.51.100.1
                port: 443
                cipher: aes-128-gcm
                password: pwd
              - name: OldB
                type: ss
                server: 198.51.100.2
                port: 443
                cipher: aes-128-gcm
                password: pwd
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - OldA
                  - OldB
                  - DIRECT
            """.trimIndent()

        val updatedProxies =
            listOf(
                mapOf("name" to "NewA", "type" to "ss", "server" to "198.51.100.1", "port" to 443, "cipher" to "aes-128-gcm", "password" to "pwd"),
            )
        val (saved, sections) = ClashProxyGroupEditor.saveProxiesWithSections(yaml, updatedProxies)
        assertEquals(2, sections.size)
        val policies = ClashProxyGroupEditor.extractAvailablePolicies(saved)
        assertTrue("NewA" in policies)
        assertFalse("OldA" in policies)
        assertFalse("OldB" in policies)
        assertTrue(saved.contains("NewA"))
    }

    @Test
    fun mobileRuntimeConfigPreparer_detectsAstFallbackTriggersAndStripsDisallowedDirectives() {
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("{mode: rule, external-controller: 0.0.0.0:9090}"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("dns:\n  enable: true\ndns:\n  enable: false"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("- root-item"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n- stray-item"))
        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\nrules:\n  - MATCH,DIRECT"))
        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\nrules:\n- MATCH,DIRECT"))

        val prepared =
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(
                rawProfileYaml = "external-controller: 0.0.0.0:9090\nmode: rule\nrules:\n  - MATCH,DIRECT",
                bypassLan = false,
            )
        assertFalse(prepared.contains("external-controller"))
        assertTrue(prepared.contains("allow-lan: false"))
        assertTrue(prepared.contains("dns:"))
        assertTrue(prepared.contains("sniffer:"))
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
    }

    @Test
    fun clashRulesEditor_parsesFlowSectionsPreservesExtraFlagsAndFallsBackOnMalformedFlow() {
        val inlineCommentLines =
            listOf("rules: !!seq ['IP-CIDR,192.168.1.0/24,DIRECT,src', 'MATCH,PROXY'] # trailing comment")
        val inlineParsed = ClashRulesEditor.parseRulesFromSectionLines(inlineCommentLines, generateIds = false)
        assertEquals(2, inlineParsed.size)
        assertEquals(listOf("src"), inlineParsed[0].extraFlags)
        assertFalse(inlineParsed[0].noResolve)

        val nextLineFlowLines =
            listOf(
                "rules: # 换行流式列表",
                "  # 注释行",
                "  [",
                "    'IP-CIDR,10.2.0.0/16,DIRECT,src,no-resolve',",
                "    'MATCH,DIRECT'",
                "  ]",
            )
        val nextLineParsed = ClashRulesEditor.parseRulesFromSectionLines(nextLineFlowLines, generateIds = false)
        assertEquals(2, nextLineParsed.size)
        assertEquals(listOf("src"), nextLineParsed[0].extraFlags)
        assertTrue(nextLineParsed[0].noResolve)
        assertEquals("  - 'IP-CIDR,10.2.0.0/16,DIRECT,src,no-resolve'", nextLineParsed[0].toRuleLine())

        val malformedLines =
            listOf(
                "rules: [",
                "  'DOMAIN,unclosed.example.com,DIRECT',",
            )
        assertEquals(emptyList<ClashRule>(), ClashRulesEditor.parseRulesFromSectionLines(malformedLines, generateIds = false))
    }
}
