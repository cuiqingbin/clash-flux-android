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
}
