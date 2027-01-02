package com.clashflux.android.core

import java.util.Locale

/**
 * 负责移动端运行时配置的单趟顶层 YAML 文档扫描与分段切片：
 * 在单次线性扫描中同时校验快速路径安全性（拒绝多文档、流式根节点、复杂键、重复特殊段等）并输出顶层段列表。
 */
internal object MobileRuntimeDocumentScanner {
    internal data class ScannedDocument(
        val leadingLines: List<String>,
        val sections: List<YamlDocumentCodec.TopLevelSection>,
        val trailingLines: List<String>,
        val rulesSectionCount: Int,
    )

    private val specialRuntimeSections =
        setOf(
            "dns",
            "sniffer",
            "proxy-providers",
            "rule-providers",
            "proxy-groups",
        )

    private fun isZeroIndentSequenceItem(line: String): Boolean =
        line.isNotEmpty() &&
            line[0] == '-' &&
            (line.length == 1 || line[1] == ' ' || line[1] == '\t')

    fun scanAndSliceSanitizedDocument(sanitized: String): ScannedDocument? {
        val leadingLines = mutableListOf<String>()
        val trailingLines = mutableListOf<String>()
        val sections = mutableListOf<YamlDocumentCodec.TopLevelSection>()
        var currentKey: String? = null
        var currentLines = mutableListOf<String>()
        var inTrailing = false
        var rulesSectionCount = 0

        val ok =
            scanSanitizedDocument(
                sanitized = sanitized,
                onNonKeyLine = { line ->
                    when {
                        inTrailing -> trailingLines.add(line)
                        currentKey == null -> leadingLines.add(line)
                        else -> currentLines.add(line)
                    }
                },
                onDocumentEnd = { line ->
                    val activeKey = currentKey
                    if (activeKey != null) {
                        sections.add(YamlDocumentCodec.TopLevelSection(activeKey, currentLines))
                        currentKey = null
                        currentLines = mutableListOf()
                    }
                    inTrailing = true
                    trailingLines.add(line)
                },
                onTopLevelKey = { key, line ->
                    val activeKey = currentKey
                    if (activeKey != null) {
                        sections.add(YamlDocumentCodec.TopLevelSection(activeKey, currentLines))
                    }
                    currentKey = key
                    if (key == "rules") rulesSectionCount++
                    currentLines = mutableListOf(line)
                },
            )
        if (!ok) return null
        val activeKey = currentKey
        if (activeKey != null) {
            sections.add(YamlDocumentCodec.TopLevelSection(activeKey, currentLines))
        }
        return ScannedDocument(
            leadingLines = leadingLines,
            sections = sections,
            trailingLines = trailingLines,
            rulesSectionCount = rulesSectionCount,
        )
    }

    fun needsFullAstRewrite(yamlContent: String): Boolean {
        for (i in 0 until yamlContent.length) {
            if (YamlDocumentCodec.isUnicodeLineBreak(yamlContent[i])) {
                return true
            }
        }
        return !scanSanitizedDocument(
            sanitized = yamlContent,
            onNonKeyLine = {},
            onDocumentEnd = {},
            onTopLevelKey = { _, _ -> },
        )
    }

    private inline fun scanSanitizedDocument(
        sanitized: String,
        onNonKeyLine: (String) -> Unit,
        onDocumentEnd: (String) -> Unit,
        onTopLevelKey: (String, String) -> Unit,
    ): Boolean {
        val seenSpecial = hashSetOf<String>()
        var checkedRootStyle = false
        var seenDocStart = false
        var seenDocEnd = false
        var seenContent = false
        var allowZeroIndentSequence = false
        for (line in sanitized.lineSequence()) {
            if (line.isEmpty()) {
                onNonKeyLine(line)
                continue
            }
            // 根节点样式已确认后直接短路缩进行，避免对大规则集逐行分配 line.trim() 临时字符串
            if (checkedRootStyle && (line[0] == ' ' || line[0] == '\t')) {
                onNonKeyLine(line)
                continue
            }

            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                onNonKeyLine(line)
                continue
            }

            if (!checkedRootStyle && !trimmed.startsWith("%")) {
                val rest = YamlDocumentCodec.stripLeadingYamlNodeProperties(trimmed)
                if (rest.isNotEmpty() && !rest.startsWith("#")) {
                    checkedRootStyle = true
                    if (rest.startsWith("{")) return false
                }
            }

            if (line[0] == ' ' || line[0] == '\t') {
                onNonKeyLine(line)
                continue
            }

            // 文档结束标记 `...` 之后若仍有内容，属于多文档流，强制走全量 AST 校验
            if (seenDocEnd) return false

            // 处理文档起始/结束标记：非首行 `---` 或带后缀属性的 `---` 一律回退全量 AST
            if (trimmed.startsWith("---")) {
                if (!YamlDocumentCodec.isPlainDocumentMarker(trimmed, "---")) return false
                if (seenContent || seenDocStart) return false
                seenDocStart = true
                allowZeroIndentSequence = false
                onNonKeyLine(line)
                continue
            }
            if (YamlDocumentCodec.isPlainDocumentMarker(trimmed, "...")) {
                seenDocEnd = true
                allowZeroIndentSequence = false
                onDocumentEnd(line)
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
                return false
            }

            // 顶层映射键（无内联值或仅含注释）之后的合法零缩进 YAML 序列项允许留在快速路径
            if (isZeroIndentSequenceItem(line)) {
                if (!allowZeroIndentSequence) return false
                seenContent = true
                onNonKeyLine(line)
                continue
            }

            seenContent = true
            // 未知顶层语法行（无法解析出顶层键）强制回退全量 AST，防止快速路径静默透传
            val (key, rest) = YamlDocumentCodec.extractTopLevelKeyAndRest(line) ?: return false
            if (key == "<<") return false
            allowZeroIndentSequence = rest.isEmpty() || rest.startsWith("#")
            val lower = key.lowercase(Locale.ROOT)
            if (lower in specialRuntimeSections && !seenSpecial.add(lower)) {
                return false
            }
            onTopLevelKey(key, line)
        }
        return true
    }
}
