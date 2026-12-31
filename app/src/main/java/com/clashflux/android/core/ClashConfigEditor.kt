package com.clashflux.android.core

import com.clashflux.android.model.ClashRule
import org.yaml.snakeyaml.Yaml
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clash / Mihomo YAML 配置编辑与运行时预处理门面。
 *
 * 具体实现按领域拆分至同包 `internal` 协作对象：
 * - [YamlDocumentCodec]：YAML 安全解析、控制字符净化、流式校验与分段切片
 * - [ProviderSecuritySanitizer]：provider 沙箱路径与 SSRF 公网 HTTPS 校验
 * - [MobileDnsSnifferMigrator]：移动端默认 DNS / Sniffer 模板与历史配置迁移
 * - [ClashRulesEditor]：规则解析、合并、保存与运行时规则预处理
 * - [ClashProxyGroupEditor]：可用策略提取、代理节点保存与策略组引用协调
 * - [MobileRuntimeConfigPreparer]：运行时高危指令剥离与默认配置预处理编排
 */
object ClashConfigEditor {
    internal val fullDocumentParseCount: AtomicInteger
        get() = YamlDocumentCodec.fullDocumentParseCount

    internal val sectionParseCount: AtomicInteger
        get() = YamlDocumentCodec.sectionParseCount

    internal val rulesParseCount: AtomicInteger
        get() = ClashRulesEditor.rulesParseCount

    internal val sanitizeCallCount: AtomicInteger
        get() = YamlDocumentCodec.sanitizeCallCount

    internal val sanitizeYamlCount: AtomicInteger
        get() = YamlDocumentCodec.sanitizeYamlCount

    internal val topLevelScanCount: AtomicInteger
        get() = YamlDocumentCodec.topLevelScanCount

    internal fun resetParseCountersForTesting() {
        YamlDocumentCodec.fullDocumentParseCount.set(0)
        YamlDocumentCodec.sectionParseCount.set(0)
        YamlDocumentCodec.sanitizeCallCount.set(0)
        YamlDocumentCodec.topLevelScanCount.set(0)
        ClashRulesEditor.rulesParseCount.set(0)
    }

    internal val disallowedRuntimeDirectives: Set<String>
        get() = MobileRuntimeConfigPreparer.disallowedRuntimeDirectives

    internal fun createSafeYaml(): Yaml = YamlDocumentCodec.createSafeYaml()

    fun sanitizeYaml(yamlContent: String): String = YamlDocumentCodec.sanitizeYaml(yamlContent)

    /**
     * Validates that [yamlContent] is a single-document YAML mapping using SnakeYAML's streaming
     * [Yaml.parse] event iterator with equivalent safety limits (nesting depth, alias count,
     * defined aliases, and standard YAML safe tag allowlist) without constructing a full JVM AST.
     * Returns `null` when valid, or a descriptive error message otherwise.
     */
    fun validateYamlSyntax(yamlContent: String): String? = YamlDocumentCodec.validateYamlSyntax(yamlContent)

    internal fun validateYamlSectionSyntax(sectionYaml: String): String? = YamlDocumentCodec.validateYamlSectionSyntax(sectionYaml)

    /**
     * Preserves user-defined `# custom` rules ahead of refreshed upstream rules without duplicating identical entries.
     */
    fun mergeCustomRules(
        newYaml: String,
        customRules: List<ClashRule>,
    ): String = ClashRulesEditor.mergeCustomRules(newYaml, customRules)

    /**
     * Serializes a top-level YAML key/value mapping (such as `proxies:` or `proxy-groups:`)
     * using SnakeYAML so nested maps (`ws-opts`, `reality-opts`, `grpc-opts`) and special
     * characters in strings are escaped safely.
     */
    fun dumpYamlSection(
        sectionKey: String,
        value: Any,
    ): String = YamlDocumentCodec.dumpYamlSection(sectionKey, value)

    fun buildDefaultMobileDnsSection(): String = MobileDnsSnifferMigrator.buildDefaultMobileDnsSection()

    fun buildDefaultMobileSnifferSection(): String = MobileDnsSnifferMigrator.buildDefaultMobileSnifferSection()

    /**
     * Strips dangerous host, listener, tunnel, controller, UI, and geo-download directives
     * (including quoted keys and flow-style root maps), validates `proxy-providers` / `rule-providers`
     * to HTTPS non-private URLs with sandboxed `./providers/` paths, strips `dns.listen`, upgrades
     * legacy ClashFlux DNS/sniffer blocks, and populates missing mobile runtime defaults.
     *
     * Uses section-scoped SnakeYAML [org.yaml.snakeyaml.constructor.SafeConstructor] parsing on standard
     * block-style YAML so large rule lists are never parsed unnecessarily, falling back to full-document
     * AST rewriting for flow-style roots, merge/complex keys, duplicate special sections, or cross-section anchors.
     */
    fun ensureMobileRuntimeDefaults(
        yamlContent: String,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891,
    ): String =
        MobileRuntimeConfigPreparer.ensureMobileRuntimeDefaults(
            yamlContent = yamlContent,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort,
        )

    internal fun prepareRuntimeYaml(
        rawProfileYaml: String,
        bypassLan: Boolean,
        mixedPort: Int = 7892,
        httpPort: Int = 7890,
        socksPort: Int = 7891,
    ): String =
        MobileRuntimeConfigPreparer.prepareRuntimeYaml(
            rawProfileYaml = rawProfileYaml,
            bypassLan = bypassLan,
            mixedPort = mixedPort,
            httpPort = httpPort,
            socksPort = socksPort,
        )

    internal fun sanitizeProvidersMap(
        sectionKey: String,
        raw: Any?,
    ): Map<String, Any>? = ProviderSecuritySanitizer.sanitizeProvidersMap(sectionKey, raw)

    internal fun buildSafeProviderPath(
        sectionKey: String,
        providerName: String,
    ): String = ProviderSecuritySanitizer.buildSafeProviderPath(sectionKey, providerName)

    internal fun isSafeProviderHttpsUrl(rawUrl: String): Boolean = ProviderSecuritySanitizer.isSafeProviderHttpsUrl(rawUrl)

    internal fun isFlowStyleRoot(yamlContent: String): Boolean = YamlDocumentCodec.isFlowStyleRoot(yamlContent)

    internal fun isBlockStyleTopLevelMapping(sanitizedYaml: String): Boolean = YamlDocumentCodec.isBlockStyleTopLevelMapping(sanitizedYaml)

    internal fun extractTopLevelKey(line: String): String? = YamlDocumentCodec.extractTopLevelKey(line)

    /**
     * Extracts a single top-level YAML section (e.g. `proxies`, `proxy-groups`, `dns`, `sniffer`)
     * without parsing unrelated sections such as large `rules:` lists.
     * Supports unquoted, double-quoted, and single-quoted top-level keys.
     * Returns `null` for flow-style root maps or when [sectionKey] is absent.
     */
    internal fun extractTopLevelSection(
        yamlContent: String,
        sectionKey: String,
    ): String? = YamlDocumentCodec.extractTopLevelSection(yamlContent, sectionKey)

    /**
     * Combines legacy Google rule deduplication and optional `bypassLan` rule injection into a
     * single rule-parsing pass with zero UUID allocations.
     */
    internal fun prepareRuntimeRules(
        rawYaml: String,
        bypassLan: Boolean,
    ): String = ClashRulesEditor.prepareRuntimeRules(rawYaml, bypassLan)

    fun parseRules(
        yamlContent: String,
        generateIds: Boolean = true,
    ): List<ClashRule> = ClashRulesEditor.parseRules(yamlContent, generateIds)

    internal fun renderRulesSection(newRules: List<ClashRule>): String = ClashRulesEditor.renderRulesSection(newRules)

    internal fun saveRulesWithSection(
        yamlContent: String,
        newRules: List<ClashRule>,
    ): Pair<String, String> = ClashRulesEditor.saveRulesWithSection(yamlContent, newRules)

    fun saveRules(
        yamlContent: String,
        newRules: List<ClashRule>,
    ): String = ClashRulesEditor.saveRules(yamlContent, newRules)

    fun extractAvailablePolicies(yamlContent: String): List<String> = ClashProxyGroupEditor.extractAvailablePolicies(yamlContent)

    /**
     * Extracts proxy definitions while preserving nested maps (`ws-opts`, `reality-opts`, `grpc-opts`, `headers`)
     * and typed scalar values. Parses only the `proxies` section when possible, falling back to full-document
     * parsing only if isolated parsing fails (e.g. YAML anchors defined outside `proxies`).
     */
    fun extractProxies(yamlContent: String): List<Map<String, Any>> = ClashProxyGroupEditor.extractProxies(yamlContent)

    /**
     * Saves updated proxies back into the YAML text using structured SnakeYAML serialization
     * and reconciles `proxy-groups` references for renamed, removed, or newly added nodes.
     */
    internal fun saveProxiesWithSections(
        yamlContent: String,
        newProxies: List<Map<String, Any>>,
    ): Pair<String, List<String>> = ClashProxyGroupEditor.saveProxiesWithSections(yamlContent, newProxies)

    fun saveProxies(
        yamlContent: String,
        newProxies: List<Map<String, Any>>,
    ): String = ClashProxyGroupEditor.saveProxies(yamlContent, newProxies)

    internal fun parseListSectionWithFallback(
        sanitizedYaml: String,
        sectionKey: String,
    ): List<*>? = YamlDocumentCodec.parseListSectionWithFallback(sanitizedYaml, sectionKey)

    internal fun parseListSectionsWithFallbackSanitized(
        sanitizedYaml: String,
        sectionKeys: Set<String>,
    ): Map<String, List<*>> = YamlDocumentCodec.parseListSectionsWithFallbackSanitized(sanitizedYaml, sectionKeys)

    internal fun loadYamlMapFullDocument(yamlContent: String): Map<String, Any>? = YamlDocumentCodec.loadYamlMapFullDocument(yamlContent)
}
