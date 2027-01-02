package com.clashflux.android.core

import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.TrafficStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml
import java.util.Locale

class ClashConfigEditorTest {
    @Test
    fun `saveProxies preserves nested maps and reconciles proxy groups`() {
        val baseYaml =
            VlessParser.parseToClashYaml(
                listOf(
                    "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=reality&pbk=PK1&type=ws&path=%2Fws&host=ws.a.com#NodeA",
                    "trojan://pass@b.example.com:443#NodeB",
                ).joinToString("\n"),
            )

        val extracted = ClashConfigEditor.extractProxies(baseYaml).map { it.toMutableMap() }
        assertEquals(2, extracted.size)

        // Rename NodeA -> NodeA-Renamed and add NodeC while keeping ws-opts & reality-opts intact
        extracted[0]["name"] = "NodeA-Renamed"
        val updatedProxies =
            extracted +
                mapOf(
                    "name" to "NodeC",
                    "type" to "hysteria2",
                    "server" to "c.example.com",
                    "port" to 443,
                    "password" to "p3",
                )

        val savedYaml = ClashConfigEditor.saveProxies(baseYaml, updatedProxies)
        val reExtracted = ClashConfigEditor.extractProxies(savedYaml)
        assertEquals(listOf("NodeA-Renamed", "NodeB", "NodeC"), reExtracted.map { it["name"] })

        val wsOpts = reExtracted[0]["ws-opts"] as? Map<*, *>
        assertNotNull(wsOpts)
        assertEquals("/ws", wsOpts?.get("path"))
        val realityOpts = reExtracted[0]["reality-opts"] as? Map<*, *>
        assertEquals("PK1", realityOpts?.get("public-key"))

        val root = Yaml().load<Map<String, Any>>(savedYaml)
        val groups = root["proxy-groups"] as List<*>
        val selectGroup = groups[0] as Map<*, *>
        val selectEntries = selectGroup["proxies"] as List<*>
        assertTrue(selectEntries.contains("NodeA-Renamed"))
        assertTrue(selectEntries.contains("NodeC"))
        assertTrue(!selectEntries.contains("NodeA"))
    }

    @Test
    fun `compound AND rules round-trip without comma corruption`() {
        val baseYaml =
            """
            mode: rule
            rules:
              - 'AND,((DOMAIN,a.example.com),(NETWORK,tcp)),DIRECT'
              - DOMAIN-SUFFIX,google.com,PROXY # custom
              - MATCH,DIRECT
            """.trimIndent()

        val parsed = ClashConfigEditor.parseRules(baseYaml)
        assertEquals(3, parsed.size)
        assertEquals("AND", parsed[0].type)
        assertEquals("((DOMAIN,a.example.com),(NETWORK,tcp))", parsed[0].payload)
        assertEquals("DIRECT", parsed[0].policy)

        assertEquals(true, parsed[1].isCustom)
        assertEquals("MATCH", parsed[2].type)

        val resaved = ClashConfigEditor.saveRules(baseYaml, parsed)
        val reparsed = ClashConfigEditor.parseRules(resaved)
        assertEquals(parsed.map { it.type to it.payload }, reparsed.map { it.type to it.payload })
    }

    @Test
    fun `formatBytes uses US decimal separator regardless of system locale`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("0 B", TrafficStats.formatBytes(0))
            assertEquals("1.5 KB", TrafficStats.formatBytes(1536))
            assertEquals("2.0 MB", TrafficStats.formatBytes(2L * 1024L * 1024L))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `subscription userinfo parser normalizes expire timestamps`() {
        val infoSec =
            ProfileRepository.parseSubscriptionUserInfo(
                "upload=1024; download=2048; total=10737418240; expire=1790000000",
            )
        assertEquals(1024L, infoSec.uploadBytes)
        assertEquals(2048L, infoSec.downloadBytes)
        assertEquals(10737418240L, infoSec.totalBytes)
        assertEquals(1790000000_000L, infoSec.expireTimestamp)

        val infoMs = ProfileRepository.parseSubscriptionUserInfo("expire=1790000000000")
        assertEquals(1790000000000L, infoMs.expireTimestamp)
    }

    @Test
    fun `prepareRuntimeYaml prepends LAN bypass rules when enabled`() {
        val source =
            """
            mode: rule
            rules:
              - DOMAIN-SUFFIX,example.com,PROXY
              - MATCH,PROXY
            """.trimIndent()

        val runtime = ClashConfigEditor.prepareRuntimeYaml(source, bypassLan = true)
        val rules = ClashConfigEditor.parseRules(runtime)
        assertTrue(rules.any { it.type == "IP-CIDR" && it.payload == "192.168.0.0/16" && it.policy == "DIRECT" })
        assertTrue(rules.any { it.type == "GEOIP" && it.payload == "lan" && it.policy == "DIRECT" })
        // Original input string remains unmodified
        assertTrue(!source.contains("192.168.0.0/16"))
    }

    @Test
    fun `validateYamlSyntax accepts valid mapping and rejects blank scalar or broken syntax`() {
        val validYaml =
            """
            mode: rule
            proxies: []
            rules:
              - MATCH,DIRECT
            """.trimIndent()
        assertNull(ClashConfigEditor.validateYamlSyntax(validYaml))

        assertNotNull(ClashConfigEditor.validateYamlSyntax("   "))
        assertNotNull(ClashConfigEditor.validateYamlSyntax("just a plain string"))
        assertNotNull(ClashConfigEditor.validateYamlSyntax("proxies:\n  - name: [unclosed"))
    }

    @Test
    fun `mergeCustomRules prepends custom rules without duplicating incoming rules`() {
        val incomingYaml =
            """
            mode: rule
            rules:
              - DOMAIN,dup.example.com,DIRECT
              - MATCH,PROXY
            """.trimIndent()
        val customRules =
            listOf(
                ClashRule(type = "DOMAIN-SUFFIX", payload = "mycustom.org", policy = "DIRECT", isCustom = true),
                ClashRule(type = "DOMAIN", payload = "dup.example.com", policy = "DIRECT", isCustom = true),
            )

        val merged = ClashConfigEditor.mergeCustomRules(incomingYaml, customRules)
        val parsed = ClashConfigEditor.parseRules(merged)
        assertEquals(3, parsed.size)
        assertEquals("mycustom.org", parsed[0].payload)
        assertTrue(parsed[0].isCustom)
        assertEquals("dup.example.com", parsed[1].payload)
        assertEquals("MATCH", parsed[2].type)
    }

    @Test
    fun `prepareRuntimeRules preserves whitelist rules without injecting GEOSITE google`() {
        val whitelistYaml =
            """
            mode: rule
            rules:
              - DOMAIN-SUFFIX,google.com,Proxy
              - GEOSITE,cn,DIRECT
              - MATCH,DIRECT
            """.trimIndent()

        val prepared = ClashConfigEditor.prepareRuntimeRules(whitelistYaml, bypassLan = false)
        val parsed = ClashConfigEditor.parseRules(prepared)

        assertTrue(parsed.none { it.type == "GEOSITE" && it.payload.equals("google", ignoreCase = true) })
        assertTrue(parsed.any { it.type == "DOMAIN-SUFFIX" && it.payload == "google.com" && it.policy == "Proxy" })
    }

    @Test
    fun `extractAvailablePolicies returns group names proxy names and built-in policies`() {
        val yaml =
            """
            proxies:
              - name: HK-01
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: pwd
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - HK-01
                  - DIRECT
            rules:
              - MATCH,Proxy
            """.trimIndent()

        val policies = ClashConfigEditor.extractAvailablePolicies(yaml)
        assertTrue("Proxy" in policies)
        assertTrue("HK-01" in policies)
        assertTrue("DIRECT" in policies)
        assertTrue("REJECT" in policies)
    }

    @Test
    fun `saveProxies reconciles empty proxy groups with DIRECT fallback`() {
        val yaml =
            """
            proxies:
              - name: OnlyNode
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: pwd
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - OnlyNode
            rules:
              - MATCH,Proxy
            """.trimIndent()

        val saved = ClashConfigEditor.saveProxies(yaml, emptyList())
        val groups = YamlProxyGroupParser.parse(saved).groups
        val proxyGroup = groups.first { it.name == "Proxy" }
        assertEquals(listOf("DIRECT"), proxyGroup.all.map { it.name })
    }

    @Test
    fun `isSafeProviderHttpsUrl blocks private IPs obfuscated IPs benchmark range and IPv4-compatible IPv6`() {
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://cdn.example.com/rules.yaml"))
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://1.1.1.1/rules.yaml"))

        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("http://cdn.example.com/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://localhost/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://127.0.0.1/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://2130706433/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://0x7f000001/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://198.18.0.1/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://198.19.255.254/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://[::ffff:198.18.0.1]/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://[::127.0.0.1]/rules.yaml"))
        assertFalse(ClashConfigEditor.isSafeProviderHttpsUrl("https://user:pass@cdn.example.com/rules.yaml"))
    }

    @Test
    fun `extractProxies normalizes unquoted yaml dates to ISO-8601 strings`() {
        val yamlWithDate =
            """
            proxies:
              - name: DateNode
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: pwd
                expire-date: 2026-12-31
            """.trimIndent()

        val proxies = ClashConfigEditor.extractProxies(yamlWithDate)
        assertEquals(1, proxies.size)
        val expireVal = proxies.single()["expire-date"]
        assertTrue(expireVal is String)
        assertTrue(expireVal.toString().startsWith("2026-12-31"))
    }

    @Test
    fun `sanitizeYaml returns same instance on clean text and strips disallowed control chars`() {
        val clean = "port: 7890\r\nrules:\n  - MATCH,DIRECT\t\n"
        org.junit.Assert.assertSame(clean, ClashConfigEditor.sanitizeYaml(clean))

        val dirty = "port: 7890\nrules:\u0000\u0007\n  - MATCH,DIRECT"
        assertEquals("port: 7890\nrules:\n  - MATCH,DIRECT", ClashConfigEditor.sanitizeYaml(dirty))
    }

    @Test
    fun `streaming validateYamlSyntax enforces single mapping root depth alias and tag limits`() {
        ClashConfigEditor.resetParseCountersForTesting()

        // Valid config with anchors & aliases
        val validAnchored =
            """
            x-base: &base
              type: ss
              cipher: aes-128-gcm
            proxies:
              - <<: *base
                name: N1
                server: 1.1.1.1
                port: 443
                password: pwd
            rules:
              - MATCH,DIRECT
            """.trimIndent()
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(validAnchored))
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // Multi-document YAML rejected
        val multiDoc = "port: 7890\n---\nport: 7891\n"
        assertTrue(ClashConfigEditor.validateYamlSyntax(multiDoc) != null)

        // Scalar or sequence root rejected
        assertTrue(ClashConfigEditor.validateYamlSyntax("just-a-scalar") != null)
        assertTrue(ClashConfigEditor.validateYamlSyntax("- item1\n- item2\n") != null)

        // Undefined alias rejected
        assertTrue(ClashConfigEditor.validateYamlSyntax("a: *undefined_anchor\n") != null)

        // Excessive nesting depth (> 50) rejected
        val deepYaml =
            buildString {
                repeat(55) { append("[") }
                append("1")
                repeat(55) { append("]") }
            }
        assertTrue(ClashConfigEditor.validateYamlSyntax("deep: $deepYaml\n") != null)

        // Excessive aliases (> 50) rejected
        val aliasSpam = List(51) { "*a" }.joinToString(", ")
        val aliasBomb = "x: &a { k: v }\ny: [$aliasSpam]\n"
        assertTrue(ClashConfigEditor.validateYamlSyntax(aliasBomb) != null)

        // Unsafe Java class tag rejected
        val evilTag = "exploit: !!javax.script.ScriptEngineManager []\n"
        assertTrue(ClashConfigEditor.validateYamlSyntax(evilTag) != null)

        // Section-scoped validation accepts valid rules section without full parse
        assertEquals(null, ClashConfigEditor.validateYamlSectionSyntax("rules:\n  - DOMAIN-SUFFIX,example.com,DIRECT\n  - MATCH,DIRECT\n"))
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
    }

    @Test
    fun saveRulesAndSaveProxies_insertAndReplaceBeforeDocumentEndMarker() {
        val yamlWithoutRules =
            """
            ---
            port: 7890
            proxies:
              - name: NodeA
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: pwd
            ...
            # trailing note
            """.trimIndent()

        // 缺失 rules 分段时，saveRules 应插入到 `...` 之前并保持单文档合法
        val withRules =
            ClashConfigEditor.saveRules(
                yamlWithoutRules,
                listOf(
                    ClashRule(type = "DOMAIN-SUFFIX", payload = "example.com", policy = "DIRECT"),
                    ClashRule(type = "MATCH", payload = "", policy = "DIRECT"),
                ),
            )
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(withRules))
        assertTrue(withRules.indexOf("rules:") in 0 until withRules.indexOf("..."))
        assertTrue(withRules.contains("# trailing note"))

        // 已有 proxies 且以 `...` 结尾时，extractTopLevelSection 不包含 `...`，saveProxies 替换在 `...` 之前
        val extractedProxies = YamlDocumentCodec.extractTopLevelSection(withRules, "proxies")
        assertTrue(extractedProxies != null && !extractedProxies.contains("..."))

        val updatedProxies =
            ClashConfigEditor.saveProxies(
                withRules,
                listOf(
                    linkedMapOf(
                        "name" to "NodeB",
                        "type" to "ss",
                        "server" to "1.2.3.4",
                        "port" to 8388,
                        "cipher" to "aes-128-gcm",
                        "password" to "pwd",
                    ),
                ),
            )
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(updatedProxies))
        assertTrue(updatedProxies.indexOf("NodeB") in 0 until updatedProxies.indexOf("..."))
    }

    @Test
    fun multiSectionCodec_handlesDuplicateKeysFlowRootMissingSectionsAndUnicodeLineBreaks() {
        // 重复顶层键：提取取最后一次出现，替换保留首次位置并丢弃后续重复块
        val duplicateKeyYaml =
            """
            port: 7890
            proxies:
              - name: OldNode
                type: ss
                server: 1.1.1.1
                port: 443
                cipher: aes-128-gcm
                password: old
            mode: rule
            proxies:
              - name: LatestNode
                type: ss
                server: 2.2.2.2
                port: 443
                cipher: aes-128-gcm
                password: new
            """.trimIndent()

        val extracted = ClashConfigEditor.extractProxies(duplicateKeyYaml)
        assertEquals(listOf("LatestNode"), extracted.map { it["name"] })

        val replaced =
            ClashConfigEditor.saveProxies(
                duplicateKeyYaml,
                listOf(
                    linkedMapOf(
                        "name" to "ReplacedNode",
                        "type" to "ss",
                        "server" to "3.3.3.3",
                        "port" to 443,
                        "cipher" to "aes-128-gcm",
                        "password" to "pwd",
                    ),
                ),
            )
        assertEquals(1, Regex("(?m)^proxies:").findAll(replaced).count())
        assertEquals(listOf("ReplacedNode"), ClashConfigEditor.extractProxies(replaced).map { it["name"] })

        // 缺失 proxies / proxy-groups 不触发全量解析
        ClashConfigEditor.resetParseCountersForTesting()
        val policies = ClashConfigEditor.extractAvailablePolicies("port: 7890\nmode: rule\n")
        assertEquals(listOf("DIRECT", "REJECT"), policies)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // 流式根节点与 Unicode 换行/控制字符兼容
        val flowWithUnicode =
            "{\u0007proxies: [{name: FlowNode, type: ss, server: 1.1.1.1, port: 443, cipher: aes-128-gcm, password: pwd}],\u2028proxy-groups: [{name: G1, type: select, proxies: [FlowNode, DIRECT]}]}"
        val parsed = YamlProxyGroupParser.parse(flowWithUnicode)
        assertEquals(1, parsed.groups.size)
        assertEquals("G1", parsed.groups.first().name)
        assertTrue(parsed.hostPortMap.containsKey("FlowNode"))
    }

    @Test
    fun `parses flow-style rules across inline comments multiline next-line and malformed fallback`() {
        val inlineCommentYaml =
            """
            mode: rule
            rules: ['DOMAIN,a.example.com,DIRECT', 'MATCH,PROXY'] # inline flow comment
            """.trimIndent()
        val inlineRules = ClashConfigEditor.parseRules(inlineCommentYaml)
        assertEquals(2, inlineRules.size)
        assertEquals("DOMAIN", inlineRules[0].type)
        assertEquals("a.example.com", inlineRules[0].payload)
        assertEquals("MATCH", inlineRules[1].type)

        val multilineFlowYaml =
            """
            mode: rule
            rules: &flow_rules [
              'DOMAIN,first.example.com,DIRECT',
              # 流式列表内部注释
              'AND,((DOMAIN,a.com),(NETWORK,tcp)),PROXY',
              'IP-CIDR,192.168.1.0/24,DIRECT,src,no-resolve',
              'MATCH,PROXY',
            ]
            proxies: []
            """.trimIndent()
        val multilineRules = ClashConfigEditor.parseRules(multilineFlowYaml)
        assertEquals(4, multilineRules.size)
        assertEquals("((DOMAIN,a.com),(NETWORK,tcp))", multilineRules[1].payload)
        assertEquals(listOf("src"), multilineRules[2].extraFlags)
        assertTrue(multilineRules[2].noResolve)
        assertEquals("MATCH", multilineRules[3].type)

        val nextLineFlowYaml =
            """
            mode: rule
            rules: # 换行起始的流式列表
              # 前置注释
              [
                'IP-CIDR,10.0.0.0/8,DIRECT,src',
                'MATCH,DIRECT'
              ]
            """.trimIndent()
        val nextLineRules = ClashConfigEditor.parseRules(nextLineFlowYaml)
        assertEquals(2, nextLineRules.size)
        assertEquals(listOf("src"), nextLineRules[0].extraFlags)
        assertFalse(nextLineRules[0].noResolve)

        val malformedFlowYaml =
            """
            mode: rule
            rules: [
              'DOMAIN,broken.example.com,DIRECT',
              'MATCH,PROXY'
            """.trimIndent()
        assertEquals(emptyList<ClashRule>(), ClashConfigEditor.parseRules(malformedFlowYaml))
    }

    @Test
    fun `preserves mihomo extra rule flags across saveRules and prepareRuntimeRules round-trips`() {
        val yaml =
            """
            mode: rule
            rules:
              - IP-CIDR,192.168.1.0/24,DIRECT,src
              - IP-CIDR,10.1.0.0/16,DIRECT,src,NO-RESOLVE,no-resolve,SRC
              - IP-CIDR,172.16.1.0/24,PROXY,no-resolve,src
              - MATCH,PROXY
            """.trimIndent()

        val parsed = ClashConfigEditor.parseRules(yaml)
        assertEquals(4, parsed.size)
        assertEquals(listOf("src"), parsed[0].extraFlags)
        assertFalse(parsed[0].noResolve)
        assertEquals(listOf("src"), parsed[1].extraFlags)
        assertTrue(parsed[1].noResolve)
        assertEquals(listOf("src"), parsed[2].extraFlags)
        assertTrue(parsed[2].noResolve)

        val saved = ClashConfigEditor.saveRules(yaml, parsed)
        assertTrue(saved.contains("'IP-CIDR,192.168.1.0/24,DIRECT,src'"))
        assertTrue(saved.contains("'IP-CIDR,10.1.0.0/16,DIRECT,src,no-resolve'"))
        assertTrue(saved.contains("'IP-CIDR,172.16.1.0/24,PROXY,src,no-resolve'"))

        val reparsedAfterSave = ClashConfigEditor.parseRules(saved)
        assertEquals(parsed.map { it.extraFlags to it.noResolve }, reparsedAfterSave.map { it.extraFlags to it.noResolve })

        val runtimeYaml = ClashConfigEditor.prepareRuntimeRules(yaml, bypassLan = true)
        val runtimeRules = ClashConfigEditor.parseRules(runtimeYaml)
        val srcOnly = runtimeRules.first { it.payload == "192.168.1.0/24" }
        assertEquals(listOf("src"), srcOnly.extraFlags)
        assertFalse(srcOnly.noResolve)
        val srcAndNoResolve = runtimeRules.first { it.payload == "10.1.0.0/16" }
        assertEquals(listOf("src"), srcAndNoResolve.extraFlags)
        assertTrue(srcAndNoResolve.noResolve)
    }

    @Test
    fun `saveRules clears rules to empty list on both block and flow root documents`() {
        val blockYaml =
            """
            mode: rule
            proxies: []
            rules:
              - DOMAIN-SUFFIX,example.com,DIRECT
              - MATCH,DIRECT
            """.trimIndent()

        val clearedBlock = ClashConfigEditor.saveRules(blockYaml, emptyList())
        assertTrue(clearedBlock.contains("rules: []"))
        assertEquals(emptyList<ClashRule>(), ClashConfigEditor.parseRules(clearedBlock))
        assertNull(ClashConfigEditor.validateYamlSyntax(clearedBlock))

        val flowYaml = "{mode: rule, proxies: [], rules: ['DOMAIN-SUFFIX,example.com,DIRECT', 'MATCH,DIRECT']}"
        val clearedFlow = ClashConfigEditor.saveRules(flowYaml, emptyList())
        assertEquals(emptyList<ClashRule>(), ClashConfigEditor.parseRules(clearedFlow))
        assertNull(ClashConfigEditor.validateYamlSyntax(clearedFlow))
    }

    @Test
    fun `ClashRule fast paths preserve semantics for standard rules control chars quotes and extraFlags`() {
        // 3 段普通规则快速路径
        val standard = ClashRule.fromLine("  - DOMAIN-SUFFIX,example.com,DIRECT", generateId = false)
        assertNotNull(standard)
        assertEquals("DOMAIN-SUFFIX", standard!!.type)
        assertEquals("example.com", standard.payload)
        assertEquals("DIRECT", standard.policy)
        assertFalse(standard.noResolve)
        assertEquals(emptyList<String>(), standard.extraFlags)
        assertEquals("  - 'DOMAIN-SUFFIX,example.com,DIRECT'", standard.toRuleLine())

        // 含控制字符输入与单引号转义往返
        val withControlAndQuote =
            ClashRule.fromLine("  - 'DOMAIN-SUFFIX,example.com,Node''s\u0007' # custom", generateId = false)
        assertNotNull(withControlAndQuote)
        assertEquals("example.com", withControlAndQuote!!.payload)
        assertEquals("Node's", withControlAndQuote.policy)
        assertTrue(withControlAndQuote.isCustom)
        assertEquals("  - 'DOMAIN-SUFFIX,example.com,Node''s' # custom", withControlAndQuote.toRuleLine())

        // 尾部多余逗号、空白项、重复大小写扩展标志与 no-resolve 组合
        val complexFlags =
            ClashRule.fromLine(
                "  - IP-CIDR,10.0.0.0/8,DIRECT, ,Src,NO-RESOLVE,src,CustomFlag,customflag,no-resolve,",
                generateId = false,
            )
        assertNotNull(complexFlags)
        assertEquals(listOf("Src", "CustomFlag"), complexFlags!!.extraFlags)
        assertTrue(complexFlags.noResolve)
        assertEquals("  - 'IP-CIDR,10.0.0.0/8,DIRECT,Src,CustomFlag,no-resolve'", complexFlags.toRuleLine())

        // toRuleLine 直接构造带空白/重复大小写/no-resolve 的 extraFlags 保持去重与顺序
        val manualFlags =
            ClashRule(
                id = "",
                type = "IP-CIDR",
                payload = "172.16.0.0/12",
                policy = "PROXY",
                noResolve = true,
                extraFlags = listOf("  ", "src", "no-resolve", "SRC", "ExtraOne", "extraone"),
            )
        assertEquals("  - 'IP-CIDR,172.16.0.0/12,PROXY,src,ExtraOne,no-resolve'", manualFlags.toRuleLine())

        // 仅含 no-resolve 且 extraFlags 为空的快速路径
        val noResolveOnly =
            ClashRule(
                id = "",
                type = "GEOIP",
                payload = "lan",
                policy = "DIRECT",
                noResolve = true,
            )
        assertEquals("  - 'GEOIP,lan,DIRECT,no-resolve'", noResolveOnly.toRuleLine())
    }
}
