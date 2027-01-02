package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [ClashRulesEditor] 独立纯 JVM 单元测试。
 */
class ClashRulesEditorTest {
    @Before
    fun setUp() {
        ClashRulesEditor.rulesParseCount.set(0)
        YamlDocumentCodec.sectionParseCount.set(0)
    }

    @Test
    fun renderRulesSection_emptyListRoundTripsAsEmptyRules() {
        val rendered = ClashRulesEditor.renderRulesSection(emptyList())
        assertTrue(rendered.startsWith("rules:"))
        val parsed = ClashRulesEditor.parseRules(rendered, generateIds = false)
        assertTrue(parsed.isEmpty())
    }

    @Test
    fun saveRulesWithSection_replacesExistingSectionAndReturnsRenderedBlock() {
        val original =
            """
            mode: rule
            rules:
              - DOMAIN,old.example.com,DIRECT
              - MATCH,DIRECT
            dns:
              enable: true
            """.trimIndent()

        val newRules =
            listOf(
                ClashRule(
                    id = "",
                    type = "IP-CIDR",
                    payload = "10.20.0.0/16",
                    policy = "DIRECT",
                    noResolve = true,
                    isCustom = true,
                    extraFlags = listOf("src"),
                ),
                ClashRule(id = "", type = "MATCH", payload = "", policy = "Proxy"),
            )

        val (updatedYaml, renderedSection) = ClashRulesEditor.saveRulesWithSection(original, newRules)
        assertTrue(renderedSection.contains("IP-CIDR,10.20.0.0/16,DIRECT,src,no-resolve"))
        assertTrue(renderedSection.contains("# custom"))
        assertTrue(updatedYaml.contains("dns:\n  enable: true"))
        assertFalse(updatedYaml.contains("old.example.com"))

        val reparsed = ClashRulesEditor.parseRules(updatedYaml, generateIds = false)
        assertEquals(2, reparsed.size)
        assertEquals("IP-CIDR", reparsed[0].type)
        assertEquals("10.20.0.0/16", reparsed[0].payload)
        assertEquals(listOf("src"), reparsed[0].extraFlags)
        assertTrue(reparsed[0].noResolve)
        assertTrue(reparsed[0].isCustom)
        assertEquals("MATCH", reparsed[1].type)
        assertEquals("Proxy", reparsed[1].policy)
    }

    @Test
    fun saveRules_updatesFlowStyleRootDocumentWithNonEmptyRules() {
        val flowRoot = """{mode: rule, rules: ["DOMAIN,alpha.example.com,DIRECT", "MATCH,Proxy"]}"""
        val parsedBefore = ClashRulesEditor.parseRules(flowRoot, generateIds = false)
        assertEquals(2, parsedBefore.size)
        assertEquals("alpha.example.com", parsedBefore[0].payload)

        val saved =
            ClashRulesEditor.saveRules(
                flowRoot,
                listOf(
                    ClashRule(id = "", type = "DOMAIN-SUFFIX", payload = "beta.example.com", policy = "Proxy"),
                    ClashRule(id = "", type = "MATCH", payload = "", policy = "DIRECT"),
                ),
            )
        val parsedAfter = ClashRulesEditor.parseRules(saved, generateIds = false)
        assertEquals(2, parsedAfter.size)
        assertEquals("beta.example.com", parsedAfter[0].payload)
        assertEquals("DIRECT", parsedAfter[1].policy)
    }

    @Test
    fun parseRules_handlesMultipleRulesSectionsAndDocumentEndMarker() {
        val yaml =
            """
            mode: rule
            rules:
              - DOMAIN,first.example.com,DIRECT
            dns:
              enable: true
            rules:
              - DOMAIN,second.example.com,Proxy
            ...
            rules:
              - DOMAIN,after-end.example.com,REJECT
            """.trimIndent()

        val parsed = ClashRulesEditor.parseRules(yaml, generateIds = true)
        assertEquals(listOf("first.example.com", "second.example.com"), parsed.map { it.payload })
        assertTrue(parsed.all { it.id.isNotBlank() })
    }

    @Test
    fun parseRules_blankYamlReturnsEmptyAndIncrementsParseCount() {
        val parsed = ClashRulesEditor.parseRules("   \n\t  ", generateIds = false)
        assertTrue(parsed.isEmpty())
        assertEquals(1, ClashRulesEditor.rulesParseCount.get())
    }

    @Test
    fun parseRulesFromSectionLines_handlesEmptyBlockAndFlowSections() {
        assertTrue(ClashRulesEditor.parseRulesFromSectionLines(emptyList(), generateIds = false).isEmpty())

        val blockLines =
            listOf(
                "rules:",
                "  # comment",
                "  - DOMAIN,block.example.com,DIRECT",
                "  - MATCH,Proxy",
            )
        val blockParsed = ClashRulesEditor.parseRulesFromSectionLines(blockLines, generateIds = false)
        assertEquals(2, blockParsed.size)
        assertEquals("block.example.com", blockParsed[0].payload)
        assertEquals("", blockParsed[0].id)

        val flowLines = listOf("rules: ['IP-CIDR,198.51.100.0/24,DIRECT,src,no-resolve', 'MATCH,Proxy']")
        val flowParsed = ClashRulesEditor.parseRulesFromSectionLines(flowLines, generateIds = false)
        assertEquals(2, flowParsed.size)
        assertEquals(listOf("src"), flowParsed[0].extraFlags)
        assertTrue(flowParsed[0].noResolve)
    }

    @Test
    fun mergeCustomRules_deduplicatesExistingPreservesExtraFlagsAndNoResolve() {
        val incomingYaml =
            """
            mode: rule
            rules:
              - DOMAIN,existing.example.com,Proxy
              - MATCH,Proxy
            """.trimIndent()

        val customRules =
            listOf(
                ClashRule(
                    id = "",
                    type = "domain",
                    payload = " existing.example.com ",
                    policy = "Proxy",
                    isCustom = true,
                ),
                ClashRule(
                    id = "",
                    type = "IP-CIDR",
                    payload = "203.0.113.0/24",
                    policy = "DIRECT",
                    noResolve = true,
                    isCustom = true,
                    extraFlags = listOf("src"),
                ),
            )

        assertEquals(incomingYaml, ClashRulesEditor.mergeCustomRules(incomingYaml, emptyList()))

        val merged = ClashRulesEditor.mergeCustomRules(incomingYaml, customRules)
        val parsed = ClashRulesEditor.parseRules(merged, generateIds = false)
        assertEquals(3, parsed.size)
        assertEquals("203.0.113.0/24", parsed[0].payload)
        assertEquals(listOf("src"), parsed[0].extraFlags)
        assertTrue(parsed[0].noResolve)
        assertTrue(parsed[0].isCustom)
        assertEquals("existing.example.com", parsed[1].payload)

        // 再次合并相同自定义规则时，全部已存在不应重复插入
        val mergedAgain = ClashRulesEditor.mergeCustomRules(merged, customRules)
        assertEquals(3, ClashRulesEditor.parseRules(mergedAgain, generateIds = false).size)
    }

    @Test
    fun prepareRuntimeRulesSanitized_handlesEmptyRulesGoogleDedupAndPartialLanInjection() {
        val noRulesYaml = "mode: rule\ndns:\n  enable: true"
        assertEquals(noRulesYaml, ClashRulesEditor.prepareRuntimeRulesSanitized(noRulesYaml, bypassLan = true))

        val yamlWithSomeLan =
            """
            mode: rule
            rules:
              - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
              - GEOIP,lan,DIRECT,no-resolve
              - GEOSITE,google,Proxy
              - DOMAIN-SUFFIX,gstatic.com,Proxy
              - DOMAIN-SUFFIX,google.com,Proxy # custom
              - MATCH,Proxy
            """.trimIndent()

        val prepared = ClashRulesEditor.prepareRuntimeRulesSanitized(yamlWithSomeLan, bypassLan = true)
        val parsed = ClashRulesEditor.parseRules(prepared, generateIds = false)

        // 冗余的非自定义 gstatic.com 被去重，自定义 google.com 保留
        assertTrue(parsed.none { !it.isCustom && it.payload == "gstatic.com" })
        assertTrue(parsed.any { it.isCustom && it.payload == "google.com" })

        // 仅补齐缺失的 3 条 LAN 规则，不重复注入已存在的 192.168.0.0/16 与 GEOIP,lan
        assertEquals(1, parsed.count { it.type == "IP-CIDR" && it.payload == "192.168.0.0/16" })
        assertEquals(1, parsed.count { it.type == "GEOIP" && it.payload.equals("lan", ignoreCase = true) })
        assertTrue(parsed.any { it.type == "IP-CIDR" && it.payload == "10.0.0.0/8" && it.noResolve })
        assertTrue(parsed.any { it.type == "IP-CIDR" && it.payload == "172.16.0.0/12" && it.noResolve })
        assertTrue(parsed.any { it.type == "IP-CIDR" && it.payload == "169.254.0.0/16" && it.noResolve })

        // 全部 5 条 LAN 规则已存在且无冗余 Google 规则时，返回原字符串不做无谓写回
        val secondPass = ClashRulesEditor.prepareRuntimeRulesSanitized(prepared, bypassLan = true)
        assertEquals(prepared, secondPass)
    }

    @Test
    fun transformRuntimeRules_returnsUnchangedWhenEmptyOrNoMutationsNeeded() {
        val (emptyResult, emptyChanged) = ClashRulesEditor.transformRuntimeRules(emptyList(), bypassLan = true)
        assertTrue(emptyResult.isEmpty())
        assertFalse(emptyChanged)

        val simple = listOf(ClashRule(id = "", type = "DOMAIN", payload = "example.com", policy = "DIRECT"))
        val (sameResult, sameChanged) = ClashRulesEditor.transformRuntimeRules(simple, bypassLan = false)
        assertEquals(simple, sameResult)
        assertFalse(sameChanged)
    }
}
