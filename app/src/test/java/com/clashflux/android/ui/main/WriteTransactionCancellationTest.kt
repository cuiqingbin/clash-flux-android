package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WriteTransactionCancellationTest {
    private val validYaml =
        """
        port: 7890
        proxies:
          - name: NodeA
            type: ss
            server: 1.1.1.1
            port: 443
            cipher: aes-128-gcm
            password: pass
        proxy-groups:
          - name: Proxy
            type: select
            proxies:
              - NodeA
        rules:
          - DOMAIN-SUFFIX,example.com,DIRECT
          - MATCH,Proxy
        """.trimIndent()

    private class FakeProfileStore(
        initialProfiles: List<Profile>,
        private val yamlById: MutableMap<String, String>,
    ) : ProfileStore {
        val profiles = initialProfiles.toMutableList()
        val deletedIds = mutableListOf<String>()
        val selectedIds = mutableListOf<String>()
        val restoredIds = mutableListOf<String>()
        var writeCount = 0
        var addProfileHandler: (suspend (String, String) -> Result<Pair<List<Profile>, Profile>>)? = null
        var importLocalHandler: (suspend (String, String) -> Result<Pair<List<Profile>, Profile>>)? = null
        var updateProfileHandler: (suspend (String) -> Result<Pair<List<Profile>, Profile>>)? = null

        override suspend fun loadProfiles(): List<Profile> = profiles.toList()

        override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> {
            yield()
            selectedIds.add(profileId)
            val updated = profiles.map { it.copy(isSelected = it.id == profileId) }
            profiles.clear()
            profiles.addAll(updated)
            return Result.success(updated to updated.find { it.id == profileId })
        }

        override suspend fun addProfile(
            nameInput: String,
            rawInput: String,
        ): Result<Pair<List<Profile>, Profile>> {
            addProfileHandler?.let { return it(nameInput, rawInput) }
            val created =
                Profile(
                    id = "new-remote",
                    name = nameInput,
                    url = rawInput,
                    filePath = "/fake/new-remote.yaml",
                    isSelected = true,
                )
            val updated = profiles.map { it.copy(isSelected = false) } + created
            profiles.clear()
            profiles.addAll(updated)
            yamlById[created.id] = validYaml
            return Result.success(updated to created)
        }

        override suspend fun importLocalYamlProfile(
            nameInput: String,
            yamlText: String,
        ): Result<Pair<List<Profile>, Profile>> {
            importLocalHandler?.let { return it(nameInput, yamlText) }
            val created =
                Profile(
                    id = "new-local",
                    name = nameInput,
                    url = "",
                    filePath = "/fake/new-local.yaml",
                    isSelected = true,
                )
            val updated = profiles.map { it.copy(isSelected = false) } + created
            profiles.clear()
            profiles.addAll(updated)
            yamlById[created.id] = yamlText
            return Result.success(updated to created)
        }

        override suspend fun updateProfile(profileId: String) =
            updateProfileHandler?.invoke(profileId)
                ?: Result.failure<Pair<List<Profile>, Profile>>(UnsupportedOperationException())

        override suspend fun editProfileInfo(
            profileId: String,
            name: String,
            url: String,
        ) = Result.success(profiles.toList())

        override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> {
            yield()
            deletedIds.add(profileId)
            profiles.removeAll { it.id == profileId }
            val fallback = profiles.firstOrNull()?.copy(isSelected = true)
            if (fallback != null) {
                profiles[0] = fallback
            }
            return Result.success(profiles.toList() to fallback)
        }

        override suspend fun readProfileYaml(profileId: String): String = yamlById[profileId].orEmpty()

        override suspend fun writeProfileYaml(
            profileId: String,
            content: String,
        ): Result<Profile?> {
            writeCount++
            yamlById[profileId] = content
            return Result.success(profiles.find { it.id == profileId })
        }

        override suspend fun hasProfileBackup(profileId: String): Boolean = true

        override suspend fun restoreProfileBackup(profileId: String): Result<Profile> {
            yield()
            restoredIds.add(profileId)
            val target =
                profiles.find { it.id == profileId }
                    ?: return Result.failure(IllegalStateException("missing"))
            return Result.success(target)
        }

        private val validYaml =
            """
            port: 7890
            proxies:
              - name: NodeA
                type: ss
                server: 1.1.1.1
                port: 443
            proxy-groups:
              - name: Proxy
                type: select
                proxies: [NodeA]
            """.trimIndent()
    }

    private fun createProfileCoordinator(
        coordinatorScope: CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        store: FakeProfileStore,
        loadCoreHandler: suspend (String) -> Boolean,
        toasts: MutableList<String>,
    ): ProfileCoordinator {
        val serviceState = MutableStateFlow(ConnectionStatus.Disconnected)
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
                ) {
                    toasts.add(message)
                }
            }
        val coreEnv =
            object : CoreControlEnvironment {
                override suspend fun initCore() = Unit

                override suspend fun loadCoreConfig(path: String): Boolean = loadCoreHandler(path)

                override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = true

                override suspend fun updateGeoDatabase(): Boolean = true
            }
        val vpnEnv =
            object : VpnServiceEnvironment {
                override val serviceState: StateFlow<ConnectionStatus> = serviceState
                override val appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
                override val serviceErrors = MutableStateFlow<String?>(null)
                override val isVpnRunning: Boolean get() = false

                override fun clearServiceError() = Unit

                override fun ensureTotalTrafficLoaded() = Unit

                override fun startVpn() = Unit

                override fun stopVpn() = Unit

                override fun restartVpn() = Unit
            }
        val proxyGroupCoordinator =
            ProxyGroupCoordinator(
                scope = coordinatorScope,
                ioDispatcher = dispatcher,
                serviceState = serviceState,
                proxyEnv = proxyEnv,
                delayEnv = delayEnv,
                feedbackEnv = feedbackEnv,
                fileExists = { true },
                readFileText = { validYaml },
            )
        return ProfileCoordinator(
            scope = coordinatorScope,
            ioDispatcher = dispatcher,
            profileStore = store,
            coreEnv = coreEnv,
            vpnEnv = vpnEnv,
            feedbackEnv = feedbackEnv,
            proxyGroupCoordinator = proxyGroupCoordinator,
            shouldAutoUpdateProfiles = { false },
            onCloseAllConnections = {},
            fileExists = { true },
            nowMillis = { 1_000L },
        )
    }

    @Test
    fun `ProfileCoordinator write transactions survive caller cancellation and complete on coordinator scope`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Existing", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store = FakeProfileStore(listOf(p1), mutableMapOf("p1" to validYaml))
            val toasts = mutableListOf<String>()
            var loadGate = CompletableDeferred<Boolean>()
            val loadedPaths = mutableListOf<String>()

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = { path ->
                        val ok = loadGate.await()
                        loadedPaths.add(path)
                        ok
                    },
                    toasts = toasts,
                )

            // 1. addProfile: cancel caller while loadCoreConfig is in-flight
            var callerCancelled = false
            val addCaller =
                launch {
                    try {
                        coordinator.addProfile("Remote", "https://example.com/sub")
                    } catch (e: CancellationException) {
                        callerCancelled = true
                        throw e
                    }
                }
            runCurrent()
            assertTrue(coordinator.isAddingProfile.value)
            addCaller.cancel()
            runCurrent()
            assertTrue("Caller must observe CancellationException", callerCancelled)
            assertTrue("isAddingProfile must stay true while coordinator transaction runs", coordinator.isAddingProfile.value)

            loadGate.complete(true)
            runCurrent()
            assertFalse("isAddingProfile must reset after background transaction finishes", coordinator.isAddingProfile.value)
            assertTrue(loadedPaths.contains("/fake/new-remote.yaml"))
            assertTrue(coordinator.profiles.value.any { it.id == "new-remote" && it.isSelected })

            // 2. importLocalProfile
            loadGate = CompletableDeferred()
            val importCaller = launch { coordinator.importLocalProfile("Local", validYaml) }
            runCurrent()
            importCaller.cancel()
            runCurrent()
            loadGate.complete(true)
            runCurrent()
            assertTrue(loadedPaths.contains("/fake/new-local.yaml"))
            assertFalse(coordinator.isAddingProfile.value)

            // 3. saveProfileYaml
            loadGate = CompletableDeferred()
            val yamlCaller = launch { coordinator.saveProfileYaml("new-local", validYaml) }
            runCurrent()
            yamlCaller.cancel()
            runCurrent()
            loadGate.complete(true)
            runCurrent()
            assertEquals(1, store.writeCount)

            // 4. saveProfileRules
            loadGate = CompletableDeferred()
            val rulesCaller =
                launch {
                    coordinator.saveProfileRules(
                        "new-local",
                        listOf(ClashRule(type = "DOMAIN-SUFFIX", payload = "google.com", policy = "Proxy")),
                    )
                }
            runCurrent()
            rulesCaller.cancel()
            runCurrent()
            loadGate.complete(true)
            runCurrent()
            assertEquals(2, store.writeCount)

            // 5. saveProfileProxies
            loadGate = CompletableDeferred()
            val proxiesCaller =
                launch {
                    coordinator.saveProfileProxies(
                        "new-local",
                        listOf(mapOf("name" to "NodeA", "type" to "ss", "server" to "1.1.1.1", "port" to 443)),
                    )
                }
            runCurrent()
            proxiesCaller.cancel()
            runCurrent()
            loadGate.complete(true)
            runCurrent()
            assertEquals(3, store.writeCount)

            // 6. restoreProfileBackup
            loadGate = CompletableDeferred()
            val restoreCaller = launch { coordinator.restoreProfileBackup("new-local") }
            runCurrent()
            restoreCaller.cancel()
            runCurrent()
            loadGate.complete(true)
            runCurrent()
            assertEquals(listOf("new-local"), store.restoredIds)
            assertTrue(toasts.any { it.contains("到上次备份") })
        }

    @Test
    fun `ProfileCoordinator import rollback runs under NonCancellable even if coordinator scope is cancelled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
            val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/fake/p1.yaml", isSelected = false)
            val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/fake/p2.yaml", isSelected = true)
            val store = FakeProfileStore(listOf(p1, p2), mutableMapOf("p1" to validYaml, "p2" to validYaml))
            val toasts = mutableListOf<String>()
            val loadGate = CompletableDeferred<Boolean>()

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = { loadGate.await() },
                    toasts = toasts,
                )
            // Load initial profiles so previousSelectedId == "p2"
            coordinator.loadSavedProfiles()
            loadGate.complete(true)
            runCurrent()

            val coordinator2 =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = { path ->
                        if (path == "/fake/new-remote.yaml") {
                            // Simulate coordinatorScope cancellation right as native load fails
                            coordinatorScope.cancel()
                            false
                        } else {
                            true
                        }
                    },
                    toasts = toasts,
                )
            coordinator2.loadSavedProfiles()
            runCurrent()
            assertEquals(
                "p2",
                coordinator2.profiles.value
                    .first { it.isSelected }
                    .id,
            )

            val job =
                launch {
                    runCatching { coordinator2.addProfile("Broken", "https://example.com/broken") }
                }
            runCurrent()
            job.join()

            assertTrue("Temporary broken profile must be deleted", store.deletedIds.contains("new-remote"))
            assertTrue("Previous selected profile p2 must be restored", store.selectedIds.contains("p2"))
            assertEquals(
                "p2",
                coordinator2.profiles.value
                    .first { it.isSelected }
                    .id,
            )
            assertFalse(coordinator2.isAddingProfile.value)
        }

    @Test
    fun `ProfileCoordinator persistAndApplyProfileYaml rollback runs under NonCancellable on scope cancel`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
            val p1 = Profile(id = "p1", name = "Active", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store = FakeProfileStore(listOf(p1), mutableMapOf("p1" to validYaml))
            val toasts = mutableListOf<String>()
            var loadAttempt = 0

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = {
                        loadAttempt++
                        if (loadAttempt == 1) {
                            // Simulate coordinatorScope cancellation right as reload fails
                            coordinatorScope.cancel()
                            false
                        } else {
                            true
                        }
                    },
                    toasts = toasts,
                )

            val job =
                launch {
                    runCatching { coordinator.saveProfileYaml("p1", validYaml) }
                }
            runCurrent()
            job.join()

            assertEquals(1, store.writeCount)
            assertEquals(listOf("p1"), store.restoredIds)
            assertEquals("Core must be reloaded with restored backup", 2, loadAttempt)
        }

    @Test
    fun `ProfileCoordinator import rollback runs under NonCancellable when loadCoreConfig throws CancellationException`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
            val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/fake/p1.yaml", isSelected = false)
            val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/fake/p2.yaml", isSelected = true)
            val store = FakeProfileStore(listOf(p1, p2), mutableMapOf("p1" to validYaml, "p2" to validYaml))
            val toasts = mutableListOf<String>()

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = { path ->
                        if (path == "/fake/new-remote.yaml") {
                            coordinatorScope.cancel()
                            throw CancellationException("native load cancelled")
                        } else {
                            true
                        }
                    },
                    toasts = toasts,
                )
            coordinator.loadSavedProfiles()
            runCurrent()

            var observedCancellation: Throwable? = null
            val job =
                launch {
                    try {
                        coordinator.addProfile("CancelledRemote", "https://example.com/cancelled")
                    } catch (e: CancellationException) {
                        observedCancellation = e
                        throw e
                    }
                }
            runCurrent()
            job.join()

            assertTrue("CancellationException 必须向上传播", observedCancellation is CancellationException)
            assertTrue("临时导入配置必须被删除", store.deletedIds.contains("new-remote"))
            assertTrue("原选中配置 p2 必须被恢复", store.selectedIds.contains("p2"))
            assertEquals(
                "p2",
                coordinator.profiles.value
                    .first { it.isSelected }
                    .id,
            )
            assertFalse("导入忙碌标志必须归位", coordinator.isAddingProfile.value)
        }

    @Test
    fun `ProfileCoordinator persistAndApplyProfileYaml rollback runs under NonCancellable when loadCoreConfig throws CancellationException`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
            val p1 = Profile(id = "p1", name = "Active", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val store = FakeProfileStore(listOf(p1), mutableMapOf("p1" to validYaml))
            val toasts = mutableListOf<String>()
            var loadAttempt = 0

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = {
                        loadAttempt++
                        if (loadAttempt == 1) {
                            coordinatorScope.cancel()
                            throw CancellationException("native load cancelled")
                        } else {
                            true
                        }
                    },
                    toasts = toasts,
                )

            var observedCancellation: Throwable? = null
            val job =
                launch {
                    try {
                        coordinator.saveProfileYaml("p1", validYaml)
                    } catch (e: CancellationException) {
                        observedCancellation = e
                        throw e
                    }
                }
            runCurrent()
            job.join()

            assertTrue("CancellationException 必须向上传播", observedCancellation is CancellationException)
            assertEquals(1, store.writeCount)
            assertEquals(listOf("p1"), store.restoredIds)
            assertEquals("回滚后必须重新加载备份配置", 2, loadAttempt)
        }

    @Test
    fun `ProfileCoordinator active updateProfile rollback runs under NonCancellable when loadCoreConfig throws CancellationException`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
            val p1 = Profile(id = "p1", name = "ActiveSub", url = "https://example.com/sub", filePath = "/fake/p1.yaml", updatedAt = 1L, isSelected = true)
            val updatedP1 = p1.copy(updatedAt = 2L)
            val store =
                FakeProfileStore(listOf(p1), mutableMapOf("p1" to validYaml)).apply {
                    updateProfileHandler = {
                        profiles[0] = updatedP1
                        Result.success(profiles.toList() to updatedP1)
                    }
                }
            val toasts = mutableListOf<String>()
            var loadAttempt = 0

            val coordinator =
                createProfileCoordinator(
                    coordinatorScope = coordinatorScope,
                    dispatcher = dispatcher,
                    store = store,
                    loadCoreHandler = {
                        loadAttempt++
                        when (loadAttempt) {
                            // 第 1 次为 loadSavedProfiles
                            1 -> {
                                true
                            }

                            // 第 2 次为更新后加载，模拟真实取消异常
                            2 -> {
                                coordinatorScope.cancel()
                                throw CancellationException("native update load cancelled")
                            }

                            // 第 3 次为 NonCancellable 回滚重载
                            else -> {
                                true
                            }
                        }
                    },
                    toasts = toasts,
                )
            coordinator.loadSavedProfiles()
            runCurrent()

            coordinator.updateProfile("p1")
            runCurrent()

            assertEquals(listOf("p1"), store.restoredIds)
            assertEquals("取消后必须在 NonCancellable 中重新加载旧配置", 3, loadAttempt)
            assertTrue("忙碌标志必须清空", coordinator.busyProfileIds.value.isEmpty())
        }

    @Test
    fun `SettingsCoordinator setProxyPorts completes DataStore write and core reload after caller cancellation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsFlow = MutableStateFlow(AppSettings())
            val settingsStore =
                object : SettingsStore {
                    override val settingsFlow: Flow<AppSettings> = settingsFlow

                    override suspend fun getSnapshot(): AppSettings = settingsFlow.value

                    override suspend fun setAllowLan(enabled: Boolean) = Unit

                    override suspend fun setIpv6Enabled(enabled: Boolean) = Unit

                    override suspend fun setStartOnBoot(enabled: Boolean) = Unit

                    override suspend fun setBypassLan(enabled: Boolean) = Unit

                    override suspend fun setLogLevel(level: String) = Unit

                    override suspend fun setProxyMode(mode: ProxyMode) = Unit

                    override suspend fun setProxyPorts(
                        mixedPort: Int,
                        httpPort: Int,
                        socksPort: Int,
                    ) {
                        settingsFlow.update { it.copy(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort) }
                    }

                    override suspend fun setAutoUpdateProfiles(enabled: Boolean) = Unit

                    override suspend fun setPerAppMode(mode: PerAppMode) = Unit

                    override suspend fun togglePerAppPackage(packageName: String) = Unit

                    override suspend fun setPerAppPackages(packages: Set<String>) = Unit

                    override suspend fun setHideSystemApps(hide: Boolean) = Unit

                    override suspend fun setThemeMode(mode: ThemeMode) = Unit

                    override suspend fun setDynamicColor(enabled: Boolean) = Unit
                }

            val applyGate = CompletableDeferred<Boolean>()
            var appliedSettings: AppSettings? = null
            val toasts = mutableListOf<String>()

            val coreEnv =
                object : CoreControlEnvironment {
                    override suspend fun initCore() = Unit

                    override suspend fun loadCoreConfig(path: String): Boolean = true

                    override suspend fun applySettingsUpdate(settings: AppSettings): Boolean {
                        val ok = applyGate.await()
                        appliedSettings = settings
                        return ok
                    }

                    override suspend fun updateGeoDatabase(): Boolean = true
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

            val coordinator =
                SettingsCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    coreEnv = coreEnv,
                    feedbackEnv = feedbackEnv,
                    isVpnRunning = { false },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onSyncSelectors = {},
                    onCloseAllConnections = {},
                )

            var callerCancelled = false
            val callerJob =
                launch {
                    try {
                        coordinator.setProxyPorts(8892, 8890, 8891)
                    } catch (e: CancellationException) {
                        callerCancelled = true
                        throw e
                    }
                }
            runCurrent()
            // DataStore already updated, now suspended in applySettingsUpdate
            assertEquals(8892, settingsFlow.value.mixedPort)

            callerJob.cancel()
            runCurrent()
            assertTrue("Caller must observe CancellationException", callerCancelled)

            // Release core reload -> transaction finishes on coordinator scope and shows toast
            applyGate.complete(true)
            runCurrent()
            assertEquals(8892, appliedSettings?.mixedPort)
            assertEquals(8890, appliedSettings?.httpPort)
            assertEquals(8891, appliedSettings?.socksPort)
            assertTrue(toasts.any { it.contains("8892 / 8890 / 8891") })
        }
}
