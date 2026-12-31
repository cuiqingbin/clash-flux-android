package com.clashflux.android.core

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
import java.io.StringReader
import java.time.Instant
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责 YAML 安全解析器构建、控制字符净化、流式语法安全校验、顶层分段切片与序列化。
 */
internal object YamlDocumentCodec {
    private const val MAX_YAML_CODE_POINTS = 16 * 1024 * 1024
    private const val MAX_YAML_ALIASES = 50
    private const val MAX_YAML_NESTING_DEPTH = 50

    val fullDocumentParseCount = AtomicInteger(0)
    val sectionParseCount = AtomicInteger(0)
    val sanitizeCallCount = AtomicInteger(0)
    val sanitizeYamlCount: AtomicInteger
        get() = sanitizeCallCount
    val topLevelScanCount = AtomicInteger(0)

    private val safeYamlTags =
        setOf(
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
            "tag:yaml.org,2002:merge",
        )

    data class TopLevelSection(
        val key: String,
        val lines: List<String>,
    )

    private fun createLoaderOptions(): LoaderOptions =
        LoaderOptions().apply {
            maxAliasesForCollections = MAX_YAML_ALIASES
            nestingDepthLimit = MAX_YAML_NESTING_DEPTH
            codePointLimit = MAX_YAML_CODE_POINTS
        }

    fun createSafeYaml(): Yaml = Yaml(SafeConstructor(createLoaderOptions()))

    private fun createDumperYaml(): Yaml {
        val dumperOptions =
            DumperOptions().apply {
                defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
                indent = 4
                indicatorIndent = 2
                isPrettyFlow = true
                isAllowUnicode = true
                splitLines = false
                width = 4096
            }
        return Yaml(SafeConstructor(createLoaderOptions()), Representer(dumperOptions), dumperOptions)
    }

    internal fun isUnicodeLineBreak(ch: Char): Boolean = ch == '\u0085' || ch == '\u2028' || ch == '\u2029'

    private fun isDisallowedControlChar(ch: Char): Boolean =
        (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') ||
            ch == '\u007F' ||
            (ch in '\u0080'..'\u009F' && ch != '\u0085')

    fun sanitizeYaml(yamlContent: String): String {
        sanitizeCallCount.incrementAndGet()
        var needsNormalization = false
        for (i in 0 until yamlContent.length) {
            val ch = yamlContent[i]
            if (isUnicodeLineBreak(ch) || isDisallowedControlChar(ch)) {
                needsNormalization = true
                break
            }
        }
        if (!needsNormalization) return yamlContent
        val sb = StringBuilder(yamlContent.length)
        for (i in 0 until yamlContent.length) {
            val ch = yamlContent[i]
            when {
                isUnicodeLineBreak(ch) -> sb.append('\n')
                isDisallowedControlChar(ch) -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun validateYamlSyntax(yamlContent: String): String? {
        val sanitized = sanitizeYaml(yamlContent).trim()
        if (sanitized.isEmpty()) return "配置内容不能为空"
        return validateYamlEvents(sanitized)
    }

    fun validateYamlSectionSyntax(sectionYaml: String): String? {
        val trimmed = sanitizeYaml(sectionYaml).trim()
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

                    is MappingEndEvent, is SequenceEndEvent -> {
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

    fun dumpYamlSection(
        sectionKey: String,
        value: Any,
    ): String = createDumperYaml().dump(linkedMapOf(sectionKey to value)).trimEnd()

    fun dumpYamlMap(root: Map<String, Any?>): String = createDumperYaml().dump(root).trimEnd()

    fun stripLeadingYamlNodeProperties(text: String): String {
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

    fun isPlainDocumentMarker(
        trimmed: String,
        marker: String,
    ): Boolean {
        if (trimmed == marker) return true
        if (!trimmed.startsWith(marker) || trimmed.length <= marker.length) return false
        val next = trimmed[marker.length]
        if (next != ' ' && next != '\t') return false
        val trailing = trimmed.substring(marker.length).trim()
        return trailing.isEmpty() || trailing.startsWith("#")
    }

    internal fun isTopLevelDocumentEndMarker(line: String): Boolean {
        if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') return false
        return isPlainDocumentMarker(line.trim(), "...")
    }

    fun isFlowStyleRoot(yamlContent: String): Boolean = isFlowStyleRootSanitized(sanitizeYaml(yamlContent))

    internal fun isFlowStyleRootSanitized(sanitized: String): Boolean {
        for (line in sanitized.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("%")) continue
            val rest = stripLeadingYamlNodeProperties(trimmed)
            if (rest.isEmpty() || rest.startsWith("#")) continue
            return rest.startsWith("{")
        }
        return false
    }

    fun isBlockStyleTopLevelMapping(sanitizedYaml: String): Boolean {
        val sanitized = sanitizeYaml(sanitizedYaml)
        if (sanitized.isBlank() || isFlowStyleRootSanitized(sanitized)) return false
        return sanitized.lineSequence().any { extractTopLevelKey(it) != null }
    }

    fun extractTopLevelKey(line: String): String? = extractTopLevelKeyAndRest(line)?.first

    fun extractTopLevelKeyAndRest(line: String): Pair<String, String>? {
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
                val decoded =
                    runCatching { createSafeYaml().load<Any>(rawScalar)?.toString() }.getOrNull()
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

    fun extractTopLevelSection(
        yamlContent: String,
        sectionKey: String,
    ): String? {
        val sanitized = sanitizeYaml(yamlContent)
        return extractTopLevelSectionsSanitized(sanitized, setOf(sectionKey))[sectionKey]
    }

    internal fun extractTopLevelSectionsSanitized(
        sanitized: String,
        sectionKeys: Set<String>,
    ): Map<String, String> {
        if (sanitized.isBlank() || sectionKeys.isEmpty() || isFlowStyleRootSanitized(sanitized)) {
            return emptyMap()
        }

        topLevelScanCount.incrementAndGet()
        var currentKey: String? = null
        var currentSection: MutableList<String>? = null
        val latestSections = linkedMapOf<String, MutableList<String>>()

        for (line in sanitized.lineSequence()) {
            if (isTopLevelDocumentEndMarker(line)) {
                currentKey = null
                currentSection = null
                break
            }
            val key = extractTopLevelKey(line)
            if (key != null) {
                if (key in sectionKeys) {
                    currentKey = key
                    currentSection = mutableListOf(line)
                    latestSections[key] = currentSection
                } else {
                    currentKey = null
                    currentSection = null
                }
            } else if (currentKey != null) {
                currentSection?.add(line)
            }
        }

        val out = linkedMapOf<String, String>()
        for ((key, lines) in latestSections) {
            val text = lines.joinToString("\n").trimEnd()
            if (text.isNotBlank()) {
                out[key] = text
            }
        }
        return out
    }

    fun parseSingleSectionValue(
        sectionYaml: String,
        expectedKey: String,
    ): Any? {
        return try {
            sectionParseCount.incrementAndGet()
            val loaded = createSafeYaml().load<Any>(sectionYaml) as? Map<*, *> ?: return null
            val entry =
                loaded.entries.firstOrNull { it.key?.toString()?.equals(expectedKey, ignoreCase = true) == true }
                    ?: return null
            normalizeYamlValue(entry.value) ?: emptyMap<String, Any>()
        } catch (_: Exception) {
            null
        }
    }

    fun parseDefaultSectionMap(
        sectionYaml: String,
        sectionKey: String,
    ): Map<String, Any>? {
        val loaded = runCatching { createSafeYaml().load<Any>(sectionYaml) }.getOrNull()
        val root = normalizeYamlMap(loaded) ?: return null
        return normalizeYamlMap(root[sectionKey])
    }

    fun replaceTopLevelSection(
        yamlContent: String,
        sectionKey: String,
        renderedSection: String,
    ): String {
        val sanitized = sanitizeYaml(yamlContent)
        val sanitizedRendered = sanitizeYaml(renderedSection)
        return replaceTopLevelSectionSanitized(sanitized, sectionKey, sanitizedRendered)
    }

    internal fun replaceTopLevelSectionSanitized(
        sanitized: String,
        sectionKey: String,
        sanitizedRenderedSection: String,
    ): String = replaceTopLevelSectionsSanitized(sanitized, linkedMapOf(sectionKey to sanitizedRenderedSection))

    internal fun replaceTopLevelSectionsSanitized(
        sanitized: String,
        renderedSections: Map<String, String>,
    ): String {
        if (renderedSections.isEmpty()) return sanitized
        if (isFlowStyleRootSanitized(sanitized)) {
            val root = loadYamlMapFullDocumentSanitized(sanitized)?.toMutableMap() ?: return sanitized
            for ((sectionKey, sanitizedRendered) in renderedSections) {
                if (sanitizedRendered.isBlank()) {
                    root.remove(sectionKey)
                } else {
                    val parsedSection =
                        runCatching {
                            createSafeYaml().load<Any>(sanitizedRendered) as? Map<*, *>
                        }.getOrNull()
                    val sectionValue = parsedSection?.get(sectionKey)?.let { normalizeYamlValue(it) }
                    if (sectionValue != null) {
                        root[sectionKey] = sectionValue
                    }
                }
            }
            return dumpYamlMap(root)
        }

        topLevelScanCount.incrementAndGet()
        val result = mutableListOf<String>()
        val writtenKeys = hashSetOf<String>()
        var activeTargetKey: String? = null

        fun appendPendingSections() {
            for ((sectionKey, sanitizedRendered) in renderedSections) {
                if (sectionKey !in writtenKeys && sanitizedRendered.isNotBlank()) {
                    if (result.isNotEmpty() && result.last().isNotBlank()) {
                        result.add("")
                    }
                    sanitizedRendered.lineSequence().forEach { result.add(it) }
                    writtenKeys.add(sectionKey)
                }
            }
        }

        for (line in sanitized.lineSequence()) {
            if (isTopLevelDocumentEndMarker(line)) {
                activeTargetKey = null
                appendPendingSections()
                result.add(line)
                continue
            }

            val key = extractTopLevelKey(line)
            if (key != null && key in renderedSections) {
                activeTargetKey = key
                if (key !in writtenKeys) {
                    val sanitizedRendered = renderedSections.getValue(key)
                    if (sanitizedRendered.isNotBlank()) {
                        sanitizedRendered.lineSequence().forEach { result.add(it) }
                    }
                    writtenKeys.add(key)
                }
                continue
            }

            if (activeTargetKey != null) {
                if (key != null) {
                    activeTargetKey = null
                    result.add(line)
                }
                continue
            }

            result.add(line)
        }

        appendPendingSections()
        return result.joinToString("\n")
    }

    fun parseListSectionWithFallback(
        sanitizedYaml: String,
        sectionKey: String,
    ): List<*>? {
        val sanitized = sanitizeYaml(sanitizedYaml)
        return parseListSectionsWithFallbackSanitized(sanitized, setOf(sectionKey))[sectionKey]
    }

    internal fun parseListSectionsWithFallbackSanitized(
        sanitized: String,
        sectionKeys: Set<String>,
    ): Map<String, List<*>> {
        if (sanitized.isBlank() || sectionKeys.isEmpty()) return emptyMap()
        if (isFlowStyleRootSanitized(sanitized)) {
            val root = loadYamlMapFullDocumentSanitized(sanitized) ?: return emptyMap()
            val out = linkedMapOf<String, List<*>>()
            for (key in sectionKeys) {
                (root[key] as? List<*>)?.let { out[key] = it }
            }
            return out
        }

        val extracted = extractTopLevelSectionsSanitized(sanitized, sectionKeys)
        if (extracted.isEmpty()) return emptyMap()

        val result = linkedMapOf<String, List<*>>()
        var needsFullFallback = false
        for ((key, sectionText) in extracted) {
            val parsed =
                try {
                    sectionParseCount.incrementAndGet()
                    val loaded = createSafeYaml().load<Any>(sectionText) as? Map<*, *>
                    loaded?.get(key) as? List<*>
                } catch (_: Exception) {
                    null
                }
            if (parsed != null) {
                result[key] = parsed
            } else {
                needsFullFallback = true
            }
        }

        if (needsFullFallback) {
            val root = loadYamlMapFullDocumentSanitized(sanitized)
            if (root != null) {
                for (key in extracted.keys) {
                    if (key !in result) {
                        (root[key] as? List<*>)?.let { result[key] = it }
                    }
                }
            }
        }
        return result
    }

    fun loadYamlMapFullDocument(yamlContent: String): Map<String, Any>? = loadYamlMapFullDocumentSanitized(sanitizeYaml(yamlContent))

    internal fun loadYamlMapFullDocumentSanitized(sanitized: String): Map<String, Any>? =
        try {
            fullDocumentParseCount.incrementAndGet()
            val loaded = createSafeYaml().load<Any>(sanitized)
            normalizeYamlMap(loaded)
        } catch (_: Exception) {
            null
        }

    fun normalizeYamlMap(value: Any?): Map<String, Any>? {
        val map = value as? Map<*, *> ?: return null
        val out = linkedMapOf<String, Any>()
        for ((k, v) in map) {
            if (k != null && v != null) {
                normalizeYamlValue(v)?.let { out[k.toString()] = it }
            }
        }
        return out
    }

    fun normalizeYamlValue(value: Any?): Any? =
        when (value) {
            null -> null
            is Map<*, *> -> normalizeYamlMap(value)
            is List<*> -> value.mapNotNull { normalizeYamlValue(it) }
            is Date -> Instant.ofEpochMilli(value.time).toString()
            else -> value
        }
}
