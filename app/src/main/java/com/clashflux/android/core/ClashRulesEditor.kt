package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责 `rules:` 分段的解析、渲染、保存、自定义规则合并以及运行时规则预处理（Google 规则去重与局域网绕过注入）。
 */
internal object ClashRulesEditor {
    val rulesParseCount = AtomicInteger(0)

    private val legacyRedundantGoogleSuffixes =
        setOf(
            "googleapis.cn",
            "googleapis.com",
            "xn--ngstr-lra8j.com",
            "gvt1.com",
            "gvt2.com",
            "gvt3.com",
            "ggpht.com",
            "gstatic.com",
            "gstatic.cn",
            "android.com",
            "google.com",
            "googlezip.net",
            "1e100.net",
        )

    private val defaultLanRules =
        listOf(
            ClashRule(id = "", type = "IP-CIDR", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
            ClashRule(id = "", type = "IP-CIDR", payload = "10.0.0.0/8", policy = "DIRECT", noResolve = true),
            ClashRule(id = "", type = "IP-CIDR", payload = "172.16.0.0/12", policy = "DIRECT", noResolve = true),
            ClashRule(id = "", type = "IP-CIDR", payload = "169.254.0.0/16", policy = "DIRECT", noResolve = true),
            ClashRule(id = "", type = "GEOIP", payload = "lan", policy = "DIRECT", noResolve = true),
        )
    private const val ALL_LAN_RULES_MASK = (1 shl 5) - 1

    private fun buildCustomRuleKey(rule: ClashRule): String = "${rule.type.uppercase()}|${rule.payload.trim()}|${rule.policy}"

    fun mergeCustomRules(
        newYaml: String,
        customRules: List<ClashRule>,
    ): String {
        if (customRules.isEmpty()) return newYaml
        val sanitized = YamlDocumentCodec.sanitizeYaml(newYaml)
        val incoming = parseRulesSanitized(sanitized, generateIds = false)

        val customKeys = ArrayList<String>(customRules.size)
        val pendingKeys = HashSet<String>(customRules.size * 2)
        val customPolicies = HashSet<String>(customRules.size * 2)
        for (rule in customRules) {
            val key = buildCustomRuleKey(rule)
            customKeys.add(key)
            pendingKeys.add(key)
            customPolicies.add(rule.policy)
        }

        for (rule in incoming) {
            if (rule.policy !in customPolicies) continue
            pendingKeys.remove(buildCustomRuleKey(rule))
            if (pendingKeys.isEmpty()) break
        }

        if (pendingKeys.isEmpty()) return sanitized
        val dedupedCustom = ArrayList<ClashRule>(customRules.size)
        for (i in customRules.indices) {
            if (customKeys[i] in pendingKeys) {
                dedupedCustom.add(customRules[i])
            }
        }
        return if (dedupedCustom.isEmpty()) sanitized else saveRulesSanitized(sanitized, dedupedCustom + incoming)
    }

    fun prepareRuntimeRules(
        rawYaml: String,
        bypassLan: Boolean,
    ): String {
        val sanitized = YamlDocumentCodec.sanitizeYaml(rawYaml)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeRulesSanitized(sanitized, bypassLan)
    }

    fun prepareRuntimeRulesSanitized(
        sanitized: String,
        bypassLan: Boolean,
    ): String {
        val rules = parseRulesSanitized(sanitized, generateIds = false)
        if (rules.isEmpty()) return sanitized
        val (finalRules, changed) = transformRuntimeRules(rules, bypassLan)
        return if (changed) saveRulesSanitized(sanitized, finalRules) else sanitized
    }

    fun transformRuntimeRules(
        rules: List<ClashRule>,
        bypassLan: Boolean,
    ): Pair<List<ClashRule>, Boolean> {
        if (rules.isEmpty()) return rules to false
        val normalized = deduplicateRedundantGoogleRules(rules)
        var finalRules = normalized
        var changed = normalized !== rules

        if (bypassLan) {
            var presentMask = 0
            for (rule in finalRules) {
                if (rule.type.equals("IP-CIDR", ignoreCase = true)) {
                    when {
                        rule.payload.equals("192.168.0.0/16", ignoreCase = true) -> presentMask = presentMask or (1 shl 0)
                        rule.payload.equals("10.0.0.0/8", ignoreCase = true) -> presentMask = presentMask or (1 shl 1)
                        rule.payload.equals("172.16.0.0/12", ignoreCase = true) -> presentMask = presentMask or (1 shl 2)
                        rule.payload.equals("169.254.0.0/16", ignoreCase = true) -> presentMask = presentMask or (1 shl 3)
                    }
                } else if (rule.type.equals("GEOIP", ignoreCase = true) &&
                    rule.payload.equals("lan", ignoreCase = true)
                ) {
                    presentMask = presentMask or (1 shl 4)
                }
                if (presentMask == ALL_LAN_RULES_MASK) break
            }
            if (presentMask != ALL_LAN_RULES_MASK) {
                val missingLan = ArrayList<ClashRule>(defaultLanRules.size)
                for (idx in defaultLanRules.indices) {
                    if ((presentMask and (1 shl idx)) == 0) {
                        missingLan.add(defaultLanRules[idx])
                    }
                }
                finalRules = missingLan + finalRules
                changed = true
            }
        }
        return finalRules to changed
    }

    fun parseRulesFromSectionLines(
        sectionLines: List<String>,
        generateIds: Boolean,
    ): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        if (sectionLines.isEmpty()) return emptyList()
        if (isFlowRulesSection(sectionLines)) {
            return parseFlowRulesSection(sectionLines, generateIds)
        }
        val rules = mutableListOf<ClashRule>()
        for (i in 1 until sectionLines.size) {
            val trimmed = sectionLines[i].trim()
            if (trimmed.startsWith("-")) {
                ClashRule.fromLine(trimmed, generateId = generateIds)?.let { rules.add(it) }
            }
        }
        return rules
    }

    private fun deduplicateRedundantGoogleRules(rules: List<ClashRule>): List<ClashRule> {
        val hasGoogleGeosite =
            rules.any {
                it.type.equals("GEOSITE", ignoreCase = true) && it.payload.equals("google", ignoreCase = true)
            }
        if (!hasGoogleGeosite) return rules

        val cleaned =
            rules.filterNot { rule ->
                !rule.isCustom &&
                    rule.type.equals("DOMAIN-SUFFIX", ignoreCase = true) &&
                    rule.payload.lowercase() in legacyRedundantGoogleSuffixes
            }
        return if (cleaned.size != rules.size) cleaned else rules
    }

    fun parseRules(
        yamlContent: String,
        generateIds: Boolean = true,
    ): List<ClashRule> {
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)
        if (sanitized.isBlank()) {
            rulesParseCount.incrementAndGet()
            return emptyList()
        }
        return parseRulesSanitized(sanitized, generateIds)
    }

    private fun parseRulesSanitized(
        sanitized: String,
        generateIds: Boolean,
    ): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        if (sanitized.isBlank()) return emptyList()

        if (YamlDocumentCodec.isFlowStyleRootSanitized(sanitized)) {
            val root = YamlDocumentCodec.loadYamlMapFullDocumentSanitized(sanitized) ?: return emptyList()
            val rawRules = root["rules"] as? List<*> ?: return emptyList()
            return rawRules.mapNotNull { item ->
                item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) }
            }
        }

        val rules = mutableListOf<ClashRule>()
        // 0 = 不在 rules 段内；1 = 待判断首个内容行；2 = 标准块级列表快速路径；3 = 流式列表收集模式
        var sectionMode = 0
        var rulesHeaderLine = ""
        var flowSectionLines: MutableList<String>? = null

        fun flushFlowSection() {
            val collected = flowSectionLines ?: return
            parseFlowRulesSection(collected, generateIds).forEach { rules.add(it) }
            flowSectionLines = null
        }

        for (line in sanitized.lineSequence()) {
            if (YamlDocumentCodec.isTopLevelDocumentEndMarker(line)) {
                flushFlowSection()
                break
            }
            val keyAndRest = YamlDocumentCodec.extractTopLevelKeyAndRest(line)
            if (keyAndRest != null) {
                flushFlowSection()
                if (keyAndRest.first == "rules") {
                    val normalizedInline = YamlDocumentCodec.stripLeadingYamlNodeProperties(keyAndRest.second)
                    when {
                        normalizedInline.startsWith("[") -> {
                            sectionMode = 3
                            flowSectionLines = mutableListOf(line)
                        }

                        normalizedInline.isEmpty() || normalizedInline.startsWith("#") -> {
                            sectionMode = 1
                            rulesHeaderLine = line
                        }

                        else -> {
                            sectionMode = 2
                        }
                    }
                } else {
                    sectionMode = 0
                }
                continue
            }

            when (sectionMode) {
                3 -> {
                    flowSectionLines?.add(line)
                }

                1 -> {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue
                    }
                    if (YamlDocumentCodec.stripLeadingYamlNodeProperties(trimmed).startsWith("[")) {
                        sectionMode = 3
                        flowSectionLines = mutableListOf(rulesHeaderLine, line)
                    } else {
                        sectionMode = 2
                        if (trimmed.startsWith("-")) {
                            ClashRule.fromLine(trimmed, generateId = generateIds)?.let { rules.add(it) }
                        }
                    }
                }

                2 -> {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("-")) {
                        ClashRule.fromLine(trimmed, generateId = generateIds)?.let { rules.add(it) }
                    }
                }
            }
        }
        flushFlowSection()
        return rules
    }

    private fun isFlowRulesSection(sectionLines: List<String>): Boolean {
        if (sectionLines.isEmpty()) return false
        val keyAndRest = YamlDocumentCodec.extractTopLevelKeyAndRest(sectionLines.first()) ?: return false
        if (keyAndRest.first != "rules") return false
        val normalizedInline = YamlDocumentCodec.stripLeadingYamlNodeProperties(keyAndRest.second)
        if (normalizedInline.startsWith("[")) return true
        if (normalizedInline.isNotEmpty() && !normalizedInline.startsWith("#")) return false
        for (i in 1 until sectionLines.size) {
            val trimmed = sectionLines[i].trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            return YamlDocumentCodec.stripLeadingYamlNodeProperties(trimmed).startsWith("[")
        }
        return false
    }

    private fun parseFlowRulesSection(
        sectionLines: List<String>,
        generateIds: Boolean,
    ): List<ClashRule> {
        if (sectionLines.isEmpty()) return emptyList()
        return try {
            YamlDocumentCodec.sectionParseCount.incrementAndGet()
            val loaded =
                YamlDocumentCodec.createSafeYaml().load<Any>(sectionLines.joinToString("\n")) as? Map<*, *>
                    ?: return emptyList()
            val rawRules =
                loaded["rules"] as? List<*>
                    ?: loaded.entries.firstOrNull { it.key?.toString() == "rules" }?.value as? List<*>
                    ?: return emptyList()
            rawRules.mapNotNull { item -> item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun renderRulesSection(newRules: List<ClashRule>): String {
        if (newRules.isEmpty()) return "rules: []"
        return buildString(8 + newRules.size * 52) {
            appendLine("rules:")
            for (rule in newRules) {
                appendLine(rule.toRuleLine())
            }
        }.trimEnd()
    }

    private fun saveRulesSanitized(
        sanitizedYaml: String,
        newRules: List<ClashRule>,
    ): String {
        val rendered = renderRulesSection(newRules)
        return YamlDocumentCodec.replaceTopLevelSectionSanitized(sanitizedYaml, "rules", rendered)
    }

    fun saveRulesWithSection(
        yamlContent: String,
        newRules: List<ClashRule>,
    ): Pair<String, String> {
        val rendered = renderRulesSection(newRules)
        return YamlDocumentCodec.replaceTopLevelSection(yamlContent, "rules", rendered) to rendered
    }

    fun saveRules(
        yamlContent: String,
        newRules: List<ClashRule>,
    ): String = saveRulesWithSection(yamlContent, newRules).first
}
