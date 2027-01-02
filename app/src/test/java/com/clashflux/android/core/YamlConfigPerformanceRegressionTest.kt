package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class YamlConfigPerformanceRegressionTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        ClashConfigEditor.resetParseCountersForTesting()
        YamlProxyGroupParser.clearCacheForTesting()
    }

    private fun buildLargeYaml(ruleCount: Int): String =
        buildString(ruleCount * 40) {
            appendLine("port: 7890")
            appendLine("socks-port: 7891")
            appendLine("mixed-port: 7892")
            appendLine("mode: rule")
            appendLine("proxies:")
            appendLine("  - name: HK-01")
            appendLine("    type: ss")
            appendLine("    server: 198.51.100.10")
            appendLine("    port: 8388")
            appendLine("    cipher: aes-128-gcm")
            appendLine("    password: secret")
            appendLine("  - name: JP-01")
            appendLine("    type: trojan")
            appendLine("    server: 198.51.100.20")
            appendLine("    port: 443")
            appendLine("    password: secret")
            appendLine("proxy-groups:")
            appendLine("  - name: Proxy")
            appendLine("    type: select")
            appendLine("    proxies:")
            appendLine("      - HK-01")
            appendLine("      - JP-01")
            appendLine("      - DIRECT")
            appendLine("rules:")
            for (i in 0 until ruleCount) {
                appendLine("  - DOMAIN-SUFFIX,site$i.example.com,Proxy")
            }
            appendLine("  - MATCH,Proxy")
        }

    @Test
    fun activeProfileProxySaveFlow_executesAtMostOneFullDocumentParseOnTenThousandRules() {
        val largeYaml = buildLargeYaml(10_000)

        // 1. saveProxies (extractProxies + reconcileProxyGroups) must NOT do full-doc or rule parses
        ClashConfigEditor.resetParseCountersForTesting()
        val proxies = ClashConfigEditor.extractProxies(largeYaml).map { it.toMutableMap() }
        proxies[0]["name"] = "HK-01-Edited"

        val t0 = System.nanoTime()
        val updatedYaml = ClashConfigEditor.saveProxies(largeYaml, proxies)
        val saveProxiesMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals("saveProxies must not trigger full-document YAML parses", 0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals("saveProxies must not parse rules section", 0, ClashConfigEditor.rulesParseCount.get())

        // 2. MainCoordinator.saveProfileYaml runs streaming validateYamlSyntax (0 full parses)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(updatedYaml))
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // 3. prepareRuntimeYaml runs single-pass preprocessing + inline rules rewrite (0 full parses, 1 rule parse)
        val t1 = System.nanoTime()
        val runtimeYaml = ClashConfigEditor.prepareRuntimeYaml(updatedYaml, bypassLan = true)
        val prepareMs = (System.nanoTime() - t1) / 1_000_000L

        assertEquals("prepareRuntimeYaml must not trigger full-document YAML parses", 0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals("prepareRuntimeYaml must parse rules at most once", 1, ClashConfigEditor.rulesParseCount.get())
        assertTrue(runtimeYaml.contains("192.168.0.0/16"))

        // 4. YamlProxyGroupParser.parse slices proxies & proxy-groups (0 full parses)
        val t2 = System.nanoTime()
        val parsedGroups = YamlProxyGroupParser.parse(updatedYaml)
        val parseGroupsMs = (System.nanoTime() - t2) / 1_000_000L

        assertEquals(1, parsedGroups.groups.size)
        assertTrue(
            parsedGroups.groups
                .first()
                .all
                .any { it.name == "HK-01-Edited" },
        )
        assertEquals("Entire proxy-save pipeline must perform 0 full-document parses", 0, ClashConfigEditor.fullDocumentParseCount.get())

        println(
            "10k-rule benchmark: saveProxies=${saveProxiesMs}ms, prepareRuntimeYaml=${prepareMs}ms, YamlProxyGroupParser.parse=${parseGroupsMs}ms",
        )
    }

    @Test
    fun clashRuleFromLine_skipsUuidAllocationWhenGenerateIdIsFalse() {
        val noIdRule = ClashRule.fromLine("  - DOMAIN-SUFFIX,example.com,DIRECT", generateId = false)
        assertEquals("", noIdRule?.id)

        val defaultIdRule = ClashRule.fromLine("  - DOMAIN-SUFFIX,example.com,DIRECT")
        assertTrue(defaultIdRule != null && defaultIdRule.id.isNotBlank())
    }

    @Test
    fun yamlProxyGroupParser_parseFileCachesByFingerprintAndOverlaysFreshSelectors() {
        val file =
            tempFolder.newFile("cached_profile.yaml").apply {
                writeText(buildLargeYaml(500))
            }

        var readCalls = 0
        val first =
            YamlProxyGroupParser.parseFile(
                file = file,
                readText = {
                    readCalls++
                    file.readText()
                },
                readSavedSelector = { if (it == "Proxy") "HK-01" else null },
            )
        assertEquals(1, readCalls)
        assertEquals("HK-01", first.groups.first().now)

        // Second call with unchanged file must NOT re-read or re-parse, yet must apply updated selector
        ClashConfigEditor.resetParseCountersForTesting()
        val second =
            YamlProxyGroupParser.parseFile(
                file = file,
                readText = {
                    readCalls++
                    file.readText()
                },
                readSavedSelector = { if (it == "Proxy") "JP-01" else null },
            )
        assertEquals("Cache hit must not re-read file", 1, readCalls)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(0, ClashConfigEditor.sectionParseCount.get())
        assertEquals("JP-01", second.groups.first().now)

        // Mutating the file invalidates cache
        file.writeText(file.readText() + "\n# modified")
        val third =
            YamlProxyGroupParser.parseFile(
                file = file,
                readText = {
                    readCalls++
                    file.readText()
                },
            )
        assertEquals("Modified file must invalidate cache", 2, readCalls)
        assertEquals(1, third.groups.size)
    }

    @Test
    fun extractProxies_fallsBackToFullDocumentParseWhenAnchorsCrossSections() {
        val anchoredYaml =
            """
            x-defaults: &ss_common
              type: ss
              cipher: aes-128-gcm
              password: shared-password
            proxies:
              - <<: *ss_common
                name: Anchored-Node
                server: 198.51.100.50
                port: 8388
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val proxies = ClashConfigEditor.extractProxies(anchoredYaml)
        assertEquals(1, proxies.size)
        assertEquals("Anchored-Node", proxies.first()["name"])
        assertEquals("ss", proxies.first()["type"])
        assertEquals("shared-password", proxies.first()["password"])
    }

    @Test
    fun prepareRuntimeYaml_zeroIndentTenThousandRulesStaysOnFastPathWithZeroFullParses() {
        val zeroIndentYaml =
            buildString(10_000 * 40) {
                appendLine("port: 7890")
                appendLine("socks-port: 7891")
                appendLine("mixed-port: 7892")
                appendLine("mode: rule")
                appendLine("proxies: # zero-indent proxies")
                appendLine("- name: HK-01")
                appendLine("  type: ss")
                appendLine("  server: 198.51.100.10")
                appendLine("  port: 8388")
                appendLine("  cipher: aes-128-gcm")
                appendLine("  password: secret")
                appendLine("- name: JP-01")
                appendLine("  type: trojan")
                appendLine("  server: 198.51.100.20")
                appendLine("  port: 443")
                appendLine("  password: secret")
                appendLine("proxy-groups:")
                appendLine("- name: Proxy")
                appendLine("  type: select")
                appendLine("  proxies:")
                appendLine("  - HK-01")
                appendLine("  - JP-01")
                appendLine("  - DIRECT")
                appendLine("rules:")
                for (i in 0 until 10_000) {
                    appendLine("- DOMAIN-SUFFIX,zero$i.example.com,Proxy")
                }
                appendLine("- MATCH,Proxy")
            }

        ClashConfigEditor.resetParseCountersForTesting()
        val runtimeYaml = ClashConfigEditor.prepareRuntimeYaml(zeroIndentYaml, bypassLan = true)

        assertEquals(
            "Zero-indent 10k-rule subscription must stay on fast path with 0 full parses",
            0,
            ClashConfigEditor.fullDocumentParseCount.get(),
        )
        assertEquals(
            "Zero-indent 10k-rule subscription must parse rules exactly once",
            1,
            ClashConfigEditor.rulesParseCount.get(),
        )
        assertTrue(runtimeYaml.contains("192.168.0.0/16"))
        assertTrue(runtimeYaml.contains("DOMAIN-SUFFIX,zero9999.example.com,Proxy"))
    }

    @Test
    fun singlePassMultiSectionApis_minimizeSanitizeAndTopLevelScanCountsOnTenThousandRules() {
        val largeYaml = buildLargeYaml(10_000)

        // 1. YamlProxyGroupParser.parse: 1 sanitizeYaml + 1 topLevelScan + 0 full parses
        ClashConfigEditor.resetParseCountersForTesting()
        val t0 = System.nanoTime()
        val parsed = YamlProxyGroupParser.parse(largeYaml)
        val parseMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(1, parsed.groups.size)
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(1, ClashConfigEditor.topLevelScanCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // 2. extractAvailablePolicies: 1 sanitizeYaml + 1 topLevelScan + 0 full parses
        ClashConfigEditor.resetParseCountersForTesting()
        val policies = ClashConfigEditor.extractAvailablePolicies(largeYaml)
        assertTrue(policies.contains("Proxy"))
        assertTrue(policies.contains("HK-01"))
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(1, ClashConfigEditor.topLevelScanCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // 3. extractProxies: 1 sanitizeYaml + 1 topLevelScan + 0 full parses
        ClashConfigEditor.resetParseCountersForTesting()
        val proxies = ClashConfigEditor.extractProxies(largeYaml).map { it.toMutableMap() }
        assertEquals(2, proxies.size)
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(1, ClashConfigEditor.topLevelScanCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        // 4. saveProxiesWithSections (节点改名并同步更新 proxy-groups): 1 sanitizeYaml + 2 topLevelScan (1 读 1 写) + 0 full parses
        proxies[0]["name"] = "HK-01-Renamed"
        ClashConfigEditor.resetParseCountersForTesting()
        val t1 = System.nanoTime()
        val (updatedYaml, renderedSections) = ClashConfigEditor.saveProxiesWithSections(largeYaml, proxies)
        val saveMs = (System.nanoTime() - t1) / 1_000_000L
        assertEquals(2, renderedSections.size)
        assertTrue(updatedYaml.contains("HK-01-Renamed"))
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(2, ClashConfigEditor.topLevelScanCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        println("10k-rule single-pass counters verified: parse=${parseMs}ms, saveProxiesWithSections=${saveMs}ms")
    }

    @Test
    fun tenThousandRules_prepareRuntimeAndMergeCustomRulesExecuteSingleSanitizeAndPreserveSemantics() {
        val largeYaml = buildLargeYaml(10_000)

        // 1. prepareRuntimeYaml 在 10,000 规则下仅执行 1 趟 sanitizeYaml 且 0 次全量解析
        ClashConfigEditor.resetParseCountersForTesting()
        val t0 = System.nanoTime()
        val runtimeYaml = ClashConfigEditor.prepareRuntimeYaml(largeYaml, bypassLan = true)
        val prepareMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(1, ClashConfigEditor.rulesParseCount.get())
        assertTrue(runtimeYaml.contains("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve"))
        assertTrue(runtimeYaml.contains("GEOIP,lan,DIRECT,no-resolve"))

        // 2. prepareRuntimeRules 直接入口仅执行 1 趟 sanitizeYaml
        ClashConfigEditor.resetParseCountersForTesting()
        val rulesOnly = ClashConfigEditor.prepareRuntimeRules(largeYaml, bypassLan = true)
        assertEquals(1, ClashConfigEditor.sanitizeCallCount.get())
        assertTrue(rulesOnly.contains("GEOIP,lan,DIRECT,no-resolve"))

        // 3. mergeCustomRules 在 10,000 规则下仅执行 1 趟 sanitizeYaml，并保持大小写/空白/重复自定义规则去重语义一致
        val customRules =
            listOf(
                // 与 incoming 中的 DOMAIN-SUFFIX,site5000.example.com,Proxy 重复（大小写和前后空白不同）
                ClashRule(id = "", type = "domain-suffix", payload = "  site5000.example.com  ", policy = "Proxy", isCustom = true),
                // 唯一自定义规则，且在 customRules 中重复出现两次时应保留两次（与原 filter 语义一致）
                ClashRule(id = "", type = "DOMAIN-SUFFIX", payload = "custom-only.example.com", policy = "DIRECT", isCustom = true),
                ClashRule(id = "", type = "DOMAIN-SUFFIX", payload = "custom-only.example.com", policy = "DIRECT", isCustom = true),
                // 不同 policy 不算重复，应保留
                ClashRule(id = "", type = "DOMAIN-SUFFIX", payload = "site1.example.com", policy = "DIRECT", isCustom = true),
            )
        ClashConfigEditor.resetParseCountersForTesting()
        val t1 = System.nanoTime()
        val mergedYaml = ClashConfigEditor.mergeCustomRules(largeYaml, customRules)
        val mergeMs = (System.nanoTime() - t1) / 1_000_000L
        assertEquals("mergeCustomRules 在 10k 规则下应仅执行 1 趟 sanitizeYaml", 1, ClashConfigEditor.sanitizeCallCount.get())
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

        val mergedRules = ClashConfigEditor.parseRules(mergedYaml, generateIds = false)
        assertEquals(10_004, mergedRules.size)
        assertEquals("custom-only.example.com", mergedRules[0].payload)
        assertEquals("custom-only.example.com", mergedRules[1].payload)
        assertEquals("site1.example.com", mergedRules[2].payload)
        assertEquals("DIRECT", mergedRules[2].policy)
        assertEquals("site0.example.com", mergedRules[3].payload)
        assertEquals(
            "重复的 site5000.example.com 自定义规则不应再次插入",
            1,
            mergedRules.count { it.payload == "site5000.example.com" && it.policy == "Proxy" },
        )

        println("10k-rule sanitize & merge verified: prepareRuntimeYaml=${prepareMs}ms, mergeCustomRules=${mergeMs}ms")
    }

    @Test
    fun transformRuntimeRules_bitmaskHandlesMixedCaseLanRulesAndEarlyExit() {
        val allPresentMixedCase =
            listOf(
                ClashRule(id = "", type = "ip-cidr", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "IP-CIDR", payload = "10.0.0.0/8", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "Ip-Cidr", payload = "172.16.0.0/12", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "IP-CIDR", payload = "169.254.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "geoip", payload = "LAN", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "MATCH", payload = "", policy = "Proxy"),
            )
        val (unchangedRules, changedWhenAllPresent) = ClashRulesEditor.transformRuntimeRules(allPresentMixedCase, bypassLan = true)
        assertEquals(false, changedWhenAllPresent)
        assertEquals(allPresentMixedCase.size, unchangedRules.size)

        val partialMixedCase =
            listOf(
                ClashRule(id = "", type = "ip-cidr", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "geoip", payload = "LAN", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "MATCH", payload = "", policy = "Proxy"),
            )
        val (completedRules, changedWhenPartial) = ClashRulesEditor.transformRuntimeRules(partialMixedCase, bypassLan = true)
        assertEquals(true, changedWhenPartial)
        assertEquals(
            listOf("10.0.0.0/8", "172.16.0.0/12", "169.254.0.0/16"),
            completedRules.take(3).map { it.payload },
        )
        assertEquals(6, completedRules.size)
    }

    @Test
    fun largeRuleSet_parseAndRenderHotLoopHandlesTenThousandAndFiftyThousandRules() {
        for (ruleCount in listOf(10_000, 50_000)) {
            val yaml = buildLargeYaml(ruleCount)
            ClashConfigEditor.resetParseCountersForTesting()

            val tParse = System.nanoTime()
            val parsed = ClashRulesEditor.parseRules(yaml, generateIds = false)
            val parseMs = (System.nanoTime() - tParse) / 1_000_000L

            assertEquals(ruleCount + 1, parsed.size)
            assertEquals("DOMAIN-SUFFIX", parsed.first().type)
            assertEquals("MATCH", parsed.last().type)
            assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())

            val tRender = System.nanoTime()
            val rendered = ClashRulesEditor.renderRulesSection(parsed)
            val renderMs = (System.nanoTime() - tRender) / 1_000_000L

            assertTrue(rendered.startsWith("rules:\n"))
            assertTrue(rendered.contains("DOMAIN-SUFFIX,site${ruleCount - 1}.example.com,Proxy"))
            assertTrue(rendered.endsWith("  - 'MATCH,Proxy'"))

            println("$ruleCount-rule hot-loop benchmark: parseRules=${parseMs}ms, renderRulesSection=${renderMs}ms")
        }
    }

    @Test
    fun largeRuleSet_parseRulesWithGeneratedIdsIsFastUniqueAndPreservesEmptyIdContract() {
        for (ruleCount in listOf(10_000, 50_000)) {
            val yaml = buildLargeYaml(ruleCount)
            ClashConfigEditor.resetParseCountersForTesting()

            val tParseWithIds = System.nanoTime()
            val parsedWithIds = ClashConfigEditor.parseRules(yaml, generateIds = true)
            val parseWithIdsMs = (System.nanoTime() - tParseWithIds) / 1_000_000L

            assertEquals(ruleCount + 1, parsedWithIds.size)
            val uniqueIds = HashSet<String>(parsedWithIds.size * 2)
            for (rule in parsedWithIds) {
                assertTrue("generateIds = true 时规则 ID 不应为空", rule.id.isNotBlank())
                assertTrue("批量解析生成的规则 ID 必须在进程内唯一", uniqueIds.add(rule.id))
            }

            val parsedWithoutIds = ClashConfigEditor.parseRules(yaml, generateIds = false)
            assertEquals(ruleCount + 1, parsedWithoutIds.size)
            assertTrue("generateIds = false 时规则 ID 应保持空字符串", parsedWithoutIds.all { it.id.isEmpty() })

            println("$ruleCount-rule generateIds=true benchmark: parseRules=${parseWithIdsMs}ms")
        }
    }

    @Test
    fun clashRule_atomicIdGeneratorIsUniqueAcrossConcurrentThreads() {
        val threadCount = 8
        val rulesPerThread = 2_500
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val tasks =
                List(threadCount) { threadIdx ->
                    Callable {
                        val ids = ArrayList<String>(rulesPerThread)
                        for (i in 0 until rulesPerThread) {
                            val rule =
                                if (i % 2 == 0) {
                                    ClashRule.fromLine("  - DOMAIN-SUFFIX,t$threadIdx-$i.example.com,Proxy", generateId = true)!!
                                } else {
                                    ClashRule(type = "DOMAIN-SUFFIX", payload = "ctor-$threadIdx-$i.example.com", policy = "DIRECT")
                                }
                            assertTrue(rule.id.isNotBlank())
                            ids.add(rule.id)
                        }
                        ids
                    }
                }
            val allIds = executor.invokeAll(tasks).flatMap { it.get() }
            val expectedTotal = threadCount * rulesPerThread
            assertEquals(expectedTotal, allIds.size)
            assertEquals("多线程并发生成的 ClashRule.id 不应发生冲突", expectedTotal, allIds.toSet().size)
        } finally {
            executor.shutdownNow()
        }
    }
}
