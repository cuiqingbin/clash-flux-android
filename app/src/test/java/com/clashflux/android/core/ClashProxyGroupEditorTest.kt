package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ClashProxyGroupEditor] 独立纯 JVM 单元测试。
 */
class ClashProxyGroupEditorTest {
    @Test
    fun extractAvailablePolicies_parsesNormalYamlAndIncludesBuiltIns() {
        val yaml =
            """
            proxies:
              - name: HK-01
                type: ss
                server: 198.51.100.1
                port: 8388
              - name: JP-01
                type: trojan
                server: 198.51.100.2
                port: 443
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - HK-01
                  - JP-01
                  - DIRECT
            """.trimIndent()

        val policies = ClashProxyGroupEditor.extractAvailablePolicies(yaml)
        assertEquals(listOf("DIRECT", "REJECT", "Proxy", "HK-01", "JP-01"), policies)
    }

    @Test
    fun extractAvailablePolicies_fallsBackToLineScanOnIncompleteYaml() {
        val brokenYaml =
            """
            proxy-groups:
              - name: "MainGroup"
                type: select
                proxies: [unclosed
            proxies:
              - name: 'Node-Alpha'
                type: ss
                alpn: [unclosed
              -
                name: Node-Beta
            rules:
              - name: IgnoredInRules
            """.trimIndent()

        val policies = ClashProxyGroupEditor.extractAvailablePolicies(brokenYaml)
        assertTrue("DIRECT" in policies)
        assertTrue("REJECT" in policies)
        assertTrue("MainGroup" in policies)
        assertTrue("Node-Alpha" in policies)
        assertTrue("Node-Beta" in policies)
        assertFalse("IgnoredInRules" in policies)
    }

    @Test
    fun extractProxies_returnsNormalizedListOrEmptyWhenMissing() {
        val yaml =
            """
            proxies:
              - name: NodeA
                type: ss
                server: 198.51.100.10
                port: 8388
            """.trimIndent()

        val proxies = ClashProxyGroupEditor.extractProxies(yaml)
        assertEquals(1, proxies.size)
        assertEquals("NodeA", proxies[0]["name"])
        assertEquals(8388, proxies[0]["port"])

        assertTrue(ClashProxyGroupEditor.extractProxies("mode: rule\nrules:\n  - MATCH,DIRECT").isEmpty())
    }

    @Test
    fun saveProxiesWithSections_replacesInPlaceRenamedNodeInProxyGroups() {
        val yaml =
            """
            proxies:
              - name: NodeA
                type: ss
                server: 198.51.100.1
                port: 8388
              - name: NodeB
                type: ss
                server: 198.51.100.2
                port: 8388
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - NodeA
                  - NodeB
                  - DIRECT
            """.trimIndent()

        val updatedProxies =
            listOf(
                mapOf("name" to "NodeA-Renamed", "type" to "ss", "server" to "198.51.100.1", "port" to 8388),
                mapOf("name" to "NodeB", "type" to "ss", "server" to "198.51.100.2", "port" to 8388),
            )

        val (saved, sections) = ClashProxyGroupEditor.saveProxiesWithSections(yaml, updatedProxies)
        assertEquals(2, sections.size)

        val groups = parseProxyGroupProxies(saved)
        assertEquals(listOf("NodeA-Renamed", "NodeB", "DIRECT"), groups["Proxy"])
    }

    @Test
    fun saveProxiesWithSections_appendsAddedNodeBeforeTrailingBuiltInPolicies() {
        val yaml =
            """
            proxies:
              - name: NodeA
                type: ss
                server: 198.51.100.1
                port: 8388
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - NodeA
                  - DIRECT
              - name: MetaOnly
                type: select
                proxies:
                  - Proxy
                  - DIRECT
            """.trimIndent()

        val updatedProxies =
            listOf(
                mapOf("name" to "NodeA", "type" to "ss", "server" to "198.51.100.1", "port" to 8388),
                mapOf("name" to "NodeB", "type" to "ss", "server" to "198.51.100.2", "port" to 8388),
            )

        val (saved, sections) = ClashProxyGroupEditor.saveProxiesWithSections(yaml, updatedProxies)
        assertEquals(2, sections.size)

        val groups = parseProxyGroupProxies(saved)
        assertEquals(listOf("NodeA", "NodeB", "DIRECT"), groups["Proxy"])
        // 仅引用策略组与内置策略的组不应被追加普通节点
        assertEquals(listOf("Proxy", "DIRECT"), groups["MetaOnly"])
    }

    @Test
    fun saveProxies_fallsBackToDirectWhenAllNodesInGroupAreRemoved() {
        val yaml =
            """
            proxies:
              - name: OnlyNode
                type: ss
                server: 198.51.100.1
                port: 8388
            proxy-groups:
              - name: Auto
                type: url-test
                proxies:
                  - OnlyNode
            """.trimIndent()

        val saved = ClashProxyGroupEditor.saveProxies(yaml, emptyList())
        val groups = parseProxyGroupProxies(saved)
        assertEquals(listOf("DIRECT"), groups["Auto"])
    }

    @Test
    fun saveProxiesWithSections_skipsGroupRewriteWhenNamesUnchangedOrNoGroupsSection() {
        val yamlWithGroups =
            """
            proxies:
              - name: NodeA
                type: ss
                server: 198.51.100.1
                port: 8388
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - NodeA
            """.trimIndent()

        val sameNameDifferentPort =
            listOf(
                mapOf("name" to "NodeA", "type" to "ss", "server" to "198.51.100.1", "port" to 9443),
            )
        val (savedSame, sectionsSame) = ClashProxyGroupEditor.saveProxiesWithSections(yamlWithGroups, sameNameDifferentPort)
        assertEquals(1, sectionsSame.size)
        assertEquals(9443, ClashProxyGroupEditor.extractProxies(savedSame).single()["port"])

        val yamlWithoutGroups =
            """
            mode: rule
            proxies:
              - name: NodeA
                type: ss
                server: 198.51.100.1
                port: 8388
            """.trimIndent()
        val (_, sectionsNoGroups) = ClashProxyGroupEditor.saveProxiesWithSections(yamlWithoutGroups, emptyList())
        assertEquals(1, sectionsNoGroups.size)
    }

    private fun parseProxyGroupProxies(yaml: String): Map<String, List<String>> {
        val sections =
            YamlDocumentCodec.parseListSectionsWithFallbackSanitized(
                YamlDocumentCodec.sanitizeYaml(yaml),
                setOf("proxy-groups"),
            )
        val rawGroups = sections["proxy-groups"].orEmpty()
        return rawGroups
            .mapNotNull { entry ->
                val map = YamlDocumentCodec.normalizeYamlMap(entry) ?: return@mapNotNull null
                val name = map["name"]?.toString() ?: return@mapNotNull null
                val proxies = (map["proxies"] as? List<*>)?.mapNotNull { it?.toString() }.orEmpty()
                name to proxies
            }.toMap()
    }
}
