package com.clashflux.android.ui.main

import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyGroup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    private val groupSelectMutexes = ConcurrentHashMap<String, Mutex>()
    private val globalSyncMutex = Mutex()
    private val globalSyncSeq = AtomicLong(0L)
    private val groupSelectSeq = ConcurrentHashMap<String, AtomicLong>()
    private val groupSelectJobs = ConcurrentHashMap<String, Job>()
    private val pendingRollbackNow = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastSyncedLiveGlobalNow: String? = null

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
        lastSyncedLiveGlobalNow = null
        delayCoordinator.resetForConfigChange()
    }

    fun clearAll() {
        cancelInFlightSelections()
        lastSyncedLiveGlobalNow = null
        delayCoordinator.resetForConfigChange()
        groupSelectMutexes.clear()
        nodeHostPortMap.clear()
        _proxyGroups.value = emptyList()
    }

    fun scheduleWarmUpPrimaryGroupDelays() {
        delayCoordinator.scheduleWarmUpPrimaryGroupDelays()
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
                val groupMutex = groupSelectMutexes.computeIfAbsent(groupName) { Mutex() }
                var failureToastMessage: String? = null
                val switchedOk =
                    groupMutex.withLock {
                        if (groupSeq != groupSelectSeq[groupName]?.get() || epoch != delayCoordinator.currentEpoch()) {
                            return@withLock false
                        }
                        val previousSavedChoice = proxyEnv.getSelectorChoice(selectorKey)
                        proxyEnv.putSelectorChoice(selectorKey, nodeName)
                        val nativeOk =
                            runSuspendCatching {
                                proxyEnv.patchNativeSelector(groupName, nodeName)
                            }.getOrDefault(false)
                        val ok =
                            if (nativeOk) {
                                true
                            } else {
                                runSuspendCatching {
                                    proxyEnv.selectControllerProxy(groupName, nodeName)
                                }.getOrDefault(false)
                            }
                        if (!ok) {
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
                                failureToastMessage = "切换节点「$nodeName」失败，已恢复原节点"
                            }
                            return@withLock false
                        }
                        pendingRollbackNow.remove(groupName)
                        true
                    }
                if (!switchedOk) {
                    failureToastMessage?.let { feedbackEnv.showToast(it) }
                    return@launch
                }
                if (shouldSyncGlobal) {
                    val syncSeq = globalSyncSeq.incrementAndGet()
                    syncGlobalSelectorToCore(
                        expectedEpoch = epoch,
                        expectedGlobalSeq = syncSeq,
                    )
                }
                if (epoch == delayCoordinator.currentEpoch() && groupSeq == groupSelectSeq[groupName]?.get()) {
                    syncSelectedGroupSnapshotFromCore(
                        groupName = groupName,
                        includeGlobal = shouldSyncGlobal,
                        expectedEpoch = epoch,
                        expectedGroupSeq = groupSeq,
                    )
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
        expectedEpoch: Long,
        expectedGroupSeq: Long,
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
        val snapshots = linkedMapOf<String, YamlProxyGroupParser.BridgeGroupSnapshot?>()
        if (targetNames.size == 1) {
            val targetSnap = runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(groupName) }.getOrNull()
            if (targetSnap == null) {
                if (expectedEpoch == delayCoordinator.currentEpoch() && expectedGroupSeq == groupSelectSeq[groupName]?.get()) {
                    syncLiveProxyGroupsFromCore(expectedEpoch = expectedEpoch, syncingGroupName = groupName)
                }
                return
            }
            snapshots[groupName] = targetSnap
        } else {
            val globalName = targetNames[1]
            // 并发查询目标组与 GLOBAL 组快照，任一缺失时回退至全量同步
            val (targetSnap, globalSnap) =
                coroutineScope {
                    val targetDeferred =
                        async(ioDispatcher) {
                            runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(groupName) }.getOrNull()
                        }
                    val globalDeferred =
                        async(ioDispatcher) {
                            runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(globalName) }.getOrNull()
                        }
                    targetDeferred.await() to globalDeferred.await()
                }
            if (targetSnap == null || globalSnap == null) {
                if (expectedEpoch == delayCoordinator.currentEpoch() && expectedGroupSeq == groupSelectSeq[groupName]?.get()) {
                    syncLiveProxyGroupsFromCore(expectedEpoch = expectedEpoch, syncingGroupName = groupName)
                }
                return
            }
            snapshots[groupName] = targetSnap
            snapshots[globalName] = globalSnap
        }
        if (expectedEpoch != delayCoordinator.currentEpoch() || expectedGroupSeq != groupSelectSeq[groupName]?.get()) {
            return
        }
        _proxyGroups.update { currentGroups ->
            if (expectedEpoch != delayCoordinator.currentEpoch() || expectedGroupSeq != groupSelectSeq[groupName]?.get()) {
                return@update currentGroups
            }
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

    suspend fun syncLiveProxyGroupsFromCore(
        expectedEpoch: Long? = null,
        syncingGroupName: String? = null,
    ) {
        val syncEpoch = expectedEpoch ?: delayCoordinator.currentEpoch()
        val liveProxies = runSuspendCatching { proxyEnv.queryLiveProxies() }.getOrNull()
        if (liveProxies != null && liveProxies.isNotEmpty()) {
            if (syncEpoch != delayCoordinator.currentEpoch()) return
            val liveGlobalNow =
                liveProxies.entries
                    .firstOrNull { it.key.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true) }
                    ?.value
                    ?.now
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            lastSyncedLiveGlobalNow = liveGlobalNow
            _proxyGroups.update { currentGroups ->
                if (syncEpoch != delayCoordinator.currentEpoch()) return@update currentGroups
                val merged = YamlProxyGroupParser.mergeLiveProxies(currentGroups, liveProxies)
                preserveInFlightSelections(currentGroups, merged, syncingGroupName)
            }
            return
        }

        val currentSnapshot = _proxyGroups.value
        val fallbackNames =
            (
                if (currentSnapshot.isNotEmpty()) {
                    currentSnapshot.map { it.name }
                } else {
                    runSuspendCatching { proxyEnv.queryNativeGroupNames() }.getOrDefault(emptyList())
                }
            ).distinct()
        if (fallbackNames.isEmpty()) {
            if (syncEpoch == delayCoordinator.currentEpoch()) {
                lastSyncedLiveGlobalNow = null
            }
            return
        }

        val snapshots: Map<String, YamlProxyGroupParser.BridgeGroupSnapshot?> =
            if (fallbackNames.size <= 1) {
                fallbackNames.associateWith { name ->
                    runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(name) }.getOrNull()
                }
            } else {
                val semaphore = Semaphore(NATIVE_SNAPSHOT_CONCURRENCY)
                val orderedPairs =
                    coroutineScope {
                        fallbackNames
                            .map { name ->
                                async(ioDispatcher) {
                                    semaphore.withPermit {
                                        name to runSuspendCatching { proxyEnv.queryNativeGroupSnapshot(name) }.getOrNull()
                                    }
                                }
                            }.awaitAll()
                    }
                LinkedHashMap<String, YamlProxyGroupParser.BridgeGroupSnapshot?>(orderedPairs.size).apply {
                    orderedPairs.forEach { (name, snap) -> put(name, snap) }
                }
            }
        if (syncEpoch != delayCoordinator.currentEpoch()) return
        val bridgeGlobalNow =
            snapshots.entries
                .firstOrNull { it.key.equals(YamlProxyGroupParser.GLOBAL_GROUP_NAME, ignoreCase = true) }
                ?.value
                ?.now
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        lastSyncedLiveGlobalNow = bridgeGlobalNow
        _proxyGroups.update { currentGroups ->
            if (syncEpoch != delayCoordinator.currentEpoch()) return@update currentGroups
            val merged = YamlProxyGroupParser.mergeBridgeSnapshots(currentGroups, fallbackNames, snapshots)
            preserveInFlightSelections(currentGroups, merged, syncingGroupName)
        }
    }

    private fun preserveInFlightSelections(
        currentGroups: List<ProxyGroup>,
        mergedGroups: List<ProxyGroup>,
        syncingGroupName: String?,
    ): List<ProxyGroup> {
        if (pendingRollbackNow.isEmpty() && groupSelectJobs.isEmpty()) return mergedGroups
        val currentByName = currentGroups.associateBy { it.name }
        return mergedGroups.map { merged ->
            val hasInFlightSelection =
                pendingRollbackNow.containsKey(merged.name) ||
                    (merged.name != syncingGroupName && groupSelectJobs[merged.name]?.isActive == true)
            if (!hasInFlightSelection) {
                merged
            } else {
                val optimisticNow = currentByName[merged.name]?.now
                if (!optimisticNow.isNullOrEmpty() && optimisticNow != merged.now) {
                    merged.copy(now = optimisticNow)
                } else {
                    merged
                }
            }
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

    suspend fun syncGlobalSelectorToCoreIfNeeded() {
        val expectedTarget = YamlProxyGroupParser.resolveGlobalTarget(_proxyGroups.value) ?: return
        val currentGlobalNow = lastSyncedLiveGlobalNow
        if (currentGlobalNow != null && currentGlobalNow == expectedTarget) {
            return
        }
        syncGlobalSelectorToCore()
    }

    suspend fun syncGlobalSelectorToCore(
        expectedEpoch: Long? = null,
        expectedGlobalSeq: Long? = null,
    ) {
        val targetSeq = expectedGlobalSeq ?: globalSyncSeq.incrementAndGet()
        globalSyncMutex.withLock {
            if (expectedEpoch != null && expectedEpoch != delayCoordinator.currentEpoch()) {
                return@withLock
            }
            if (targetSeq != globalSyncSeq.get()) {
                return@withLock
            }
            val groups = _proxyGroups.value
            val target = YamlProxyGroupParser.resolveGlobalTarget(groups) ?: return@withLock
            val nativeOk =
                runSuspendCatching {
                    proxyEnv.patchNativeSelector(YamlProxyGroupParser.GLOBAL_GROUP_NAME, target)
                }.getOrDefault(false)
            if (nativeOk) return@withLock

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
    }

    fun parseProxyGroupsFromYamlPath(
        filePath: String,
        profileId: String? = null,
        resolveProfileIdByPath: (String) -> String? = { null },
        resetDelayEpoch: Boolean = true,
    ) {
        val parsed =
            preparseProxyGroups(
                filePath = filePath,
                profileId = profileId,
                resolveProfileIdByPath = resolveProfileIdByPath,
            ) ?: return
        commitParsedProxyGroups(parsed, resetDelayEpoch = resetDelayEpoch)
    }

    fun parseProxyGroupsFromYamlText(
        yamlText: String,
        profileId: String? = null,
        resetDelayEpoch: Boolean = true,
    ) {
        val parsed =
            preparseProxyGroupsFromText(
                yamlText = yamlText,
                profileId = profileId,
            ) ?: return
        commitParsedProxyGroups(parsed, resetDelayEpoch = resetDelayEpoch)
    }

    /**
     * 预解析配置文件策略组而不修改当前内存状态；提供 [preloadedYaml] 时直接复用内存文本，避免二次读盘。
     */
    internal fun preparseProxyGroups(
        filePath: String,
        profileId: String? = null,
        resolveProfileIdByPath: (String) -> String? = { null },
        preloadedYaml: String? = null,
    ): YamlProxyGroupParser.ParsedProxyConfig? {
        if (preloadedYaml != null) {
            val resolvedProfileId = profileId ?: resolveProfileIdByPath(filePath)
            return preparseProxyGroupsFromText(
                yamlText = preloadedYaml,
                profileId = resolvedProfileId,
            )
        }
        return try {
            if (!fileExists(filePath)) return null
            val resolvedProfileId = profileId ?: resolveProfileIdByPath(filePath)
            val selectorReader = buildSelectorReader(resolvedProfileId)
            val diskFile = File(filePath)
            if (diskFile.isFile) {
                YamlProxyGroupParser.parseFile(
                    file = diskFile,
                    readText = { readFileText(filePath) },
                    readSavedSelector = selectorReader,
                )
            } else {
                YamlProxyGroupParser.parse(readFileText(filePath), readSavedSelector = selectorReader)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // 文件解析失败时返回 null，保留既有代理组快照
            null
        }
    }

    internal fun preparseProxyGroupsFromText(
        yamlText: String,
        profileId: String? = null,
    ): YamlProxyGroupParser.ParsedProxyConfig? =
        try {
            val selectorReader = buildSelectorReader(profileId)
            YamlProxyGroupParser.parse(yamlText, readSavedSelector = selectorReader)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

    internal fun commitParsedProxyGroups(
        parsed: YamlProxyGroupParser.ParsedProxyConfig,
        resetDelayEpoch: Boolean = true,
    ) {
        if (resetDelayEpoch) {
            delayCoordinator.resetForConfigChange()
        }
        nodeHostPortMap.clear()
        nodeHostPortMap.putAll(parsed.hostPortMap)
        _proxyGroups.value = parsed.groups
    }

    private fun buildSelectorReader(profileId: String?): (String) -> String? =
        { groupName ->
            YamlProxyGroupParser.resolveSavedSelectorChoice(
                profileId = profileId,
                groupName = groupName,
                readPreference = proxyEnv::getSelectorChoice,
            )
        }

    companion object {
        internal const val NATIVE_SNAPSHOT_CONCURRENCY = 4
    }
}
