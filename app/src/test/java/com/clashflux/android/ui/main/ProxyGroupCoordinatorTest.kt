package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ProxyGroupCoordinatorTest {
    private val sampleYaml =
        """
        proxies:
          - name: NodeA
            type: ss
            server: 10.0.0.2
            port: 8388
            cipher: aes-128-gcm
            password: pass
          - name: NodeB
            type: ss
            server: 10.0.0.3
            port: 8389
            cipher: aes-128-gcm
            password: pass
        proxy-groups:
          - name: Proxy
            type: select
            proxies:
              - NodeA
              - NodeB
              - DIRECT
              - REJECT
        """.trimIndent()

    @Test
    fun `syncLiveProxyGroupsFromCore falls back to native bridge and queries group names when empty`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var queryGroupNamesCalls = 0
            val queriedSnapshotNames = mutableListOf<String>()

            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    liveProxies = null
                    nativeGroupNamesProvider = {
                        queryGroupNamesCalls++
                        listOf("Proxy", "Auto")
                    }
                    nativeGroupSnapshotProvider = { name ->
                        queriedSnapshotNames.add(name)
                        when (name) {
                            "Proxy" -> {
                                YamlProxyGroupParser.BridgeGroupSnapshot(
                                    type = "Selector",
                                    now = "NodeB",
                                    nodes = listOf(ProxyNode("NodeA", "Shadowsocks", 45), ProxyNode("NodeB", "Shadowsocks", 28)),
                                    delays = mapOf("NodeA" to 45, "NodeB" to 28),
                                )
                            }

                            "Auto" -> {
                                YamlProxyGroupParser.BridgeGroupSnapshot(
                                    type = "URLTest",
                                    now = "NodeA",
                                    nodes = listOf(ProxyNode("NodeA", "Shadowsocks", 45)),
                                    delays = mapOf("NodeA" to 45),
                                )
                            }

                            else -> {
                                null
                            }
                        }
                    }
                }

            val coordinator = buildCoordinator(backgroundScope, dispatcher, proxyEnv, emptyMap())
            assertTrue(coordinator.proxyGroups.value.isEmpty())

            coordinator.syncLiveProxyGroupsFromCore()

            assertEquals(1, queryGroupNamesCalls)
            assertEquals(listOf("Proxy", "Auto"), queriedSnapshotNames)
            assertEquals(2, coordinator.proxyGroups.value.size)
            val proxyGroup = coordinator.proxyGroups.value.first { it.name == "Proxy" }
            assertEquals("NodeB", proxyGroup.now)
            assertEquals(28, proxyGroup.all.first { it.name == "NodeB" }.delay)
        }

    @Test
    fun `syncLiveProxyGroupsFromCore uses existing group names when proxyGroups is non-empty and handles empty bridge`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var queryGroupNamesCalls = 0
            val queriedSnapshotNames = mutableListOf<String>()

            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    liveProxies = emptyMap()
                    nativeGroupNamesProvider = {
                        queryGroupNamesCalls++
                        emptyList()
                    }
                    nativeGroupSnapshotProvider = { name ->
                        queriedSnapshotNames.add(name)
                        YamlProxyGroupParser.BridgeGroupSnapshot(
                            type = "Selector",
                            now = "NodeB",
                            nodes = listOf(ProxyNode("NodeA", "ss", 80), ProxyNode("NodeB", "ss", 35)),
                            delays = mapOf("NodeA" to 80, "NodeB" to 35),
                        )
                    }
                }

            // Empty groups + empty nativeGroupNames -> safe no-op
            val emptyCoordinator = buildCoordinator(backgroundScope, dispatcher, proxyEnv, emptyMap())
            emptyCoordinator.syncLiveProxyGroupsFromCore()
            assertEquals(1, queryGroupNamesCalls)
            assertTrue(emptyCoordinator.proxyGroups.value.isEmpty())

            // Non-empty groups -> queries snapshots by existing names without calling queryNativeGroupNames again
            val populatedCoordinator =
                buildCoordinator(
                    backgroundScope,
                    dispatcher,
                    proxyEnv,
                    mapOf("/fake/p1.yaml" to sampleYaml),
                )
            populatedCoordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")
            populatedCoordinator.syncLiveProxyGroupsFromCore()

            assertEquals(1, queryGroupNamesCalls)
            assertEquals(listOf("Proxy"), queriedSnapshotNames)
            assertEquals(
                "NodeB",
                populatedCoordinator.proxyGroups.value
                    .single()
                    .now,
            )
        }

    @Test
    fun `parseProxyGroupsFromYamlPath prefers scoped selector and filters DIRECT or REJECT on legacy fallback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val proxyEnv = FakeProxyControlEnvironment()
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/p1.yaml" to sampleYaml),
                )

            // 1. Legacy unscoped key with valid node name -> used as fallback when scoped key is absent
            proxyEnv.selectors["Proxy"] = "NodeB"
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")
            assertEquals(
                "NodeB",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            // 2. Legacy unscoped key set to DIRECT or REJECT (case-insensitive) -> filtered out, falls back to YAML default NodeA
            proxyEnv.selectors["Proxy"] = "DIRECT"
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            proxyEnv.selectors["Proxy"] = "reject"
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")
            assertEquals(
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            // 3. Scoped selector key takes precedence (even if set to DIRECT explicitly for this profile)
            val scopedKey = YamlProxyGroupParser.scopedSelectorKey("p1", "Proxy")
            proxyEnv.selectors[scopedKey] = "DIRECT"
            proxyEnv.selectors["Proxy"] = "NodeB"
            coordinator.parseProxyGroupsFromYamlPath(
                filePath = "/fake/p1.yaml",
                profileId = null,
                resolveProfileIdByPath = { "p1" },
            )
            assertEquals(
                "DIRECT",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )
        }

    @Test
    fun `syncLiveProxyGroupsFromCore and syncGlobalSelectorToCore catch non-cancellation failures and propagate cancellation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    liveProxiesProvider = { throw IllegalStateException("controller timeout") }
                    nativeGroupNamesProvider = { throw IllegalStateException("jni error") }
                    patchNativeSelectorResult = false
                    selectControllerProxyProvider = { _, _ -> throw IllegalStateException("http 500") }
                }
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/p1.yaml" to sampleYaml),
                )

            // 1. 非取消异常均被安全捕获，不向上抛出
            coordinator.syncLiveProxyGroupsFromCore()
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")
            coordinator.syncGlobalSelectorToCore()

            // 2. CancellationException 必须立即透传
            proxyEnv.liveProxiesProvider = { throw CancellationException("live cancelled") }
            val liveCancelled =
                runCatching { coordinator.syncLiveProxyGroupsFromCore() }.exceptionOrNull()
            assertTrue(liveCancelled is CancellationException)

            proxyEnv.selectControllerProxyProvider = { _, _ -> throw CancellationException("select cancelled") }
            val selectCancelled =
                runCatching { coordinator.syncGlobalSelectorToCore() }.exceptionOrNull()
            assertTrue(selectCancelled is CancellationException)
        }

    @Test
    fun `syncLiveProxyGroupsFromCore queries native snapshots concurrently with bounded concurrency preserving order and error isolation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groupNames = (1..12).map { "Group-$it" }
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)

            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    liveProxies = null
                    nativeGroupNamesProvider = { groupNames }
                    nativeGroupSnapshotProvider = { name ->
                        val active = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(active, ::maxOf)
                        try {
                            delay(100)
                            when (name) {
                                "Group-3" -> {
                                    throw IllegalStateException("simulated JNI failure")
                                }

                                "Group-7" -> {
                                    null
                                }

                                else -> {
                                    YamlProxyGroupParser.BridgeGroupSnapshot(
                                        type = "Selector",
                                        now = "Node-$name",
                                        nodes = listOf(ProxyNode("Node-$name", "vless", 40)),
                                        delays = mapOf("Node-$name" to 40),
                                    )
                                }
                            }
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }

            val coordinator = buildCoordinator(backgroundScope, dispatcher, proxyEnv, emptyMap())
            val startVirtualMs = testScheduler.currentTime
            coordinator.syncLiveProxyGroupsFromCore()
            val elapsedVirtualMs = testScheduler.currentTime - startVirtualMs

            assertEquals(
                "并发度峰值必须等于上限 ${ProxyGroupCoordinator.NATIVE_SNAPSHOT_CONCURRENCY}",
                ProxyGroupCoordinator.NATIVE_SNAPSHOT_CONCURRENCY,
                maxConcurrent.get(),
            )
            assertEquals("12 组每组 100ms、并发度 4 应在约 300ms 完成（串行为 1200ms）", 300L, elapsedVirtualMs)

            val expectedOrder = groupNames.filterNot { it == "Group-3" || it == "Group-7" }
            assertEquals(expectedOrder, coordinator.proxyGroups.value.map { it.name })
        }

    @Test
    fun `syncLiveProxyGroupsFromCore cancels in-flight concurrent snapshot queries when parent coroutine is cancelled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groupNames = (1..8).map { "CancelGroup-$it" }
            val started = AtomicInteger(0)
            val cancelled = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()

            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    liveProxies = null
                    nativeGroupNamesProvider = { groupNames }
                    nativeGroupSnapshotProvider = {
                        started.incrementAndGet()
                        try {
                            gate.await()
                            null
                        } catch (e: CancellationException) {
                            cancelled.incrementAndGet()
                            throw e
                        }
                    }
                }

            val coordinator = buildCoordinator(backgroundScope, dispatcher, proxyEnv, emptyMap())
            val syncJob = launch(dispatcher) { coordinator.syncLiveProxyGroupsFromCore() }
            runCurrent()
            assertEquals(ProxyGroupCoordinator.NATIVE_SNAPSHOT_CONCURRENCY, started.get())

            syncJob.cancel()
            advanceUntilIdle()
            assertEquals("父协程取消时在途快照查询必须全部被取消", started.get(), cancelled.get())
        }

    @Test
    fun `selectNode allows concurrent switches across different groups without head-of-line blocking`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val multiGroupYaml =
                """
                proxies:
                  - name: NodeA1
                    type: ss
                    server: 10.0.0.1
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeA2
                    type: ss
                    server: 10.0.0.2
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeB1
                    type: ss
                    server: 10.0.0.3
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeB2
                    type: ss
                    server: 10.0.0.4
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                proxy-groups:
                  - name: GroupA
                    type: select
                    proxies:
                      - NodeA1
                      - NodeA2
                  - name: GroupB
                    type: select
                    proxies:
                      - NodeB1
                      - NodeB2
                """.trimIndent()

            val groupAGate = CompletableDeferred<Boolean>()
            val groupBCompleted = CompletableDeferred<Unit>()
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    patchNativeSelectorResult = false
                    selectControllerProxyProvider = { group, node ->
                        if (group == "GroupA") {
                            groupAGate.await()
                        } else {
                            if (group == "GroupB" && node == "NodeB2") {
                                groupBCompleted.complete(Unit)
                            }
                            true
                        }
                    }
                    nativeGroupSnapshotProvider = { group ->
                        YamlProxyGroupParser.BridgeGroupSnapshot(
                            type = "Selector",
                            now = if (group == "GroupA") "NodeA2" else "NodeB2",
                            nodes = emptyList(),
                            delays = emptyMap(),
                        )
                    }
                }

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/multi.yaml" to multiGroupYaml),
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/multi.yaml", profileId = "p1")

            // 挂起 GroupA 的控制器请求，同时切换 GroupB
            coordinator.selectNode("GroupA", "NodeA2", activeProfileId = "p1")
            runCurrent()
            coordinator.selectNode("GroupB", "NodeB2", activeProfileId = "p1")
            runCurrent()

            assertTrue("GroupB 切换不得被 GroupA 的慢 HTTP 请求阻塞", groupBCompleted.isCompleted)
            val keyB = YamlProxyGroupParser.scopedSelectorKey("p1", "GroupB")
            assertEquals("NodeB2", proxyEnv.selectors[keyB])
            assertEquals(
                "NodeB2",
                coordinator.proxyGroups.value
                    .first { it.name == "GroupB" }
                    .now,
            )

            // 释放 GroupA
            groupAGate.complete(true)
            advanceUntilIdle()
            assertEquals(
                "NodeA2",
                coordinator.proxyGroups.value
                    .first { it.name == "GroupA" }
                    .now,
            )
        }

    @Test
    fun `selectNode fallback full sync preserves in-flight optimistic selection of another group`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val multiGroupYaml =
                """
                proxies:
                  - name: NodeA1
                    type: ss
                    server: 10.0.0.1
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeA2
                    type: ss
                    server: 10.0.0.2
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeB1
                    type: ss
                    server: 10.0.0.3
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: NodeB2
                    type: ss
                    server: 10.0.0.4
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                proxy-groups:
                  - name: GroupA
                    type: select
                    proxies:
                      - NodeA1
                      - NodeA2
                  - name: GroupB
                    type: select
                    proxies:
                      - NodeB1
                      - NodeB2
                """.trimIndent()

            val groupBGate = CompletableDeferred<Boolean>()
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    patchNativeSelectorResult = false
                    selectControllerProxyProvider = { group, _ ->
                        if (group == "GroupB") groupBGate.await() else true
                    }
                    // GroupA 单组快照返回 null，触发全量回退 syncLiveProxyGroupsFromCore，
                    // 而控制器返回的全量数据中 GroupB 仍为旧值 NodeB1
                    nativeGroupSnapshotProvider = { null }
                    liveProxies =
                        mapOf(
                            "GroupA" to MihomoControllerClient.LiveProxyInfo("GroupA", "Selector", "NodeA2", listOf("NodeA1", "NodeA2"), 0),
                            "GroupB" to MihomoControllerClient.LiveProxyInfo("GroupB", "Selector", "NodeB1", listOf("NodeB1", "NodeB2"), 0),
                        )
                }

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/multi2.yaml" to multiGroupYaml),
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/multi2.yaml", profileId = "p1")

            // GroupB 处于在途切换（乐观态已更新为 NodeB2），此时 GroupA 切换并触发全量回退同步
            coordinator.selectNode("GroupB", "NodeB2", activeProfileId = "p1")
            runCurrent()
            coordinator.selectNode("GroupA", "NodeA2", activeProfileId = "p1")
            runCurrent()

            assertEquals(
                "GroupA 应完成切换",
                "NodeA2",
                coordinator.proxyGroups.value
                    .first { it.name == "GroupA" }
                    .now,
            )
            assertEquals(
                "GroupA 触发全量回退同步时不得覆盖 GroupB 的在途乐观选择",
                "NodeB2",
                coordinator.proxyGroups.value
                    .first { it.name == "GroupB" }
                    .now,
            )

            // 释放 GroupB 失败回滚，验证其仍可准确恢复原节点 NodeB1
            groupBGate.complete(false)
            runCurrent()
            advanceUntilIdle()
            assertEquals(
                "NodeB1",
                coordinator.proxyGroups.value
                    .first { it.name == "GroupB" }
                    .now,
            )
            assertFalse(coordinator.proxyGroups.value.isEmpty())
        }

    @Test
    fun `selectNode releases groupMutex before calling showToast on failure`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val toastGate = CompletableDeferred<Unit>()
            var toastCalled = false
            var attempt = 0
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    patchNativeSelectorResult = false
                    selectControllerProxyProvider = { group, _ ->
                        if (group == "Proxy") {
                            attempt++
                            attempt != 1
                        } else {
                            true
                        }
                    }
                }
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/p1.yaml" to sampleYaml),
                    onShowToast = { _, _ ->
                        toastCalled = true
                        toastGate.await()
                    },
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")

            // 第 1 次切换失败并在 showToast 处挂起
            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            runCurrent()
            assertTrue("失败分支应调用 showToast", toastCalled)
            assertEquals(
                "失败后应回滚到原节点 NodeA",
                "NodeA",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            // 在 Toast 仍挂起时发起同组第 2 次切换，应立即获取 groupMutex 并成功，不被 Toast 阻塞
            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            runCurrent()
            assertEquals("同组后续切换不应被失败 Toast 阻塞", 2, attempt)
            assertEquals(
                "NodeB",
                coordinator.proxyGroups.value
                    .single()
                    .now,
            )

            toastGate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `syncSelectedGroupSnapshotFromCore queries target group and GLOBAL concurrently and falls back on null`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val yamlWithGlobal =
                sampleYaml +
                    "\n" +
                    """
                    - name: GLOBAL
                      type: select
                      proxies:
                        - Proxy
                        - NodeA
                        - NodeB
                    """.trimIndent().prependIndent("  ")
            val queried = mutableListOf<String>()
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    nativeGroupSnapshotProvider = { name ->
                        queried.add(name)
                        val active = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(active, ::maxOf)
                        try {
                            delay(100)
                            YamlProxyGroupParser.BridgeGroupSnapshot(
                                type = "Selector",
                                now = "NodeB",
                                nodes = listOf(ProxyNode("NodeA", "ss", 20), ProxyNode("NodeB", "ss", 15)),
                                delays = mapOf("NodeA" to 20, "NodeB" to 15),
                            )
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            val coordinator =
                buildCoordinator(
                    scope = this,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/global.yaml" to yamlWithGlobal),
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/global.yaml", profileId = "p1")

            val startMs = testScheduler.currentTime
            coordinator.selectNode("Proxy", "NodeB", activeProfileId = "p1")
            advanceUntilIdle()
            val elapsedMs = testScheduler.currentTime - startMs

            assertTrue(queried.containsAll(listOf("Proxy", "GLOBAL")))
            assertEquals("目标组与 GLOBAL 快照应并发执行", 2, maxConcurrent.get())
            assertEquals("目标组与 GLOBAL 快照应并发查询，耗时应为 100ms 而非 200ms", 100L, elapsedMs)

            // 当 GLOBAL 快照返回 null 时，应回退至全量同步 syncLiveProxyGroupsFromCore
            var liveQueryCalls = 0
            proxyEnv.liveProxiesProvider = {
                liveQueryCalls++
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "NodeB"), 0),
                    "GLOBAL" to MihomoControllerClient.LiveProxyInfo("GLOBAL", "Selector", "NodeA", listOf("Proxy", "NodeA", "NodeB"), 0),
                )
            }
            proxyEnv.nativeGroupSnapshotProvider = { name ->
                if (name == "GLOBAL") {
                    null
                } else {
                    YamlProxyGroupParser.BridgeGroupSnapshot("Selector", "NodeA", emptyList(), emptyMap())
                }
            }
            coordinator.selectNode("Proxy", "NodeA", activeProfileId = "p1")
            advanceUntilIdle()
            assertEquals("任一快照返回 null 时应回退调用全量同步", 1, liveQueryCalls)
        }

    @Test
    fun `syncGlobalSelectorToCoreIfNeeded skips sync when live GLOBAL matches target and syncs otherwise`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val patched = mutableListOf<Pair<String, String>>()
            val proxyEnv =
                FakeProxyControlEnvironment().apply {
                    patchNativeSelectorProvider = { group, node ->
                        patched.add(group to node)
                        true
                    }
                    liveProxies =
                        mapOf(
                            "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "NodeB"), 0),
                            "GLOBAL" to MihomoControllerClient.LiveProxyInfo("GLOBAL", "Selector", "NodeA", listOf("Proxy", "NodeA", "NodeB"), 0),
                        )
                }
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    proxyEnv = proxyEnv,
                    files = mapOf("/fake/p1.yaml" to sampleYaml),
                )
            coordinator.parseProxyGroupsFromYamlPath("/fake/p1.yaml", profileId = "p1")

            // 1. GLOBAL.now == 期望目标 NodeA -> 跳过同步
            coordinator.syncLiveProxyGroupsFromCore()
            coordinator.syncGlobalSelectorToCoreIfNeeded()
            assertTrue("GLOBAL 已与期望目标一致时不应触发冗余同步", patched.isEmpty())

            // 2. GLOBAL.now == DIRECT != NodeA -> 触发同步
            proxyEnv.liveProxies =
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "NodeB"), 0),
                    "GLOBAL" to MihomoControllerClient.LiveProxyInfo("GLOBAL", "Selector", "DIRECT", listOf("Proxy", "NodeA", "NodeB"), 0),
                )
            coordinator.syncLiveProxyGroupsFromCore()
            coordinator.syncGlobalSelectorToCoreIfNeeded()
            assertEquals(listOf("GLOBAL" to "NodeA"), patched)

            // 3. 实时快照缺失 GLOBAL -> 触发同步
            patched.clear()
            proxyEnv.liveProxies =
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeB", listOf("NodeA", "NodeB"), 0),
                )
            coordinator.syncLiveProxyGroupsFromCore()
            coordinator.syncGlobalSelectorToCoreIfNeeded()
            assertEquals(listOf("GLOBAL" to "NodeB"), patched)
        }

    private fun buildCoordinator(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        proxyEnv: FakeProxyControlEnvironment,
        files: Map<String, String>,
        onShowToast: suspend (String, Boolean) -> Unit = { _, _ -> },
    ): ProxyGroupCoordinator {
        val delayEnv =
            object : ProxyDelayEnvironment {
                override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

                override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

                override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

                override suspend fun measureDirectHttpDelay(): Int = -1

                override suspend fun measureTcpConnectDelay(
                    host: String,
                    port: Int,
                ): Int = -1
            }
        val feedbackEnv =
            object : UiFeedbackEnvironment {
                override suspend fun showToast(
                    message: String,
                    long: Boolean,
                ) = onShowToast(message, long)
            }
        return ProxyGroupCoordinator(
            scope = scope,
            ioDispatcher = dispatcher,
            serviceState = MutableStateFlow(ConnectionStatus.Disconnected),
            proxyEnv = proxyEnv,
            delayEnv = delayEnv,
            feedbackEnv = feedbackEnv,
            fileExists = { it in files },
            readFileText = { files[it].orEmpty() },
        )
    }

    private class FakeProxyControlEnvironment : ProxyControlEnvironment {
        val selectors = mutableMapOf<String, String>()
        var liveProxies: Map<String, MihomoControllerClient.LiveProxyInfo>? = null
        var liveProxiesProvider: (suspend () -> Map<String, MihomoControllerClient.LiveProxyInfo>?)? = null
        var nativeGroupNamesProvider: suspend () -> List<String> = { emptyList() }
        var nativeGroupSnapshotProvider: suspend (String) -> YamlProxyGroupParser.BridgeGroupSnapshot? = { null }
        var patchNativeSelectorResult: Boolean = true
        var patchNativeSelectorProvider: ((String, String) -> Boolean)? = null
        var selectControllerProxyProvider: suspend (String, String) -> Boolean = { _, _ -> true }

        override fun getSelectorChoice(groupName: String): String? = selectors[groupName]

        override fun putSelectorChoice(
            groupName: String,
            nodeName: String,
        ) {
            selectors[groupName] = nodeName
        }

        override fun patchNativeSelector(
            groupName: String,
            nodeName: String,
        ): Boolean = patchNativeSelectorProvider?.invoke(groupName, nodeName) ?: patchNativeSelectorResult

        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = liveProxiesProvider?.invoke() ?: liveProxies

        override suspend fun queryNativeGroupNames(): List<String> = nativeGroupNamesProvider()

        override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = nativeGroupSnapshotProvider(groupName)

        override suspend fun selectControllerProxy(
            groupName: String,
            nodeName: String,
        ): Boolean = selectControllerProxyProvider(groupName, nodeName)
    }
}
