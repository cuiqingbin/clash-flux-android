package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.ProxyNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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

    private fun buildCoordinator(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        proxyEnv: FakeProxyControlEnvironment,
        files: Map<String, String>,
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
                ) = Unit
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
        ): Boolean = patchNativeSelectorResult

        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = liveProxiesProvider?.invoke() ?: liveProxies

        override suspend fun queryNativeGroupNames(): List<String> = nativeGroupNamesProvider()

        override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = nativeGroupSnapshotProvider(groupName)

        override suspend fun selectControllerProxy(
            groupName: String,
            nodeName: String,
        ): Boolean = selectControllerProxyProvider(groupName, nodeName)
    }
}
