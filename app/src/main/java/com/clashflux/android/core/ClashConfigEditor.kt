package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import java.io.StringReader
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.events.AliasEvent
import org.yaml.snakeyaml.events.DocumentStartEvent
import org.yaml.snakeyaml.events.MappingEndEvent
import org.yaml.snakeyaml.events.MappingStartEvent
import org.yaml.snakeyaml.events.ScalarEvent
import org.yaml.snakeyaml.events.SequenceEndEvent
import org.yaml.snakeyaml.events.SequenceStartEvent
import org.yaml.snakeyaml.representer.Representer

object ClashConfigEditor {

    private const val MAX_YAML_CODE_POINTS = 16 * 1024 * 1024
    private const val MAX_YAML_ALIASES = 50
    private const val MAX_YAML_NESTING_DEPTH = 50

    internal val fullDocumentParseCount = AtomicInteger(0)
    internal val sectionParseCount = AtomicInteger(0)
    internal val rulesParseCount = AtomicInteger(0)

    internal fun resetParseCountersForTesting() {
        fullDocumentParseCount.set(0)
        sectionParseCount.set(0)
        rulesParseCount.set(0)
    }

    internal val disallowedRuntimeDirectives = setOf(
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
        "routing-mark"
    )

    private val specialRuntimeSections = setOf(
        "dns",
        "sniffer",
        "proxy-providers",
        "rule-providers"
    )

    private val legacyRedundantGoogleSuffixes = setOf(
        "googleapis.cn", "googleapis.com", "xn--ngstr-lra8j.com",
        "gvt1.com", "gvt2.com", "gvt3.com", "ggpht.com",
        "gstatic.com", "gstatic.cn", "android.com",
        "google.com", "googlezip.net", "1e100.net"
    )

    private val builtInPolicies = BUILT_IN_POLICIES

    private val blockedHostNames = setOf(
        "localhost",
        "ip6-localhost",
        "ip6-loopback"
    )

    private val blockedHostSuffixes = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".home.arpa"
    )

    internal fun createSafeYaml(): Yaml {
        val loaderOptions = LoaderOptions().apply {
            maxAliasesForCollections = MAX_YAML_ALIASES
            nestingDepthLimit = MAX_YAML_NESTING_DEPTH
            codePointLimit = MAX_YAML_CODE_POINTS
        }
        return Yaml(SafeConstructor(loaderOptions))
    }

    private fun createDumperYaml(): Yaml {
        val dumperOptions = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            indent = 4
            indicatorIndent = 2
            isPrettyFlow = true
            isAllowUnicode = true
            splitLines = false
            width = 4096
        }
        val loaderOptions = LoaderOptions().apply {
            maxAliasesForCollections = MAX_YAML_ALIASES
            nestingDepthLimit = MAX_YAML_NESTING_DEPTH
            codePointLimit = MAX_YAML_CODE_POINTS
        }
        return Yaml(SafeConstructor(loaderOptions), Representer(dumperOptions), dumperOptions)
    }

    private val safeYamlTags = setOf(
        "!",
        "tag:yaml.org,2002:str",
        "tag:yaml.org,2002:int",
        "tag:yaml.org,2002:float",
        "tag:yaml.org,2002:bool",
        "tag:yaml.org,2002:null",
        "tag:yaml.org,2002:seq",
        "tag:yaml.org,2002:map",
        "tag:yaml.org,2002:set",
        "tag:yaml.org,2002:omap",
        "tag:yaml.org,2002:pairs",
        "tag:yaml.org,2002:binary",
        "tag:yaml.org,2002:timestamp",
        "tag:yaml.org,2002:merge"
    )

    fun sanitizeYaml(yamlContent: String): String {
        var hasDisallowedControl = false
        for (i in 0 until yamlContent.length) {
            val ch = yamlContent[i]
            if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') {
                hasDisallowedControl = true
                break
            }
        }
        if (!hasDisallowedControl) return yamlContent
        val sb = StringBuilder(yamlContent.length)
        for (i in 0 until yamlContent.length) {
            val ch = yamlContent[i]
            if (ch >= ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Validates that [yamlContent] is a single-document YAML mapping using SnakeYAML's streaming
     * [Yaml.parse] event iterator with equivalent safety limits (nesting depth, alias count,
     * defined aliases, and standard YAML safe tag allowlist) without constructing a full JVM AST.
     * Returns `null` when valid, or a descriptive error message otherwise.
     */
    fun validateYamlSyntax(yamlContent: String): String? {
        val sanitized = sanitizeYaml(yamlContent).trim()
        if (sanitized.isEmpty()) return "配置内容不能为空"
        return validateYamlEvents(sanitized)
    }

    internal fun validateYamlSectionSyntax(sectionYaml: String): String? {
        val trimmed = sectionYaml.trim()
        if (trimmed.isEmpty()) return "配置内容不能为空"
        return validateYamlEvents(trimmed)
    }

    private fun validateYamlEvents(sanitized: String): String? {
        return try {
            val events = createSafeYaml().parse(StringReader(sanitized))
            var documentCount = 0
            var rootEventChecked = false
            var rootIsMapping = false
            var depth = 0
            var aliasCount = 0
            val definedAnchors = hashSetOf<String>()

            for (event in events) {
                when (event) {
                    is DocumentStartEvent -> {
                        documentCount++
                        if (documentCount > 1) {
                            return "YAML 语法错误: 不支持多文档 YAML"
                        }
                    }

                    is MappingStartEvent -> {
                        if (!rootEventChecked) {
                            rootEventChecked = true
                            rootIsMapping = true
                        }
                        validateEventTag(event.tag)?.let { return it }
                        event.anchor?.let { definedAnchors.add(it) }
                        depth++
                        if (depth > MAX_YAML_NESTING_DEPTH) {
                            return "YAML 语法错误: 嵌套深度超过限制 ($MAX_YAML_NESTING_DEPTH)"
                        }
                    }

                    is MappingEndEvent -> {
                        depth = (depth - 1).coerceAtLeast(0)
                    }

                    is SequenceStartEvent -> {
                        if (!rootEventChecked) {
                            rootEventChecked = true
                            rootIsMapping = false
                        }
                        validateEventTag(event.tag)?.let { return it }
                        event.anchor?.let { definedAnchors.add(it) }
                        depth++
                        if (depth > MAX_YAML_NESTING_DEPTH) {
                            return "YAML 语法错误: 嵌套深度超过限制 ($MAX_YAML_NESTING_DEPTH)"
                        }
                    }

                    is SequenceEndEvent -> {
                        depth = (depth - 1).coerceAtLeast(0)
                    }

                    is ScalarEvent -> {
                        if (!rootEventChecked) {
                            rootEventChecked = true
                            rootIsMapping = false
                        }
                        validateEventTag(event.tag)?.let { return it }
                        event.anchor?.let { definedAnchors.add(it) }
                    }

                    is AliasEvent -> {
                        if (!rootEventChecked) {
                            rootEventChecked = true
                            rootIsMapping = false
                        }
                        aliasCount++
                        if (aliasCount > MAX_YAML_ALIASES) {
                            return "YAML 语法错误: 别名引用数量超过限制 ($MAX_YAML_ALIASES)"
                        }
                        val aliasName = event.anchor
                        if (aliasName == null || aliasName !in definedAnchors) {
                            return "YAML 语法错误: 存在未定义的别名引用 *${aliasName.orEmpty()}"
                        }
                    }
                }
            }

            if (documentCount == 0 || !rootEventChecked) {
                return "配置内容不能为空"
            }
            if (!rootIsMapping) {
                return "根节点必须为 YAML 键值映射"
            }
            null
        } catch (e: Exception) {
            "YAML 语法错误: ${e.message ?: "格式无效"}"
        }
    }

    private fun validateEventTag(tag: String?): String? {
        if (tag.isNullOrEmpty()) return null
        if (tag !in safeYamlTags) {
            return "YAML 语法错误: 不允许使用非标准标签 $tag"
        }
        return null
    }

    /**
     * Preserves user-defined `# custom` rules ahead of refreshed upstream rules without duplicating identical entries.
     */
    fun mergeCustomRules(newYaml: String, customRules: List<ClashRule>): String {
        if (customRules.isEmpty()) return newYaml
        val sanitized = sanitizeYaml(newYaml)
        val incoming = parseRules(sanitized)
        val incomingKeys = incoming.map { "${it.type.uppercase()}|${it.payload.trim()}|${it.policy}" }.toSet()
        val dedupedCustom = customRules.filter { rule ->
            "${rule.type.uppercase()}|${rule.payload.trim()}|${rule.policy}" !in incomingKeys
        }
        return if (dedupedCustom.isEmpty()) sanitized else saveRules(sanitized, dedupedCustom + incoming)
    }

    /**
     * Serializes a top-level YAML key/value mapping (such as `proxies:` or `proxy-groups:`)
     * using SnakeYAML so nested maps (`ws-opts`, `reality-opts`, `grpc-opts`) and special
     * characters in strings are escaped safely.
     */
    fun dumpYamlSection(sectionKey: String, value: Any): String {
        return createDumperYaml().dump(linkedMapOf(sectionKey to value)).trimEnd()
    }

    private fun dumpYamlMap(root: Map<String, Any?>): String {
        return createDumperYaml().dump(root).trimEnd()
    }

    private val legacyDomesticOnlyDnsServers = setOf(
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
        "223.5.5.5",
        "119.29.29.29"
    )

    private val legacyDirectTaggedDomesticDnsServers = setOf(
        "https://dns.alidns.com/dns-query#direct",
        "https://doh.pub/dns-query#direct"
    )

    private val defaultForeignDohServers = setOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/dns-query"
    )

    /**
     * Split mobile DNS config for Mihomo:
     * - `proxy-server-nameserver` & `direct-nameserver` always resolve directly via domestic DoH
     * - `nameserver-policy` places `geosite:google` BEFORE `geosite:cn,private` so Google's `.cn`
     *   domains (`services.googleapis.cn`, `googleapis.cn`, `gstatic.cn`, etc.) and `gvt2-cn.com`
     *   do not get resolved to mainland China IPs during local/UDP lookups (e.g. Google Play QUIC)
     * - `nameserver-policy` keeps remaining `geosite:cn,private` on domestic DoH (`#DIRECT`, even in GLOBAL mode)
     * - `nameserver` uses pure-IP foreign DoH routed by `respect-rules: true` so proxied UDP/QUIC
     *   (`Base.ResolveUDP`, e.g. X `api.x.com:443`) resolves via proxy instead of GFW-poisoned local DNS.
     */
    fun buildDefaultMobileDnsSection(): String = """
        dns:
          enable: true
          ipv6: false
          enhanced-mode: fake-ip
          fake-ip-range: 198.18.0.1/16
          respect-rules: true
          fake-ip-filter:
            - "+.lan"
            - "+.local"
            - "localhost.ptlogin2.qq.com"
            - "+.msftconnecttest.com"
            - "+.msftncsi.com"
            - "time.*.com"
            - "ntp.*.com"
            - "+.stun.*.*"
            - "+.stun.*.*.*"
            - "+.stun.*.*.*.*"
            - "*.mcdn.bilivideo.cn"
            - "WORKGROUP"
          default-nameserver:
            - 223.5.5.5
            - 119.29.29.29
          proxy-server-nameserver:
            - https://dns.alidns.com/dns-query
            - https://doh.pub/dns-query
          direct-nameserver:
            - https://dns.alidns.com/dns-query
            - https://doh.pub/dns-query
          nameserver-policy:
            "geosite:google":
              - https://1.1.1.1/dns-query
              - https://8.8.8.8/dns-query
            "geosite:cn,private":
              - https://dns.alidns.com/dns-query#DIRECT
              - https://doh.pub/dns-query#DIRECT
          nameserver:
            - https://1.1.1.1/dns-query
            - https://8.8.8.8/dns-query
    """.trimIndent()

    fun buildDefaultMobileSnifferSection(): String = """
        sniffer:
          enable: true
          force-dns-mapping: true
          parse-pure-ip: true
          override-destination: true
          sniff:
            HTTP:
              ports: [80, 8080-8880]
              override-destination: true
            TLS:
              ports: [443, 8443]
              override-destination: true
            QUIC:
              ports: [443, 8443]
              override-destination: true
          skip-domain:
            - "Mijia Cloud"
            - "+.push.apple.com"
            - "+.qq.com"
            - "+.tencent.com"
            - "+.wechat.com"
            - "+.weixin.qq.com"
    """.trimIndent()

    /**
     * Strips dangerous host, listener, tunnel, controller, UI, and geo-download directives
     * (including quoted keys and flow-style root maps), validates `proxy-providers` / `rule-providers`
     * to HTTPS non-private URLs with sandboxed `./providers/` paths, strips `dns.listen`, upgrades
     * legacy ClashFlux DNS/sniffer blocks, and populates missing mobile runtime defaults.
     *
     * Uses section-scoped SnakeYAML [SafeConstructor] parsing on standard block-style YAML so large
     * rule lists are never parsed unnecessarily, falling back to full-document AST rewriting for
     * flow-style roots, merge/complex keys, duplicate special sections, or cross-section anchors.
     */
    fun ensureMobileRuntimeDefaults(
        yamlContent: String,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891
    ): String {
        val sanitized = sanitizeYaml(yamlContent)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeYamlSanitized(
            sanitized = sanitized,
            bypassLan = false,
            applyRuntimeRules = false,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort
        )
    }

    internal fun prepareRuntimeYaml(
        rawProfileYaml: String,
        bypassLan: Boolean,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891
    ): String {
        val sanitized = sanitizeYaml(rawProfileYaml)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeYamlSanitized(
            sanitized = sanitized,
            bypassLan = bypassLan,
            applyRuntimeRules = true,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort
        )
    }

    private fun prepareRuntimeYamlSanitized(
        sanitized: String,
        bypassLan: Boolean,
        applyRuntimeRules: Boolean,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int
    ): String {
        if (needsFullAstRewrite(sanitized)) {
            val rewritten = ensureMobileRuntimeDefaultsViaFullAst(sanitized, mixedPort, httpPort, socksPort)
            return if (applyRuntimeRules) prepareRuntimeRulesSanitized(rewritten, bypassLan) else rewritten
        }

        val leadingLines = mutableListOf<String>()
        val sections = mutableListOf<TopLevelSection>()
        var currentKey: String? = null
        var currentLines = mutableListOf<String>()
        var rulesSectionCount = 0

        for (line in sanitized.lineSequence()) {
            val key = extractTopLevelKey(line)
            if (key != null) {
                if (currentKey != null) {
                    sections.add(TopLevelSection(currentKey, currentLines))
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
            sections.add(TopLevelSection(currentKey, currentLines))
        }

        val inlineRulesRewrite = applyRuntimeRules && rulesSectionCount == 1
        val outputChunks = mutableListOf<String>()
        val leadingText = leadingLines.joinToString("\n").trimEnd()
        if (leadingText.isNotBlank()) {
            outputChunks.add(leadingText)
        }

        val presentKeys = hashSetOf<String>()
        for (section in sections) {
            val lowerKey = section.key.lowercase(Locale.ROOT)
            if (lowerKey in disallowedRuntimeDirectives) {
                continue
            }

            if (inlineRulesRewrite && section.key == "rules") {
                val parsedRules = parseRulesFromSectionLines(section.lines, generateIds = false)
                val (transformedRules, changed) = transformRuntimeRules(parsedRules, bypassLan)
                if (changed) {
                    outputChunks.add(renderRulesSection(transformedRules))
                } else {
                    outputChunks.add(section.lines.joinToString("\n").trimEnd())
                }
                presentKeys.add(lowerKey)
                continue
            }

            val rawSection = section.lines.joinToString("\n").trimEnd()
            when (lowerKey) {
                "dns" -> {
                    val parsedDns = parseSingleSectionValue(rawSection, "dns")
                        ?: return fallbackFullAstAndOptionalRules(
                            sanitized, bypassLan, applyRuntimeRules, mixedPort, httpPort, socksPort
                        )
                    val dnsMap = parsedDns as? Map<*, *>
                    when {
                        shouldUpgradeLegacyClashFluxDns(dnsMap) -> {
                            outputChunks.add(buildDefaultMobileDnsSection())
                        }
                        dnsMap != null && dnsMap.keys.any { it?.toString()?.equals("listen", ignoreCase = true) == true } -> {
                            val cleanedDns = stripDnsListen(dnsMap)
                            outputChunks.add(dumpYamlSection("dns", cleanedDns))
                        }
                        else -> outputChunks.add(rawSection)
                    }
                    presentKeys.add("dns")
                }

                "sniffer" -> {
                    val parsedSniffer = parseSingleSectionValue(rawSection, "sniffer")
                        ?: return fallbackFullAstAndOptionalRules(
                            sanitized, bypassLan, applyRuntimeRules, mixedPort, httpPort, socksPort
                        )
                    val snifferMap = parsedSniffer as? Map<*, *>
                    if (isLegacyClashFluxSnifferWithoutExclusions(snifferMap)) {
                        outputChunks.add(buildDefaultMobileSnifferSection())
                    } else {
                        outputChunks.add(rawSection)
                    }
                    presentKeys.add("sniffer")
                }

                "proxy-providers", "rule-providers" -> {
                    val parsedProviders = parseSingleSectionValue(rawSection, lowerKey)
                        ?: return fallbackFullAstAndOptionalRules(
                            sanitized, bypassLan, applyRuntimeRules, mixedPort, httpPort, socksPort
                        )
                    val sanitizedProviders = sanitizeProvidersMap(lowerKey, parsedProviders)
                    if (!sanitizedProviders.isNullOrEmpty()) {
                        outputChunks.add(dumpYamlSection(lowerKey, sanitizedProviders))
                        presentKeys.add(lowerKey)
                    }
                }

                else -> {
                    outputChunks.add(rawSection)
                    presentKeys.add(lowerKey)
                }
            }
        }

        val working = outputChunks.joinToString("\n").trim()
        val missingHeader = buildString {
            if ("port" !in presentKeys) appendLine("port: $httpPort")
            if ("socks-port" !in presentKeys) appendLine("socks-port: $socksPort")
            if ("mixed-port" !in presentKeys) appendLine("mixed-port: $mixedPort")
            if ("allow-lan" !in presentKeys) appendLine("allow-lan: false")
            if ("dns" !in presentKeys) appendLine(buildDefaultMobileDnsSection())
            if ("sniffer" !in presentKeys) appendLine(buildDefaultMobileSnifferSection())
        }.trimEnd()

        val assembled = when {
            missingHeader.isEmpty() -> working
            working.isEmpty() -> missingHeader
            else -> "$missingHeader\n$working"
        }

        return if (applyRuntimeRules && rulesSectionCount > 1) {
            prepareRuntimeRulesSanitized(assembled, bypassLan)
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
        socksPort: Int
    ): String {
        val rewritten = ensureMobileRuntimeDefaultsViaFullAst(sanitized, mixedPort, httpPort, socksPort)
        return if (applyRuntimeRules) prepareRuntimeRulesSanitized(rewritten, bypassLan) else rewritten
    }

    private fun ensureMobileRuntimeDefaultsViaFullAst(
        sanitized: String,
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int
    ): String {
        val loaded = loadYamlMapFullDocument(sanitized)
            ?: throw IllegalArgumentException(
                "YAML 配置无法通过安全解析（可能存在语法错误、多文档结构、根节点非映射，或超出别名/嵌套深度限制），已拒绝加载"
            )
        val cleaned = linkedMapOf<String, Any>()

        for ((rawKey, value) in loaded) {
            val lowerKey = rawKey.lowercase(Locale.ROOT)
            if (lowerKey in disallowedRuntimeDirectives) continue

            when (lowerKey) {
                "dns" -> {
                    val dnsMap = value as? Map<*, *>
                    val nextDns = when {
                        shouldUpgradeLegacyClashFluxDns(dnsMap) -> parseDefaultSectionMap(buildDefaultMobileDnsSection(), "dns")
                        dnsMap != null -> stripDnsListen(dnsMap)
                        else -> value
                    }
                    if (nextDns != null) cleaned["dns"] = nextDns
                }

                "sniffer" -> {
                    val snifferMap = value as? Map<*, *>
                    val nextSniffer = if (isLegacyClashFluxSnifferWithoutExclusions(snifferMap)) {
                        parseDefaultSectionMap(buildDefaultMobileSnifferSection(), "sniffer")
                    } else {
                        value
                    }
                    if (nextSniffer != null) cleaned["sniffer"] = nextSniffer
                }

                "proxy-providers", "rule-providers" -> {
                    val sanitizedProviders = sanitizeProvidersMap(lowerKey, value)
                    if (!sanitizedProviders.isNullOrEmpty()) {
                        cleaned[lowerKey] = sanitizedProviders
                    }
                }

                else -> cleaned[rawKey] = value
            }
        }

        val finalRoot = linkedMapOf<String, Any>()
        val existingLower = cleaned.keys.map { it.lowercase(Locale.ROOT) }.toSet()
        if ("port" !in existingLower) finalRoot["port"] = httpPort
        if ("socks-port" !in existingLower) finalRoot["socks-port"] = socksPort
        if ("mixed-port" !in existingLower) finalRoot["mixed-port"] = mixedPort
        if ("allow-lan" !in existingLower) finalRoot["allow-lan"] = false
        if ("dns" !in existingLower) {
            parseDefaultSectionMap(buildDefaultMobileDnsSection(), "dns")?.let { finalRoot["dns"] = it }
        }
        if ("sniffer" !in existingLower) {
            parseDefaultSectionMap(buildDefaultMobileSnifferSection(), "sniffer")?.let { finalRoot["sniffer"] = it }
        }
        finalRoot.putAll(cleaned)

        return dumpYamlMap(finalRoot)
    }

    private fun parseDefaultSectionMap(sectionYaml: String, sectionKey: String): Map<String, Any>? {
        val loaded = runCatching { createSafeYaml().load<Any>(sectionYaml) }.getOrNull()
        val root = normalizeYamlMap(loaded) ?: return null
        return normalizeYamlMap(root[sectionKey])
    }

    private fun stripDnsListen(dnsMap: Map<*, *>): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        for ((k, v) in dnsMap) {
            val keyStr = k?.toString() ?: continue
            if (keyStr.equals("listen", ignoreCase = true)) continue
            normalizeYamlValue(v)?.let { out[keyStr] = it }
        }
        return out
    }

    internal fun sanitizeProvidersMap(sectionKey: String, raw: Any?): Map<String, Any>? {
        val map = raw as? Map<*, *> ?: return null
        val sanitized = linkedMapOf<String, Any>()
        for ((nameObj, entryObj) in map) {
            val providerName = nameObj?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val entryMap = normalizeYamlMap(entryObj)?.toMutableMap() ?: continue
            val type = entryMap["type"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (type != "http") continue
            val url = entryMap["url"]?.toString()?.trim() ?: continue
            if (!isSafeProviderHttpsUrl(url)) continue

            entryMap["type"] = "http"
            entryMap["url"] = url
            entryMap["path"] = buildSafeProviderPath(sectionKey, providerName)
            sanitizeProviderHealthCheck(entryMap)
            sanitized[providerName] = entryMap
        }
        return sanitized
    }

    /**
     * 校验并净化 provider 配置中的 `health-check` 映射：
     * - 若 `health-check` 非合法映射，直接移除；
     * - 若 `health-check.url` 未通过 [isSafeProviderHttpsUrl] 校验，移除该不安全的 `health-check` 配置块，
     *   避免误伤合法公网 HTTPS provider 本身；
     * - 若 `health-check.url` 合法（或未配置 `url`），规范化保留。
     */
    private fun sanitizeProviderHealthCheck(entryMap: MutableMap<String, Any>) {
        val healthCheckKeys = entryMap.keys.filter { it.equals("health-check", ignoreCase = true) }
        if (healthCheckKeys.isEmpty()) return

        var sanitizedHealthCheck: MutableMap<String, Any>? = null
        for (key in healthCheckKeys) {
            val rawHealthCheck = entryMap.remove(key)
            val hcMap = normalizeYamlMap(rawHealthCheck)?.toMutableMap()
            if (hcMap == null) {
                sanitizedHealthCheck = null
                continue
            }
            val urlKeys = hcMap.keys.filter { it.equals("url", ignoreCase = true) }
            if (urlKeys.isEmpty()) {
                sanitizedHealthCheck = hcMap
                continue
            }
            var allUrlsSafe = true
            var lastSafeUrl: String? = null
            for (urlKey in urlKeys) {
                val rawUrl = hcMap.remove(urlKey)?.toString()?.trim()
                if (rawUrl.isNullOrEmpty() || !isSafeProviderHttpsUrl(rawUrl)) {
                    allUrlsSafe = false
                } else {
                    lastSafeUrl = rawUrl
                }
            }
            if (allUrlsSafe && lastSafeUrl != null) {
                hcMap["url"] = lastSafeUrl
                sanitizedHealthCheck = hcMap
            } else {
                sanitizedHealthCheck = null
            }
        }

        if (sanitizedHealthCheck != null) {
            entryMap["health-check"] = sanitizedHealthCheck
        }
    }

    internal fun buildSafeProviderPath(sectionKey: String, providerName: String): String {
        val safeBase = providerName
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .trim('_')
            .take(32)
            .ifEmpty { "provider" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$sectionKey:$providerName".toByteArray(Charsets.UTF_8))
        val shortHash = digest.take(4).joinToString("") { "%02x".format(it) }
        return "./providers/$safeBase-$shortHash.yaml"
    }

    internal fun isSafeProviderHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false

        val rawHost = uri.host?.trim()?.removeSuffix(".")?.lowercase(Locale.ROOT) ?: return false
        if (rawHost.isEmpty()) return false
        if (rawHost in blockedHostNames || blockedHostSuffixes.any { rawHost.endsWith(it) }) {
            return false
        }

        val unbracketed = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }
        if (unbracketed.isEmpty()) return false

        // Reject non-standard numeric/octal/hex IPv4 obfuscations (e.g. 2130706433, 0x7f000001, 127.1, 0177.0.0.1)
        if (isSuspiciousNumericHost(unbracketed)) {
            return false
        }

        if (isIpv4Literal(unbracketed) || isIpv6Literal(unbracketed)) {
            val addr = try {
                InetAddress.getByName(unbracketed)
            } catch (_: Exception) {
                return false
            }
            return NetworkClients.isPublicAddress(addr)
        }

        // Standard hostname must contain at least one dot and valid LDH characters
        if (!unbracketed.contains('.')) return false
        if (!unbracketed.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) return false
        if (unbracketed.startsWith('.') || unbracketed.startsWith('-') || unbracketed.endsWith('-')) return false
        return true
    }

    private fun isIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith('0')) return false
            val num = part.toIntOrNull() ?: return false
            num in 0..255
        }
    }

    private fun isIpv6Literal(host: String): Boolean {
        return host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }
    }

    private fun isSuspiciousNumericHost(host: String): Boolean {
        if (host.contains(':')) return false
        val parts = host.split('.')
        if (parts.isEmpty()) return true
        val allNumericLike = parts.all { part ->
            part.isNotEmpty() && (
                part.all { it in '0'..'9' } ||
                    (part.startsWith("0x") && part.length > 2 && part.drop(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
        }
        if (!allNumericLike) return false
        // Only allow standard 4-octet decimal IPv4 without leading zeros
        return !isIpv4Literal(host)
    }

    private fun shouldUpgradeLegacyClashFluxDns(dns: Map<*, *>?): Boolean {
        if (dns == null || dns["enable"] != true) return false
        val enhancedMode = (dns["enhanced-mode"] as? String)?.trim()
        if (!enhancedMode.equals("fake-ip", ignoreCase = true)) return false
        if (dns["fallback"] != null) return false

        val nameservers = normalizedStringList(dns["nameserver"]) ?: return false
        if (nameservers.isEmpty()) return false

        // v1.0.0 - v1.0.3: domestic-only fake-ip DNS without split policy or respect-rules
        if (dns["nameserver-policy"] == null &&
            dns["respect-rules"] == null &&
            dns["direct-nameserver"] == null
        ) {
            return nameservers.all { it in legacyDomesticOnlyDnsServers }
        }

        // v1.0.4: split DNS whose nameserver-policy only had `geosite:cn,private` (missing `geosite:google`)
        if (dns["respect-rules"] != true) return false
        if (nameservers.toSet() != defaultForeignDohServers) return false
        val proxyNs = normalizedStringList(dns["proxy-server-nameserver"]) ?: return false
        val directNs = normalizedStringList(dns["direct-nameserver"]) ?: return false
        if (proxyNs.isEmpty() || !proxyNs.all { it in legacyDomesticOnlyDnsServers }) return false
        if (directNs.isEmpty() || !directNs.all { it in legacyDomesticOnlyDnsServers }) return false

        val policy = dns["nameserver-policy"] as? Map<*, *> ?: return false
        if (policy.size != 1) return false
        val onlyEntry = policy.entries.single()
        val onlyKey = (onlyEntry.key as? String)?.trim()?.lowercase() ?: return false
        if (onlyKey != "geosite:cn,private") return false
        val policyServers = normalizedStringList(onlyEntry.value) ?: return false
        return policyServers.isNotEmpty() && policyServers.all { it in legacyDirectTaggedDomesticDnsServers }
    }

    private fun normalizedStringList(value: Any?): List<String>? {
        val list = value as? List<*> ?: return null
        return list.mapNotNull { (it as? String)?.trim()?.lowercase() }.filter { it.isNotEmpty() }
    }

    private fun isLegacyClashFluxSnifferWithoutExclusions(sniffer: Map<*, *>?): Boolean {
        if (sniffer == null) return false
        if (sniffer["enable"] != true) return false
        if (sniffer["override-destination"] != true || sniffer["parse-pure-ip"] != true) return false
        if (sniffer["skip-domain"] != null || sniffer["skip-dst-address"] != null) return false
        val sniff = sniffer["sniff"] as? Map<*, *> ?: return false
        val httpPorts = (sniff["HTTP"] as? Map<*, *>)?.get("ports") as? List<*> ?: return false
        val tls = sniff["TLS"] as? Map<*, *> ?: return false
        val quic = sniff["QUIC"] as? Map<*, *> ?: return false
        return httpPorts.any { it.toString() == "8080-8880" } &&
            tls["override-destination"] == true &&
            quic["override-destination"] == true
    }

    private data class TopLevelSection(
        val key: String,
        val lines: List<String>
    )

    private fun stripLeadingYamlNodeProperties(text: String): String {
        var rest = text.trimStart()
        if (rest == "---" || (rest.startsWith("---") && rest.length > 3 && (rest[3] == ' ' || rest[3] == '\t'))) {
            rest = rest.substring(3).trimStart()
        }
        while (rest.startsWith("!") || rest.startsWith("&")) {
            var idx = 0
            while (idx < rest.length && rest[idx] != ' ' && rest[idx] != '\t') {
                idx++
            }
            rest = rest.substring(idx).trimStart()
        }
        return rest
    }

    private fun isPlainDocumentMarker(trimmed: String, marker: String): Boolean {
        if (trimmed == marker) return true
        if (!trimmed.startsWith(marker) || trimmed.length <= marker.length) return false
        val next = trimmed[marker.length]
        if (next != ' ' && next != '\t') return false
        val trailing = trimmed.substring(marker.length).trim()
        return trailing.isEmpty() || trailing.startsWith("#")
    }

    internal fun isFlowStyleRoot(yamlContent: String): Boolean {
        for (line in yamlContent.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("%")) continue
            val rest = stripLeadingYamlNodeProperties(trimmed)
            if (rest.isEmpty() || rest.startsWith("#")) continue
            return rest.startsWith("{")
        }
        return false
    }

    internal fun isBlockStyleTopLevelMapping(sanitizedYaml: String): Boolean {
        if (sanitizedYaml.isBlank() || isFlowStyleRoot(sanitizedYaml)) return false
        return sanitizedYaml.lineSequence().any { extractTopLevelKey(it) != null }
    }

    private fun needsFullAstRewrite(yamlContent: String): Boolean {
        val seenSpecial = hashSetOf<String>()
        var checkedRootStyle = false
        var seenDocStart = false
        var seenDocEnd = false
        var seenContent = false
        for (line in yamlContent.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            if (!checkedRootStyle && !trimmed.startsWith("%")) {
                val rest = stripLeadingYamlNodeProperties(trimmed)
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
                if (!isPlainDocumentMarker(trimmed, "---")) return true
                if (seenContent || seenDocStart) return true
                seenDocStart = true
                continue
            }
            if (isPlainDocumentMarker(trimmed, "...")) {
                seenDocEnd = true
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
                trimmed.startsWith("<<:") ||
                trimmed.startsWith("<< ")
            ) {
                return true
            }

            seenContent = true
            // 未知顶层语法行（无法解析出顶层键）强制回退全量 AST，防止快速路径静默透传
            val key = extractTopLevelKey(line) ?: return true
            val lower = key.lowercase(Locale.ROOT)
            if (lower in specialRuntimeSections && !seenSpecial.add(lower)) {
                return true
            }
        }
        return false
    }

    internal fun extractTopLevelKey(line: String): String? {
        return extractTopLevelKeyAndRest(line)?.first
    }

    private fun extractTopLevelKeyAndRest(line: String): Pair<String, String>? {
        if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') return null
        val trimmed = line.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("#") ||
            trimmed.startsWith("-") ||
            trimmed.startsWith("?") ||
            trimmed.startsWith("{") ||
            trimmed.startsWith("[") ||
            trimmed == "---" ||
            trimmed == "..."
        ) {
            return null
        }

        return when (line[0]) {
            '"' -> {
                var i = 1
                var escaped = false
                var closeIdx = -1
                while (i < line.length) {
                    val c = line[i]
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        closeIdx = i
                        break
                    }
                    i++
                }
                if (closeIdx <= 0) return null
                var colonIdx = closeIdx + 1
                while (colonIdx < line.length && (line[colonIdx] == ' ' || line[colonIdx] == '\t')) {
                    colonIdx++
                }
                if (colonIdx >= line.length || line[colonIdx] != ':') return null
                if (colonIdx + 1 < line.length && line[colonIdx + 1] != ' ' && line[colonIdx + 1] != '\t') return null
                val rawScalar = line.substring(0, closeIdx + 1)
                val decoded = runCatching { createSafeYaml().load<Any>(rawScalar)?.toString() }.getOrNull()
                    ?: line.substring(1, closeIdx)
                decoded to line.substring(colonIdx + 1).trim()
            }

            '\'' -> {
                var i = 1
                var closeIdx = -1
                while (i < line.length) {
                    if (line[i] == '\'') {
                        if (i + 1 < line.length && line[i + 1] == '\'') {
                            i += 2
                            continue
                        }
                        closeIdx = i
                        break
                    }
                    i++
                }
                if (closeIdx <= 0) return null
                var colonIdx = closeIdx + 1
                while (colonIdx < line.length && (line[colonIdx] == ' ' || line[colonIdx] == '\t')) {
                    colonIdx++
                }
                if (colonIdx >= line.length || line[colonIdx] != ':') return null
                if (colonIdx + 1 < line.length && line[colonIdx + 1] != ' ' && line[colonIdx + 1] != '\t') return null
                val decoded = line.substring(1, closeIdx).replace("''", "'")
                decoded to line.substring(colonIdx + 1).trim()
            }

            else -> {
                var colonIdx = -1
                for (i in line.indices) {
                    if (line[i] == ':' && (i + 1 == line.length || line[i + 1] == ' ' || line[i + 1] == '\t')) {
                        colonIdx = i
                        break
                    }
                }
                if (colonIdx <= 0) {
                    colonIdx = line.indexOf(':')
                }
                if (colonIdx <= 0) return null
                val key = line.substring(0, colonIdx).trim()
                if (key.isEmpty()) return null
                key to line.substring(colonIdx + 1).trim()
            }
        }
    }

    /**
     * Extracts a single top-level YAML section (e.g. `proxies`, `proxy-groups`, `dns`, `sniffer`)
     * without parsing unrelated sections such as large `rules:` lists.
     * Supports unquoted, double-quoted, and single-quoted top-level keys.
     * Returns `null` for flow-style root maps or when [sectionKey] is absent.
     */
    internal fun extractTopLevelSection(yamlContent: String, sectionKey: String): String? {
        val sanitized = sanitizeYaml(yamlContent)
        if (sanitized.isBlank() || isFlowStyleRoot(sanitized)) return null

        var inTarget = false
        var latestSection: MutableList<String>? = null
        var currentSection: MutableList<String>? = null

        for (line in sanitized.lineSequence()) {
            val key = extractTopLevelKey(line)
            if (key != null) {
                if (key == sectionKey) {
                    inTarget = true
                    currentSection = mutableListOf(line)
                    latestSection = currentSection
                } else {
                    inTarget = false
                    currentSection = null
                }
            } else if (inTarget) {
                currentSection?.add(line)
            }
        }

        return latestSection?.joinToString("\n")?.trimEnd()?.takeIf { it.isNotBlank() }
    }

    private fun parseSingleSectionValue(sectionYaml: String, expectedKey: String): Any? {
        return try {
            sectionParseCount.incrementAndGet()
            val loaded = createSafeYaml().load<Any>(sectionYaml) as? Map<*, *> ?: return null
            val entry = loaded.entries.firstOrNull { it.key?.toString()?.equals(expectedKey, ignoreCase = true) == true }
                ?: return null
            normalizeYamlValue(entry.value) ?: emptyMap<String, Any>()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Replaces all occurrences of a top-level YAML section (including quoted key variants)
     * while preserving comments and formatting in unrelated sections.
     */
    private fun replaceTopLevelSection(
        yamlContent: String,
        sectionKey: String,
        renderedSection: String
    ): String {
        val sanitized = sanitizeYaml(yamlContent)
        if (isFlowStyleRoot(sanitized)) {
            val root = loadYamlMapFullDocument(sanitized)?.toMutableMap() ?: return sanitized
            if (renderedSection.isBlank()) {
                root.remove(sectionKey)
            } else {
                val parsedSection = runCatching { createSafeYaml().load<Any>(renderedSection) as? Map<*, *> }.getOrNull()
                val sectionValue = parsedSection?.get(sectionKey)?.let { normalizeYamlValue(it) }
                if (sectionValue != null) {
                    root[sectionKey] = sectionValue
                }
            }
            return dumpYamlMap(root)
        }

        val result = mutableListOf<String>()
        var inTargetSection = false
        var sectionWritten = false

        for (line in sanitized.lineSequence()) {
            val key = extractTopLevelKey(line)
            if (key != null && key == sectionKey) {
                inTargetSection = true
                if (!sectionWritten && renderedSection.isNotBlank()) {
                    renderedSection.lineSequence().forEach { result.add(it) }
                    sectionWritten = true
                }
                continue
            }

            if (inTargetSection) {
                if (key != null) {
                    inTargetSection = false
                    result.add(line)
                }
                continue
            }

            result.add(line)
        }

        if (!sectionWritten && renderedSection.isNotBlank()) {
            if (result.isNotEmpty() && result.last().isNotBlank()) {
                result.add("")
            }
            renderedSection.lineSequence().forEach { result.add(it) }
        }

        return result.joinToString("\n")
    }

    /**
     * Combines legacy Google rule deduplication and optional `bypassLan` rule injection into a
     * single rule-parsing pass with zero UUID allocations.
     */
    internal fun prepareRuntimeRules(rawYaml: String, bypassLan: Boolean): String {
        val sanitized = sanitizeYaml(rawYaml)
        if (sanitized.isBlank()) return sanitized
        return prepareRuntimeRulesSanitized(sanitized, bypassLan)
    }

    private fun prepareRuntimeRulesSanitized(sanitized: String, bypassLan: Boolean): String {
        val rules = parseRulesSanitized(sanitized, generateIds = false)
        if (rules.isEmpty()) return sanitized
        val (finalRules, changed) = transformRuntimeRules(rules, bypassLan)
        return if (changed) saveRules(sanitized, finalRules) else sanitized
    }

    private fun transformRuntimeRules(rules: List<ClashRule>, bypassLan: Boolean): Pair<List<ClashRule>, Boolean> {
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

    private fun parseRulesFromSectionLines(sectionLines: List<String>, generateIds: Boolean): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        if (sectionLines.isEmpty()) return emptyList()
        val firstLine = sectionLines.first()
        val keyAndRest = extractTopLevelKeyAndRest(firstLine)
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
        val sanitized = sanitizeYaml(yamlContent)
        if (sanitized.isBlank()) {
            rulesParseCount.incrementAndGet()
            return emptyList()
        }
        return parseRulesSanitized(sanitized, generateIds)
    }

    private fun parseRulesSanitized(sanitized: String, generateIds: Boolean): List<ClashRule> {
        rulesParseCount.incrementAndGet()
        if (sanitized.isBlank()) return emptyList()

        if (isFlowStyleRoot(sanitized)) {
            val root = loadYamlMapFullDocument(sanitized) ?: return emptyList()
            val rawRules = root["rules"] as? List<*> ?: return emptyList()
            return rawRules.mapNotNull { item ->
                item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) }
            }
        }

        val rules = mutableListOf<ClashRule>()
        var inRulesSection = false

        for (line in sanitized.lineSequence()) {
            val keyAndRest = extractTopLevelKeyAndRest(line)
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
            sectionParseCount.incrementAndGet()
            val loaded = createSafeYaml().load<Any>(inlineList) as? List<*> ?: return emptyList()
            loaded.mapNotNull { item -> item?.toString()?.let { ClashRule.fromLine(it, generateId = generateIds) } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun renderRulesSection(newRules: List<ClashRule>): String = buildString {
        appendLine("rules:")
        for (rule in newRules) {
            appendLine(rule.toRuleLine())
        }
    }.trimEnd()

    internal fun saveRulesWithSection(yamlContent: String, newRules: List<ClashRule>): Pair<String, String> {
        val rendered = renderRulesSection(newRules)
        return replaceTopLevelSection(yamlContent, "rules", rendered) to rendered
    }

    fun saveRules(yamlContent: String, newRules: List<ClashRule>): String {
        return saveRulesWithSection(yamlContent, newRules).first
    }

    fun extractAvailablePolicies(yamlContent: String): List<String> {
        val policies = linkedSetOf("DIRECT", "REJECT")
        val sanitized = sanitizeYaml(yamlContent)

        val groupsList = parseListSectionWithFallback(sanitized, "proxy-groups")
        val proxiesList = parseListSectionWithFallback(sanitized, "proxies")
        if (groupsList != null || proxiesList != null) {
            groupsList?.forEach { group ->
                val name = (group as? Map<*, *>)?.get("name")?.toString()?.trim()
                if (!name.isNullOrEmpty()) policies.add(name)
            }
            proxiesList?.forEach { proxy ->
                val name = (proxy as? Map<*, *>)?.get("name")?.toString()?.trim()
                if (!name.isNullOrEmpty()) policies.add(name)
            }
            return policies.toList()
        }

        // Fallback line scanner for incomplete YAML
        var currentSection = ""
        for (line in sanitized.lines()) {
            val key = extractTopLevelKey(line)
            if (key != null) {
                currentSection = key
                continue
            }
            val trimmed = line.trim()
            if ((currentSection == "proxy-groups" || currentSection == "proxies") &&
                (trimmed.startsWith("- name:") || trimmed.startsWith("name:"))
            ) {
                val namePart = trimmed.substringAfter("name:").trim().trim('"', '\'')
                if (namePart.isNotEmpty()) policies.add(namePart)
            }
        }
        return policies.toList()
    }

    /**
     * Extracts proxy definitions while preserving nested maps (`ws-opts`, `reality-opts`, `grpc-opts`, `headers`)
     * and typed scalar values. Parses only the `proxies` section when possible, falling back to full-document
     * parsing only if isolated parsing fails (e.g. YAML anchors defined outside `proxies`).
     */
    fun extractProxies(yamlContent: String): List<Map<String, Any>> {
        val rawProxies = parseListSectionWithFallback(sanitizeYaml(yamlContent), "proxies") ?: return emptyList()
        return rawProxies.mapNotNull { entry ->
            normalizeYamlMap(entry)
        }
    }

    /**
     * Saves updated proxies back into the YAML text using structured SnakeYAML serialization
     * and reconciles `proxy-groups` references for renamed, removed, or newly added nodes.
     */
    internal fun saveProxiesWithSections(
        yamlContent: String,
        newProxies: List<Map<String, Any>>
    ): Pair<String, List<String>> {
        val sanitized = sanitizeYaml(yamlContent)
        val oldProxies = extractProxies(sanitized)
        val cleanedProxies = newProxies.mapNotNull { normalizeYamlMap(it) }

        val proxiesSection = dumpYamlSection("proxies", cleanedProxies)
        val updatedWithProxies = replaceTopLevelSection(sanitized, "proxies", proxiesSection)
        val (finalYaml, groupsSection) = reconcileProxyGroupsWithSection(updatedWithProxies, oldProxies, cleanedProxies)
        val renderedSections = if (groupsSection != null) {
            listOf(proxiesSection, groupsSection)
        } else {
            listOf(proxiesSection)
        }
        return finalYaml to renderedSections
    }

    fun saveProxies(yamlContent: String, newProxies: List<Map<String, Any>>): String {
        return saveProxiesWithSections(yamlContent, newProxies).first
    }

    private fun reconcileProxyGroupsWithSection(
        yamlContent: String,
        oldProxies: List<Map<String, Any>>,
        newProxies: List<Map<String, Any>>
    ): Pair<String, String?> {
        val oldNames = oldProxies.mapNotNull { it["name"]?.toString()?.takeIf { n -> n.isNotBlank() } }
        val newNames = newProxies.mapNotNull { it["name"]?.toString()?.takeIf { n -> n.isNotBlank() } }
        if (oldNames == newNames) return yamlContent to null

        val oldSet = oldNames.toSet()
        val newSet = newNames.toSet()

        // Pair positional renames if the list size matches and only names changed at those indices
        val renameMap = mutableMapOf<String, String>()
        if (oldNames.size == newNames.size) {
            for (i in oldNames.indices) {
                if (oldNames[i] != newNames[i] && oldNames[i] !in newSet) {
                    renameMap[oldNames[i]] = newNames[i]
                }
            }
        }

        val removedNames = oldSet - newSet - renameMap.keys
        val addedNames = newNames.filter { it !in oldSet && it !in renameMap.values }
        if (renameMap.isEmpty() && removedNames.isEmpty() && addedNames.isEmpty()) return yamlContent to null

        val rawGroups = parseListSectionWithFallback(yamlContent, "proxy-groups") ?: return yamlContent to null
        val normalizedGroups = rawGroups.mapNotNull { normalizeYamlMap(it)?.toMutableMap() }
        if (normalizedGroups.isEmpty()) return yamlContent to null

        val groupNames = normalizedGroups.mapNotNull { it["name"]?.toString() }.toSet()
        var anyModified = false

        for (group in normalizedGroups) {
            val currentList = (group["proxies"] as? List<*>)
                ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }
                ?: continue

            val hadProxyNodes = currentList.any { it in oldSet || (it !in builtInPolicies && it !in groupNames) }
            val nextList = LinkedHashSet<String>()
            var groupModified = false

            for (entry in currentList) {
                val renamed = renameMap[entry]
                when {
                    renamed != null -> {
                        nextList.add(renamed)
                        groupModified = true
                    }
                    entry in removedNames -> {
                        groupModified = true
                    }
                    else -> nextList.add(entry)
                }
            }

            if (addedNames.isNotEmpty() && hadProxyNodes) {
                val builtInsAtTail = nextList.filter { it in builtInPolicies }
                val nonBuiltIns = nextList.filterNot { it in builtInPolicies }
                nextList.clear()
                nextList.addAll(nonBuiltIns)
                nextList.addAll(addedNames)
                nextList.addAll(builtInsAtTail)
                groupModified = true
            }

            if (nextList.isEmpty()) {
                nextList.add("DIRECT")
                groupModified = true
            }

            if (groupModified) {
                group["proxies"] = nextList.toList()
                anyModified = true
            }
        }

        if (!anyModified) return yamlContent to null
        val groupsSection = dumpYamlSection("proxy-groups", normalizedGroups)
        return replaceTopLevelSection(yamlContent, "proxy-groups", groupsSection) to groupsSection
    }

    internal fun parseListSectionWithFallback(sanitizedYaml: String, sectionKey: String): List<*>? {
        if (sanitizedYaml.isBlank()) return null
        if (!isFlowStyleRoot(sanitizedYaml)) {
            val sectionText = extractTopLevelSection(sanitizedYaml, sectionKey)
                ?: return null
            val parsed = try {
                sectionParseCount.incrementAndGet()
                val loaded = createSafeYaml().load<Any>(sectionText) as? Map<*, *>
                loaded?.get(sectionKey) as? List<*>
            } catch (_: Exception) {
                null
            }
            if (parsed != null) return parsed
        }
        val root = loadYamlMapFullDocument(sanitizedYaml) ?: return null
        return root[sectionKey] as? List<*>
    }

    internal fun loadYamlMapFullDocument(yamlContent: String): Map<String, Any>? {
        return try {
            fullDocumentParseCount.incrementAndGet()
            val loaded = createSafeYaml().load<Any>(sanitizeYaml(yamlContent))
            normalizeYamlMap(loaded)
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeYamlMap(value: Any?): Map<String, Any>? {
        val map = value as? Map<*, *> ?: return null
        val out = linkedMapOf<String, Any>()
        for ((k, v) in map) {
            if (k != null && v != null) {
                normalizeYamlValue(v)?.let { out[k.toString()] = it }
            }
        }
        return out
    }

    private fun normalizeYamlValue(value: Any?): Any? {
        return when (value) {
            null -> null
            is Map<*, *> -> normalizeYamlMap(value)
            is List<*> -> value.mapNotNull { normalizeYamlValue(it) }
            is Date -> Instant.ofEpochMilli(value.time).toString()
            else -> value
        }
    }
}
