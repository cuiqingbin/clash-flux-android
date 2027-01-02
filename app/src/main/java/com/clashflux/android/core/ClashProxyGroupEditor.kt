package com.clashflux.android.core

/**
 * 负责可用策略提取、`proxies:` 读写以及节点增删改后的 `proxy-groups:` 引用协调。
 */
internal object ClashProxyGroupEditor {
    private val builtInPolicies = BUILT_IN_POLICIES

    fun extractAvailablePolicies(yamlContent: String): List<String> {
        val policies = linkedSetOf("DIRECT", "REJECT")
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)

        val sections =
            YamlDocumentCodec.parseListSectionsWithFallbackSanitized(
                sanitized,
                setOf("proxy-groups", "proxies"),
            )
        val groupsList = sections["proxy-groups"]
        val proxiesList = sections["proxies"]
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

        // 不完整 YAML 的回退行扫描
        var currentSection = ""
        for (line in sanitized.lineSequence()) {
            val key = YamlDocumentCodec.extractTopLevelKey(line)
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

    fun extractProxies(yamlContent: String): List<Map<String, Any>> {
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)
        val rawProxies =
            YamlDocumentCodec.parseListSectionsWithFallbackSanitized(
                sanitized,
                setOf("proxies"),
            )["proxies"] ?: return emptyList()
        return rawProxies.mapNotNull { entry ->
            YamlDocumentCodec.normalizeYamlMap(entry)
        }
    }

    fun saveProxiesWithSections(
        yamlContent: String,
        newProxies: List<Map<String, Any>>,
    ): Pair<String, List<String>> {
        val sanitized = YamlDocumentCodec.sanitizeYaml(yamlContent)
        val existingSections =
            YamlDocumentCodec.parseListSectionsWithFallbackSanitized(
                sanitized,
                setOf("proxies", "proxy-groups"),
            )
        val oldProxies =
            existingSections["proxies"]
                ?.mapNotNull { YamlDocumentCodec.normalizeYamlMap(it) }
                .orEmpty()
        val cleanedProxies = newProxies.mapNotNull { YamlDocumentCodec.normalizeYamlMap(it) }

        val proxiesSection = YamlDocumentCodec.dumpYamlSection("proxies", cleanedProxies)
        val groupsSection =
            reconcileProxyGroupsSection(
                rawGroups = existingSections["proxy-groups"],
                oldProxies = oldProxies,
                newProxies = cleanedProxies,
            )

        val replacements = linkedMapOf("proxies" to proxiesSection)
        if (groupsSection != null) {
            replacements["proxy-groups"] = groupsSection
        }
        val finalYaml = YamlDocumentCodec.replaceTopLevelSectionsSanitized(sanitized, replacements)
        val renderedSections =
            if (groupsSection != null) {
                listOf(proxiesSection, groupsSection)
            } else {
                listOf(proxiesSection)
            }
        return finalYaml to renderedSections
    }

    fun saveProxies(
        yamlContent: String,
        newProxies: List<Map<String, Any>>,
    ): String = saveProxiesWithSections(yamlContent, newProxies).first

    private fun reconcileProxyGroupsSection(
        rawGroups: List<*>?,
        oldProxies: List<Map<String, Any>>,
        newProxies: List<Map<String, Any>>,
    ): String? {
        if (rawGroups == null) return null
        val oldNames = oldProxies.mapNotNull { it["name"]?.toString()?.takeIf { n -> n.isNotBlank() } }
        val newNames = newProxies.mapNotNull { it["name"]?.toString()?.takeIf { n -> n.isNotBlank() } }
        if (oldNames == newNames) return null

        val oldSet = oldNames.toSet()
        val newSet = newNames.toSet()

        // 列表长度一致且仅对应位置名称变更时，按位置配对重命名（排除新名已存在于旧列表的删旧加新场景）
        val renameMap = mutableMapOf<String, String>()
        if (oldNames.size == newNames.size) {
            for (i in oldNames.indices) {
                if (oldNames[i] != newNames[i] && oldNames[i] !in newSet && newNames[i] !in oldSet) {
                    renameMap[oldNames[i]] = newNames[i]
                }
            }
        }

        val removedNames = oldSet - newSet - renameMap.keys
        val addedNames = newNames.filter { it !in oldSet && it !in renameMap.values }
        if (renameMap.isEmpty() && removedNames.isEmpty() && addedNames.isEmpty()) return null

        val normalizedGroups = rawGroups.mapNotNull { YamlDocumentCodec.normalizeYamlMap(it)?.toMutableMap() }
        if (normalizedGroups.isEmpty()) return null

        val groupNames = normalizedGroups.mapNotNull { it["name"]?.toString() }.toSet()
        var anyModified = false

        for (group in normalizedGroups) {
            val currentList =
                (group["proxies"] as? List<*>)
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

                    else -> {
                        nextList.add(entry)
                    }
                }
            }

            if (addedNames.isNotEmpty() && hadProxyNodes) {
                val ordered = nextList.toList()
                var trailingBuiltInStart = ordered.size
                while (trailingBuiltInStart > 0 && ordered[trailingBuiltInStart - 1] in builtInPolicies) {
                    trailingBuiltInStart--
                }
                // 仅将新节点插入尾部连续内置策略之前，保留首部或中间位置的内置策略；
                // 若原有节点已全部删除导致仅剩内置策略，则根据原首项是否为内置策略决定追加在其后或插在其前。
                val insertIndex =
                    if (trailingBuiltInStart == 0 && ordered.isNotEmpty() && currentList.firstOrNull() in builtInPolicies) {
                        ordered.size
                    } else {
                        trailingBuiltInStart
                    }
                nextList.clear()
                for (i in 0 until insertIndex) {
                    nextList.add(ordered[i])
                }
                nextList.addAll(addedNames)
                for (i in insertIndex until ordered.size) {
                    nextList.add(ordered[i])
                }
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

        if (!anyModified) return null
        return YamlDocumentCodec.dumpYamlSection("proxy-groups", normalizedGroups)
    }
}
