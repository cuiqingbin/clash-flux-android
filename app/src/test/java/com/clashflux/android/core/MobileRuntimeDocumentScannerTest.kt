package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileRuntimeDocumentScannerTest {
    @Test
    fun `scanAndSliceSanitizedDocument slices leading sections zero-indent items and trailing lines`() {
        val doc =
            """
            # 顶部注释
            ---
            port: 7890
            dns:
              enable: true
            rules: # 允许零缩进序列项
            - DOMAIN,example.com,DIRECT
            - MATCH,PROXY
            ...
            # 尾部注释
            """.trimIndent()

        val scanned = MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(doc)
        assertNotNull(scanned)
        assertEquals(listOf("# 顶部注释", "---"), scanned?.leadingLines)
        assertEquals(listOf("port", "dns", "rules"), scanned?.sections?.map { it.key })
        assertEquals(1, scanned?.rulesSectionCount)
        assertEquals(
            listOf(
                "rules: # 允许零缩进序列项",
                "- DOMAIN,example.com,DIRECT",
                "- MATCH,PROXY",
            ),
            scanned?.sections?.last()?.lines,
        )
        assertEquals(listOf("...", "# 尾部注释"), scanned?.trailingLines)
        assertFalse(MobileRuntimeDocumentScanner.needsFullAstRewrite(doc))
    }

    @Test
    fun `scanAndSliceSanitizedDocument rejects unsafe roots duplicate special sections and multi-document streams`() {
        // 流式根节点
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("{port: 7890}"))

        // 重复特殊运行时段（大小写不敏感）
        val duplicateDns =
            """
            dns:
              enable: true
            DNS:
              enable: false
            """.trimIndent()
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(duplicateDns))

        // 多文档或内容后的文档起始标记
        val multiDoc =
            """
            port: 7890
            ---
            mode: rule
            """.trimIndent()
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(multiDoc))

        // 文档结束标记 '...' 之后仍有内容
        val contentAfterEnd =
            """
            port: 7890
            ...
            mode: rule
            """.trimIndent()
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(contentAfterEnd))

        // 带属性的 '---'
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("--- !!map\nport: 7890"))
    }

    @Test
    fun `scanAndSliceSanitizedDocument rejects column-zero directives merge keys and stray zero-indent items`() {
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("<<: *base\nport: 7890"))
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("&anchor\nport: 7890"))
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("!custom\nport: 7890"))
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("? complex-key\n: value"))

        // 带内联值的顶层键之后不允许零缩进序列项
        val straySequence =
            """
            mode: rule
            - MATCH,DIRECT
            """.trimIndent()
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(straySequence))

        // 无法解析为顶层键的孤立文本行
        assertNull(MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument("plain-line-without-colon"))
    }

    @Test
    fun `needsFullAstRewrite detects unicode line breaks and unsafe documents`() {
        assertTrue(MobileRuntimeDocumentScanner.needsFullAstRewrite("port: 7890\u2028mode: rule"))
        assertTrue(MobileRuntimeDocumentScanner.needsFullAstRewrite("port: 7890\u2029mode: rule"))
        assertTrue(MobileRuntimeDocumentScanner.needsFullAstRewrite("port: 7890\u0085mode: rule"))
        assertTrue(MobileRuntimeDocumentScanner.needsFullAstRewrite("[1, 2, 3]"))
        assertFalse(MobileRuntimeDocumentScanner.needsFullAstRewrite("port: 7890\nmode: rule\n"))
    }
}
