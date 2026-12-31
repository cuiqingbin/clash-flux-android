package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates proxy group warmup, per-group/per-node delay probes, and epoch-based cancellation
 * so stale in-flight tests from an earlier profile never overwrite newly loaded groups.
 */
internal class ProxyDelayCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val serviceState: StateFlow<ConnectionStatus>,
    private val delayEnv: ProxyDelayEnvironment,
    private val feedbackEnv: UiFeedbackEnvironment,
    private val proxyGroups: MutableStateFlow<List<ProxyGroup>>,
    private val nodeHostPortMap: ConcurrentHashMap<String, Pair<String, Int>>,
) {
    constructor(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher,
        env: MainRuntimeEnvironment,
        proxyGroups: MutableStateFlow<List<ProxyGroup>>,
        nodeHostPortMap: ConcurrentHashMap<String, Pair<String, Int>>,
    ) : this(
        scope = scope,
        ioDispatcher = ioDispatcher,
        serviceState = env.serviceState,
        delayEnv = env,
        feedbackEnv = env,
        proxyGroups = proxyGroups,
        nodeHostPortMap = nodeHostPortMap,
    )

    private val groupDelayJobs = ConcurrentHashMap<String, Job>()
    private val nodeDelayJobs = ConcurrentHashMap<String, Job>()
    private val profileEpoch = AtomicLong(0L)
    private val warmUpStateLock = Any()
    private var warmUpJob: Job? = null
    private var inFlightWarmUpEpoch = -1L
    private var inFlightWarmUpConnected = false
    private var lastWarmedEpoch = -1L
    private var lastWarmedConnected = false

    fun currentEpoch(): Long = profileEpoch.get()

    fun resetForConfigChange(): Long {
        val nextEpoch = profileEpoch.incrementAndGet()
        val jobToCancel =
            synchronized(warmUpStateLock) {
                val current = warmUpJob
                warmUpJob = null
                inFlightWarmUpEpoch = -1L
                inFlightWarmUpConnected = false
                current
            }
        jobToCancel?.cancel()
        groupDelayJobs.values.forEach { it.cancel() }
        groupDelayJobs.clear()
        nodeDelayJobs.values.forEach { it.cancel() }
        nodeDelayJobs.clear()
        return nextEpoch
    }

    fun scheduleWarmUpPrimaryGroupDelays() {
        val epoch = profileEpoch.get()
        val isConnected = serviceState.value == ConnectionStatus.Connected
        var jobToCancel: Job? = null
        synchronized(warmUpStateLock) {
            if (lastWarmedEpoch == epoch && (lastWarmedConnected || !isConnected)) {
                return
            }
            if (warmUpJob?.isActive == true &&
                inFlightWarmUpEpoch == epoch &&
                (inFlightWarmUpConnected || !isConnected)
            ) {
                return
            }
            jobToCancel = warmUpJob
            inFlightWarmUpEpoch = epoch
            inFlightWarmUpConnected = isConnected
            val nextJob =
                scope.launch(ioDispatcher) {
                    runWarmUpPrimaryGroupDelays(epoch = epoch, isConnected = isConnected)
                }
            warmUpJob = nextJob
            nextJob.invokeOnCompletion {
                synchronized(warmUpStateLock) {
                    if (warmUpJob === nextJob) {
                        warmUpJob = null
                        inFlightWarmUpEpoch = -1L
                        inFlightWarmUpConnected = false
                    }
                }
            }
        }
        jobToCancel?.cancel()
    }

    suspend fun warmUpPrimaryGroupDelays() {
        val epoch = profileEpoch.get()
        val isConnected = serviceState.value == ConnectionStatus.Connected
        synchronized(warmUpStateLock) {
            if (lastWarmedEpoch == epoch && (lastWarmedConnected || !isConnected)) {
                return
            }
        }
        runWarmUpPrimaryGroupDelays(epoch = epoch, isConnected = isConnected)
    }

    private suspend fun runWarmUpPrimaryGroupDelays(
        epoch: Long,
        isConnected: Boolean,
    ) {
        if (epoch != profileEpoch.get()) return
        val primaryGroup =
            YamlProxyGroupParser.selectPrimaryGroup(proxyGroups.value)?.name
                ?: return

        val delayMap = mutableMapOf<String, Int>()
        delayEnv.testControllerGroupDelay(primaryGroup)?.let { delayMap.putAll(it) }
        if (epoch != profileEpoch.get()) return

        if (delayMap.isEmpty()) {
            delayMap.putAll(delayEnv.nativeHealthCheckGroup(primaryGroup))
            if (epoch != profileEpoch.get()) return
        }
        if (!delayMap.containsKey("DIRECT")) {
            val directDelay = delayEnv.measureDirectHttpDelay()
            if (directDelay > 0) delayMap["DIRECT"] = directDelay
        }
        if (epoch != profileEpoch.get()) return

        val groupsSnapshot = proxyGroups.value
        groupsSnapshot.forEach { group ->
            if (!delayMap.containsKey(group.name) || (delayMap[group.name] ?: -1) <= 0) {
                val subDelay =
                    delayMap[group.now]
                        ?: group.all
                            .mapNotNull { delayMap[it.name] }
                            .filter { it > 0 }
                            .minOrNull()
                if (subDelay != null && subDelay > 0) {
                    delayMap[group.name] = subDelay
                }
            }
        }
        if (delayMap.isNotEmpty() && epoch == profileEpoch.get()) {
            proxyGroups.update { groups ->
                updateGroupsWithDelays(groups = groups, delayMap = delayMap)
            }
        }
        if (epoch == profileEpoch.get()) {
            synchronized(warmUpStateLock) {
                if (epoch > lastWarmedEpoch) {
                    lastWarmedEpoch = epoch
                    lastWarmedConnected = isConnected
                } else if (epoch == lastWarmedEpoch && isConnected) {
                    lastWarmedConnected = true
                }
            }
        }
    }

    fun testGroupDelay(groupName: String) {
        if (groupDelayJobs[groupName]?.isActive == true) return
        val epoch = profileEpoch.get()
        val job =
            scope.launch(ioDispatcher) {
                proxyGroups.update { groups ->
                    groups.map { group ->
                        if (group.name == groupName) {
                            group.copy(all = group.all.map { it.copy(isTesting = true) })
                        } else {
                            group
                        }
                    }
                }
                try {
                    feedbackEnv.showToast("正在测试「$groupName」延迟...")

                    val delayMap = mutableMapOf<String, Int>()
                    val controllerGroupDelays = delayEnv.testControllerGroupDelay(groupName)
                    controllerGroupDelays?.let { delayMap.putAll(it) }
                    if (epoch != profileEpoch.get()) return@launch

                    val nativeGroupDelays =
                        if (controllerGroupDelays == null) {
                            delayEnv.nativeHealthCheckGroup(groupName).also {
                                delayMap.putAll(it)
                            }
                        } else {
                            emptyMap()
                        }
                    if (epoch != profileEpoch.get()) return@launch

                    val batchProbed = controllerGroupDelays != null || nativeGroupDelays.isNotEmpty()
                    val groupsSnapshot = proxyGroups.value
                    val groupsByName = groupsSnapshot.associateBy { it.name }
                    val nodesToTest = groupsByName[groupName]?.all.orEmpty()

                    if (batchProbed) {
                        val directNode = nodesToTest.firstOrNull { it.name.equals("DIRECT", ignoreCase = true) }
                        if (directNode != null) {
                            val existingDirect = delayMap[directNode.name] ?: delayMap["DIRECT"]
                            if (existingDirect == null || existingDirect <= 0) {
                                val directDelay = delayEnv.measureDirectHttpDelay()
                                if (directDelay > 0) {
                                    delayMap[directNode.name] = directDelay
                                }
                            }
                        }
                    } else {
                        val controllerReachable = delayEnv.isControllerReachable()
                        val allowRawTcpFallback =
                            !controllerReachable &&
                                serviceState.value != ConnectionStatus.Connected

                        val remaining =
                            nodesToTest.filter { node ->
                                val existing = delayMap[node.name]
                                existing == null || existing <= 0
                            }

                        if (remaining.isNotEmpty()) {
                            val semaphore = Semaphore(6)
                            coroutineScope {
                                remaining
                                    .map { node ->
                                        async {
                                            semaphore.withPermit {
                                                node.name to
                                                    measureSingleNodeDelay(
                                                        nodeName = node.name,
                                                        groupsByName = groupsByName,
                                                        allowRawTcpFallback = allowRawTcpFallback,
                                                        controllerReachable = controllerReachable,
                                                    )
                                            }
                                        }
                                    }.awaitAll()
                                    .forEach { (name, d) ->
                                        delayMap[name] = d
                                    }
                            }
                        }
                    }

                    if (epoch != profileEpoch.get()) return@launch
                    resolveSubGroupDelays(nodesToTest, groupsByName, delayMap)
                    applyGroupDelayResults(groupName, delayMap)
                    if (epoch == profileEpoch.get()) {
                        feedbackEnv.showToast("测速完成")
                    }
                } finally {
                    if (epoch == profileEpoch.get()) {
                        clearGroupTestingFlag(groupName)
                    }
                }
            }
        groupDelayJobs[groupName] = job
        job.invokeOnCompletion { groupDelayJobs.remove(groupName, job) }
    }

    fun testNodeDelay(
        groupName: String,
        nodeName: String,
    ) {
        val key = "$groupName\u0000$nodeName"
        if (groupDelayJobs[groupName]?.isActive == true || nodeDelayJobs[key]?.isActive == true) return

        val epoch = profileEpoch.get()
        val job =
            scope.launch(ioDispatcher) {
                proxyGroups.update { groups ->
                    groups.map { group ->
                        if (group.name == groupName) {
                            group.copy(
                                all =
                                    group.all.map { node ->
                                        if (node.name == nodeName) node.copy(isTesting = true) else node
                                    },
                            )
                        } else {
                            group
                        }
                    }
                }

                try {
                    val allowRawTcpFallback = serviceState.value != ConnectionStatus.Connected
                    val groupsByName = proxyGroups.value.associateBy { it.name }
                    val delay =
                        measureSingleNodeDelay(
                            nodeName = nodeName,
                            groupsByName = groupsByName,
                            allowRawTcpFallback = allowRawTcpFallback,
                        )
                    if (epoch != profileEpoch.get()) return@launch

                    proxyGroups.update { groups ->
                        groups.map { group ->
                            if (group.name == groupName) {
                                group.copy(
                                    all =
                                        group.all.map { node ->
                                            if (node.name == nodeName) {
                                                node.copy(delay = if (delay > 0) delay else -1, isTesting = false)
                                            } else {
                                                node
                                            }
                                        },
                                )
                            } else {
                                group
                            }
                        }
                    }
                } finally {
                    if (epoch == profileEpoch.get()) {
                        clearNodeTestingFlag(groupName, nodeName)
                    }
                }
            }
        nodeDelayJobs[key] = job
        job.invokeOnCompletion { nodeDelayJobs.remove(key, job) }
    }

    private fun clearGroupTestingFlag(groupName: String) {
        proxyGroups.update { groups ->
            if (groups.none { it.name == groupName && it.all.any { node -> node.isTesting } }) {
                return@update groups
            }
            groups.map { group ->
                if (group.name == groupName && group.all.any { it.isTesting }) {
                    group.copy(all = group.all.map { if (it.isTesting) it.copy(isTesting = false) else it })
                } else {
                    group
                }
            }
        }
    }

    private fun clearNodeTestingFlag(
        groupName: String,
        nodeName: String,
    ) {
        proxyGroups.update { groups ->
            groups.map { group ->
                if (group.name == groupName) {
                    group.copy(
                        all =
                            group.all.map { node ->
                                if (node.name == nodeName && node.isTesting) node.copy(isTesting = false) else node
                            },
                    )
                } else {
                    group
                }
            }
        }
    }

    private suspend fun measureSingleNodeDelay(
        nodeName: String,
        groupsByName: Map<String, ProxyGroup>,
        allowRawTcpFallback: Boolean,
        controllerReachable: Boolean = true,
    ): Int {
        if (nodeName.equals("REJECT", ignoreCase = true)) return -1

        val controllerResult =
            if (controllerReachable) {
                val result = delayEnv.testControllerProxyDelay(nodeName)
                if (result is MihomoControllerClient.ProxyDelayResult.Success &&
                    result.delayMs in 1..65534
                ) {
                    return result.delayMs
                }
                result
            } else {
                MihomoControllerClient.ProxyDelayResult.ControllerUnreachable
            }

        if (nodeName.equals("DIRECT", ignoreCase = true)) {
            return delayEnv.measureDirectHttpDelay()
        }

        if (controllerResult !is MihomoControllerClient.ProxyDelayResult.ControllerUnreachable ||
            !allowRawTcpFallback
        ) {
            return -1
        }

        val subGroup = groupsByName[nodeName]
        val targetNode = subGroup?.now ?: nodeName
        val hostPort = nodeHostPortMap[targetNode] ?: return -1
        return delayEnv.measureTcpConnectDelay(hostPort.first, hostPort.second)
    }

    private fun resolveSubGroupDelays(
        nodesToTest: List<ProxyNode>,
        groupsByName: Map<String, ProxyGroup>,
        delayMap: MutableMap<String, Int>,
    ) {
        for (node in nodesToTest) {
            val subGroup = groupsByName[node.name] ?: continue
            val subDelay =
                delayMap[subGroup.now]
                    ?: subGroup.all
                        .mapNotNull { delayMap[it.name] }
                        .filter { it > 0 }
                        .minOrNull()
            val currentDelay = delayMap[node.name] ?: -1
            if (subDelay != null && subDelay > 0 && (currentDelay <= 0 || subDelay < currentDelay)) {
                delayMap[node.name] = subDelay
            }
        }
    }

    private fun applyGroupDelayResults(
        targetGroupName: String,
        delayMap: Map<String, Int>,
    ) {
        proxyGroups.update { groups ->
            updateGroupsWithDelays(
                groups = groups,
                delayMap = delayMap,
                targetGroupName = targetGroupName,
            )
        }
    }

    private fun updateGroupsWithDelays(
        groups: List<ProxyGroup>,
        delayMap: Map<String, Int>,
        targetGroupName: String? = null,
    ): List<ProxyGroup> {
        var anyGroupChanged = false
        val updatedGroups = ArrayList<ProxyGroup>(groups.size)
        for (group in groups) {
            val isTargetGroup = targetGroupName != null && group.name == targetGroupName
            var groupChanged = false
            val updatedNodes = ArrayList<ProxyNode>(group.all.size)
            for (node in group.all) {
                val realDelay = delayMap[node.name]
                val updatedNode =
                    if (isTargetGroup) {
                        val nextDelay = if (realDelay != null && realDelay > 0) realDelay else -1
                        if (node.delay != nextDelay || node.isTesting) {
                            groupChanged = true
                            node.copy(delay = nextDelay, isTesting = false)
                        } else {
                            node
                        }
                    } else {
                        if (realDelay != null && realDelay > 0 && (node.delay != realDelay || node.isTesting)) {
                            groupChanged = true
                            node.copy(delay = realDelay, isTesting = false)
                        } else {
                            node
                        }
                    }
                updatedNodes.add(updatedNode)
            }
            if (groupChanged) {
                anyGroupChanged = true
                updatedGroups.add(group.copy(all = updatedNodes))
            } else {
                updatedGroups.add(group)
            }
        }
        return if (anyGroupChanged) updatedGroups else groups
    }
}
