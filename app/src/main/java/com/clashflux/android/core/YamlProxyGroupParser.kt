package com.clashflux.android.core

import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * Pure-Kotlin helper that parses Clash YAML proxy groups and merges live REST / Bridge snapshots.
 */
object YamlProxyGroupParser {
    const val GLOBAL_GROUP_NAME = "GLOBAL"

    private val builtInDirectPolicies = BUILT_IN_POLICIES

    data class ParsedProxyConfig(
        val groups: List<ProxyGroup>,
        val hostPortMap: Map<String, Pair<String, Int>>,
    )

    internal data class FileFingerprint(
        val canonicalPath: String,
        val fileLength: Long,
        val lastModified: Long,
    )

    private data class CachedFileParse(
        val fingerprint: FileFingerprint,
        val parsed: ParsedProxyConfig,
    )

    @Volatile
    private var lastFileCache: CachedFileParse? = null

    internal fun clearCacheForTesting() {
        lastFileCache = null
    }

    /**
     * Parses [file] into [ParsedProxyConfig] while reusing the lightweight cached metadata from the
     * most recent file parse when `(canonicalPath, fileLength, lastModified)` is unchanged, overlaying
     * fresh [readSavedSelector] choices without re-reading or re-parsing the YAML file.
     */
    fun parseFile(
        file: File,
        readText: () -> String = { file.readText() },
        readSavedSelector: (groupName: String) -> String? = { null },
    ): ParsedProxyConfig {
        val fingerprint =
            FileFingerprint(
                canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath),
                fileLength = file.length(),
                lastModified = file.lastModified(),
            )
        val cached = lastFileCache
        if (cached != null && cached.fingerprint == fingerprint) {
            return applySavedSelectors(cached.parsed, readSavedSelector)
        }
        val baseParsed = parse(readText(), readSavedSelector = { null })
        lastFileCache = CachedFileParse(fingerprint = fingerprint, parsed = baseParsed)
        return applySavedSelectors(baseParsed, readSavedSelector)
    }

    fun applySavedSelectors(
        base: ParsedProxyConfig,
        readSavedSelector: (groupName: String) -> String?,
    ): ParsedProxyConfig {
        if (base.groups.isEmpty()) return base
        val updatedGroups =
            base.groups.map { group ->
                val savedNow = readSavedSelector(group.name)
                if (!savedNow.isNullOrBlank() && group.all.any { it.name == savedNow }) {
                    group.copy(now = savedNow)
                } else {
                    group
                }
            }
        return base.copy(groups = updatedGroups)
    }

    data class BridgeGroupSnapshot(
        val type: String,
        val now: String,
        val nodes: List<ProxyNode>,
        val delays: Map<String, Int>,
    )

    /**
     * Produces a profile-scoped SharedPreferences key for persisting selector choices without
     * leaking a group's choice (e.g. `DIRECT`) across unrelated profiles that share group names.
     */
    fun scopedSelectorKey(
        profileId: String?,
        groupName: String,
    ): String {
        val cleanProfileId = profileId?.trim().orEmpty()
        return if (cleanProfileId.isEmpty()) groupName else "profile:$cleanProfileId:$groupName"
    }

    /**
     * Resolves a saved selector choice by checking the profile-scoped key first and falling back
     * to the legacy unscoped group key while ignoring built-in `DIRECT`/`REJECT` values so they
     * never leak across profiles.
     */
    fun resolveSavedSelectorChoice(
        profileId: String?,
        groupName: String,
        readPreference: (String) -> String?,
    ): String? {
        val scopedKey = scopedSelectorKey(profileId, groupName)
        return readPreference(scopedKey) ?: if (scopedKey != groupName) {
            readPreference(groupName)?.takeUnless {
                it.equals("DIRECT", ignoreCase = true) || it.equals("REJECT", ignoreCase = true)
            }
        } else {
            null
        }
    }

    /**
     * Returns true when [groupType] represents a manual selector group, accepting both
     * YAML (`select`) and Mihomo live REST / JNI bridge (`Selector`) type names.
     */
    fun isManualSelectorType(groupType: String): Boolean {
        val normalized = groupType.trim().lowercase()
        return normalized == "select" || normalized == "selector"
    }

    /**
     * Picks the primary user-facing selector group consistently across UI display and delay warmup.
     */
    fun selectPrimaryGroup(groups: List<ProxyGroup>): ProxyGroup? =
        groups.find { it.name.contains("节点") }
            ?: groups.find { isManualSelectorType(it.type) && !it.name.equals(GLOBAL_GROUP_NAME, ignoreCase = true) }
            ?: groups.find { isManualSelectorType(it.type) }
            ?: groups.firstOrNull()

    /**
     * Resolves the target proxy/group that Mihomo's built-in `GLOBAL` selector should point to so
     * Global mode never stays stuck on Mihomo's default `DIRECT` entry.
     */
    fun resolveGlobalTarget(groups: List<ProxyGroup>): String? {
        val explicitGlobal = groups.find { it.name.equals(GLOBAL_GROUP_NAME, ignoreCase = true) }
        if (explicitGlobal != null && explicitGlobal.now.isNotBlank()) {
            return explicitGlobal.now
        }
        val primary = selectPrimaryGroup(groups) ?: return null
        val selectedNow = primary.now.trim()
        if (selectedNow.isNotEmpty() && selectedNow.uppercase() !in builtInDirectPolicies) {
            return selectedNow
        }
        val firstProxyCandidate =
            primary.all
                .firstOrNull { node ->
                    node.name.isNotBlank() && node.name.trim().uppercase() !in builtInDirectPolicies
                }?.name
        if (!firstProxyCandidate.isNullOrBlank()) {
            return firstProxyCandidate
        }
        return selectedNow.ifEmpty { primary.name.takeIf { it.isNotBlank() } }
    }

    fun parse(
        rawYaml: String,
        readSavedSelector: (groupName: String) -> String? = { null },
    ): ParsedProxyConfig {
        val text = ClashConfigEditor.sanitizeYaml(rawYaml)
        if (text.isBlank()) return ParsedProxyConfig(emptyList(), emptyMap())

        val sections =
            ClashConfigEditor.parseListSectionsWithFallbackSanitized(
                text,
                setOf("proxies", "proxy-groups"),
            )
        val rawProxies = sections["proxies"]
        val rawGroups = sections["proxy-groups"]

        val nodeTypeMap = mutableMapOf<String, String>()
        val hostPortMap = mutableMapOf<String, Pair<String, Int>>()

        rawProxies?.forEach { p ->
            val pMap = p as? Map<*, *> ?: return@forEach
            val pName = pMap["name"]?.toString() ?: return@forEach
            val pType = pMap["type"]?.toString() ?: "vless"
            nodeTypeMap[pName] = pType
            val server = pMap["server"]?.toString() ?: return@forEach
            val port =
                pMap["port"]?.toString()?.toIntOrNull()
                    ?: (pMap["port"] as? Number)?.toInt()
                    ?: return@forEach
            hostPortMap[pName] = server to port
        }

        if (nodeTypeMap.isEmpty()) {
            extractProxyFallbackFromText(text, nodeTypeMap, hostPortMap)
        }

        val parsedGroups = mutableListOf<ProxyGroup>()
        val groupTypeMap = mutableMapOf<String, String>()

        if (!rawGroups.isNullOrEmpty()) {
            rawGroups.forEach { item ->
                val groupMap = item as? Map<*, *> ?: return@forEach
                val gName = groupMap["name"]?.toString() ?: return@forEach
                groupTypeMap[gName] = groupMap["type"]?.toString() ?: "select"
            }
            rawGroups.forEach { item ->
                val groupMap = item as? Map<*, *> ?: return@forEach
                val name = groupMap["name"]?.toString() ?: return@forEach
                val type = groupMap["type"]?.toString() ?: "select"
                val proxiesList = (groupMap["proxies"] as? List<*>)?.mapNotNull { it?.toString() }.orEmpty()
                val savedNow = readSavedSelector(name)
                val preferredNow =
                    if (!savedNow.isNullOrBlank() && proxiesList.contains(savedNow)) {
                        savedNow
                    } else {
                        proxiesList.firstOrNull { nodeTypeMap.containsKey(it) }
                            ?: proxiesList.firstOrNull()
                            ?: ""
                    }
                parsedGroups.add(
                    ProxyGroup(
                        name = name,
                        type = type,
                        now = preferredNow,
                        all =
                            proxiesList.map { nodeName ->
                                val resolvedType =
                                    when {
                                        nodeTypeMap.containsKey(nodeName) -> nodeTypeMap[nodeName]!!
                                        groupTypeMap.containsKey(nodeName) -> groupTypeMap[nodeName]!!
                                        nodeName.equals("DIRECT", ignoreCase = true) -> "DIRECT"
                                        nodeName.equals("REJECT", ignoreCase = true) -> "REJECT"
                                        else -> type
                                    }
                                ProxyNode(name = nodeName, type = resolvedType)
                            },
                    ),
                )
            }
        }

        if (parsedGroups.isEmpty() && nodeTypeMap.isNotEmpty()) {
            val proxyNames = nodeTypeMap.keys.toList()
            parsedGroups.add(
                ProxyGroup(
                    name = "🚀 节点选择",
                    type = "select",
                    now = proxyNames.first(),
                    all =
                        proxyNames.map { ProxyNode(name = it, type = nodeTypeMap[it] ?: "vless") } +
                            ProxyNode(name = "DIRECT", type = "DIRECT"),
                ),
            )
        }

        return ParsedProxyConfig(groups = parsedGroups, hostPortMap = hostPortMap)
    }

    fun mergeLiveProxies(
        currentGroups: List<ProxyGroup>,
        liveProxies: Map<String, MihomoControllerClient.LiveProxyInfo>,
    ): List<ProxyGroup> {
        if (liveProxies.isEmpty()) return currentGroups

        val baseGroups =
            if (currentGroups.isNotEmpty()) {
                currentGroups
            } else {
                val discovered =
                    liveProxies.values.filter {
                        it.all.isNotEmpty() && !it.name.equals("GLOBAL", ignoreCase = true)
                    }
                val candidates =
                    discovered.ifEmpty {
                        liveProxies.values.filter { it.all.isNotEmpty() }
                    }
                candidates.map { info ->
                    ProxyGroup(
                        name = info.name,
                        type = info.type.ifBlank { "select" },
                        now = info.now,
                        all = emptyList(),
                    )
                }
            }

        return baseGroups.map { group ->
            val live = liveProxies[group.name] ?: return@map group
            val existingByName = group.all.associateBy { it.name }
            val candidateNames = if (live.all.isNotEmpty()) live.all else group.all.map { it.name }
            val nextType = live.type.ifBlank { group.type }
            val nextNodes =
                candidateNames.map { nodeName ->
                    val existing = existingByName[nodeName]
                    val liveNode = liveProxies[nodeName]
                    ProxyNode(
                        name = nodeName,
                        type = liveNode?.type?.takeIf { it.isNotBlank() } ?: existing?.type ?: nextType,
                        delay = liveNode?.delay?.takeIf { it > 0 } ?: existing?.delay,
                        isTesting = existing?.isTesting ?: false,
                    )
                }
            group.copy(
                type = nextType,
                now = live.now.ifBlank { group.now },
                all = nextNodes,
            )
        }
    }

    fun parseBridgeGroupSnapshot(groupInfoJson: String): BridgeGroupSnapshot? {
        if (groupInfoJson.isBlank()) return null
        return try {
            val groupJson = Json.parseToJsonElement(groupInfoJson).jsonObject
            val groupType = (groupJson["type"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "select"
            val now = (groupJson["now"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val delays = linkedMapOf<String, Int>()
            val nodesByName = linkedMapOf<String, ProxyNode>()

            (groupJson["proxies"] as? JsonArray)?.forEach { elem ->
                val item = elem as? JsonObject ?: return@forEach
                val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (name.isEmpty()) return@forEach
                val d = (item["delay"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..65534 }
                if (d != null) delays[name] = d
                val itemType = (item["type"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: groupType
                nodesByName[name] = ProxyNode(name = name, type = itemType, delay = d)
            }

            (groupJson["all"] as? JsonArray)?.forEach { elem ->
                val item = elem as? JsonObject
                if (item == null) {
                    val rawName = (elem as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (rawName.isNotEmpty() && !nodesByName.containsKey(rawName)) {
                        nodesByName[rawName] = ProxyNode(name = rawName, type = groupType)
                    }
                    return@forEach
                }
                val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (name.isEmpty()) return@forEach
                val history = item["history"] as? JsonArray
                val lastHistory = history?.lastOrNull() as? JsonObject
                val histDelay = (lastHistory?.get("delay") as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..65534 }
                if (histDelay != null) delays[name] = histDelay
                val prev = nodesByName[name]
                val itemType =
                    (item["type"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: prev?.type
                        ?: groupType
                nodesByName[name] =
                    ProxyNode(
                        name = name,
                        type = itemType,
                        delay = histDelay ?: prev?.delay,
                    )
            }

            BridgeGroupSnapshot(
                type = groupType,
                now = now,
                nodes = nodesByName.values.toList(),
                delays = delays,
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun mergeBridgeSnapshots(
        currentGroups: List<ProxyGroup>,
        groupNames: List<String>,
        snapshots: Map<String, BridgeGroupSnapshot?>,
    ): List<ProxyGroup> {
        val baseGroups =
            currentGroups.ifEmpty {
                groupNames.mapNotNull { name ->
                    val snap = snapshots[name] ?: return@mapNotNull null
                    ProxyGroup(name = name, type = snap.type, now = snap.now, all = snap.nodes)
                }
            }
        return baseGroups.map { group ->
            val snap = snapshots[group.name] ?: return@map group
            val existingByName = group.all.associateBy { it.name }
            val nextNodes =
                if (snap.nodes.isNotEmpty()) {
                    snap.nodes.map { n ->
                        val existing = existingByName[n.name]
                        n.copy(
                            delay = n.delay ?: existing?.delay,
                            isTesting = existing?.isTesting ?: false,
                        )
                    }
                } else {
                    group.all
                }
            group.copy(
                type = snap.type.ifBlank { group.type },
                now = snap.now.ifBlank { group.now },
                all = nextNodes,
            )
        }
    }

    fun parseGroupNamesJson(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            Json.parseToJsonElement(rawJson).jsonArray.mapNotNull { elem ->
                (elem as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    private fun extractProxyFallbackFromText(
        text: String,
        nodeTypeMap: MutableMap<String, String>,
        hostPortMap: MutableMap<String, Pair<String, Int>>,
    ) {
        var inProxiesSection = false
        var currentName: String? = null
        var currentType: String? = null
        var currentServer: String? = null
        var currentPort: Int? = null

        fun flush() {
            val n = currentName
            if (!n.isNullOrEmpty()) {
                nodeTypeMap[n] = currentType ?: "vless"
                val s = currentServer
                val p = currentPort
                if (!s.isNullOrEmpty() && p != null) {
                    hostPortMap[n] = s to p
                }
            }
            currentName = null
            currentType = null
            currentServer = null
            currentPort = null
        }

        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("proxies:")) {
                inProxiesSection = true
                continue
            }
            if (inProxiesSection) {
                if (!line.startsWith(" ") && !line.startsWith("\t") && line.contains(":") && !trimmed.startsWith("-")) {
                    flush()
                    inProxiesSection = false
                    continue
                }
                if (trimmed.startsWith("- name:") || (trimmed.startsWith("-") && trimmed.contains("name:"))) {
                    flush()
                    currentName =
                        trimmed
                            .substringAfter("name:")
                            .substringBefore(",")
                            .substringBefore("}")
                            .trim()
                            .trim('"', '\'')
                } else if (trimmed.startsWith("type:")) {
                    currentType = trimmed.substringAfter("type:").trim().trim('"', '\'')
                } else if (trimmed.startsWith("server:")) {
                    currentServer = trimmed.substringAfter("server:").trim().trim('"', '\'')
                } else if (trimmed.startsWith("port:")) {
                    currentPort =
                        trimmed
                            .substringAfter("port:")
                            .trim()
                            .trim('"', '\'')
                            .toIntOrNull()
                }
            }
        }
        flush()
    }
}
