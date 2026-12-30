package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责 `rules:` 分段的解析、渲染、保存、自定义规则合并以及运行时规则预处理（Google 规则去重与局域网绕过注入）。
 */
internal object ClashRulesEditor {

    val rulesParseCount = AtomicInteger(0)

    private val legacyRedundantGoogleSuffixes = setOf(
        "googleapis.cn", "googleapis.com", "xn--ngstr-lra8j.com",
        "gvt1.com", "gvt2.com", "gvt3.com", "ggpht.com",
        "gstatic.com", "gstatic.cn", "android.com",
        "google.com", "googlezip.net", "1e100.net"
    )

    fun mergeCustomRules(newYaml: String, customRules: List<ClashRule>): String {
        if (customRules.isEmpty()) return newYaml
        val sanitized = YamlDocumentCodec.sanitizeYaml(newYaml)
        val incoming = parseRules(sanitized, generateIds = false)
        val incomingKeys = incoming.map { "${it.type.uppercase()}|${it.payload.trim()}|${it.policy}" }.toSet()
        val dedupedCustom = customRules.filter { rule ->
            "${rule.type.uppercase()}|${rule.payload.trim()}|${rule.policy}" !in incomingKeys
        }
        return if (dedupedCustom.isEmpty()) sanitized else saveRules(sanitized, dedupedCustom + incoming)
    }

    fun prepareRuntimeRules(rawYaml: String, bypassLan: Boolean): String {
        val sanitized = YamlDocumentCodec.sanitizeYaml(rawYaml)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeRulesSanitized(sanitized, bypassLan)
    }

    fun prepareRuntimeRulesSanitized(sanitized: String, bypassLan: Boolean): String {
        val rules = parseRulesSanitized(sanitized, generateIds = false)
        if (rules.isEmpty()) return sanitized
        val (finalRules, changed) = transformRuntimeRules(rules, bypassLan)
        return if (changed) saveRules(sanitized, finalRules) else sanitized
    }

    fun transformRuntimeRules(rules: List<ClashRule>, bypassLan: Boolean): Pair<List<ClashRule>, Boolean> {
        if (rules.isEmpty()) return rules to false
        val normalized = deduplicateRedundantGoogleRules(rules)
        var finalRules = normalized
        var changed = normalized !== rules

        if (bypassLan) {
            val lanRules = listOf(
                ClashRule(id = "", type = "IP-CIDR", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "IP-CIDR", payload = "10.0.0.0/8", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "IP-CIDR", payload = "172.16.0.0/12", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "IP-CIDR", payload = "169.254.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(id = "", type = "GEOIP", payload = "lan", policy = "DIRECT", noResolve = true)
            )
            val existingKeys = finalRules.map { "${it.type.uppercase()}:${it.payload.lowercase()}" }.toSet()
            val missingLan = lanRules.filter { "${it.type}:${it.payload.lowercase()}" !in existingKeys }
            if (missingLan.isNotEmpty()) {
                finalRules = missingLan + finalRules
                changed = true
            }
        }
        return finalRules to changed
    }

    fun parseRulesFromSectionLines(sectionLines: List<String>, generateIds: Boolean): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        if (sectionLines.isEmpty()) return emptyList()
        val firstLine = sectionLines.first()
        val keyAndRest = YamlDocumentCodec.extractTopLevelKeyAndRest(firstLine)
        if (keyAndRest != null && keyAndRest.first == "rules") {
            val inlineRest = keyAndRest.second
            if (inlineRest.startsWith("[") && inlineRest.endsWith("]")) {
                return parseInlineRulesList(inlineRest, generateIds)
            }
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
        val hasGoogleGeosite = rules.any {
            it.type.equals("GEOSITE", ignoreCase = true) && it.payload.equals("google", ignoreCase = true)
        }
        if (!hasGoogleGeosite) return rules

        val cleaned = rules.filterNot { rule ->
            !rule.isCustom &&
                rule.type.equals("DOMAIN-SUFFIX", ignoreCase = true) &&
                rule.payload.lowercase() in legacyRedundantGoogleSuffixes
        }
        return if (cleaned.size != rules.size) cleaned else rules
    }

    fun parseRules(yamlContent: String, generateIds: Boolean = true): List<ClashRule> {
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)
        if (sanitized.isBlank()) {
            rulesParseCount.incrementAndGet()
            return emptyList()
        }
        return parseRulesSanitized(sanitized, generateIds)
    }

    private fun parseRulesSanitized(sanitized: String, generateIds: Boolean): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        val normalized = YamlDocumentCodec.sanitizeYaml(sanitized)
        if (normalized.isBlank()) return emptyList()

        if (YamlDocumentCodec.isFlowStyleRoot(normalized)) {
            val root = YamlDocumentCodec.loadYamlMapFullDocument(normalized) ?: return emptyList()
            val rawRules = root["rules"] as? List<*> ?: return emptyList()
            return rawRules.mapNotNull { item ->
                item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) }
            }
        }

        val rules = mutableListOf<ClashRule>()
        var inRulesSection = false

        for (line in normalized.lineSequence()) {
            val keyAndRest = YamlDocumentCodec.extractTopLevelKeyAndRest(line)
            if (keyAndRest != null) {
                if (keyAndRest.first == "rules") {
                    inRulesSection = true
                    val inlineRest = keyAndRest.second
                    if (inlineRest.startsWith("[") && inlineRest.endsWith("]")) {
                        parseInlineRulesList(inlineRest, generateIds).forEach { rules.add(it) }
                        inRulesSection = false
                    }
                } else {
                    inRulesSection = false
                }
                continue
            }

            if (inRulesSection) {
                val trimmed = line.trim()
                if (trimmed.startsWith("-")) {
                    ClashRule.fromLine(trimmed, generateId = generateIds)?.let { rules.add(it) }
                }
            }
        }
        return rules
    }

    private fun parseInlineRulesList(inlineList: String, generateIds: Boolean): List<ClashRule> {
        return try {
            YamlDocumentCodec.sectionParseCount.incrementAndGet()
            val loaded = YamlDocumentCodec.createSafeYaml().load<Any>(inlineList) as? List<*> ?: return emptyList()
            loaded.mapNotNull { item -> item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun renderRulesSection(newRules: List<ClashRule>): String = buildString {
        appendLine("rules:")
        for (rule in newRules) {
            appendLine(rule.toRuleLine())
        }
    }.trimEnd()

    fun saveRulesWithSection(yamlContent: String, newRules: List<ClashRule>): Pair<String, String> {
        val rendered = renderRulesSection(newRules)
        return YamlDocumentCodec.replaceTopLevelSection(yamlContent, "rules", rendered) to rendered
    }

    fun saveRules(yamlContent: String, newRules: List<ClashRule>): String {
        return saveRulesWithSection(yamlContent, newRules).first
    }
}
