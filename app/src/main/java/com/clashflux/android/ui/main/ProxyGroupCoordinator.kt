package com.clashflux.android.ui.main

import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyGroup
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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
    private val readFileText: (String) -> String,
) {
    private val _proxyGroups = MutableStateFlow<List<ProxyGroup>>(emptyList())
    val proxyGroups: StateFlow<List<ProxyGroup>> = _proxyGroups.asStateFlow()

    private val nodeHostPortMap = ConcurrentHashMap<String, Pair<String, Int>>()
    private val selectMutex = Mutex()
    private val groupSelectSeq = ConcurrentHashMap<String, AtomicLong>()
    private val groupSelectJobs = ConcurrentHashMap<String, Job>()
    private val pendingRollbackNow = ConcurrentHashMap<String, String>()

    private val delayCoordinator =
        ProxyDelayCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            serviceState = serviceState,
            delayEnv = delayEnv,
            feedbackEnv = feedbackEnv,
            proxyGroups = _proxyGroups,
            nodeHostPortMap = nodeHostPortMap,
        )

    fun resetForConfigChange() {
        cancelInFlightSelections()
        delayCoordinator.resetForConfigChange()
    }

    fun clearAll() {
        cancelInFlightSelections()
        delayCoordinator.resetForConfigChange()
        nodeHostPortMap.clear()
        _proxyGroups.value = emptyList()
    }

    fun scheduleWarmUpPrimaryGroupDelays() {
        delayCoordinator.scheduleWarmUpPrimaryGroupDelays()
    }

    suspend fun warmUpPrimaryGroupDelays() {
        delayCoordinator.warmUpPrimaryGroupDelays()
    }

    private fun cancelInFlightSelections() {
        groupSelectJobs.values.forEach { it.cancel() }
        groupSelectJobs.clear()
        pendingRollbackNow.clear()
    }

    fun selectNode(
        groupName: String,
        nodeName: String,
        activeProfileId: String?,
    ) {
        val currentGroups = _proxyGroups.value
        val targetGroup = currentGroups.find { it.name == groupName }
        if (targetGroup != null && !YamlProxyGroupParser.isManualSelectorType(targetGroup.type)) {
            scope.launch {
                feedbackEnv.showToast("「$groupName」为 ${targetGroup.type} 自动策略组，请点击右上角测速触发重选")
            }
            return
        }
        val previousNowSnapshot = targetGroup?.now
        if (previousNowSnapshot != null) {
            pendingRollbackNow.putIfAbsent(groupName, previousNowSnapshot)
        }
        _proxyGroups.update { groups ->
            groups.map { group ->
                if (group.name == groupName) group.copy(now = nodeName) else group
            }
        }
        val selectorKey = YamlProxyGroupParser.scopedSelectorKey(activeProfileId, groupName)
        val primaryName = YamlProxyGroupParser.selectPrimaryGroup(_proxyGroups.value)?.name
        val shouldSyncGlobal =
            groupName.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true) ||
                groupName == primaryName
        val epoch = delayCoordinator.currentEpoch()
        val groupSeq = groupSelectSeq.computeIfAbsent(groupName) { AtomicLong(0L) }.incrementAndGet()
        val previousJob = groupSelectJobs[groupName]
        val nextJob =
            scope.launch(ioDispatcher) {
                selectMutex.withLock {
                    if (groupSeq != groupSelectSeq[groupName]?.get() || epoch != delayCoordinator.currentEpoch()) {
                        return@withLock
                    }
                    val previousSavedChoice = proxyEnv.getSelectorChoice(selectorKey)
                    proxyEnv.putSelectorChoice(selectorKey, nodeName)
                    val nativeOk =
                        runSuspendCatching {
                            proxyEnv.patchNativeSelector(groupName, nodeName)
                        }.getOrDefault(false)
                    val switchedOk =
                        if (nativeOk) {
                            true
                        } else {
                            runSuspendCatching {
                                proxyEnv.selectControllerProxy(groupName, nodeName)
                            }.getOrDefault(false)
                        }
                    if (!switchedOk) {
                        if (groupSeq == groupSelectSeq[groupName]?.get() && epoch == delayCoordinator.currentEpoch()) {
                            val rollbackNow =
                                pendingRollbackNow.remove(groupName)
                                    ?: previousSavedChoice
                                    ?: previousNowSnapshot
                            val choiceToRestore = previousSavedChoice ?: rollbackNow
                            if (choiceToRestore != null) {
                                withContext(NonCancellable) {
                                    proxyEnv.putSelectorChoice(selectorKey, choiceToRestore)
                                }
                            }
                            if (rollbackNow != null) {
                                _proxyGroups.update { groups ->
                                    groups.map { group ->
                                        if (group.name == groupName) group.copy(now = rollbackNow) else group
                                    }
                                }
                            }
                            feedbackEnv.showToast("切换节点「$nodeName」失败，已恢复原节点")
                        }
                        return@withLock
                    }
                    pendingRollbackNow.remove(groupName)
                    if (shouldSyncGlobal) {
                        syncGlobalSelectorToCore()
                    }
                    if (epoch == delayCoordinator.currentEpoch() && groupSeq == groupSelectSeq[groupName]?.get()) {
                        syncSelectedGroupSnapshotFromCore(
                            groupName = groupName,
                            includeGlobal = shouldSyncGlobal,
                        )
                    }
                }
            }
        groupSelectJobs[groupName] = nextJob
        previousJob?.cancel()
        nextJob.invokeOnCompletion {
            groupSelectJobs.remove(groupName, nextJob)
        }
    }

    private suspend fun syncSelectedGroupSnapshotFromCore(
        groupName: String,
        includeGlobal: Boolean,
    ) {
        val currentSnapshot = _proxyGroups.value
        val hasExplicitGlobal =
            includeGlobal &&
                currentSnapshot.any {
                    it.name.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true)
                }
        val targetNames =
            buildList {
                add(groupName)
                if (hasExplicitGlobal && !groupName.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true)) {
                    val globalName =
                        currentSnapshot
                            .first {
                                it.name.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true)
                            }.name
                    add(globalName)
                }
            }
        val targetSnap = runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(groupName) }.getOrNull()
        if (targetSnap == null) {
            syncLiveProxyGroupsFromCore()
            return
        }
        val snapshots = linkedMapOf<String, YamlProxyGroupParser.BridgeGroupSnapshot?>(groupName to targetSnap)
        if (targetNames.size > 1) {
            val globalName = targetNames[1]
            val globalSnap = runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(globalName) }.getOrNull()
            if (globalSnap == null) {
                syncLiveProxyGroupsFromCore()
                return
            }
            snapshots[globalName] = globalSnap
        }
        _proxyGroups.update { currentGroups ->
            YamlProxyGroupParser.mergeBridgeSnapshots(currentGroups, targetNames, snapshots)
        }
    }

    fun testGroupDelay(groupName: String) {
        delayCoordinator.testGroupDelay(groupName)
    }

    fun testNodeDelay(
        groupName: String,
        nodeName: String,
    ) {
        delayCoordinator.testNodeDelay(groupName, nodeName)
    }

    suspend fun syncLiveProxyGroupsFromCore() {
        val liveProxies = runSuspendCatching { proxyEnv.queryLiveProxies() }.getOrNull()
        if (liveProxies != null && liveProxies.isNotEmpty()) {
            _proxyGroups.update { currentGroups ->
                YamlProxyGroupParser.mergeLiveProxies(currentGroups, liveProxies)
            }
            return
        }

        val currentSnapshot = _proxyGroups.value
        val fallbackNames =
            if (currentSnapshot.isNotEmpty()) {
                currentSnapshot.map { it.name }
            } else {
                runSuspendCatching { proxyEnv.queryNativeGroupNames() }.getOrDefault(emptyList())
            }
        if (fallbackNames.isEmpty()) return

        val snapshots =
            fallbackNames.associateWith { name ->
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
        val nativeOk =
            runSuspendCatching {
                proxyEnv.patchNativeSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, target)
            }.getOrDefault(false)
        if (nativeOk) return

        val controllerOk =
            runSuspendCatching {
                proxyEnv.selectControllerProxy(YamlProxyGroupParser.GLOBAL_GROUP_NAME, target)
            }.getOrDefault(false)
        if (!controllerOk) {
            val primaryName = YamlProxyGroupParser.selectPrimaryGroup(groups)?.name
            if (!primaryName.isNullOrBlank() && primaryName != target) {
                val primaryNativeOk =
                    runSuspendCatching {
                        proxyEnv.patchNativeSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, primaryName)
                    }.getOrDefault(false)
                if (!primaryNativeOk) {
                    runSuspendCatching {
                        proxyEnv.selectControllerProxy(YamlProxyGroupParser.GLOBAL_GROUP_NAME, primaryName)
                    }
                }
            }
        }
    }

    fun parseProxyGroupsFromYamlPath(
        filePath: String,
        profileId: String? = null,
        resolveProfileIdByPath: (String) -> String? = { null },
        resetDelayEpoch: Boolean = true,
    ) {
        try {
            if (!fileExists(filePath)) return
            val resolvedProfileId = profileId ?: resolveProfileIdByPath(filePath)
            val selectorReader: (String) -> String? = { groupName ->
                YamlProxyGroupParser.resolveSavedSelectorChoice(
                    profileId = resolvedProfileId,
                    groupName = groupName,
                    readPreference = proxyEnv::getSelectorChoice,
                )
            }
            val diskFile = File(filePath)
            val parsed =
                if (diskFile.isFile) {
                    YamlProxyGroupParser.parseFile(
                        file = diskFile,
                        readText = { readFileText(filePath) },
                        readSavedSelector = selectorReader,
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
