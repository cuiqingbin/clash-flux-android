package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * [MobileRuntimeConfigPreparer] 的独立纯 JVM 单元测试，覆盖 `needsFullAstRewrite` 全量 AST 回退判定
 * 与 `prepareRuntimeYaml` / `ensureMobileRuntimeDefaults`（即 `prepareRuntimeYamlSanitized`）的核心路径与边界分支。
 */
class MobileRuntimeConfigPreparerTest {
    @Before
    fun setUp() {
        ClashConfigEditor.resetParseCountersForTesting()
    }

    @Test
    fun needsFullAstRewrite_returnsFalseForCleanBlockStyleDocuments() {
        val simpleYaml =
            """
            ---
            # 注释与空行应被安全跳过
            mode: rule
            rules:
              - DOMAIN-SUFFIX,example.com,DIRECT
              - MATCH,DIRECT
            ...
            """.trimIndent()

        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite(simpleYaml))

        // 顶层无内联值的键后允许零缩进 YAML 序列项
        val zeroIndentSeqYaml =
            """
            mode: rule
            rules: # 仅含注释的键头
            - DOMAIN-SUFFIX,example.com,DIRECT
            - MATCH,DIRECT
            """.trimIndent()

        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite(zeroIndentSeqYaml))
    }

    @Test
    fun needsFullAstRewrite_detectsUnicodeLineBreaksAndFlowRoot() {
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\u0085port: 7890"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\u2028port: 7890"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\u2029port: 7890"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("{mode: rule, port: 7890}"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("--- !!map {mode: rule}"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("&root {mode: rule}"))
    }

    @Test
    fun needsFullAstRewrite_detectsMultiDocumentMarkers() {
        // 非首行 `---`
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n---\nmode: global"))
        // 重复 `---`
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("---\n---\nmode: rule"))
        // 带后缀属性的 `---`
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("--- !custom\nmode: rule"))
        // 文档结束标记 `...` 后仍有内容
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n...\nmode: global"))
    }

    @Test
    fun needsFullAstRewrite_detectsColumnZeroTagsAnchorsAliasesMergeKeysAndContainers() {
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("!custom\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("&anchor\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("*alias\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("%YAML 1.2\n---\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("? complex-key\n: value"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("[a, b, c]"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("<<: *base\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("<< : *base\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("<<\t: *base\nmode: rule"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("\"<<\": *base\nmode: rule"))
    }

    @Test
    fun needsFullAstRewrite_detectsInvalidZeroIndentSequenceAndUnknownTopLevelSyntax() {
        // 根节点即为序列项
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("- orphan-item"))
        // 前一个顶层键带有内联值，后接零缩进序列项非法
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n- stray-item"))
        // `---` 后立即出现零缩进序列项
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("---\n- stray-item"))
        // 无法解析出顶层键的非法顶层行
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\njust-a-bare-scalar"))
    }

    @Test
    fun needsFullAstRewrite_detectsDuplicateSpecialRuntimeSections() {
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("dns:\n  enable: true\nDNS:\n  enable: false"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("sniffer:\n  enable: true\nsniffer:\n  enable: false"))
        assertTrue(
            MobileRuntimeConfigPreparer.needsFullAstRewrite(
                "proxy-providers:\n  a: {}\nproxy-providers:\n  b: {}",
            ),
        )
        assertTrue(
            MobileRuntimeConfigPreparer.needsFullAstRewrite(
                "rule-providers:\n  a: {}\nrule-providers:\n  b: {}",
            ),
        )
        assertTrue(
            MobileRuntimeConfigPreparer.needsFullAstRewrite(
                "proxy-groups:\n  - name: A\nproxy-groups:\n  - name: B",
            ),
        )
    }

    @Test
    fun prepareRuntimeYaml_fastPathStripsDisallowedDirectivesAndInjectsDefaults() {
        val rawYaml =
            """
            tun:
              enable: true
            external-controller: 0.0.0.0:9090
            secret: top-secret
            allow-lan: true
            bind-address: "*"
            hosts:
              example.com: 127.0.0.1
            mode: rule
            rules:
              - DOMAIN-SUFFIX,example.com,Proxy
              - MATCH,Proxy
            """.trimIndent()

        val prepared =
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(
                rawProfileYaml = rawYaml,
                bypassLan = true,
                mixedPort = 17892,
                httpPort = 17890,
                socksPort = 17891,
            )

        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertFalse(prepared.contains("tun:"))
        assertFalse(prepared.contains("external-controller"))
        assertFalse(prepared.contains("secret:"))
        assertFalse(prepared.contains("bind-address"))
        assertFalse(prepared.contains("hosts:"))
        assertTrue(prepared.contains("port: 17890"))
        assertTrue(prepared.contains("socks-port: 17891"))
        assertTrue(prepared.contains("mixed-port: 17892"))
        assertTrue(prepared.contains("allow-lan: false"))
        assertTrue(prepared.contains("dns:"))
        assertTrue(prepared.contains("sniffer:"))
        // bypassLan = true 应通过内联规则路径注入内网直连规则
        assertTrue(prepared.contains("192.168.0.0/16"))
    }

    @Test
    fun prepareRuntimeYaml_preservesBlankInputAndHandlesDocumentEndMarker() {
        assertEquals("   ", MobileRuntimeConfigPreparer.prepareRuntimeYaml("   ", bypassLan = false))
        assertEquals("", MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(""))

        val withTrailingDocEnd =
            """
            # 顶部注释
            mode: rule
            rules:
              - MATCH,DIRECT
            ...
            """.trimIndent()

        val prepared = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(withTrailingDocEnd)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertTrue(prepared.startsWith("# 顶部注释"))
        assertTrue(prepared.endsWith("..."))
        assertTrue(prepared.contains("port: 7890"))
        assertTrue(prepared.contains("dns:"))
        assertTrue(prepared.contains("sniffer:"))
    }

    @Test
    fun prepareRuntimeYaml_fastPathSanitizesDnsProvidersAndProxyGroupsAndPreservesNonMapSections() {
        val rawYaml =
            """
            mode: rule
            dns: "not-a-map"
            sniffer: "not-a-map"
            proxy-providers:
              good:
                type: http
                url: https://sub.example.com/nodes.yaml
                path: /etc/passwd
              bad:
                type: file
                path: /etc/shadow
            proxy-groups:
              - name: Auto
                type: url-test
                url: http://127.0.0.1/check
                proxies:
                  - DIRECT
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val prepared = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(rawYaml)

        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        // 非 Map 顶层段在快路径下按原样保留且不重复追加默认段
        assertTrue(prepared.contains("dns: \"not-a-map\""))
        assertTrue(prepared.contains("sniffer: \"not-a-map\""))
        assertTrue(prepared.contains("./providers/good-"))
        assertFalse(prepared.contains("/etc/passwd"))
        assertFalse(prepared.contains("bad:"))
        assertTrue(prepared.contains(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL))
    }

    @Test
    fun prepareRuntimeYaml_fastPathUpgradesLegacyDnsAndFallsBackForUnsafeDns() {
        val unsafeDnsYaml =
            """
            mode: rule
            dns:
              enable: true
              nameserver:
                - 127.0.0.1
            """.trimIndent()

        val prepared = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(unsafeDnsYaml)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertFalse(prepared.contains("127.0.0.1"))
        assertTrue(prepared.contains("https://1.1.1.1/dns-query"))
        assertTrue(prepared.contains("geosite:google"))
    }

    @Test
    fun prepareRuntimeYaml_fallsBackToFullAstForFlowRootAndDuplicateSpecialSections() {
        val flowRootYaml =
            "{mode: rule, external-controller: '0.0.0.0:9090', dns: {enable: true, listen: '0.0.0.0:53', nameserver: ['1.1.1.1']}, rules: ['MATCH,DIRECT']}"

        val prepared =
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(
                rawProfileYaml = flowRootYaml,
                bypassLan = false,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )

        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertFalse(prepared.contains("external-controller"))
        assertFalse(prepared.contains("listen:"))
        assertTrue(prepared.contains("1.1.1.1"))
        assertTrue(prepared.contains("allow-lan: false"))
        assertTrue(prepared.contains("sniffer:"))
    }

    @Test
    fun prepareRuntimeYaml_fallsBackToFullAstWhenSingleSectionParseFails() {
        // dns 段内使用未在单段内定义的锚点引用，单段解析返回 null 从而触发全量 AST 回退
        val yamlWithCrossSectionAnchor =
            """
            x-dns-server: &primary_dns "https://1.1.1.1/dns-query"
            mode: rule
            dns:
              enable: true
              nameserver:
                - *primary_dns
            """.trimIndent()

        val prepared = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(yamlWithCrossSectionAnchor)

        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertTrue(prepared.contains("https://1.1.1.1/dns-query"))
        assertTrue(prepared.contains("allow-lan: false"))
    }

    @Test
    fun prepareRuntimeYaml_rejectsUnparseableOrNonMapRootInFullAstFallback() {
        try {
            MobileRuntimeConfigPreparer.prepareRuntimeYaml("- just\n- a\n- sequence", bypassLan = false)
            fail("非 Map 根节点应抛出 IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
            assertTrue(expected.message!!.contains("YAML 配置无法通过安全解析"))
        }
    }

    @Test
    fun prepareRuntimeYaml_sanitizesProxyServerNameserverPolicyInFastAndFullAstPaths() {
        val blockYaml =
            """
            mode: rule
            dns:
              enable: true
              nameserver:
                - https://1.1.1.1/dns-query
              proxy-server-nameserver:
                - https://223.5.5.5/dns-query
              proxy-server-nameserver-policy:
                "proxy.example.test":
                  - http://127.0.0.1:9090/configs
                  - 169.254.169.254:53
                  - https://8.8.8.8/dns-query
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val fastOut = ClashConfigEditor.prepareRuntimeYaml(blockYaml, bypassLan = false)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertFalse(fastOut.contains("127.0.0.1:9090"))
        assertFalse(fastOut.contains("169.254.169.254:53"))
        assertTrue(fastOut.contains("https://8.8.8.8/dns-query"))

        ClashConfigEditor.resetParseCountersForTesting()
        val flowYaml =
            """
            {mode: rule, dns: {enable: true, nameserver: ["https://1.1.1.1/dns-query"], proxy-server-nameserver: ["https://223.5.5.5/dns-query"], Proxy-Server-Nameserver-Policy: {"proxy.example.test": "http://127.0.0.1:9090/configs"}}, rules: ["MATCH,DIRECT"]}
            """.trimIndent()

        val astOut = ClashConfigEditor.prepareRuntimeYaml(flowYaml, bypassLan = false)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertFalse(astOut.contains("127.0.0.1:9090"))
        assertFalse(astOut.contains("proxy-server-nameserver-policy"))
        assertFalse(astOut.contains("Proxy-Server-Nameserver-Policy"))

        ClashConfigEditor.resetParseCountersForTesting()
        val emptiedProxyNsYaml =
            """
            mode: rule
            dns:
              enable: true
              nameserver:
                - https://1.1.1.1/dns-query
              proxy-server-nameserver:
                - 127.0.0.1
              proxy-server-nameserver-policy:
                "proxy.example.test": https://8.8.8.8/dns-query
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val emptiedOut = ClashConfigEditor.prepareRuntimeYaml(emptiedProxyNsYaml, bypassLan = false)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertFalse(emptiedOut.contains("proxy-server-nameserver-policy"))
        assertFalse(emptiedOut.contains("proxy-server-nameserver:"))
    }

    @Test
    fun prepareRuntimeYaml_stripsTopLevelNtpInFastAndFullAstPathsWithoutHarmingSnifferExclusions() {
        val fastPathYaml =
            """
            ntp:
              enable: true
              write-to-system: false
              server: 127.0.0.1
              port: 123
              interval: 1
            NTP:
              enable: true
              server: 169.254.169.254
            "ntp":
              enable: true
              server: 10.0.0.1
            sniffer:
              enable: true
              skip-domain:
                - "ntp.*.com"
            proxies:
              - name: test-node
                type: socks5
                server: 1.1.1.1
                port: 1080
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val fastOut = ClashConfigEditor.prepareRuntimeYaml(fastPathYaml, bypassLan = false)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        val fastRoot = YamlDocumentCodec.createSafeYaml().load<Any>(fastOut) as Map<*, *>
        assertFalse(fastRoot.keys.any { it.toString().equals("ntp", ignoreCase = true) })
        assertTrue(fastOut.contains("test-node"))
        assertTrue(fastOut.contains("ntp.*.com"))

        ClashConfigEditor.resetParseCountersForTesting()
        val fullAstYaml =
            """
            {Ntp: {enable: true, write-to-system: false, server: 127.0.0.1, port: 123, interval: 1}, sniffer: {enable: true, skip-domain: ["ntp.*.com"]}, proxies: [{name: test-node, type: socks5, server: 1.1.1.1, port: 1080}]}
            """.trimIndent()

        val astOut = ClashConfigEditor.prepareRuntimeYaml(fullAstYaml, bypassLan = false)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        val astRoot = YamlDocumentCodec.createSafeYaml().load<Any>(astOut) as Map<*, *>
        assertFalse(astRoot.keys.any { it.toString().equals("ntp", ignoreCase = true) })
        assertTrue(astOut.contains("test-node"))
        assertTrue(astOut.contains("ntp.*.com"))

        ClashConfigEditor.resetParseCountersForTesting()
        val mergeKeyYaml =
            """
            x-injected: &ntp_payload
              ntp:
                enable: true
                server: 127.0.0.1
            <<: *ntp_payload
            proxies:
              - name: test-node
                type: socks5
                server: 1.1.1.1
                port: 1080
            """.trimIndent()

        val mergedOut = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(mergeKeyYaml)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        val mergedRoot = YamlDocumentCodec.createSafeYaml().load<Any>(mergedOut) as Map<*, *>
        assertFalse(mergedRoot.keys.any { it.toString().equals("ntp", ignoreCase = true) })
        assertTrue(mergedOut.contains("test-node"))
    }

    @Test
    fun singlePassScan_detectsIndentedFlowRootAndHandlesDocumentEndBoundaries() {
        val indentedFlowYaml =
            "\n# 前置注释\n   {mode: rule, ntp: {enable: true, server: 127.0.0.1}} \n"
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(indentedFlowYaml))

        val indentedFlowAfterDocStart = "---\n# 注释\n  {mode: rule}\n"
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(indentedFlowAfterDocStart))

        val preparedFlow = MobileRuntimeConfigPreparer.prepareRuntimeYaml(indentedFlowYaml, bypassLan = false)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        val parsedFlow = YamlDocumentCodec.createSafeYaml().load<Any>(preparedFlow) as Map<*, *>
        assertFalse(parsedFlow.keys.any { it.toString().equals("ntp", ignoreCase = true) })
        assertEquals("rule", parsedFlow["mode"])

        // `...` 后仅含空行、注释与缩进行时应留在快速路径并保留文件头注释、段内空行与尾随内容
        ClashConfigEditor.resetParseCountersForTesting()
        val withTrailingCommentsAndIndented =
            """
            # 文件头注释
            mode: rule

            rules:
              - DOMAIN-SUFFIX,example.com,DIRECT

              - MATCH,DIRECT
            ...
            # 尾部注释
              # 缩进尾部注释
              indented-after-doc-end
            """.trimIndent()

        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite(withTrailingCommentsAndIndented))
        val preparedFast = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(withTrailingCommentsAndIndented)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertTrue(preparedFast.startsWith("# 文件头注释"))
        assertTrue(preparedFast.contains("- DOMAIN-SUFFIX,example.com,DIRECT\n\n  - MATCH,DIRECT"))
        assertTrue(preparedFast.contains("...\n# 尾部注释\n  # 缩进尾部注释\n  indented-after-doc-end"))

        // `...` 后出现第 0 列非注释内容必须触发全量 AST 回退并拒绝多文档流
        val multiDocAfterEnd = "mode: rule\n...\nmode: global"
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(multiDocAfterEnd))
        try {
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(multiDocAfterEnd, bypassLan = false)
            fail("`...` 之后出现顶层键应触发全量 AST 回退并拒绝加载")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun singlePassScan_fallsBackMidDocumentOnDuplicateSpecialSectionAndPreservesNeedsFullAstUnicodeContract() {
        // 验证 needsFullAstRewrite 直接调用契约对未净化 Unicode 换行符仍返回 true
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n  indented: 1\u0085"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n  indented: 1\u2028"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n  indented: 1\u2029"))

        // 前半段为合法块式映射，后半段出现重复 dns 段时中途触发全量 AST 回退
        val midFallbackYaml =
            """
            mode: rule
            proxies:
              - name: node-a
                type: socks5
                server: 1.1.1.1
                port: 1080
            dns:
              enable: true
              nameserver:
                - 1.1.1.1
            DNS:
              enable: true
              nameserver:
                - 8.8.8.8
            """.trimIndent()

        val prepared = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(midFallbackYaml)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertTrue(prepared.contains("node-a"))
        assertTrue(prepared.contains("8.8.8.8"))
    }

    @Test
    fun prepareRuntimeYaml_stripsLegacyInboundDirectivesInFastAndFullAstPaths() {
        val forbiddenKeys = setOf("ss-config", "vmess-config", "tuic-server")

        fun assertNoLegacyInbounds(yamlOutput: String) {
            val parsedRoot = YamlDocumentCodec.createSafeYaml().load<Any>(yamlOutput) as Map<*, *>
            assertFalse(parsedRoot.keys.any { it.toString().lowercase() in forbiddenKeys })
            assertFalse(yamlOutput.contains("marker-ss-config"))
            assertFalse(yamlOutput.contains("marker-tuic-token"))
        }

        val fastPathYaml =
            """
            proxies:
              - name: outbound-ss
                type: ss
                server: 1.1.1.1
                port: 8388
                cipher: aes-128-gcm
                password: pass
              - name: outbound-vmess
                type: vmess
                server: 1.1.1.1
                port: 443
                uuid: 00000000-0000-0000-0000-000000000000
                alterId: 0
                cipher: auto
              - name: outbound-tuic
                type: tuic
                server: 1.1.1.1
                port: 8443
                token: outbound-token
            proxy-groups: []
            rules:
              - MATCH,DIRECT
            ss-config: "0.0.0.0:18388@aes-128-gcm:marker-ss-config"
            "SS-CONFIG": "0.0.0.0:18391@aes-128-gcm:marker-ss-config"
            vmess-config: "0.0.0.0:18389@00000000-0000-0000-0000-000000000000"
            'Vmess-Config': "0.0.0.0:18392@00000000-0000-0000-0000-000000000000"
            tuic-server:
              enable: true
              listen: "0.0.0.0:18390"
              token:
                - "marker-tuic-token"
            Tuic-Server:
              enable: true
              listen: "0.0.0.0:18393"
            """.trimIndent()

        val fastPrepared = ClashConfigEditor.prepareRuntimeYaml(fastPathYaml, bypassLan = false)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertNoLegacyInbounds(fastPrepared)
        assertTrue(fastPrepared.contains("outbound-ss"))
        assertTrue(fastPrepared.contains("outbound-vmess"))
        assertTrue(fastPrepared.contains("outbound-tuic"))

        ClashConfigEditor.resetParseCountersForTesting()
        val fastDefaults = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(fastPathYaml)
        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertNoLegacyInbounds(fastDefaults)
        assertTrue(fastDefaults.contains("outbound-ss"))

        ClashConfigEditor.resetParseCountersForTesting()
        val fullAstYaml =
            "{proxies: [{name: outbound-ss, type: ss, server: 1.1.1.1, port: 8388, cipher: aes-128-gcm, password: pass}], " +
                "proxy-groups: [], rules: [\"MATCH,DIRECT\"], " +
                "\"SS-CONFIG\": \"0.0.0.0:18388@aes-128-gcm:marker-ss-config\", " +
                "\"Vmess-Config\": \"0.0.0.0:18389@00000000-0000-0000-0000-000000000000\", " +
                "\"Tuic-Server\": {enable: true, listen: \"0.0.0.0:18390\", token: [\"marker-tuic-token\"]}}\n"

        val astPrepared = ClashConfigEditor.prepareRuntimeYaml(fullAstYaml, bypassLan = false)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertNoLegacyInbounds(astPrepared)
        assertTrue(astPrepared.contains("outbound-ss"))

        ClashConfigEditor.resetParseCountersForTesting()
        val astDefaults = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(fullAstYaml)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        assertNoLegacyInbounds(astDefaults)
        assertTrue(astDefaults.contains("outbound-ss"))

        ClashConfigEditor.resetParseCountersForTesting()
        val mergeKeyYaml =
            """
            x-inbound-payload: &inbound_payload
              ss-config: "0.0.0.0:18388@aes-128-gcm:marker-ss-config"
              vmess-config: "0.0.0.0:18389@00000000-0000-0000-0000-000000000000"
              tuic-server:
                enable: true
                listen: "0.0.0.0:18390"
            <<: *inbound_payload
            proxies:
              - name: outbound-tuic
                type: tuic
                server: 1.1.1.1
                port: 8443
                token: outbound-token
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val mergedDefaults = MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(mergeKeyYaml)
        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        val mergedRoot = YamlDocumentCodec.createSafeYaml().load<Any>(mergedDefaults) as Map<*, *>
        assertFalse(mergedRoot.keys.any { it.toString().lowercase() in forbiddenKeys })
        assertTrue(mergedDefaults.contains("outbound-tuic"))
    }
}
