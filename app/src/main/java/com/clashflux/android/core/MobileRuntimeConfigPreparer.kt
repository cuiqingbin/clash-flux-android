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
        )

    private val specialRuntimeSections =
        setOf(
            "dns",
            "sniffer",
            "proxy-providers",
            "rule-providers",
            "proxy-groups",
        )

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

    private fun prepareRuntimeYamlSanitized(
        sanitized: String,
        bypassLan: Boolean,
        applyRuntimeRules: Boolean,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): String {
        if (needsFullAstRewrite(sanitized)) {
            val rewritten = ensureMobileRuntimeDefaultsViaFullAst(sanitized, mixedPort, httpPort, socksPort)
            return if (applyRuntimeRules) {
                ClashRulesEditor.prepareRuntimeRulesSanitized(rewritten, bypassLan)
            } else {
                rewritten
            }
        }

        val leadingLines = mutableListOf<String>()
        val trailingLines = mutableListOf<String>()
        val sections = mutableListOf<YamlDocumentCodec.TopLevelSection>()
        var currentKey: String? = null
        var currentLines = mutableListOf<String>()
        var inTrailing = false
        var rulesSectionCount = 0

        for (line in sanitized.lineSequence()) {
            if (inTrailing) {
                trailingLines.add(line)
                continue
            }
            if (YamlDocumentCodec.isTopLevelDocumentEndMarker(line)) {
                if (currentKey != null) {
                    sections.add(YamlDocumentCodec.TopLevelSection(currentKey, currentLines))
                    currentKey = null
                    currentLines = mutableListOf()
                }
                inTrailing = true
                trailingLines.add(line)
                continue
            }
            val key = YamlDocumentCodec.extractTopLevelKey(line)
            if (key != null) {
                if (currentKey != null) {
                    sections.add(YamlDocumentCodec.TopLevelSection(currentKey, currentLines))
                }
                currentKey = key
                if (key == "rules") rulesSectionCount++
                currentLines = mutableListOf(line)
            } else if (currentKey == null) {
                leadingLines.add(line)
            } else {
                currentLines.add(line)
            }
        }
        if (currentKey != null) {
            sections.add(YamlDocumentCodec.TopLevelSection(currentKey, currentLines))
        }

        val inlineRulesRewrite = applyRuntimeRules && rulesSectionCount == 1
        val outputChunks = mutableListOf<String>()
        val leadingText = leadingLines.joinToString("\n").trimEnd()
        val trailingText = trailingLines.joinToString("\n").trimEnd()

        val presentKeys = hashSetOf<String>()
        for (section in sections) {
            val lowerKey = section.key.lowercase(Locale.ROOT)
            if (lowerKey in disallowedRuntimeDirectives) {
                continue
            }

            if (inlineRulesRewrite && section.key == "rules") {
                val parsedRules = ClashRulesEditor.parseRulesFromSectionLines(section.lines, generateIds = false)
                val (transformedRules, changed) = ClashRulesEditor.transformRuntimeRules(parsedRules, bypassLan)
                if (changed) {
                    outputChunks.add(ClashRulesEditor.renderRulesSection(transformedRules))
                } else {
                    outputChunks.add(section.lines.joinToString("\n").trimEnd())
                }
                presentKeys.add(lowerKey)
                continue
            }

            val rawSection = section.lines.joinToString("\n").trimEnd()
            when (lowerKey) {
                "dns" -> {
                    val parsedDns =
                        YamlDocumentCodec.parseSingleSectionValue(rawSection, "dns")
                            ?: return fallbackFullAstAndOptionalRules(
                                sanitized,
                                bypassLan,
                                applyRuntimeRules,
                                mixedPort,
                                httpPort,
                                socksPort,
                            )
                    val dnsMap = parsedDns as? Map<*, *>
                    when {
                        MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(dnsMap) -> {
                            outputChunks.add(MobileDnsSnifferMigrator.buildDefaultMobileDnsSection())
                        }

                        dnsMap != null -> {
                            val sanitizedDns = DnsSecuritySanitizer.sanitizeDnsMap(dnsMap)
                            when {
                                sanitizedDns.requiresDefaultFallback -> {
                                    outputChunks.add(MobileDnsSnifferMigrator.buildDefaultMobileDnsSection())
                                }

                                sanitizedDns.modified -> {
                                    outputChunks.add(YamlDocumentCodec.dumpYamlSection("dns", sanitizedDns.sanitizedMap))
                                }

                                else -> {
                                    outputChunks.add(rawSection)
                                }
                            }
                        }

                        else -> {
                            outputChunks.add(rawSection)
                        }
                    }
                    presentKeys.add("dns")
                }

                "sniffer" -> {
                    val parsedSniffer =
                        YamlDocumentCodec.parseSingleSectionValue(rawSection, "sniffer")
                            ?: return fallbackFullAstAndOptionalRules(
                                sanitized,
                                bypassLan,
                                applyRuntimeRules,
                                mixedPort,
                                httpPort,
                                socksPort,
                            )
                    val snifferMap = parsedSniffer as? Map<*, *>
                    if (MobileDnsSnifferMigrator.isLegacyClashFluxSnifferWithoutExclusions(snifferMap)) {
                        outputChunks.add(MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection())
                    } else {
                        outputChunks.add(rawSection)
                    }
                    presentKeys.add("sniffer")
                }

                "proxy-providers", "rule-providers" -> {
                    val parsedProviders =
                        YamlDocumentCodec.parseSingleSectionValue(rawSection, lowerKey)
                            ?: return fallbackFullAstAndOptionalRules(
                                sanitized,
                                bypassLan,
                                applyRuntimeRules,
                                mixedPort,
                                httpPort,
                                socksPort,
                            )
                    val sanitizedProviders = ProviderSecuritySanitizer.sanitizeProvidersMap(lowerKey, parsedProviders)
                    if (!sanitizedProviders.isNullOrEmpty()) {
                        outputChunks.add(YamlDocumentCodec.dumpYamlSection(lowerKey, sanitizedProviders))
                        presentKeys.add(lowerKey)
                    }
                }

                "proxy-groups" -> {
                    val parsedGroups =
                        YamlDocumentCodec.parseSingleSectionValue(rawSection, "proxy-groups")
                            ?: return fallbackFullAstAndOptionalRules(
                                sanitized,
                                bypassLan,
                                applyRuntimeRules,
                                mixedPort,
                                httpPort,
                                socksPort,
                            )
                    val sanitizedGroups = ProviderSecuritySanitizer.sanitizeProxyGroupsListWithStatus(parsedGroups)
                    if (sanitizedGroups != null && sanitizedGroups.modified) {
                        outputChunks.add(YamlDocumentCodec.dumpYamlSection("proxy-groups", sanitizedGroups.groups))
                    } else {
                        outputChunks.add(rawSection)
                    }
                    presentKeys.add("proxy-groups")
                }

                else -> {
                    outputChunks.add(rawSection)
                    presentKeys.add(lowerKey)
                }
            }
        }

        val sectionBody = outputChunks.joinToString("\n").trim()
        val missingHeader =
            buildString {
                if ("port" !in presentKeys) appendLine("port: $httpPort")
                if ("socks-port" !in presentKeys) appendLine("socks-port: $socksPort")
                if ("mixed-port" !in presentKeys) appendLine("mixed-port: $mixedPort")
                if ("allow-lan" !in presentKeys) appendLine("allow-lan: false")
                if ("dns" !in presentKeys) appendLine(MobileDnsSnifferMigrator.buildDefaultMobileDnsSection())
                if ("sniffer" !in presentKeys) appendLine(MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection())
            }.trimEnd()

        val assembled =
            listOf(leadingText, missingHeader, sectionBody, trailingText)
                .filter { it.isNotBlank() }
                .joinToString("\n")

        return if (applyRuntimeRules && rulesSectionCount > 1) {
            ClashRulesEditor.prepareRuntimeRulesSanitized(assembled, bypassLan)
        } else {
            assembled
        }
    }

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

            when (lowerKey) {
                "dns" -> {
                    val dnsMap = value as? Map<*, *>
                    val nextDns =
                        when {
                            MobileDnsSnifferMigrator.shouldUpgradeLegacyClashFluxDns(dnsMap) -> {
                                YamlDocumentCodec.parseDefaultSectionMap(
                                    MobileDnsSnifferMigrator.buildDefaultMobileDnsSection(),
                                    "dns",
                                )
                            }

                            dnsMap != null -> {
                                val sanitizedDns = DnsSecuritySanitizer.sanitizeDnsMap(dnsMap)
                                if (sanitizedDns.requiresDefaultFallback) {
                                    YamlDocumentCodec.parseDefaultSectionMap(
                                        MobileDnsSnifferMigrator.buildDefaultMobileDnsSection(),
                                        "dns",
                                    )
                                } else {
                                    sanitizedDns.sanitizedMap
                                }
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
                            YamlDocumentCodec.parseDefaultSectionMap(
                                MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection(),
                                "sniffer",
                            )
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

        val finalRoot = linkedMapOf<String, Any>()
        val existingLower = cleaned.keys.map { it.lowercase(Locale.ROOT) }.toSet()
        if ("port" !in existingLower) finalRoot["port"] = httpPort
        if ("socks-port" !in existingLower) finalRoot["socks-port"] = socksPort
        if ("mixed-port" !in existingLower) finalRoot["mixed-port"] = mixedPort
        if ("allow-lan" !in existingLower) finalRoot["allow-lan"] = false
        if ("dns" !in existingLower) {
            YamlDocumentCodec
                .parseDefaultSectionMap(
                    MobileDnsSnifferMigrator.buildDefaultMobileDnsSection(),
                    "dns",
                )?.let { finalRoot["dns"] = it }
        }
        if ("sniffer" !in existingLower) {
            YamlDocumentCodec
                .parseDefaultSectionMap(
                    MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection(),
                    "sniffer",
                )?.let { finalRoot["sniffer"] = it }
        }
        finalRoot.putAll(cleaned)

        return YamlDocumentCodec.dumpYamlMap(finalRoot)
    }

    private fun isZeroIndentSequenceItem(line: String): Boolean =
        line.isNotEmpty() &&
            line[0] == '-' &&
            (line.length == 1 || line[1] == ' ' || line[1] == '\t')

    internal fun needsFullAstRewrite(yamlContent: String): Boolean {
        for (i in 0 until yamlContent.length) {
            if (YamlDocumentCodec.isUnicodeLineBreak(yamlContent[i])) {
                return true
            }
        }
        val seenSpecial = hashSetOf<String>()
        var checkedRootStyle = false
        var seenDocStart = false
        var seenDocEnd = false
        var seenContent = false
        var allowZeroIndentSequence = false
        for (line in yamlContent.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            if (!checkedRootStyle && !trimmed.startsWith("%")) {
                val rest = YamlDocumentCodec.stripLeadingYamlNodeProperties(trimmed)
                if (rest.isNotEmpty() && !rest.startsWith("#")) {
                    checkedRootStyle = true
                    if (rest.startsWith("{")) return true
                }
            }

            if (line[0] == ' ' || line[0] == '\t') continue

            // 文档结束标记 `...` 之后若仍有内容，属于多文档流，强制走全量 AST 校验
            if (seenDocEnd) return true

            // 处理文档起始/结束标记：非首行 `---` 或带后缀属性的 `---` 一律回退全量 AST
            if (trimmed.startsWith("---")) {
                if (!YamlDocumentCodec.isPlainDocumentMarker(trimmed, "---")) return true
                if (seenContent || seenDocStart) return true
                seenDocStart = true
                allowZeroIndentSequence = false
                continue
            }
            if (YamlDocumentCodec.isPlainDocumentMarker(trimmed, "...")) {
                seenDocEnd = true
                allowZeroIndentSequence = false
                continue
            }

            // 第 0 列显式标签、锚点、别名、指令、复杂键、合并键或流式容器均强制走全量 AST 净化
            val firstChar = line[0]
            if (firstChar == '!' ||
                firstChar == '&' ||
                firstChar == '*' ||
                firstChar == '%' ||
                firstChar == '?' ||
                firstChar == '{' ||
                firstChar == '[' ||
                trimmed == "<<" ||
                trimmed.startsWith("<<:") ||
                trimmed.startsWith("<< ") ||
                trimmed.startsWith("<<\t")
            ) {
                return true
            }

            // 顶层映射键（无内联值或仅含注释）之后的合法零缩进 YAML 序列项允许留在快速路径
            if (isZeroIndentSequenceItem(line)) {
                if (!allowZeroIndentSequence) return true
                seenContent = true
                continue
            }

            seenContent = true
            // 未知顶层语法行（无法解析出顶层键）强制回退全量 AST，防止快速路径静默透传
            val (key, rest) = YamlDocumentCodec.extractTopLevelKeyAndRest(line) ?: return true
            if (key == "<<") return true
            allowZeroIndentSequence = rest.isEmpty() || rest.startsWith("#")
            val lower = key.lowercase(Locale.ROOT)
            if (lower in specialRuntimeSections && !seenSpecial.add(lower)) {
                return true
            }
        }
        return false
    }
}
