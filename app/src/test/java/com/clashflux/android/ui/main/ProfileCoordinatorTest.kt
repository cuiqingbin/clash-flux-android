package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileCoordinatorTest {
    private val sampleYaml =
        """
        mixed-port: 7892
        proxies:
          - name: NodeA
            type: ss
            server: 10.0.0.2
            port: 8388
            cipher: aes-128-gcm
            password: pass
          - name: NodeB
            type: trojan
            server: 10.0.0.3
            port: 443
            password: secret
        proxy-groups:
          - name: Proxy
            type: select
            proxies:
              - NodeA
              - NodeB
              - DIRECT
          - name: Streaming
            type: select
            proxies:
              - NodeB
              - REJECT
        rules:
          - DOMAIN-SUFFIX,google.com,Proxy
          - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
          - MATCH,Proxy
        """.trimIndent()

    @Test
    fun `addProfile and importLocalProfile enforce atomic isAddingProfile guard and reset on completion`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TestProfileStore(initialYaml = sampleYaml)
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, mapOf())
            val coordinator = buildCoordinator(backgroundScope, dispatcher, store, proxyGroups)

            // 1. In-flight addProfile rejects concurrent addProfile and importLocalProfile
            val remoteGate = CompletableDeferred<Unit>()
            store.addGate = remoteGate
            val firstRemote = async { coordinator.addProfile("Remote1", "https://example.com/1.yaml") }
            runCurrent()
            assertTrue(coordinator.isAddingProfile.value)
            assertEquals(1, store.addCalls)

            val concurrentRemote = coordinator.addProfile("Remote2", "https://example.com/2.yaml")
            val concurrentLocal = coordinator.importLocalProfile("Local1", sampleYaml)
            assertTrue(concurrentRemote.isFailure)
            assertTrue(concurrentLocal.isFailure)
            assertEquals("正在导入配置，请稍候", concurrentRemote.exceptionOrNull()?.message)
            assertEquals("正在导入配置，请稍候", concurrentLocal.exceptionOrNull()?.message)
            assertEquals(1, store.addCalls)

            remoteGate.complete(Unit)
            runCurrent()
            assertTrue(firstRemote.await().isSuccess)
            assertFalse(coordinator.isAddingProfile.value)

            // 2. In-flight importLocalProfile rejects concurrent triggers and resets flag even on failure
            val localGate = CompletableDeferred<Unit>()
            store.addGate = localGate
            store.nextAddFailure = IllegalStateException("disk full")
            val firstLocal = async { coordinator.importLocalProfile("Local2", sampleYaml) }
            runCurrent()
            assertTrue(coordinator.isAddingProfile.value)
            assertEquals(2, store.addCalls)

            val rejectedRemote = coordinator.addProfile("Remote3", "https://example.com/3.yaml")
            assertTrue(rejectedRemote.isFailure)
            assertEquals(2, store.addCalls)

            localGate.complete(Unit)
            runCurrent()
            assertTrue(firstLocal.await().isFailure)
            assertFalse(coordinator.isAddingProfile.value)
        }

    @Test
    fun `loadProfileYaml returns stored profile yaml text`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Main", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store =
                TestProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, mapOf("/fake/p1.yaml" to sampleYaml))
            val coordinator = buildCoordinator(backgroundScope, dispatcher, store, proxyGroups)

            assertEquals(sampleYaml, coordinator.loadProfileYaml("p1"))
            assertEquals("", coordinator.loadProfileYaml("non-existent"))
        }

    @Test
    fun `loadProfileRulesData parses rules and merges deduplicated policies from yaml and live proxyGroups`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Main", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store =
                TestProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val extraGroupYaml =
                """
                proxies:
                  - name: NodeA
                    type: ss
                    server: 10.0.0.2
                    port: 8388
                    cipher: aes-128-gcm
                    password: pass
                  - name: LiveOnlyNode
                    type: ss
                    server: 10.0.0.9
                    port: 8390
                    cipher: aes-128-gcm
                    password: pass
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies:
                      - NodeA
                      - LiveOnlyNode
                      - DIRECT
                  - name: LiveOnlyGroup
                    type: select
                    proxies:
                      - LiveOnlyNode
                      - REJECT
                """.trimIndent()
            val proxyGroups =
                buildProxyGroupCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    files = mapOf("/fake/live.yaml" to extraGroupYaml),
                )
            proxyGroups.parseProxyGroupsFromYamlPath("/fake/live.yaml", profileId = "p1")

            val coordinator = buildCoordinator(backgroundScope, dispatcher, store, proxyGroups)
            val (rules, policies) = coordinator.loadProfileRulesData("p1")

            assertEquals(3, rules.size)
            assertEquals("DOMAIN-SUFFIX", rules[0].type)
            assertEquals("google.com", rules[0].payload)
            assertEquals("Proxy", rules[0].policy)
            assertEquals("MATCH", rules[2].type)

            // Policies start with DIRECT & REJECT, include YAML policies + live proxyGroups + member nodes, all deduplicated
            assertEquals("DIRECT", policies[0])
            assertEquals("REJECT", policies[1])
            assertEquals(policies.distinct(), policies)
            assertTrue(policies.containsAll(listOf("DIRECT", "REJECT", "Proxy", "Streaming", "NodeA", "NodeB", "LiveOnlyGroup", "LiveOnlyNode")))
        }

    @Test
    fun `loadProfileProxies extracts proxy definitions from yaml`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Main", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store =
                TestProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, emptyMap())
            val coordinator = buildCoordinator(backgroundScope, dispatcher, store, proxyGroups)

            val proxies = coordinator.loadProfileProxies("p1")
            assertEquals(2, proxies.size)
            assertEquals("NodeA", proxies[0]["name"])
            assertEquals("ss", proxies[0]["type"])
            assertEquals("10.0.0.2", proxies[0]["server"])
            assertEquals("NodeB", proxies[1]["name"])
            assertEquals("trojan", proxies[1]["type"])
            assertEquals(443, proxies[1]["port"])
        }

    @Test
    fun `loadSavedProfiles catches loadProfiles and loadCoreConfig exceptions shows toast and still checks auto update`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val toasts = mutableListOf<String>()
            var autoUpdateChecked = 0
            val p1 = Profile(id = "p1", name = "Main", url = "", filePath = "/fake/p1.yaml", isSelected = true)

            // 1. loadProfiles 抛异常时安全降级并提示，仍触发自动更新检查
            val failingStore =
                TestProfileStore(initialProfiles = listOf(p1)).apply {
                    loadProfilesOverride = { throw IllegalStateException("index read failed") }
                }
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, mapOf("/fake/p1.yaml" to sampleYaml))
            val coordinator1 =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = failingStore,
                    proxyGroups = proxyGroups,
                    toasts = toasts,
                    shouldAutoUpdateProfiles = {
                        autoUpdateChecked++
                        false
                    },
                )
            coordinator1.loadSavedProfiles()
            runCurrent()
            assertEquals(1, autoUpdateChecked)
            assertTrue(toasts.any { it.contains("index read failed") })

            // 2. loadCoreConfig 抛异常时配置列表仍可用，不崩溃且提示失败
            toasts.clear()
            val okStore = TestProfileStore(initialProfiles = listOf(p1), initialYamls = mapOf("p1" to sampleYaml))
            val coordinator2 =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = okStore,
                    proxyGroups = proxyGroups,
                    toasts = toasts,
                    onLoadCoreConfig = { throw IllegalStateException("core crash") },
                    shouldAutoUpdateProfiles = {
                        autoUpdateChecked++
                        false
                    },
                )
            coordinator2.loadSavedProfiles()
            runCurrent()
            assertEquals(1, coordinator2.profiles.value.size)
            assertEquals(2, autoUpdateChecked)
            assertTrue(toasts.any { it.contains("core crash") })
        }

    @Test
    fun `updateAllRemoteProfiles isolates sibling exception with supervisorScope and clears busy state`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val toasts = mutableListOf<String>()
            val p1 = Profile(id = "p1", name = "Sub1", url = "https://a.example.com/sub", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "Sub2", url = "https://b.example.com/sub", filePath = "/fake/p2.yaml", isSelected = false)
            val store =
                TestProfileStore(initialProfiles = listOf(p1, p2)).apply {
                    updateProfileOverride = { id ->
                        if (id == "p1") {
                            throw IllegalStateException("network parser crash")
                        } else {
                            Result.success(listOf(p1, p2) to p2)
                        }
                    }
                }
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, mapOf("/fake/p1.yaml" to sampleYaml))
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    proxyGroups = proxyGroups,
                    toasts = toasts,
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            coordinator.updateAllRemoteProfiles()
            runCurrent()

            assertTrue("并发更新结束后 busyProfileIds 应清空", coordinator.busyProfileIds.value.isEmpty())
            assertTrue("应报告部分成功与失败数量: $toasts", toasts.any { it.contains("成功 1") && it.contains("失败 1") })
        }

    @Test
    fun `readProfileYamlResult failure shows toast without silent overwrite and cancellation propagates`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val toasts = mutableListOf<String>()
            val p1 = Profile(id = "p1", name = "Main", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store =
                TestProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                ).apply {
                    readYamlResultOverride = { Result.failure(IOException("disk read error")) }
                }
            val proxyGroups = buildProxyGroupCoordinator(backgroundScope, dispatcher, emptyMap())
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    proxyGroups = proxyGroups,
                    toasts = toasts,
                )

            assertEquals("", coordinator.loadProfileYaml("p1"))
            assertFalse(coordinator.saveProfileRules("p1", listOf(ClashRule(type = "MATCH", payload = "", policy = "DIRECT"))))
            assertFalse(coordinator.saveProfileProxies("p1", emptyList()))
            assertEquals("读取失败时不得静默覆写原配置", 0, store.writeCalls)
            assertEquals(3, toasts.size)
            assertTrue(toasts.all { it.contains("disk read error") })

            // CancellationException 透传且不弹出误报错误提示
            toasts.clear()
            store.readYamlResultOverride = { throw CancellationException("cancelled") }
            val cancelled = runCatching { coordinator.loadProfileYaml("p1") }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
            assertTrue(toasts.isEmpty())
        }

    private fun buildCoordinator(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        store: TestProfileStore,
        proxyGroups: ProxyGroupCoordinator,
        toasts: MutableList<String> = mutableListOf(),
        onLoadCoreConfig: suspend (String) -> Boolean = { true },
        shouldAutoUpdateProfiles: suspend () -> Boolean = { false },
    ): ProfileCoordinator {
        val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
        val coreEnv =
            object : CoreControlEnvironment {
                override suspend fun initCore() = Unit

                override suspend fun loadCoreConfig(path: String): Boolean = onLoadCoreConfig(path)

                override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                override suspend fun updateGeoDatabase(): Boolean = true
            }
        val vpnEnv =
            object : VpnServiceEnvironment {
                override val serviceState: StateFlow<ConnectionStatus> = serviceState
                override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = MutableStateFlow(null)
                override val serviceErrors: StateFlow<String?> = MutableStateFlow(null)
                override val isVpnRunning: Boolean = false

                override fun clearServiceError() = Unit

                override fun ensureTotalTrafficLoaded() = Unit

                override fun startVpn() = Unit

                override fun stopVpn() = Unit

                override fun restartVpn() = Unit
            }
        val feedbackEnv =
            object : UiFeedbackEnvironment {
                override suspend fun showToast(
                    message: String,
                    long: Boolean,
                ) {
                    toasts.add(message)
                }
            }
        return ProfileCoordinator(
            scope = scope,
            ioDispatcher = dispatcher,
            profileStore = store,
            coreEnv = coreEnv,
            vpnEnv = vpnEnv,
            feedbackEnv = feedbackEnv,
            proxyGroupCoordinator = proxyGroups,
            shouldAutoUpdateProfiles = shouldAutoUpdateProfiles,
            onCloseAllConnections = {},
            fileExists = { true },
            nowMillis = { 0L },
        )
    }

    private fun buildProxyGroupCoordinator(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        files: Map<String, String>,
    ): ProxyGroupCoordinator {
        val proxyEnv =
            object : ProxyControlEnvironment {
                override fun getSelectorChoice(groupName: String): String? = null

                override fun putSelectorChoice(
                    groupName: String,
                    nodeName: String,
                ) = Unit

                override fun patchNativeSelector(
                    groupName: String,
                    nodeName: String,
                ): Boolean = true

                override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

                override suspend fun queryNativeGroupNames(): List<String> = emptyList()

                override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

                override suspend fun selectControllerProxy(
                    groupName: String,
                    nodeName: String,
                ): Boolean = true
            }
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

    private class TestProfileStore(
        initialProfiles: List<Profile> = emptyList(),
        initialYamls: Map<String, String> = emptyMap(),
        private val initialYaml: String = "",
    ) : ProfileStore {
        private val list = initialProfiles.toMutableList()
        private val yamls = initialYamls.toMutableMap()
        var addGate: CompletableDeferred<Unit>? = null
        var addCalls = 0
        var writeCalls = 0
        var nextAddFailure: Throwable? = null
        var loadProfilesOverride: (suspend () -> List<Profile>)? = null
        var updateProfileOverride: (suspend (String) -> Result<Pair<List<Profile>, Profile>>)? = null
        var readYamlResultOverride: (suspend (String) -> Result<String>)? = null

        override suspend fun loadProfiles(): List<Profile> = loadProfilesOverride?.invoke() ?: list.toList()

        override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> = Result.success(list.toList() to list.find { it.id == profileId })

        override suspend fun addProfile(
            nameInput: String,
            rawInput: String,
        ): Result<Pair<List<Profile>, Profile>> {
            addCalls++
            addGate?.await()
            nextAddFailure?.let {
                nextAddFailure = null
                return Result.failure(it)
            }
            val id = UUID.randomUUID().toString()
            val created = Profile(id = id, name = nameInput, url = rawInput, filePath = "/fake/$id.yaml", isSelected = true)
            yamls[id] = initialYaml
            list.replaceAll { it.copy(isSelected = false) }
            list.add(created)
            return Result.success(list.toList() to created)
        }

        override suspend fun importLocalYamlProfile(
            nameInput: String,
            yamlText: String,
        ): Result<Pair<List<Profile>, Profile>> = addProfile(nameInput, "")

        override suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>> = updateProfileOverride?.invoke(profileId) ?: Result.failure(UnsupportedOperationException())

        override suspend fun editProfileInfo(
            profileId: String,
            name: String,
            url: String,
        ): Result<List<Profile>> = Result.success(list.toList())

        override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> {
            list.removeAll { it.id == profileId }
            return Result.success(list.toList() to list.firstOrNull())
        }

        override suspend fun readProfileYaml(profileId: String): String = yamls[profileId].orEmpty()

        override suspend fun readProfileYamlResult(profileId: String): Result<String> = readYamlResultOverride?.invoke(profileId) ?: Result.success(yamls[profileId].orEmpty())

        override suspend fun writeProfileYaml(
            profileId: String,
            content: String,
        ): Result<Profile?> {
            writeCalls++
            return Result.success(list.find { it.id == profileId })
        }

        override suspend fun hasProfileBackup(profileId: String): Boolean = false

        override suspend fun restoreProfileBackup(profileId: String): Result<Profile> = Result.failure(UnsupportedOperationException())
    }
}
