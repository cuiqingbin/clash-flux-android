package com.clashflux.android.core

import android.content.Context
import java.io.File

/**
 * 已保存策略组选择器恢复组件：在内核加载配置后，统一通过 [MihomoCoreManager.patchSelector]
 * 恢复用户上次选择的手动策略组节点及 GLOBAL 目标。
 */
internal object VpnSelectorRestorer {

    fun applySavedSelectorsToCore(context: Context, profileId: String?, configFile: File) {
        try {
            val prefs = context.getSharedPreferences(ClashVpnService.PREFS_SELECTORS, Context.MODE_PRIVATE)
            restoreSavedSelectors(
                profileId = profileId,
                configFile = configFile,
                readText = { runCatching { configFile.readText() }.getOrDefault("") },
                readPreference = { key -> prefs.getString(key, null) },
                readAllPreferences = { prefs.all },
                patchSelector = { group, target -> MihomoCoreManager.patchSelector(group, target) }
            )
        } catch (_: Exception) {
        }
    }

    internal fun restoreSavedSelectors(
        profileId: String?,
        configFile: File,
        readText: () -> String = { runCatching { configFile.readText() }.getOrDefault("") },
        readPreference: (String) -> String?,
        readAllPreferences: () -> Map<String, *>,
        patchSelector: (group: String, target: String) -> Boolean = { group, target ->
            MihomoCoreManager.patchSelector(group, target)
        }
    ) {
        try {
            val parsed = YamlProxyGroupParser.parseFile(
                file = configFile,
                readText = readText
            ) { groupName ->
                val scopedKey = YamlProxyGroupParser.scopedSelectorKey(profileId, groupName)
                readPreference(scopedKey) ?: if (scopedKey != groupName) {
                    readPreference(groupName)?.takeUnless {
                        it.equals("DIRECT", ignoreCase = true) || it.equals("REJECT", ignoreCase = true)
                    }
                } else {
                    null
                }
            }

            if (parsed.groups.isNotEmpty()) {
                for (group in parsed.groups) {
                    if (YamlProxyGroupParser.isManualSelectorType(group.type) && group.now.isNotBlank()) {
                        runCatching { patchSelector(group.name, group.now) }
                    }
                }
                val globalTarget = YamlProxyGroupParser.resolveGlobalTarget(parsed.groups)
                if (!globalTarget.isNullOrBlank()) {
                    val patched = runCatching {
                        patchSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, globalTarget)
                    }.getOrDefault(false)
                    if (!patched) {
                        val primaryName = YamlProxyGroupParser.selectPrimaryGroup(parsed.groups)?.name
                        if (!primaryName.isNullOrBlank() && primaryName != globalTarget) {
                            runCatching {
                                patchSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, primaryName)
                            }
                        }
                    }
                }
                return
            }

            // Fallback for configs without parseable groups (e.g. proxy-providers-only YAML)
            for ((key, nodeNameObj) in readAllPreferences()) {
                val nodeName = nodeNameObj as? String ?: continue
                if (key.isNullOrBlank() || nodeName.isBlank()) continue
                val groupName = when {
                    !profileId.isNullOrBlank() && key.startsWith("profile:$profileId:") ->
                        key.removePrefix("profile:$profileId:")
                    !key.startsWith("profile:") -> key
                    else -> continue
                }
                runCatching { patchSelector(groupName, nodeName) }
            }
        } catch (_: Exception) {
        }
    }
}
