package com.clashflux.android.core

import java.util.Locale

/**
 * 负责移动端运行时配置预处理：剥离高危顶层指令、编排分段快速路径与全量 AST fail-closed 回退路径、
 * 补齐端口与默认 DNS/Sniffer，以及单趟内联规则预处理。
 */
internal object MobileRuntimeConfigPreparer {
    val disallowedRuntimeDirectives =
        setOf(
            "tun",
            "listeners",
            "tunnels",
            "external-controller",
            "external-controller-tls",
            "external-controller-unix",
            "external-controller-pipe",
            "external-controller-cors",
            "external-ui",
            "external-ui-url",
            "external-ui-name",
            "external-doh-server",
            "secret",
            "allow-lan",
            "geox-url",
            "geo-auto-update",
            "geo-update-interval",
            "bind-address",
            "redir-port",
            "tproxy-port",
            "ebpf",
            "hosts",
            "authentication",
            "interface-name",
            "routing-mark",
            "tls",
            "ntp",
            "ss-config",
            "vmess-config",
            "tuic-server",
        )

    private sealed interface FastPathSectionOutcome {
        data class Emit(
            val text: String,
            val presentKey: String,
        ) : FastPathSectionOutcome

        data object Skip : FastPathSectionOutcome

        data object FallbackToFullAst : FastPathSectionOutcome
    }

    fun ensureMobileRuntimeDefaults(
        yamlContent: String,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891,
    ): String {
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeYamlSanitized(
            sanitized = sanitized,
            bypassLan = false,
            applyRuntimeRules = false,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort,
        )
    }

    fun prepareRuntimeYaml(
        rawProfileYaml: String,
        bypassLan: Boolean,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891,
    ): String {
        val sanitized = YamlDocumentCodec.sanitizeYaml(rawProfileYaml)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeYamlSanitized(
            sanitized = sanitized,
            bypassLan = bypassLan,
            applyRuntimeRules = true,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort,
        )
    }

    internal fun needsFullAstRewrite(yamlContent: String): Boolean = MobileRuntimeDocumentScanner.needsFullAstRewrite(yamlContent)

    private fun prepareRuntimeYamlSanitized(
        sanitized: String,
        bypassLan: Boolean,
        applyRuntimeRules: Boolean,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): String {
        val scanned =
            MobileRuntimeDocumentScanner.scanAndSliceSanitizedDocument(sanitized)
                ?: return fallbackFullAstAndOptionalRules(
                    sanitized,
                    bypassLan,
                    applyRuntimeRules,
                    mixedPort,
                    httpPort,
                    socksPort,
                )

        val inlineRulesRewrite = applyRuntimeRules && scanned.rulesSectionCount == 1
        val outputChunks = mutableListOf<String>()
        val presentKeys = hashSetOf<String>()

        for (section in scanned.sections) {
            when (val outcome = rewriteFastPathSection(section, inlineRulesRewrite, bypassLan)) {
                is FastPathSectionOutcome.Emit -> {
                    outputChunks.add(outcome.text)
                    presentKeys.add(outcome.presentKey)
                }

                FastPathSectionOutcome.Skip -> {
                    continue
                }

                FastPathSectionOutcome.FallbackToFullAst -> {
                    return fallbackFullAstAndOptionalRules(
                        sanitized,
                        bypassLan,
                        applyRuntimeRules,
                        mixedPort,
                        httpPort,
                        socksPort,
                    )
                }
            }
        }

        val leadingText = scanned.leadingLines.joinToString("\n").trimEnd()
        val trailingText = scanned.trailingLines.joinToString("\n").trimEnd()
        val sectionBody = outputChunks.joinToString("\n").trim()
        val missingHeader = buildMissingDefaultsHeader(presentKeys, httpPort, socksPort, mixedPort)

        val assembled =
            listOf(leadingText, missingHeader, sectionBody, trailingText)
                .filter { it.isNotBlank() }
                .joinToString("\n")

        return if (applyRuntimeRules && scanned.rulesSectionCount > 1) {
            ClashRulesEditor.prepareRuntimeRulesSanitized(assembled, bypassLan)
        } else {
            assembled
        }
    }

    private fun rewriteFastPathSection(
        section: YamlDocumentCodec.TopLevelSection,
        inlineRulesRewrite: Boolean,
        bypassLan: Boolean,
    ): FastPathSectionOutcome {
        val lowerKey = section.key.lowercase(Locale.ROOT)
        if (lowerKey in disallowedRuntimeDirectives) {
            return FastPathSectionOutcome.Skip
        }

        if (inlineRulesRewrite && section.key == "rules") {
            val parsedRules = ClashRulesEditor.parseRulesFromSectionLines(section.lines, generateIds = false)
            val (transformedRules, changed) = ClashRulesEditor.transformRuntimeRules(parsedRules, bypassLan)
            val rendered =
                if (changed) {
                    ClashRulesEditor.renderRulesSection(transformedRules)
                } else {
                    section.lines.joinToString("\n").trimEnd()
                }
            return FastPathSectionOutcome.Emit(text = rendered, presentKey = lowerKey)
        }

        val rawSection = section.lines.joinToString("\n").trimEnd()
        return when (lowerKey) {
            "dns" -> rewriteFastPathDnsSection(rawSection)
            "sniffer" -> rewriteFastPathSnifferSection(rawSection)
            "proxy-providers", "rule-providers" -> rewriteFastPathProvidersSection(lowerKey, rawSection)
            "proxy-groups" -> rewriteFastPathProxyGroupsSection(rawSection)
            else -> FastPathSectionOutcome.Emit(text = rawSection, presentKey = lowerKey)
        }
    }

    private fun rewriteFastPathDnsSection(rawSection: String): FastPathSectionOutcome {
        val parsedDns =
            YamlDocumentCodec.parseSingleSectionValue(rawSection, "dns")
                ?: return FastPathSectionOutcome.FallbackToFullAst
        val dnsMap = parsedDns as? Map<*, *>
        val rendered =
            when {
                MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(dnsMap) -> {
                    MobileDnsSnifferMigrator.buildDefaultMobileDnsSection()
                }

                dnsMap != null -> {
                    val sanitizedDns = DnsSecuritySanitizer.sanitizeDnsMap(dnsMap)
                    when {
                        sanitizedDns.requiresDefaultFallback -> MobileDnsSnifferMigrator.buildDefaultMobileDnsSection()
                        sanitizedDns.modified -> YamlDocumentCodec.dumpYamlSection("dns", sanitizedDns.sanitizedMap)
                        else -> rawSection
                    }
                }

                else -> {
                    rawSection
                }
            }
        return FastPathSectionOutcome.Emit(text = rendered, presentKey = "dns")
    }

    private fun rewriteFastPathSnifferSection(rawSection: String): FastPathSectionOutcome {
        val parsedSniffer =
            YamlDocumentCodec.parseSingleSectionValue(rawSection, "sniffer")
                ?: return FastPathSectionOutcome.FallbackToFullAst
        val snifferMap = parsedSniffer as? Map<*, *>
        val rendered =
            if (MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(snifferMap)) {
                MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection()
            } else {
                rawSection
            }
        return FastPathSectionOutcome.Emit(text = rendered, presentKey = "sniffer")
    }

    private fun rewriteFastPathProvidersSection(
        lowerKey: String,
        rawSection: String,
    ): FastPathSectionOutcome {
        val parsedProviders =
            YamlDocumentCodec.parseSingleSectionValue(rawSection, lowerKey)
                ?: return FastPathSectionOutcome.FallbackToFullAst
        val sanitizedProviders = ProviderSecuritySanitizer.sanitizeProvidersMap(lowerKey, parsedProviders)
        return if (!sanitizedProviders.isNullOrEmpty()) {
            FastPathSectionOutcome.Emit(
                text = YamlDocumentCodec.dumpYamlSection(lowerKey, sanitizedProviders),
                presentKey = lowerKey,
            )
        } else {
            FastPathSectionOutcome.Skip
        }
    }

    private fun rewriteFastPathProxyGroupsSection(rawSection: String): FastPathSectionOutcome {
        val parsedGroups =
            YamlDocumentCodec.parseSingleSectionValue(rawSection, "proxy-groups")
                ?: return FastPathSectionOutcome.FallbackToFullAst
        val sanitizedGroups = ProviderSecuritySanitizer.sanitizeProxyGroupsListWithStatus(parsedGroups)
        val rendered =
            if (sanitizedGroups != null && sanitizedGroups.modified) {
                YamlDocumentCodec.dumpYamlSection("proxy-groups", sanitizedGroups.groups)
            } else {
                rawSection
            }
        return FastPathSectionOutcome.Emit(text = rendered, presentKey = "proxy-groups")
    }

    private fun buildMissingDefaultsHeader(
        presentKeys: Set<String>,
        httpPort: Int,
        socksPort: Int,
        mixedPort: Int,
    ): String =
        buildString {
            if ("port" !in presentKeys) appendLine("port: $httpPort")
            if ("socks-port" !in presentKeys) appendLine("socks-port: $socksPort")
            if ("mixed-port" !in presentKeys) appendLine("mixed-port: $mixedPort")
            if ("allow-lan" !in presentKeys) appendLine("allow-lan: false")
            if ("dns" !in presentKeys) appendLine(MobileDnsSnifferMigrator.buildDefaultMobileDnsSection())
            if ("sniffer" !in presentKeys) appendLine(MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection())
        }.trimEnd()

    private fun fallbackFullAstAndOptionalRules(
        sanitized: String,
        bypassLan: Boolean,
        applyRuntimeRules: Boolean,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): String {
        val rewritten = ensureMobileRuntimeDefaultsViaFullAst(sanitized, mixedPort, httpPort, socksPort)
        return if (applyRuntimeRules) {
            ClashRulesEditor.prepareRuntimeRulesSanitized(rewritten, bypassLan)
        } else {
            rewritten
        }
    }

    private fun ensureMobileRuntimeDefaultsViaFullAst(
        sanitized: String,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): String {
        val loaded =
            YamlDocumentCodec.loadYamlMapFullDocument(sanitized)
                ?: throw IllegalArgumentException(
                    "YAML 配置无法通过安全解析（可能存在语法错误、多文档结构、根节点非映射，或超出别名/嵌套深度限制），已拒绝加载",
                )
        val cleaned = linkedMapOf<String, Any>()

        for ((rawKey, value) in loaded) {
            val lowerKey = rawKey.lowercase(Locale.ROOT)
            if (lowerKey in disallowedRuntimeDirectives) continue
            rewriteAstSectionEntry(rawKey, lowerKey, value, cleaned)
        }

        val finalRoot =
            buildMissingDefaultsAstRoot(
                existingLower = cleaned.keys.map { it.lowercase(Locale.ROOT) }.toSet(),
                httpPort = httpPort,
                socksPort = socksPort,
                mixedPort = mixedPort,
            )
        finalRoot.putAll(cleaned)

        return YamlDocumentCodec.dumpYamlMap(finalRoot)
    }

    private fun rewriteAstSectionEntry(
        rawKey: String,
        lowerKey: String,
        value: Any,
        cleaned: MutableMap<String, Any>,
    ) {
        when (lowerKey) {
            "dns" -> {
                val dnsMap = value as? Map<*, *>
                val nextDns =
                    when {
                        MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(dnsMap) -> {
                            parseDefaultDnsMap()
                        }

                        dnsMap != null -> {
                            val sanitizedDns = DnsSecuritySanitizer.sanitizeDnsMap(dnsMap)
                            if (sanitizedDns.requiresDefaultFallback) parseDefaultDnsMap() else sanitizedDns.sanitizedMap
                        }

                        else -> {
                            value
                        }
                    }
                if (nextDns != null) cleaned["dns"] = nextDns
            }

            "sniffer" -> {
                val snifferMap = value as? Map<*, *>
                val nextSniffer =
                    if (MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(snifferMap)) {
                        parseDefaultSnifferMap()
                    } else {
                        value
                    }
                if (nextSniffer != null) cleaned["sniffer"] = nextSniffer
            }

            "proxy-providers", "rule-providers" -> {
                val sanitizedProviders = ProviderSecuritySanitizer.sanitizeProvidersMap(lowerKey, value)
                if (!sanitizedProviders.isNullOrEmpty()) {
                    cleaned[lowerKey] = sanitizedProviders
                }
            }

            "proxy-groups" -> {
                val sanitizedGroups = ProviderSecuritySanitizer.sanitizeProxyGroupsList(value)
                cleaned["proxy-groups"] = sanitizedGroups ?: value
            }

            else -> {
                cleaned[rawKey] = value
            }
        }
    }

    private fun buildMissingDefaultsAstRoot(
        existingLower: Set<String>,
        httpPort: Int,
        socksPort: Int,
        mixedPort: Int,
    ): LinkedHashMap<String, Any> {
        val root = linkedMapOf<String, Any>()
        if ("port" !in existingLower) root["port"] = httpPort
        if ("socks-port" !in existingLower) root["socks-port"] = socksPort
        if ("mixed-port" !in existingLower) root["mixed-port"] = mixedPort
        if ("allow-lan" !in existingLower) root["allow-lan"] = false
        if ("dns" !in existingLower) {
            parseDefaultDnsMap()?.let { root["dns"] = it }
        }
        if ("sniffer" !in existingLower) {
            parseDefaultSnifferMap()?.let { root["sniffer"] = it }
        }
        return root
    }

    private fun parseDefaultDnsMap(): Map<String, Any>? =
        YamlDocumentCodec.parseDefaultSectionMap(
            MobileDnsSnifferMigrator.buildDefaultMobileDnsSection(),
            "dns",
        )

    private fun parseDefaultSnifferMap(): Map<String, Any>? =
        YamlDocumentCodec.parseDefaultSectionMap(
            MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection(),
            "sniffer",
        )
}
