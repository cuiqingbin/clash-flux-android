package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [YamlDocumentCodec] 的独立纯 JVM 单元测试，覆盖 `extractTopLevelKeyAndRest` 各类键解析边界
 * 与 `replaceTopLevelSectionsSanitized` 在流式/块式文档下的段替换、移除、追加与 `...` 前插入逻辑。
 */
class YamlDocumentCodecTest {
    @Before
    fun setUp() {
        ClashConfigEditor.resetParseCountersForTesting()
    }

    @Test
    fun extractTopLevelKeyAndRest_parsesDoubleQuotedEscapedKeys() {
        // 含转义双引号与反斜杠的双引号键
        assertEquals(
            "a\"b\\c" to "value",
            YamlDocumentCodec.extractTopLevelKeyAndRest("\"a\\\"b\\\\c\": value"),
        )
        // 引号与冒号之间允许空格或制表符，行尾冒号返回空 rest
        assertEquals(
            "dns" to "",
            YamlDocumentCodec.extractTopLevelKeyAndRest("\"dns\"  :"),
        )
        assertEquals(
            "proxy-groups" to "# comment",
            YamlDocumentCodec.extractTopLevelKeyAndRest("\"proxy-groups\"\t:\t# comment"),
        )
    }

    @Test
    fun extractTopLevelKeyAndRest_parsesSingleQuotedDoubledQuoteKeys() {
        // 单引号内双写单引号 `''` 解码为单个 `'`
        assertEquals(
            "user's-key" to "enabled",
            YamlDocumentCodec.extractTopLevelKeyAndRest("'user''s-key': enabled"),
        )
        assertEquals(
            "rules" to "",
            YamlDocumentCodec.extractTopLevelKeyAndRest("'rules' :"),
        )
    }

    @Test
    fun extractTopLevelKeyAndRest_rejectsMissingWhitespaceAfterColonAndInvalidLines() {
        // 引号键冒号后紧跟非空白字符必须拒绝
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("\"key\":value"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("'key':value"))

        // 未闭合引号或引号后无冒号
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("\"unterminated: value"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("'unterminated: value"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("\"key\" value"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("'key' value"))

        // 缩进行、空行、注释、序列项、复杂键、流式容器与文档标记
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest(""))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("  indented: 1"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("\tindented: 1"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("# comment: 1"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("- item: 1"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("? complex"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("{a: 1}"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("[a, b]"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("---"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("..."))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest(": leading-colon"))
        assertNull(YamlDocumentCodec.extractTopLevelKeyAndRest("plain-line-without-colon"))
    }

    @Test
    fun extractTopLevelKeyAndRest_parsesPlainKeysIncludingValuesWithColons() {
        assertEquals("mixed-port" to "7892", YamlDocumentCodec.extractTopLevelKeyAndRest("mixed-port: 7892"))
        assertEquals("rules" to "", YamlDocumentCodec.extractTopLevelKeyAndRest("rules:"))
        assertEquals(
            "url" to "https://example.com:8443/sub",
            YamlDocumentCodec.extractTopLevelKeyAndRest("url: https://example.com:8443/sub"),
        )
    }

    @Test
    fun replaceTopLevelSectionsSanitized_handlesEmptyMapAndBlockStyleReplaceRemoveAppend() {
        val original =
            """
            mode: rule
            proxies:
              - name: OldNode
            proxy-groups:
              - name: OldGroup
            rules:
              - MATCH,OldGroup
            """.trimIndent()

        // 空替换映射原样返回
        assertEquals(original, YamlDocumentCodec.replaceTopLevelSectionsSanitized(original, emptyMap()))

        val updated =
            YamlDocumentCodec.replaceTopLevelSectionsSanitized(
                sanitized = original,
                renderedSections =
                    linkedMapOf(
                        "proxies" to "proxies:\n  - name: NewNode",
                        "proxy-groups" to "   ",
                        "sniffer" to "sniffer:\n  enable: true",
                    ),
            )

        assertEquals(0, YamlDocumentCodec.fullDocumentParseCount.get())
        assertTrue(updated.contains("mode: rule"))
        assertTrue(updated.contains("name: NewNode"))
        assertFalse(updated.contains("name: OldNode"))
        // 空白渲染段应移除既有 proxy-groups 段
        assertFalse(updated.contains("proxy-groups:"))
        assertFalse(updated.contains("name: OldGroup"))
        // 保留既有 rules 段，并在文档末尾追加缺失的 sniffer 段
        assertTrue(updated.contains("MATCH,OldGroup"))
        assertTrue(updated.contains("sniffer:\n  enable: true"))
        assertTrue(updated.indexOf("MATCH,OldGroup") < updated.indexOf("sniffer:"))
    }

    @Test
    fun replaceTopLevelSectionsSanitized_insertsMissingSectionsBeforeDocumentEndMarker() {
        val withDocEnd =
            """
            mode: rule
            proxies:
              - name: NodeA
            ...
            # trailing note
            """.trimIndent()

        val updated =
            YamlDocumentCodec.replaceTopLevelSectionsSanitized(
                sanitized = withDocEnd,
                renderedSections =
                    linkedMapOf(
                        "rules" to "rules:\n  - MATCH,DIRECT",
                    ),
            )

        val rulesIdx = updated.indexOf("rules:\n  - MATCH,DIRECT")
        val docEndIdx = updated.indexOf("\n...")
        assertTrue("缺失段应插入成功", rulesIdx >= 0)
        assertTrue("应保留文档结束标记", docEndIdx >= 0)
        assertTrue("缺失段必须插入在 `...` 之前", rulesIdx < docEndIdx)
        assertTrue(updated.endsWith("# trailing note"))
    }

    @Test
    fun replaceTopLevelSectionsSanitized_handlesFlowStyleRootReplaceRemoveAppendAndInvalidFallback() {
        val flowRoot = "{mode: rule, proxies: [{name: OldNode}], proxy-groups: [{name: DropMe}]}"

        val updated =
            YamlDocumentCodec.replaceTopLevelSectionsSanitized(
                sanitized = flowRoot,
                renderedSections =
                    linkedMapOf(
                        "proxies" to "proxies:\n  - name: FlowNewNode",
                        "proxy-groups" to "",
                        "rules" to "rules:\n  - MATCH,DIRECT",
                    ),
            )

        assertTrue(YamlDocumentCodec.fullDocumentParseCount.get() >= 1)
        val parsed = YamlDocumentCodec.loadYamlMapFullDocument(updated)
        assertNotNull(parsed)
        assertEquals("rule", parsed!!["mode"])
        assertFalse(parsed.containsKey("proxy-groups"))
        val proxies = parsed["proxies"] as List<*>
        assertEquals(1, proxies.size)
        assertEquals("FlowNewNode", (proxies.single() as Map<*, *>)["name"])
        assertEquals(listOf("MATCH,DIRECT"), parsed["rules"])

        // 损坏的流式根文档无法解析时原样返回
        val brokenFlow = "{mode: rule, proxies: ["
        assertEquals(
            brokenFlow,
            YamlDocumentCodec.replaceTopLevelSectionsSanitized(
                sanitized = brokenFlow,
                renderedSections = linkedMapOf("mode" to "mode: global"),
            ),
        )
    }
}
