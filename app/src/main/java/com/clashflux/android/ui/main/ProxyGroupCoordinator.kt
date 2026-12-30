package com.clashflux.android.ui.main

import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyGroup
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 负责代理组解析、选择器同步、实时代理组状态合并以及延迟测速委派。
 */
internal class ProxyGroupCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    serviceState: StateFlow<ConnectionStatus>,
    private val proxyEnv: ProxyControlEnvironment,
    delayEnv: ProxyDelayEnvironment,
    private val feedbackEnv: UiFeedbackEnvironment,
    private val fileExists: (String) -> Boolean,
    private val readFileText: (String) -> String
) {
    private val _proxyGroups = MutableStateFlow<List<ProxyGroup>>(emptyList())
    val proxyGroups: StateFlow<List<ProxyGroup>> = _proxyGroups.asStateFlow()

    private val nodeHostPortMap = ConcurrentHashMap<String, Pair<String, Int>>()

    private val delayCoordinator = ProxyDelayCoordinator(
        scope = scope,
        ioDispatcher = ioDispatcher,
        serviceState = serviceState,
        delayEnv = delayEnv,
        feedbackEnv = feedbackEnv,
        queryLiveProxies = proxyEnv::queryLiveProxies,
        proxyGroups = _proxyGroups,
        nodeHostPortMap = nodeHostPortMap
    )

    fun resetForConfigChange() {
        delayCoordinator.resetForConfigChange()
    }

    fun clearAll() {
        delayCoordinator.resetForConfigChange()
        nodeHostPortMap.clear()
        _proxyGroups.value = emptyList()
    }

    suspend fun warmUpPrimaryGroupDelays() {
        delayCoordinator.warmUpPrimaryGroupDelays()
    }

    fun selectNode(groupName: String, nodeName: String, activeProfileId: String?) {
        val currentGroups = _proxyGroups.value
        val targetGroup = currentGroups.find { it.name == groupName }
        if (targetGroup != null && !YamlProxyGroupParser.isManualSelectorType(targetGroup.type)) {
            scope.launch {
                feedbackEnv.showToast("「$groupName」为 ${targetGroup.type} 自动策略组，请点击右上角测速触发重选")
            }
            return
        }
        proxyEnv.putSelectorChoice(YamlProxyGroupParser.scopedSelectorKey(activeProfileId, groupName), nodeName)
        _proxyGroups.update { groups ->
            groups.map { group ->
                if (group.name == groupName) group.copy(now = nodeName) else group
            }
        }
        val primaryName = YamlProxyGroupParser.selectPrimaryGroup(_proxyGroups.value)?.name
        val shouldSyncGlobal = groupName.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true) ||
            groupName == primaryName
        val epoch = delayCoordinator.currentEpoch()
        scope.launch(ioDispatcher) {
            runSuspendCatching { proxyEnv.patchNativeSelector(groupName, nodeName) }
            proxyEnv.selectControllerProxy(groupName, nodeName)
            if (shouldSyncGlobal) {
                syncGlobalSelectorToCore()
            }
            if (epoch == delayCoordinator.currentEpoch()) {
                syncLiveProxyGroupsFromCore()
            }
        }
    }

    fun testGroupDelay(groupName: String) {
        delayCoordinator.testGroupDelay(groupName, ::syncLiveProxyGroupsFromCore)
    }

    fun testNodeDelay(groupName: String, nodeName: String) {
        delayCoordinator.testNodeDelay(groupName, nodeName)
    }

    suspend fun syncLiveProxyGroupsFromCore() {
        val liveProxies = proxyEnv.queryLiveProxies()
        if (liveProxies != null && liveProxies.isNotEmpty()) {
            _proxyGroups.update { currentGroups ->
                YamlProxyGroupParser.mergeLiveProxies(currentGroups, liveProxies)
            }
            return
        }

        val currentSnapshot = _proxyGroups.value
        val fallbackNames = if (currentSnapshot.isNotEmpty()) {
            currentSnapshot.map { it.name }
        } else {
            proxyEnv.queryNativeGroupNames()
        }
        if (fallbackNames.isEmpty()) return

        val snapshots = fallbackNames.associateWith { name ->
            runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(name) }.getOrNull()
        }
        _proxyGroups.update { currentGroups ->
            YamlProxyGroupParser.mergeBridgeSnapshots(currentGroups, fallbackNames, snapshots)
        }
    }

    suspend fun syncSelectorsToCore() {
        _proxyGroups.value.forEach { group ->
            if (YamlProxyGroupParser.isManualSelectorType(group.type) && group.now.isNotEmpty()) {
                runSuspendCatching { proxyEnv.patchNativeSelector(group.name, group.now) }
            }
        }
        syncGlobalSelectorToCore()
    }

    suspend fun syncGlobalSelectorToCore() {
        val groups = _proxyGroups.value
        val target = YamlProxyGroupParser.resolveGlobalTarget(groups) ?: return
        val nativeOk = runSuspendCatching {
            proxyEnv.patchNativeSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, target)
        }.getOrDefault(false)
        val controllerOk = proxyEnv.selectControllerProxy(YamlProxyGroupParser.GLOBAL_GROUP_NAME, target)
        if (!nativeOk && !controllerOk) {
            val primaryName = YamlProxyGroupParser.selectPrimaryGroup(groups)?.name
            if (!primaryName.isNullOrBlank() && primaryName != target) {
                runSuspendCatching { proxyEnv.patchNativeSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, primaryName) }
                proxyEnv.selectControllerProxy(YamlProxyGroupParser.GLOBAL_GROUP_NAME, primaryName)
            }
        }
    }

    fun parseProxyGroupsFromYamlPath(
        filePath: String,
        profileId: String? = null,
        resolveProfileIdByPath: (String) -> String? = { null },
        resetDelayEpoch: Boolean = true
    ) {
        try {
            if (!fileExists(filePath)) return
            val resolvedProfileId = profileId ?: resolveProfileIdByPath(filePath)
            val selectorReader: (String) -> String? = { groupName ->
                val scopedKey = YamlProxyGroupParser.scopedSelectorKey(resolvedProfileId, groupName)
                proxyEnv.getSelectorChoice(scopedKey) ?: if (scopedKey != groupName) {
                    proxyEnv.getSelectorChoice(groupName)?.takeUnless {
                        it.equals("DIRECT", ignoreCase = true) || it.equals("REJECT", ignoreCase = true)
                    }
                } else {
                    null
                }
            }
            val diskFile = File(filePath)
            val parsed = if (diskFile.isFile) {
                YamlProxyGroupParser.parseFile(
                    file = diskFile,
                    readText = { readFileText(filePath) },
                    readSavedSelector = selectorReader
                )
            } else {
                YamlProxyGroupParser.parse(readFileText(filePath), readSavedSelector = selectorReader)
            }
            if (resetDelayEpoch) {
                delayCoordinator.resetForConfigChange()
            }
            nodeHostPortMap.clear()
            nodeHostPortMap.putAll(parsed.hostPortMap)
            _proxyGroups.value = parsed.groups
        } catch (_: Exception) {
            // Leave existing group snapshot intact if the file cannot be parsed
        }
    }
}
