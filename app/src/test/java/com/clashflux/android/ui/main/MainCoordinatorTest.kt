package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class MainCoordinatorTest {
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
            type: ss
            server: 10.0.0.3
            port: 8389
            cipher: aes-128-gcm
            password: pass
        proxy-groups:
          - name: Proxy
            type: select
            proxies:
              - Auto
              - NodeA
              - DIRECT
          - name: Auto
            type: url-test
            proxies:
              - NodeB
        rules:
          - MATCH,Proxy
        """.trimIndent()

    @Test
    fun setProxyPorts_validatesRangeAndDistinctnessBeforePersisting() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore = FakeProfileStore()
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                )

            val outOfRange = coordinator.setProxyPorts(80, 7890, 7891)
            assertTrue(outOfRange.isFailure)
            assertTrue(
                outOfRange
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("1024"),
            )

            val duplicate = coordinator.setProxyPorts(7892, 7892, 7891)
            assertTrue(duplicate.isFailure)
            assertTrue(
                duplicate
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("不能重复"),
            )

            val controllerConflict =
                coordinator.setProxyPorts(
                    MihomoControllerClient.CONTROLLER_PORT,
                    7890,
                    7891,
                )
            assertTrue(controllerConflict.isFailure)
            assertTrue(
                controllerConflict
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains(MihomoControllerClient.CONTROLLER_PORT.toString()),
            )
            assertEquals(
                SettingsRepository.DEFAULT_MIXED_PORT,
                SettingsRepository.normalizePort(
                    MihomoControllerClient.CONTROLLER_PORT,
                    SettingsRepository.DEFAULT_MIXED_PORT,
                ),
            )

            val valid = coordinator.setProxyPorts(8892, 8890, 8891)
            assertTrue(valid.isSuccess)
            assertEquals(8892, settingsStore.getSnapshot().mixedPort)
            assertEquals(8890, settingsStore.getSnapshot().httpPort)
            assertEquals(8891, settingsStore.getSnapshot().socksPort)
            assertEquals(1, env.appliedSettings.size)
            assertEquals(8892, env.appliedSettings.single().mixedPort)
        }

    @Test
    fun addProfile_keepsErrorOnFailureAndAppliesCoreOnSuccess() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore().apply {
                    nextAddFailure = IllegalStateException("网络超时")
                }
            val env = FakeMainRuntimeEnvironment()
            val files = mutableMapOf<String, String>()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { path -> path in files },
                    readFileText = { path -> files[path].orEmpty() },
                )

            val failed = coordinator.addProfile("Fail", "https://example.com/sub")
            assertTrue(failed.isFailure)
            assertEquals("网络超时", failed.exceptionOrNull()?.message)
            assertFalse(coordinator.isAddingProfile.value)
            assertTrue(env.loadedConfigPaths.isEmpty())

            profileStore.nextAddFailure = null
            profileStore.yamlByIdWriter = { path, yaml -> files[path] = yaml }
            profileStore.nextYaml = sampleYaml

            val succeeded = coordinator.addProfile("Good", "https://example.com/ok")
            assertTrue(succeeded.isSuccess)
            assertFalse(coordinator.isAddingProfile.value)
            assertEquals(1, coordinator.profiles.value.size)
            assertEquals(1, env.loadedConfigPaths.size)
        }

    @Test
    fun deleteProfile_refusesDeletionWhileUpdating() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val profile =
                Profile(
                    id = "p1",
                    name = "Sub",
                    url = "https://example.com/sub",
                    filePath = "/fake/p1.yaml",
                    isSelected = true,
                )
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore = FakeProfileStore(initialProfiles = listOf(profile), initialYamls = mapOf("p1" to sampleYaml))
            val updateGate = CompletableDeferred<Unit>()
            profileStore.updateGate = updateGate
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )
            coordinator.loadSavedProfiles()
            runCurrent()

            coordinator.updateProfile("p1")
            runCurrent()
            assertTrue("p1" in coordinator.busyProfileIds.value)

            coordinator.deleteProfile("p1")
            runCurrent()
            assertEquals(1, coordinator.profiles.value.size)
            assertTrue(env.toasts.any { it.contains("正在更新中") })

            updateGate.complete(Unit)
            runCurrent()
            assertFalse("p1" in coordinator.busyProfileIds.value)
        }

    @Test
    fun restoreProfileBackup_restoresYamlAndReloadsSelectedCoreConfig() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val profile =
                Profile(
                    id = "p1",
                    name = "BackupTest",
                    url = "",
                    filePath = "/fake/p1.yaml",
                    isSelected = true,
                )
            val files = mutableMapOf("/fake/p1.yaml" to sampleYaml)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(profile),
                    initialYamls = mapOf("p1" to sampleYaml),
                    initialBackups = mapOf("p1" to sampleYaml.replace("NodeA", "NodeRestored")),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { path -> path in files },
                    readFileText = { path -> profileStore.currentYaml(path) },
                )
            coordinator.loadSavedProfiles()
            runCurrent()
            env.loadedConfigPaths.clear()

            assertTrue(coordinator.hasProfileBackup("p1"))
            assertTrue(coordinator.restoreProfileBackup("p1"))
            assertFalse(coordinator.hasProfileBackup("p1"))
            assertEquals(listOf("/fake/p1.yaml"), env.loadedConfigPaths)
            assertTrue(
                coordinator.proxyGroups.value
                    .first()
                    .all
                    .any { it.name == "NodeRestored" },
            )
        }

    @Test
    fun testGroupDelay_deduplicatesAndFallsBackToDirectTcpAndSubGroupRollup() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val profile =
                Profile(
                    id = "p1",
                    name = "DelayTest",
                    url = "",
                    filePath = "/fake/p1.yaml",
                    isSelected = true,
                )
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(profile),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val groupGate = CompletableDeferred<Map<String, Int>?>()
            val env =
                FakeMainRuntimeEnvironment().apply {
                    directDelayResult = 18
                    tcpConnectDelays["10.0.0.3:8389"] = 77
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )
            coordinator.loadSavedProfiles()
            runCurrent()
            env.groupDelayCalls.clear()
            env.testGroupDelayHandler = { groupName ->
                if (groupName == "Proxy") groupGate.await() else emptyMap()
            }

            // First call starts test; second call and node call for same active group must be deduplicated
            coordinator.testGroupDelay("Proxy")
            runCurrent()
            coordinator.testGroupDelay("Proxy")
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()

            assertTrue(
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .all { it.isTesting },
            )

            // Controller returns NodeA=42 and NodeB=77 (sub-group Auto points to NodeB -> rolls up 77 to Auto!)
            groupGate.complete(mapOf("NodeA" to 42, "NodeB" to 77))
            runCurrent()

            assertEquals(listOf("Proxy"), env.groupDelayCalls)
            val proxyGroup = coordinator.proxyGroups.value.first { it.name == "Proxy" }
            assertEquals(42, proxyGroup.all.first { it.name == "NodeA" }.delay)
            assertEquals(18, proxyGroup.all.first { it.name == "DIRECT" }.delay)
            assertEquals(77, proxyGroup.all.first { it.name == "Auto" }.delay)
            assertTrue(proxyGroup.all.none { it.isTesting })
        }

    @Test
    fun start_autoUpdatesOnlyStaleRemoteProfilesWhenEnabled() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val now = 1_000_000_000_000L
            val staleRemote =
                Profile(
                    id = "stale",
                    name = "StaleRemote",
                    url = "https://example.com/stale",
                    filePath = "/fake/stale.yaml",
                    updatedAt = now - MainCoordinator.AUTO_UPDATE_INTERVAL_MS - 1_000L,
                    isSelected = false,
                )
            val freshRemote =
                Profile(
                    id = "fresh",
                    name = "FreshRemote",
                    url = "https://example.com/fresh",
                    filePath = "/fake/fresh.yaml",
                    updatedAt = now - 60_000L,
                    isSelected = true,
                )
            val staleLocal =
                Profile(
                    id = "local",
                    name = "LocalOnly",
                    url = "",
                    filePath = "/fake/local.yaml",
                    updatedAt = now - MainCoordinator.AUTO_UPDATE_INTERVAL_MS - 1_000L,
                    isSelected = false,
                )
            val settingsStore = FakeSettingsStore(AppSettings(autoUpdateProfiles = true))
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(staleRemote, freshRemote, staleLocal),
                    initialYamls = mapOf("stale" to sampleYaml, "fresh" to sampleYaml, "local" to sampleYaml),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                    nowMillis = { now },
                )

            coordinator.start(autoLoadSavedProfiles = true)
            runCurrent()

            assertEquals(listOf("stale"), profileStore.updatedIds)
        }

    @Test
    fun connectingWatchdog_stopsVpnAfterTimeoutAndCancelsWhenConnected() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore = FakeProfileStore()
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    connectTimeoutMs = 5_000L,
                )

            coordinator.start(autoLoadSavedProfiles = false)
            runCurrent()

            env.serviceStateFlow.value = ConnectionStatus.Connecting
            runCurrent()
            advanceTimeBy(4_999L)
            assertEquals(0, env.stopVpnCalls)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, env.stopVpnCalls)
            assertTrue(env.toasts.any { it.contains("连接超时") })

            // Reaching Connected before timeout cancels the watchdog
            env.serviceStateFlow.value = ConnectionStatus.Connecting
            runCurrent()
            advanceTimeBy(2_000L)
            env.serviceStateFlow.value = ConnectionStatus.Connected
            runCurrent()
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(1, env.stopVpnCalls)
        }

    @Test
    fun updateGeoDatabase_togglesBusyFlagAndReportsResultToast() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore = FakeProfileStore()
            val gate = CompletableDeferred<Boolean>()
            val env =
                FakeMainRuntimeEnvironment().apply {
                    geoHandler = { gate.await() }
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                )

            coordinator.updateGeoDatabase()
            runCurrent()
            assertTrue(coordinator.isUpdatingGeo.value)

            gate.complete(true)
            runCurrent()
            assertFalse(coordinator.isUpdatingGeo.value)
            assertTrue(env.toasts.any { it.contains("已更新") })
        }

    @Test
    fun start_deduplicatesConnectedWarmupAndCancelsStaleDelaysOnProfileSwitch() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val yaml2 = sampleYaml.replace("NodeA", "SecondNode")
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to yaml2),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> if (path == "/fake/p2.yaml") yaml2 else sampleYaml },
                )

            coordinator.start(autoLoadSavedProfiles = true)
            runCurrent()
            assertEquals(listOf("Proxy"), env.groupDelayCalls)

            // Start a manual delay test on p1, hold it with gate, switch to p2 before gate resolves
            env.groupDelayCalls.clear()
            val staleGate = CompletableDeferred<Map<String, Int>?>()
            var delayHandlerCalls = 0
            env.testGroupDelayHandler = {
                if (delayHandlerCalls++ == 0) {
                    staleGate.await()
                } else {
                    mapOf("SecondNode" to 55)
                }
            }
            coordinator.testGroupDelay("Proxy")
            runCurrent()

            coordinator.selectProfile("p2")
            runCurrent()
            staleGate.complete(mapOf("NodeA" to 999))
            runCurrent()

            val activeGroup = coordinator.proxyGroups.value.first { it.name == "Proxy" }
            assertTrue(activeGroup.all.any { it.name == "SecondNode" && it.delay == 55 })
            assertTrue(activeGroup.all.none { it.name == "NodeA" })
            assertFalse(activeGroup.all.any { it.isTesting })
        }

    @Test
    fun updateAllRemoteProfiles_updatesConcurrentlyWithoutDroppingProfileUpdates() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val r1 = Profile(id = "r1", name = "R1", url = "https://example.com/1", filePath = "/fake/r1.yaml", updatedAt = 0L, isSelected = true)
            val r2 = Profile(id = "r2", name = "R2", url = "https://example.com/2", filePath = "/fake/r2.yaml", updatedAt = 0L, isSelected = false)
            val r3 = Profile(id = "r3", name = "R3", url = "https://example.com/3", filePath = "/fake/r3.yaml", updatedAt = 0L, isSelected = false)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(r1, r2, r3),
                    initialYamls = mapOf("r1" to sampleYaml, "r2" to sampleYaml, "r3" to sampleYaml),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )
            coordinator.loadSavedProfiles()
            runCurrent()

            coordinator.updateAllRemoteProfiles()
            runCurrent()

            assertEquals(setOf("r1", "r2", "r3"), profileStore.updatedIds.toSet())
            assertTrue(coordinator.profiles.value.all { it.updatedAt == 1L })
            assertTrue(env.toasts.any { it.contains("全部 3 个订阅更新成功") })
        }

    @Test
    fun saveProfileYaml_rejectsInvalidYamlWithoutOverwritingStore() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                )

            val saved = coordinator.saveProfileYaml("p1", "proxies: [unclosed")
            assertFalse(saved)
            assertEquals(sampleYaml, profileStore.readProfileYaml("p1"))
            assertTrue(env.loadedConfigPaths.isEmpty())
            assertTrue(env.toasts.isNotEmpty())
        }

    @Test
    fun saveProfileYaml_rollsBackAndReloadsBackupWhenCoreLoadFails() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env = FakeMainRuntimeEnvironment()
            var loadCalls = 0
            env.loadCoreConfigHandler = {
                loadCalls++
                loadCalls != 1
            }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { profileStore.currentYaml("/fake/p1.yaml") },
                )

            val editedYaml = "$sampleYaml\n# edited\n"
            val saved = coordinator.saveProfileYaml("p1", editedYaml)

            assertFalse(saved)
            assertEquals(sampleYaml, profileStore.readProfileYaml("p1"))
            assertEquals(listOf("/fake/p1.yaml", "/fake/p1.yaml"), env.loadedConfigPaths)
            assertTrue(env.toasts.any { it.contains("自动恢复") })
        }

    @Test
    fun hasPendingVpnRestart_tracksRouteChangesWhileConnectedAndClearsAfterSnapshotSync() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )
            runCurrent()
            assertFalse(coordinator.hasPendingVpnRestart.value)

            env.serviceStateFlow.value = ConnectionStatus.Connected
            env.appliedRouteSnapshotFlow.value =
                VpnRouteSnapshot(
                    perAppMode = PerAppMode.ALL,
                    perAppPackages = emptySet(),
                    ipv6Enabled = false,
                    bypassLan = true,
                )
            runCurrent()
            assertFalse(coordinator.hasPendingVpnRestart.value)

            coordinator.setAllowLan(true)
            runCurrent()
            assertFalse(coordinator.hasPendingVpnRestart.value)

            coordinator.setIpv6Enabled(true)
            runCurrent()
            assertTrue(coordinator.hasPendingVpnRestart.value)

            env.appliedRouteSnapshotFlow.value =
                VpnRouteSnapshot(
                    perAppMode = PerAppMode.ALL,
                    perAppPackages = emptySet(),
                    ipv6Enabled = true,
                    bypassLan = true,
                )
            runCurrent()
            assertFalse(coordinator.hasPendingVpnRestart.value)

            coordinator.setBypassLan(false)
            runCurrent()
            assertTrue(coordinator.hasPendingVpnRestart.value)

            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            runCurrent()
            assertFalse(coordinator.hasPendingVpnRestart.value)
        }

    @Test
    fun selectProfile_rapidSwitchesApplyOnlyLatestSelection() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/fake/p1.yaml", isSelected = false)
            val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val yaml2 = sampleYaml.replace("NodeA", "SecondNode")
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to yaml2),
                ).apply {
                    selectGates["p1"] = CompletableDeferred()
                }
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> if (path == "/fake/p2.yaml") yaml2 else sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            env.loadedConfigPaths.clear()

            coordinator.selectProfile("p1")
            runCurrent()

            coordinator.selectProfile("p2")
            runCurrent()

            assertEquals(
                "p2",
                coordinator.profiles.value
                    .find { it.isSelected }
                    ?.id,
            )
            assertEquals(listOf("/fake/p2.yaml"), env.loadedConfigPaths)
        }

    @Test
    fun deleteProfile_stopsRunningVpnWhenLastProfileRemoved() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "OnlyProfile", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()

            coordinator.deleteProfile("p1")
            runCurrent()

            assertEquals(1, env.stopVpnCalls)
            assertTrue(coordinator.profiles.value.isEmpty())
            assertTrue(coordinator.proxyGroups.value.isEmpty())
            assertTrue(env.toasts.any { it.contains("已删除最后一份配置") })
        }

    @Test
    fun deleteProfile_stopsVpnWhenConnectingAndLastOrUnavailableFallbackRemoved() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "OnlyProfile", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connecting
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(listOf(p1), mapOf("p1" to sampleYaml)),
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            assertFalse("isVpnRunning must remain false while Connecting", env.isVpnRunning)

            coordinator.deleteProfile("p1")
            runCurrent()

            assertEquals(1, env.stopVpnCalls)
            assertTrue(coordinator.profiles.value.isEmpty())
            assertTrue(coordinator.proxyGroups.value.isEmpty())
            assertTrue(env.toasts.any { it.contains("已删除最后一份配置") })

            // Fallback profile exists in store but file is unavailable while Connecting -> must also stop VPN
            val p2 = Profile(id = "p2", name = "Active", url = "", filePath = "/fake/p2.yaml", isSelected = true)
            val p3 = Profile(id = "p3", name = "MissingFile", url = "", filePath = "/fake/missing.yaml", isSelected = false)
            val env2 =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connecting
                }
            val coordinator2 =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(listOf(p2, p3), mapOf("p2" to sampleYaml)),
                    env = env2,
                    fileExists = { path -> path != "/fake/missing.yaml" },
                    readFileText = { sampleYaml },
                )
            coordinator2.loadSavedProfiles()
            runCurrent()
            coordinator2.deleteProfile("p2")
            runCurrent()
            assertEquals(1, env2.stopVpnCalls)
            assertTrue(env2.toasts.any { it.contains("当前配置不可用") })
        }

    @Test
    fun deleteProfile_doesNotStopVpnWhenDisconnectingOrDisconnected() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            for (status in listOf(ConnectionStatus.Disconnecting, ConnectionStatus.Disconnected)) {
                val p1 = Profile(id = "p1", name = "OnlyProfile", url = "", filePath = "/fake/p1.yaml", isSelected = true)
                val env =
                    FakeMainRuntimeEnvironment().apply {
                        serviceStateFlow.value = status
                    }
                val coordinator =
                    MainCoordinator(
                        scope = backgroundScope,
                        ioDispatcher = dispatcher,
                        settingsStore = FakeSettingsStore(AppSettings()),
                        profileStore = FakeProfileStore(listOf(p1), mapOf("p1" to sampleYaml)),
                        env = env,
                        fileExists = { true },
                        readFileText = { sampleYaml },
                    )
                coordinator.loadSavedProfiles()
                runCurrent()

                coordinator.deleteProfile("p1")
                runCurrent()

                assertEquals("stopVpn must not be called in $status", 0, env.stopVpnCalls)
                assertTrue(coordinator.profiles.value.isEmpty())
            }
        }

    @Test
    fun profileOperationsAndColdStartAutoUpdate_doNotBlockOnHangingWarmUpProbe() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val probeGate = CompletableDeferred<Map<String, Int>?>()
            val staleProfile =
                Profile(
                    id = "p1",
                    name = "RemoteStale",
                    url = "https://example.com/sub",
                    filePath = "/fake/p1.yaml",
                    updatedAt = 0L,
                    isSelected = true,
                )
            val p2 =
                Profile(
                    id = "p2",
                    name = "Second",
                    url = "",
                    filePath = "/fake/p2.yaml",
                    isSelected = false,
                )
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(staleProfile, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    testGroupDelayHandler = { probeGate.await() }
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings(autoUpdateProfiles = true)),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                    nowMillis = { MainCoordinator.AUTO_UPDATE_INTERVAL_MS + 10_000L },
                )

            // Cold start triggers autoUpdateStaleRemoteProfiles even while warmup probe hangs
            coordinator.loadSavedProfiles()
            runCurrent()
            assertTrue(
                "autoUpdateStaleRemoteProfiles must not be blocked by hanging warmup",
                profileStore.updatedIds.contains("p1"),
            )

            // Profile mutations return immediately without waiting for hanging warmup
            assertTrue(coordinator.saveProfileYaml("p1", sampleYaml))
            assertTrue(
                coordinator.saveProfileRules(
                    "p1",
                    listOf(ClashRule(type = "DOMAIN-SUFFIX", payload = "example.com", policy = "DIRECT")),
                ),
            )
            assertTrue(
                coordinator.saveProfileProxies(
                    "p1",
                    listOf(mapOf("name" to "NodeA", "type" to "ss", "server" to "1.1.1.1", "port" to 443)),
                ),
            )
            assertTrue(coordinator.restoreProfileBackup("p1"))
            assertTrue(coordinator.addProfile("NewRemote", "https://example.com/new").isSuccess)
            assertTrue(coordinator.importLocalProfile("NewLocal", sampleYaml).isSuccess)
            assertFalse(coordinator.isAddingProfile.value)

            coordinator.selectProfile("p2")
            runCurrent()
            assertEquals(
                "p2",
                coordinator.profiles.value
                    .first { it.isSelected }
                    .id,
            )
        }

    @Test
    fun setProxyMode_globalSyncsGlobalSelectorClosesConnectionsAndFallsBackOnPatchFailure() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "GlobalTest", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val settingsStore = FakeSettingsStore(AppSettings(proxyMode = ProxyMode.Rule))
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    applySettingsResult = false
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            env.loadedConfigPaths.clear()
            env.nativeSelectorPatches.clear()
            env.controllerSelectorPatches.clear()
            env.closeAllConnectionsCalls = 0

            coordinator.setProxyMode(ProxyMode.Global)
            runCurrent()

            assertEquals(ProxyMode.Global, settingsStore.getSnapshot().proxyMode)
            assertEquals(listOf("/fake/p1.yaml"), env.loadedConfigPaths)
            assertTrue(env.nativeSelectorPatches.any { it == (YamlProxyGroupParser.GLOBAL_GROUP_NAME to "NodeA") })
            assertTrue(
                "JNI 成功时应跳过冗余回环 HTTP PUT",
                env.controllerSelectorPatches.isEmpty(),
            )
            assertEquals(1, env.closeAllConnectionsCalls)
        }

    @Test
    fun selectNode_syncsGlobalAndIsolatesSavedSelectorsAcrossProfiles() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "P2", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val yaml2 = sampleYaml.replace("NodeA", "NodeC")
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to yaml2),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> if (path == "/fake/p2.yaml") yaml2 else sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            env.nativeSelectorPatches.clear()
            env.controllerSelectorPatches.clear()

            // Selecting DIRECT on profile p1 must not leak to profile p2's Proxy group
            coordinator.selectNode("Proxy", "DIRECT")
            runCurrent()
            assertEquals(
                "DIRECT",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
            // GLOBAL target still prefers real proxy/group over DIRECT
            assertTrue(env.nativeSelectorPatches.any { it == (YamlProxyGroupParser.GLOBAL_GROUP_NAME to "Auto") })

            coordinator.selectProfile("p2")
            runCurrent()
            assertEquals(
                "NodeC",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
        }

    @Test
    fun testNodeDelay_doesNotFallbackToRawTcpWhenControllerIsReachableOrVpnConnected() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "DelayGuard", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    tcpConnectDelays["10.0.0.2:8388"] = 45
                    liveProxiesResult =
                        mapOf(
                            "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "DIRECT"), -1),
                        )
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()

            // Real proxy delay test returns null (timed out), so UI must report -1 instead of fake 45ms raw TCP
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()

            val nodeA =
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "NodeA" }
            assertEquals(-1, nodeA.delay)
            assertFalse(nodeA.isTesting)
        }

    @Test
    fun addProfile_rollsBackEmptyListOnCoreLoadFailureAndAvoidsDuplicateOnRetry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val files = mutableMapOf<String, String>()
            val profileStore =
                FakeProfileStore().apply {
                    nextYaml = sampleYaml
                    yamlByIdWriter = { path, yaml -> files[path] = yaml }
                }
            val env =
                FakeMainRuntimeEnvironment().apply {
                    loadCoreConfigHandler = { false }
                    lastLoadErrorValue = "内核加载配置超时 (20s)"
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { path -> path in files },
                    readFileText = { path -> files[path].orEmpty() },
                )

            val firstAttempt = coordinator.addProfile("美西洛杉矶", "vless://example")
            assertTrue(firstAttempt.isFailure)
            assertTrue(
                firstAttempt
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("未导入列表"),
            )
            assertTrue(
                firstAttempt
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("内核加载配置超时"),
            )
            assertTrue("Failed import must not remain in UI list", coordinator.profiles.value.isEmpty())
            assertTrue("Failed import must be rolled back from store", profileStore.loadProfiles().isEmpty())
            assertTrue("Failed import must not populate proxy groups", coordinator.proxyGroups.value.isEmpty())
            assertEquals(1, env.toasts.size)

            // Retrying after the core load recovers must result in a single clean profile
            env.loadCoreConfigHandler = { true }
            env.lastLoadErrorValue = null
            val secondAttempt = coordinator.addProfile("美西洛杉矶", "vless://example")
            assertTrue(secondAttempt.isSuccess)
            assertEquals(1, coordinator.profiles.value.size)
            assertEquals(1, profileStore.loadProfiles().size)
            assertEquals(
                "美西洛杉矶",
                coordinator.profiles.value
                    .single()
                    .name,
            )
            assertTrue(
                coordinator.profiles.value
                    .single()
                    .isSelected,
            )
        }

    @Test
    fun addProfile_restoresPreviouslySelectedProfileAndGroupsWhenCoreLoadFails() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Existing", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "Secondary", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val files =
                mutableMapOf(
                    "/fake/p1.yaml" to sampleYaml,
                    "/fake/p2.yaml" to sampleYaml.replace("NodeA", "SecondaryNode"),
                )
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p2, p1),
                    initialYamls = mapOf("p1" to files["/fake/p1.yaml"]!!, "p2" to files["/fake/p2.yaml"]!!),
                ).apply {
                    nextYaml = sampleYaml.replace("NodeA", "BrokenNode")
                    yamlByIdWriter = { path, yaml -> files[path] = yaml }
                }
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { path -> path in files },
                    readFileText = { path -> files[path].orEmpty() },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            assertEquals(
                "p1",
                coordinator.profiles.value
                    .find { it.isSelected }
                    ?.id,
            )
            assertTrue(
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .any { it.name == "NodeA" },
            )

            env.loadCoreConfigHandler = { false }
            env.lastLoadErrorValue = "invalid short-id"
            val failed = coordinator.addProfile("BrokenImport", "vless://broken")
            assertTrue(failed.isFailure)
            assertEquals(2, coordinator.profiles.value.size)
            assertEquals(2, profileStore.loadProfiles().size)
            assertEquals(
                "p1",
                coordinator.profiles.value
                    .find { it.isSelected }
                    ?.id,
            )
            assertEquals("p1", profileStore.loadProfiles().find { it.isSelected }?.id)
            assertTrue(
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .any { it.name == "NodeA" },
            )
            assertFalse(
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .any { it.name == "BrokenNode" },
            )
        }

    @Test
    fun selectNode_allowsLiveSelectorGroupAndBlocksAutoUrlTestGroup() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "LiveSelector", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    liveProxiesResult =
                        mapOf(
                            "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "NodeB", "Auto", "DIRECT"), -1),
                            "Auto" to MihomoControllerClient.LiveProxyInfo("Auto", "URLTest", "NodeB", listOf("NodeB"), -1),
                        )
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings(proxyMode = ProxyMode.Rule)),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            assertEquals(
                "Selector",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .type,
            )
            assertEquals(
                "URLTest",
                coordinator.proxyGroups.value
                    .first { it.name == "Auto" }
                    .type,
            )

            env.nativeSelectorPatches.clear()
            env.controllerSelectorPatches.clear()
            env.toasts.clear()
            // Update live mock response to reflect core switch when syncLiveProxyGroupsFromCore refreshes
            env.liveProxiesResult =
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeB", listOf("NodeA", "NodeB", "Auto", "DIRECT"), -1),
                    "Auto" to MihomoControllerClient.LiveProxyInfo("Auto", "URLTest", "NodeB", listOf("NodeB"), -1),
                )

            coordinator.selectNode("Proxy", "NodeB")
            runCurrent()

            assertEquals(
                "NodeB",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .now,
            )
            assertTrue(env.nativeSelectorPatches.any { it == ("Proxy" to "NodeB") })
            assertTrue(
                "JNI 成功时不应发起冗余回环 HTTP PUT",
                env.controllerSelectorPatches.isEmpty(),
            )
            assertTrue(env.nativeSelectorPatches.any { it == (YamlProxyGroupParser.GLOBAL_GROUP_NAME to "NodeB") })
            assertTrue("Selector group must not show auto-group warning toast", env.toasts.isEmpty())

            // Mode change must still sync live Selector groups back to core
            env.nativeSelectorPatches.clear()
            coordinator.setProxyMode(ProxyMode.Global)
            runCurrent()
            assertTrue(env.nativeSelectorPatches.any { it == ("Proxy" to "NodeB") })

            // True automatic group (URLTest) must remain guarded
            coordinator.selectNode("Auto", "NodeB")
            runCurrent()
            assertTrue(env.toasts.any { it.contains("URLTest 自动策略组") })
        }

    @Test
    fun testNodeDelay_skipsQueryLiveProxiesPreflightAndRespectsProxyDelayResultFallbackRules() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "SingleProbe", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    tcpConnectDelays["10.0.0.2:8388"] = 45
                    tcpConnectDelays["10.0.0.3:8389"] = 67
                    directDelayResult = 22
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            env.queryLiveProxiesCalls = 0

            // 1. Success -> returns controller delay without calling queryLiveProxies
            env.testProxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.Success(88) }
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                88,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "NodeA" }
                    .delay,
            )

            // 2. Disconnected + ProbeFailed -> controller responded, so raw TCP fallback stays blocked
            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            env.testProxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.ProbeFailed }
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                -1,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "NodeA" }
                    .delay,
            )

            // 3. Connected + ControllerUnreachable -> VPN connected, so raw TCP fallback stays blocked
            env.serviceStateFlow.value = ConnectionStatus.Connected
            env.testProxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.ControllerUnreachable }
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                -1,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "NodeA" }
                    .delay,
            )

            // 4. Disconnected + ControllerUnreachable -> raw TCP fallback runs for node and sub-group target
            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            env.testProxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.ControllerUnreachable }
            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                45,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "NodeA" }
                    .delay,
            )

            coordinator.testNodeDelay("Proxy", "Auto")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                67,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "Auto" }
                    .delay,
            )

            // 5. DIRECT falls back to measureDirectHttpDelay when controller probe fails
            env.testProxyDelayHandler = { MihomoControllerClient.ProxyDelayResult.ProbeFailed }
            coordinator.testNodeDelay("Proxy", "DIRECT")
            runCurrent()
            assertEquals(0, env.queryLiveProxiesCalls)
            assertEquals(
                22,
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .first { it.name == "DIRECT" }
                    .delay,
            )
        }

    @Test
    fun logPipeline_coalescesBurstsIn200msWindowEnforcesCapAndSynchronizesClearLogs() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                    logFlushWindowMs = MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS,
                )

            val emissions = mutableListOf<List<LogEntry>>()
            val collectorJob =
                backgroundScope.launch(dispatcher) {
                    coordinator.logs.collect { emissions.add(it) }
                }

            coordinator.start(autoLoadSavedProfiles = false)
            coordinator.setLogsMonitoringActive(true)
            runCurrent()
            emissions.clear()

            // Emit a burst of 1,000 log events within the same 200ms window
            val burstCount = 1_000
            for (i in 1..burstCount) {
                env.logEventsFlow.emit(LogEntry(type = "INFO", payload = "line-$i", timeText = "12:00:00"))
            }
            runCurrent()

            // Before the 200ms flush window completes, _logs must not churn on every line
            assertTrue(coordinator.logs.value.isEmpty())
            assertEquals(0, emissions.size)

            advanceTimeBy(199L)
            runCurrent()
            assertTrue(coordinator.logs.value.isEmpty())
            assertEquals(0, emissions.size)

            advanceTimeBy(1L)
            runCurrent()

            // Entire 1,000-line burst coalesces into a single _logs update (>99% reduction)
            assertEquals(1, emissions.size)
            val snapshot = coordinator.logs.value
            assertEquals(MainCoordinator.MAX_LOG_ENTRIES, snapshot.size)
            assertEquals("line-$burstCount", snapshot.first().payload)
            assertEquals("line-${burstCount - MainCoordinator.MAX_LOG_ENTRIES + 1}", snapshot.last().payload)

            // Continuous traffic across fixed 200ms windows flushes periodically without starvation
            env.logEventsFlow.emit(LogEntry(type = "WARN", payload = "stream-1", timeText = "12:00:01"))
            runCurrent()
            advanceTimeBy(100L)
            runCurrent()
            env.logEventsFlow.emit(LogEntry(type = "WARN", payload = "stream-2", timeText = "12:00:01"))
            runCurrent()
            advanceTimeBy(100L)
            runCurrent()
            assertEquals(2, emissions.size)
            assertEquals(
                "stream-2",
                coordinator.logs.value
                    .first()
                    .payload,
            )
            assertEquals("stream-1", coordinator.logs.value[1].payload)

            // clearLogs cancels pending flush and clears both _logs and buffered entries
            env.logEventsFlow.emit(LogEntry(type = "ERROR", payload = "pending-before-clear", timeText = "12:00:02"))
            runCurrent()
            coordinator.clearLogs()
            assertTrue(coordinator.logs.value.isEmpty())

            advanceTimeBy(MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS * 2)
            runCurrent()
            assertTrue("Cleared buffered logs must not reappear after flush window", coordinator.logs.value.isEmpty())

            // Subsequent log after clearLogs only contains new entries
            env.logEventsFlow.emit(LogEntry(type = "INFO", payload = "fresh-after-clear", timeText = "12:00:03"))
            runCurrent()
            advanceTimeBy(MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS)
            runCurrent()
            assertEquals(listOf("fresh-after-clear"), coordinator.logs.value.map { it.payload })

            collectorJob.cancel()
        }

    @Test
    fun logPipeline_gatesCollectionOnVisibilityAndCancelsPendingFlushOnHide() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                    logFlushWindowMs = MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS,
                )

            coordinator.start(autoLoadSavedProfiles = false)
            runCurrent()

            // Default state: logs monitoring is inactive -> 0 subscribers on logEventsFlow
            assertEquals(0, env.logEventsFlow.subscriptionCount.value)
            repeat(50) { idx ->
                env.logEventsFlow.emit(LogEntry(type = "INFO", payload = "hidden-$idx", timeText = "12:00:00"))
            }
            advanceTimeBy(MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS * 2)
            runCurrent()
            assertTrue("Logs must not be collected while logs tab is hidden", coordinator.logs.value.isEmpty())

            // Activate logs monitoring -> subscribes and flushes incoming logs
            coordinator.setLogsMonitoringActive(true)
            runCurrent()
            assertEquals(1, env.logEventsFlow.subscriptionCount.value)

            env.logEventsFlow.emit(LogEntry(type = "INFO", payload = "visible-1", timeText = "12:00:01"))
            runCurrent()
            advanceTimeBy(MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS)
            runCurrent()
            assertEquals(listOf("visible-1"), coordinator.logs.value.map { it.payload })

            // Queue a new log then hide logs tab before 200ms window -> cancels pending flush & unsubscribes, preserving snapshot
            env.logEventsFlow.emit(LogEntry(type = "WARN", payload = "pending-on-hide", timeText = "12:00:02"))
            runCurrent()
            coordinator.setLogsMonitoringActive(false)
            runCurrent()
            assertEquals(0, env.logEventsFlow.subscriptionCount.value)

            advanceTimeBy(MainCoordinator.DEFAULT_LOG_FLUSH_WINDOW_MS * 2)
            runCurrent()
            assertEquals(
                "Existing snapshot must be preserved without flushing pending entries after hide",
                listOf("visible-1"),
                coordinator.logs.value.map { it.payload },
            )
        }

    @Test
    fun connectionsPolling_doesNotPollWhenMonitoringInactive_andPollsImmediatelyWhenActive() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env = FakeMainRuntimeEnvironment()
            val liveConn =
                ConnectionItem(
                    id = "conn-1",
                    metadata =
                        ConnectionMetadata(
                            network = "tcp",
                            type = "HTTPS",
                            sourceIP = "127.0.0.1",
                            destinationIP = "1.1.1.1",
                            sourcePort = "12345",
                            destinationPort = "443",
                            host = "example.com",
                        ),
                    upload = 128,
                    download = 512,
                    start = "2026-01-01T00:00:00Z",
                    chains = listOf("Proxy", "NodeA"),
                    rule = "MATCH",
                    rulePayload = "",
                )
            env.liveConnectionsResult = listOf(liveConn)

            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )
            coordinator.start(autoLoadSavedProfiles = false)
            env.serviceStateFlow.value = ConnectionStatus.Connected
            runCurrent()

            // While connected on Dashboard or Logs sub-tab (monitoring inactive): 0 polls over 60 seconds
            coordinator.setConnectionsMonitoringActive(false)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(0, env.getLiveConnectionsCalls)
            assertTrue(coordinator.connections.value.isEmpty())

            // Activate monitoring (Connections sub-tab): polls immediately and updates connections
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, env.getLiveConnectionsCalls)
            assertEquals(listOf(liveConn), coordinator.connections.value)

            // Advance 59_000ms -> total 60 calls over 60 seconds (1 immediate + 59 subsequent ticks)
            advanceTimeBy(59_000)
            runCurrent()
            assertEquals(60, env.getLiveConnectionsCalls)

            // Deactivate monitoring (e.g. switch to Dashboard or Logs sub-tab): stops polling and retains snapshot
            coordinator.setConnectionsMonitoringActive(false)
            runCurrent()
            val countAfterStop = env.getLiveConnectionsCalls
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(countAfterStop, env.getLiveConnectionsCalls)
            assertEquals(listOf(liveConn), coordinator.connections.value)

            // Disconnect clears retained connections
            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            runCurrent()
            assertTrue(coordinator.connections.value.isEmpty())
        }

    @Test
    fun saveProfileRulesAndProxies_executeOnInjectedIoDispatcher() =
        runTest {
            val ioExecutor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "test-io-worker")
                }
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = false)
                val readThreads = mutableListOf<String>()
                val writeThreads = mutableListOf<String>()
                val profileStore =
                    FakeProfileStore(
                        initialProfiles = listOf(p1),
                        initialYamls = mapOf("p1" to sampleYaml),
                    ).apply {
                        onReadYaml = { readThreads.add(Thread.currentThread().name) }
                        onWriteYaml = { writeThreads.add(Thread.currentThread().name) }
                    }
                val env = FakeMainRuntimeEnvironment()
                val coordinator =
                    MainCoordinator(
                        scope = backgroundScope,
                        ioDispatcher = ioDispatcher,
                        settingsStore = FakeSettingsStore(AppSettings()),
                        profileStore = profileStore,
                        env = env,
                    )

                val rulesSaved =
                    coordinator.saveProfileRules(
                        "p1",
                        listOf(
                            ClashRule(type = "DOMAIN-SUFFIX", payload = "example.com", policy = "DIRECT"),
                            ClashRule(type = "MATCH", payload = "", policy = "Proxy"),
                        ),
                    )
                assertTrue(rulesSaved)

                val proxiesSaved =
                    coordinator.saveProfileProxies(
                        "p1",
                        listOf(
                            mapOf(
                                "name" to "NodeC",
                                "type" to "ss",
                                "server" to "10.0.0.4",
                                "port" to 8390,
                                "cipher" to "aes-128-gcm",
                                "password" to "pass",
                            ),
                        ),
                    )
                assertTrue(proxiesSaved)

                assertEquals(
                    listOf("test-io-worker", "test-io-worker"),
                    readThreads.map { it.substringBefore(" @coroutine#") },
                )
                assertEquals(
                    listOf("test-io-worker", "test-io-worker"),
                    writeThreads.map { it.substringBefore(" @coroutine#") },
                )
            } finally {
                ioDispatcher.close()
            }
        }

    @Test
    fun connectTimeoutContract_strictlyExceedsNativeLoadTimeout() {
        assertTrue(
            "DEFAULT_CONNECT_TIMEOUT_MS must exceed NATIVE_LOAD_TIMEOUT_MS",
            MainCoordinator.DEFAULT_CONNECT_TIMEOUT_MS > com.clashflux.android.core.MihomoCoreManager.NATIVE_LOAD_TIMEOUT_MS,
        )
        assertEquals(
            com.clashflux.android.core.MihomoCoreManager.NATIVE_LOAD_TIMEOUT_MS + 5_000L,
            MainCoordinator.DEFAULT_CONNECT_TIMEOUT_MS,
        )
    }

    @Test
    fun updateGeoDatabase_andImportProfile_rejectConcurrentTriggersAtomically() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val geoGate = CompletableDeferred<Boolean>()
            var geoCalls = 0
            val env =
                FakeMainRuntimeEnvironment().apply {
                    geoHandler = {
                        geoCalls++
                        geoGate.await()
                    }
                }
            val profileStore =
                FakeProfileStore().apply {
                    nextYaml = sampleYaml
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                )

            coordinator.updateGeoDatabase()
            coordinator.updateGeoDatabase()
            runCurrent()
            assertEquals(1, geoCalls)
            assertTrue(coordinator.isUpdatingGeo.value)

            geoGate.complete(true)
            runCurrent()
            assertFalse(coordinator.isUpdatingGeo.value)

            // Concurrent addProfile / importLocalProfile while addProfile is in-flight
            val remoteAddGate = CompletableDeferred<Unit>()
            profileStore.addGate = remoteAddGate
            val firstRemoteAdd = async { coordinator.addProfile("RemoteA", "https://example.com/a.yaml") }
            runCurrent()
            assertTrue(coordinator.isAddingProfile.value)
            assertEquals(1, profileStore.addCalls)

            val rejectedRemote = coordinator.addProfile("RemoteB", "https://example.com/b.yaml")
            val rejectedLocal = coordinator.importLocalProfile("LocalA", sampleYaml)
            assertTrue(rejectedRemote.isFailure)
            assertTrue(rejectedLocal.isFailure)
            assertTrue(rejectedRemote.exceptionOrNull()?.message?.contains("正在导入配置") == true)
            assertTrue(rejectedLocal.exceptionOrNull()?.message?.contains("正在导入配置") == true)
            assertEquals(1, profileStore.addCalls)

            remoteAddGate.complete(Unit)
            runCurrent()
            assertTrue(firstRemoteAdd.await().isSuccess)
            assertFalse(coordinator.isAddingProfile.value)

            // Concurrent addProfile / importLocalProfile while importLocalProfile is in-flight
            val localAddGate = CompletableDeferred<Unit>()
            profileStore.addGate = localAddGate
            val firstLocalImport = async { coordinator.importLocalProfile("LocalB", sampleYaml) }
            runCurrent()
            assertTrue(coordinator.isAddingProfile.value)
            assertEquals(2, profileStore.addCalls)

            val rejectedRemoteDuringLocal = coordinator.addProfile("RemoteC", "https://example.com/c.yaml")
            val rejectedLocalDuringLocal = coordinator.importLocalProfile("LocalC", sampleYaml)
            assertTrue(rejectedRemoteDuringLocal.isFailure)
            assertTrue(rejectedLocalDuringLocal.isFailure)
            assertEquals(2, profileStore.addCalls)

            localAddGate.complete(Unit)
            runCurrent()
            assertTrue(firstLocalImport.await().isSuccess)
            assertFalse(coordinator.isAddingProfile.value)
        }

    @Test
    fun testGroupDelay_andTestNodeDelay_clearIsTestingFlagInFinallyWhenProbeThrows() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val caughtErrors = mutableListOf<Throwable>()
            val coordinatorScope =
                kotlinx.coroutines.CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() +
                        dispatcher +
                        kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
                            caughtErrors.add(throwable)
                        },
                )
            val p1 = Profile(id = "p1", name = "ErrDelay", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                }
            val coordinator =
                MainCoordinator(
                    scope = coordinatorScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )
            coordinator.loadSavedProfiles()
            runCurrent()

            env.testGroupDelayHandler = { throw IllegalStateException("unexpected controller crash") }
            env.testProxyDelayHandler = { throw IllegalStateException("unexpected node probe crash") }

            coordinator.testGroupDelay("Proxy")
            runCurrent()
            assertTrue(
                "Group delay failure must still clear isTesting in finally",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .none { it.isTesting },
            )

            coordinator.testNodeDelay("Proxy", "NodeA")
            runCurrent()
            assertTrue(
                "Node delay failure must still clear isTesting in finally",
                coordinator.proxyGroups.value
                    .first { it.name == "Proxy" }
                    .all
                    .none { it.isTesting },
            )
            assertEquals(2, caughtErrors.size)
        }

    @Test
    fun vpnLifecycleControls_validateProfilePresenceRunningStateAndCancelConnecting() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settingsStore = FakeSettingsStore(AppSettings())
            val profileStore = FakeProfileStore()
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                )

            // startVpnService delegates directly to env.startVpn
            coordinator.startVpnService()
            assertEquals(1, env.startVpnCalls)
            assertEquals(ConnectionStatus.Connecting, env.serviceStateFlow.value)

            // cancelConnecting stops VPN when Connecting
            coordinator.cancelConnecting()
            assertEquals(1, env.stopVpnCalls)
            assertEquals(ConnectionStatus.Disconnected, env.serviceStateFlow.value)

            // cancelConnecting is a no-op when Disconnected
            coordinator.cancelConnecting()
            assertEquals(1, env.stopVpnCalls)

            // restartVpnIfRunning is a no-op when disconnected
            coordinator.restartVpnIfRunning()
            assertEquals(0, env.restartVpnCalls)

            // restartVpnIfRunning restarts when connected
            env.serviceStateFlow.value = ConnectionStatus.Connected
            coordinator.restartVpnIfRunning()
            assertEquals(1, env.restartVpnCalls)

            // stopVpnService delegates to env.stopVpn
            coordinator.stopVpnService()
            assertEquals(2, env.stopVpnCalls)
        }

    @Test
    fun closeConnection_andCloseAllConnections_updateUiStateAndInvokeController() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    liveConnectionsResult =
                        listOf(
                            ConnectionItem(id = "c1", metadata = ConnectionMetadata(host = "a.com")),
                            ConnectionItem(id = "c2", metadata = ConnectionMetadata(host = "b.com")),
                        )
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )
            coordinator.start(autoLoadSavedProfiles = false)
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(2, coordinator.connections.value.size)

            coordinator.closeConnection("c1")
            runCurrent()
            assertEquals(listOf("c2"), coordinator.connections.value.map { it.id })
            assertEquals(listOf("c1"), env.closedConnectionIds)

            coordinator.closeAllConnections()
            runCurrent()
            assertTrue(coordinator.connections.value.isEmpty())
            assertEquals(1, env.closeAllConnectionsCalls)
        }

    @Test
    fun updateGeoDatabase_showsFailureToastAndResetsFlag() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env =
                FakeMainRuntimeEnvironment().apply {
                    geoHandler = { false }
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )

            coordinator.updateGeoDatabase()
            runCurrent()
            assertFalse(coordinator.isUpdatingGeo.value)
            assertTrue(env.toasts.any { it.contains("失败") })
        }

    @Test
    fun deleteProfile_fallsBackToRemainingProfileAndReloadsCore() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val yaml2 = sampleYaml.replace("NodeA", "FallbackNode")
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to yaml2),
                )
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> if (path == "/fake/p2.yaml") yaml2 else sampleYaml },
                )

            coordinator.loadSavedProfiles()
            runCurrent()
            env.loadedConfigPaths.clear()

            coordinator.deleteProfile("p1")
            runCurrent()

            assertEquals(listOf("p2"), coordinator.profiles.value.map { it.id })
            assertTrue(
                coordinator.profiles.value
                    .single()
                    .isSelected,
            )
            assertEquals(listOf("/fake/p2.yaml"), env.loadedConfigPaths)
            assertEquals(0, env.stopVpnCalls)
        }

    @Test
    fun connectionsPause_stopsPollingAllowsManualCloseAndResumesCleanly() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    liveConnectionsResult =
                        listOf(
                            ConnectionItem(id = "c1", metadata = ConnectionMetadata(host = "a.com")),
                            ConnectionItem(id = "c2", metadata = ConnectionMetadata(host = "b.com")),
                        )
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )
            coordinator.start(autoLoadSavedProfiles = false)
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, env.getLiveConnectionsCalls)
            assertEquals(2, coordinator.connections.value.size)

            coordinator.setConnectionsPaused(true)
            runCurrent()
            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(1, env.getLiveConnectionsCalls)
            assertTrue(coordinator.isConnectionsPaused.value)

            // Closing connections while paused still works without resuming polling
            coordinator.closeConnection("c1")
            runCurrent()
            assertEquals(listOf("c2"), coordinator.connections.value.map { it.id })
            assertTrue(coordinator.isConnectionsPaused.value)
            assertEquals(1, env.getLiveConnectionsCalls)

            coordinator.closeAllConnections()
            runCurrent()
            assertTrue(coordinator.connections.value.isEmpty())
            assertTrue(coordinator.isConnectionsPaused.value)
            assertEquals(1, env.getLiveConnectionsCalls)

            // Resuming immediately polls live connections again
            coordinator.setConnectionsPaused(false)
            runCurrent()
            assertFalse(coordinator.isConnectionsPaused.value)
            assertEquals(2, env.getLiveConnectionsCalls)
            assertEquals(2, coordinator.connections.value.size)
        }

    @Test
    fun telemetryAndConnectionsPause_freezeSnapshotAndResetOnDisconnect() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(),
                    env = env,
                )
            coordinator.start(autoLoadSavedProfiles = false)
            runCurrent()

            val snapshot =
                TelemetrySnapshot(
                    currentSpeed = TrafficStats(128_000L, 64_000L),
                    sessionTraffic = TrafficStats(1_000_000L, 500_000L),
                    totalTraffic = TrafficStats(10_000_000L, 2_000_000L),
                    speedHistory = listOf(TrafficStats(100L, 50L), TrafficStats(200L, 100L)),
                )
            coordinator.setTelemetryPaused(true, snapshot)
            coordinator.setConnectionsPaused(true)
            assertTrue(coordinator.isTelemetryPaused.value)
            assertEquals(snapshot, coordinator.pausedTelemetrySnapshot.value)
            assertTrue(coordinator.isConnectionsPaused.value)

            // Disconnecting resets both pause flags and clears frozen snapshot
            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            runCurrent()
            assertFalse(coordinator.isTelemetryPaused.value)
            assertEquals(null, coordinator.pausedTelemetrySnapshot.value)
            assertFalse(coordinator.isConnectionsPaused.value)
        }

    @Test
    fun profileWriteOperations_onCorruptIndexFailure_degradeSafelyWithToastAndNoCrash() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val corruptMsg = "profiles.json 索引已损坏并已隔离，请手动检查备份"
            val p1 = Profile(id = "p1", name = "Alpha", url = "https://a.example/sub", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "Beta", url = "https://b.example/sub", filePath = "/fake/p2.yaml", isSelected = false)
            val validYaml =
                """
                mode: rule
                proxies:
                  - name: NodeA
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: pwd
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, DIRECT]
                rules:
                  - MATCH,Proxy
                """.trimIndent()
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to validYaml, "p2" to validYaml),
                )
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                }
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> profileStore.currentYaml(path) },
                )
            coordinator.loadSavedProfiles()
            runCurrent()
            env.toasts.clear()

            // 1. selectProfile failure keeps current profiles and emits error toast
            profileStore.nextSelectFailure = IllegalStateException(corruptMsg)
            coordinator.selectProfile("p2")
            runCurrent()
            assertEquals(listOf(p1, p2), coordinator.profiles.value)
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            profileStore.nextSelectFailure = null
            env.toasts.clear()

            // 2. editProfileInfo failure keeps current profiles and emits error toast (no success toast)
            profileStore.nextEditFailure = IllegalStateException(corruptMsg)
            coordinator.editProfileInfo("p1", "Renamed", "https://new.example/sub")
            runCurrent()
            assertEquals(
                "Alpha",
                coordinator.profiles.value
                    .first { it.id == "p1" }
                    .name,
            )
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            assertFalse(env.toasts.any { it.contains("配置信息已更新") })
            profileStore.nextEditFailure = null
            env.toasts.clear()

            // 3. editProfileInfo success emits success toast
            coordinator.editProfileInfo("p1", "AlphaRenamed", "https://a.example/sub")
            runCurrent()
            assertEquals(
                "AlphaRenamed",
                coordinator.profiles.value
                    .first { it.id == "p1" }
                    .name,
            )
            assertTrue(env.toasts.any { it.contains("配置信息已更新") })
            env.toasts.clear()

            // 4. deleteProfile failure keeps profiles and VPN state unchanged
            profileStore.nextDeleteFailure = IllegalStateException(corruptMsg)
            coordinator.deleteProfile("p1")
            runCurrent()
            assertEquals(2, coordinator.profiles.value.size)
            assertEquals(0, env.stopVpnCalls)
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            profileStore.nextDeleteFailure = null
            env.toasts.clear()

            // 5. executeProfileImport rollback failure does not throw and merges rollback error into Result & toast
            env.loadCoreConfigHandler = { false }
            env.lastLoadErrorValue = "bad proxy"
            profileStore.nextDeleteFailure = IllegalStateException(corruptMsg)
            val importResult = coordinator.importLocalProfile("Broken", validYaml)
            assertTrue(importResult.isFailure)
            assertTrue(
                importResult
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains(corruptMsg),
            )
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            profileStore.nextDeleteFailure = null
            env.loadCoreConfigHandler = null
            env.lastLoadErrorValue = null
            env.toasts.clear()

            // 6. saveProfileYaml / saveProfileRules / saveProfileProxies failure degrades cleanly with error toast
            profileStore.nextWriteYamlFailure = IllegalStateException(corruptMsg)
            assertFalse(coordinator.saveProfileYaml("p1", validYaml))
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            env.toasts.clear()

            assertFalse(coordinator.saveProfileRules("p1", listOf(ClashRule(type = "MATCH", payload = "", policy = "DIRECT"))))
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
            env.toasts.clear()

            assertFalse(
                coordinator.saveProfileProxies(
                    "p1",
                    listOf(
                        mapOf(
                            "name" to "NodeB",
                            "type" to "ss",
                            "server" to "2.2.2.2",
                            "port" to 443,
                            "cipher" to "aes-128-gcm",
                            "password" to "pwd",
                        ),
                    ),
                ),
            )
            assertTrue(env.toasts.any { it.contains(corruptMsg) })
        }

    @Test
    fun saveProfileYamlAndSelectProfile_returnImmediatelyWhenCloseAllControllerConnectionsHangs() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val p2 = Profile(id = "p2", name = "P2", url = "", filePath = "/fake/p2.yaml", isSelected = false)
            val yaml2 = sampleYaml.replace("NodeA", "NodeAlt")
            val hangGate = CompletableDeferred<Boolean>()
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    liveConnectionsResult =
                        listOf(
                            ConnectionItem(
                                id = "conn-1",
                                metadata = ConnectionMetadata(host = "example.com", destinationPort = "443"),
                                chains = listOf("Proxy"),
                            ),
                        )
                    closeAllConnectionsHandler = { hangGate.await() }
                }
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1, p2),
                    initialYamls = mapOf("p1" to sampleYaml, "p2" to yaml2),
                )
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { path -> if (path == "/fake/p2.yaml") yaml2 else sampleYaml },
                )

            coordinator.start(autoLoadSavedProfiles = true)
            coordinator.setConnectionsMonitoringActive(true)
            runCurrent()
            assertEquals(1, coordinator.connections.value.size)

            // 1. saveProfileYaml：closeAllControllerConnections 挂起时仍立即返回 true、清空连接并触发延迟预热
            env.groupDelayCalls.clear()
            val saveDeferred = async { coordinator.saveProfileYaml("p1", sampleYaml) }
            runCurrent()
            assertTrue("saveProfileYaml 不得被挂起的连接清理阻塞", saveDeferred.isCompleted)
            assertTrue(saveDeferred.await())
            assertTrue("保存后应立即清空 UI 活跃连接", coordinator.connections.value.isEmpty())
            assertTrue("保存后应立即调度主组延迟预热", env.groupDelayCalls.contains("Proxy"))
            assertFalse("后台连接清理仍在挂起状态", hangGate.isCompleted)

            // 2. selectProfile：切换配置同样不被挂起的连接清理阻塞
            env.groupDelayCalls.clear()
            coordinator.selectProfile("p2")
            runCurrent()
            assertEquals(
                "p2",
                coordinator.profiles.value
                    .first { it.isSelected }
                    .id,
            )
            assertTrue(coordinator.connections.value.isEmpty())
            assertTrue("切换配置后应立即调度主组延迟预热", env.groupDelayCalls.contains("Proxy"))

            hangGate.complete(true)
            runCurrent()
        }

    @Test
    fun onConnected_skipsRedundantGlobalSyncWhenLiveGlobalMatchesTargetAndSyncsWhenMismatched() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val env = FakeMainRuntimeEnvironment()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = FakeProfileStore(listOf(p1), mapOf("p1" to sampleYaml)),
                    env = env,
                    fileExists = { true },
                    readFileText = { sampleYaml },
                )

            coordinator.start(autoLoadSavedProfiles = true)
            runCurrent()
            env.nativeSelectorPatches.clear()
            env.controllerSelectorPatches.clear()

            // 1. 实时快照中 GLOBAL.now 已等于期望目标 NodeA -> onConnected 不再触发冗余 GLOBAL 同步
            env.liveProxiesResult =
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "DIRECT"), 0),
                    "GLOBAL" to MihomoControllerClient.LiveProxyInfo("GLOBAL", "Selector", "NodeA", listOf("Proxy", "NodeA", "DIRECT"), 0),
                )
            env.serviceStateFlow.value = ConnectionStatus.Connected
            runCurrent()

            assertTrue(
                "GLOBAL.now 已匹配目标时不应调用 patchNativeSelector(GLOBAL)",
                env.nativeSelectorPatches.none { it.first == YamlProxyGroupParser.GLOBAL_GROUP_NAME },
            )
            assertTrue(
                "GLOBAL.now 已匹配目标时不应调用 selectControllerProxy(GLOBAL)",
                env.controllerSelectorPatches.none { it.first == YamlProxyGroupParser.GLOBAL_GROUP_NAME },
            )

            // 2. 实时快照中 GLOBAL.now 为 DIRECT（与期望目标 NodeA 不一致）-> onConnected 触发 GLOBAL 同步
            env.serviceStateFlow.value = ConnectionStatus.Disconnected
            runCurrent()
            env.liveProxiesResult =
                mapOf(
                    "Proxy" to MihomoControllerClient.LiveProxyInfo("Proxy", "Selector", "NodeA", listOf("NodeA", "DIRECT"), 0),
                    "GLOBAL" to MihomoControllerClient.LiveProxyInfo("GLOBAL", "Selector", "DIRECT", listOf("Proxy", "NodeA", "DIRECT"), 0),
                )
            env.serviceStateFlow.value = ConnectionStatus.Connected
            runCurrent()

            assertTrue(
                "GLOBAL.now 与目标不一致时应触发同步",
                env.nativeSelectorPatches.contains(YamlProxyGroupParser.GLOBAL_GROUP_NAME to "NodeA"),
            )
        }

    @Test
    fun saveProfileYamlAndImportLocal_avoidDiskRereadAndDoNotWaitForSlowConnectionCleanup() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "P1", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            var diskReadCount = 0
            val env =
                FakeMainRuntimeEnvironment().apply {
                    serviceStateFlow.value = ConnectionStatus.Connected
                    loadCoreConfigHandler = {
                        delay(100)
                        true
                    }
                    closeAllConnectionsHandler = {
                        delay(8_000)
                        true
                    }
                }
            val profileStore =
                FakeProfileStore(
                    initialProfiles = listOf(p1),
                    initialYamls = mapOf("p1" to sampleYaml),
                )
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = FakeSettingsStore(AppSettings()),
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = {
                        diskReadCount++
                        sampleYaml
                    },
                )

            val startMs = testScheduler.currentTime
            assertTrue(coordinator.saveProfileYaml("p1", sampleYaml))
            val saveElapsedMs = testScheduler.currentTime - startMs

            assertEquals("编辑保存复用内存 YAML，磁盘读取次数应为 0", 0, diskReadCount)
            assertEquals("编辑保存耗时应仅等于内核加载耗时 100ms，不被 8000ms 连接清理阻塞", 100L, saveElapsedMs)

            val importStartMs = testScheduler.currentTime
            assertTrue(coordinator.importLocalProfile("Local", sampleYaml).isSuccess)
            val importElapsedMs = testScheduler.currentTime - importStartMs
            assertEquals("本地导入复用内存 YAML，磁盘读取次数应为 0", 0, diskReadCount)
            assertEquals("本地导入耗时应仅等于内核加载耗时 100ms", 100L, importElapsedMs)
        }

    private class FakeSettingsStore(
        initial: AppSettings,
    ) : SettingsStore {
        private val flow = MutableStateFlow(initial)
        override val settingsFlow: Flow<AppSettings> = flow

        override suspend fun getSnapshot(): AppSettings = flow.value

        override suspend fun setAllowLan(enabled: Boolean) {
            flow.update { it.copy(allowLan = enabled) }
        }

        override suspend fun setIpv6Enabled(enabled: Boolean) {
            flow.update { it.copy(ipv6Enabled = enabled) }
        }

        override suspend fun setStartOnBoot(enabled: Boolean) {
            flow.update { it.copy(startOnBoot = enabled) }
        }

        override suspend fun setBypassLan(enabled: Boolean) {
            flow.update { it.copy(bypassLan = enabled) }
        }

        override suspend fun setLogLevel(level: String) {
            flow.update { it.copy(logLevel = level) }
        }

        override suspend fun setProxyMode(mode: ProxyMode) {
            flow.update { it.copy(proxyMode = mode) }
        }

        override suspend fun setProxyPorts(
            mixedPort: Int,
            httpPort: Int,
            socksPort: Int,
        ) {
            flow.update { it.copy(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort) }
        }

        override suspend fun setAutoUpdateProfiles(enabled: Boolean) {
            flow.update { it.copy(autoUpdateProfiles = enabled) }
        }

        override suspend fun setPerAppMode(mode: PerAppMode) {
            flow.update { it.copy(perAppMode = mode) }
        }

        override suspend fun togglePerAppPackage(packageName: String) {
            flow.update { cur ->
                val next =
                    cur.perAppPackages.toMutableSet().apply {
                        if (!add(packageName)) remove(packageName)
                    }
                cur.copy(perAppPackages = next)
            }
        }

        override suspend fun setPerAppPackages(packages: Set<String>) {
            flow.update { it.copy(perAppPackages = packages) }
        }

        override suspend fun setHideSystemApps(hide: Boolean) {
            flow.update { it.copy(hideSystemApps = hide) }
        }

        override suspend fun setThemeMode(mode: ThemeMode) {
            flow.update { it.copy(themeMode = mode) }
        }

        override suspend fun setDynamicColor(enabled: Boolean) {
            flow.update { it.copy(dynamicColor = enabled) }
        }
    }

    private class FakeProfileStore(
        initialProfiles: List<Profile> = emptyList(),
        initialYamls: Map<String, String> = emptyMap(),
        initialBackups: Map<String, String> = emptyMap(),
    ) : ProfileStore {
        private val list = initialProfiles.toMutableList()
        private val yamls = initialYamls.toMutableMap()
        private val backups = initialBackups.toMutableMap()
        var nextAddFailure: Throwable? = null
        var nextSelectFailure: Throwable? = null
        var nextEditFailure: Throwable? = null
        var nextDeleteFailure: Throwable? = null
        var nextWriteYamlFailure: Throwable? = null
        var nextYaml: String = ""
        var yamlByIdWriter: ((String, String) -> Unit)? = null
        var addGate: CompletableDeferred<Unit>? = null
        var addCalls = 0
        var updateGate: CompletableDeferred<Unit>? = null
        val selectGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val updatedIds = mutableListOf<String>()
        var onReadYaml: (() -> Unit)? = null
        var onWriteYaml: (() -> Unit)? = null

        fun currentYaml(filePath: String): String {
            val id = list.find { it.filePath == filePath }?.id ?: return ""
            return yamls[id].orEmpty()
        }

        override suspend fun loadProfiles(): List<Profile> = list.toList()

        override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> {
            selectGates[profileId]?.await()
            nextSelectFailure?.let { return Result.failure(it) }
            for (i in list.indices) {
                list[i] = list[i].copy(isSelected = list[i].id == profileId)
            }
            return Result.success(list.toList() to list.find { it.isSelected })
        }

        override suspend fun addProfile(
            nameInput: String,
            rawInput: String,
        ): Result<Pair<List<Profile>, Profile>> {
            addCalls++
            addGate?.await()
            nextAddFailure?.let { return Result.failure(it) }
            val id = UUID.randomUUID().toString()
            val path = "/fake/$id.yaml"
            yamls[id] = nextYaml
            yamlByIdWriter?.invoke(path, nextYaml)
            for (i in list.indices) list[i] = list[i].copy(isSelected = false)
            val created = Profile(id = id, name = nameInput, url = rawInput, filePath = path, isSelected = true)
            list.add(created)
            return Result.success(list.toList() to created)
        }

        override suspend fun importLocalYamlProfile(
            nameInput: String,
            yamlText: String,
        ): Result<Pair<List<Profile>, Profile>> {
            nextYaml = yamlText
            return addProfile(nameInput, "")
        }

        override suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>> {
            updateGate?.await()
            updatedIds.add(profileId)
            val idx = list.indexOfFirst { it.id == profileId }
            if (idx == -1) return Result.failure(IllegalStateException("Missing"))
            val updated = list[idx].copy(updatedAt = list[idx].updatedAt + 1)
            list[idx] = updated
            return Result.success(list.toList() to updated)
        }

        override suspend fun editProfileInfo(
            profileId: String,
            name: String,
            url: String,
        ): Result<List<Profile>> {
            nextEditFailure?.let { return Result.failure(it) }
            val idx = list.indexOfFirst { it.id == profileId }
            if (idx != -1) list[idx] = list[idx].copy(name = name, url = url)
            return Result.success(list.toList())
        }

        override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> {
            nextDeleteFailure?.let { return Result.failure(it) }
            list.removeAll { it.id == profileId }
            yamls.remove(profileId)
            backups.remove(profileId)
            if (list.isNotEmpty() && list.none { it.isSelected }) {
                list[0] = list[0].copy(isSelected = true)
            }
            return Result.success(list.toList() to list.find { it.isSelected })
        }

        override suspend fun readProfileYaml(profileId: String): String {
            onReadYaml?.invoke()
            return yamls[profileId].orEmpty()
        }

        override suspend fun writeProfileYaml(
            profileId: String,
            content: String,
        ): Result<Profile?> {
            onWriteYaml?.invoke()
            nextWriteYamlFailure?.let { return Result.failure(it) }
            val profile = list.find { it.id == profileId } ?: return Result.success(null)
            yamls[profileId]?.let { backups[profileId] = it }
            yamls[profileId] = content
            return Result.success(profile)
        }

        override suspend fun hasProfileBackup(profileId: String): Boolean = profileId in backups

        override suspend fun restoreProfileBackup(profileId: String): Result<Profile> {
            val profile = list.find { it.id == profileId } ?: return Result.failure(IllegalStateException("Missing"))
            val bak = backups.remove(profileId) ?: return Result.failure(IllegalStateException("No backup"))
            yamls[profileId] = bak
            return Result.success(profile)
        }
    }

    private class FakeMainRuntimeEnvironment : MainRuntimeEnvironment {
        val serviceStateFlow = MutableStateFlow(ConnectionStatus.Disconnected)
        val appliedRouteSnapshotFlow = MutableStateFlow<VpnRouteSnapshot?>(null)
        val serviceErrorsFlow = MutableStateFlow<String?>(null)
        val logEventsFlow = MutableSharedFlow<LogEntry>(extraBufferCapacity = 1024)
        override val serviceState: StateFlow<ConnectionStatus> = serviceStateFlow
        override val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?> = appliedRouteSnapshotFlow
        override val serviceErrors: StateFlow<String?> = serviceErrorsFlow
        override val logEvents: Flow<LogEntry> = logEventsFlow
        override val isVpnRunning: Boolean get() = serviceStateFlow.value == ConnectionStatus.Connected

        val loadedConfigPaths = mutableListOf<String>()
        val appliedSettings = mutableListOf<AppSettings>()
        val groupDelayCalls = mutableListOf<String>()
        val tcpConnectDelays = mutableMapOf<String, Int>()
        val toasts = mutableListOf<String>()
        val nativeSelectorPatches = mutableListOf<Pair<String, String>>()
        val controllerSelectorPatches = mutableListOf<Pair<String, String>>()
        private val selectors = mutableMapOf<String, String>()
        var startVpnCalls = 0
        var stopVpnCalls = 0
        var restartVpnCalls = 0
        val closedConnectionIds = mutableListOf<String>()
        var closeAllConnectionsCalls = 0
        var queryLiveProxiesCalls = 0
        var getLiveConnectionsCalls = 0
        var liveConnectionsResult: List<ConnectionItem>? = emptyList()
        var directDelayResult = -1
        var applySettingsResult = true
        var liveProxiesResult: Map<String, MihomoControllerClient.LiveProxyInfo>? = null
        var loadCoreConfigHandler: (suspend (String) -> Boolean)? = null
        var closeAllConnectionsHandler: (suspend () -> Boolean)? = null
        var lastLoadErrorValue: String? = null
        var testGroupDelayHandler: (suspend (String) -> Map<String, Int>?)? = null
        var testProxyDelayHandler: (suspend (String) -> MihomoControllerClient.ProxyDelayResult)? = null
        var geoHandler: (suspend () -> Boolean)? = null

        override fun clearServiceError() {
            serviceErrorsFlow.value = null
        }

        override fun ensureTotalTrafficLoaded() = Unit

        override fun startVpn() {
            startVpnCalls++
            serviceStateFlow.value = ConnectionStatus.Connecting
        }

        override fun stopVpn() {
            stopVpnCalls++
            serviceStateFlow.value = ConnectionStatus.Disconnected
        }

        override fun restartVpn() {
            restartVpnCalls++
        }

        override suspend fun initCore() = Unit

        override suspend fun loadCoreConfig(path: String): Boolean {
            loadedConfigPaths.add(path)
            return loadCoreConfigHandler?.invoke(path) ?: true
        }

        override fun lastCoreLoadError(): String? = lastLoadErrorValue

        override suspend fun applySettingsUpdate(settings: AppSettings): Boolean {
            appliedSettings.add(settings)
            return applySettingsResult
        }

        override suspend fun updateGeoDatabase(): Boolean = geoHandler?.invoke() ?: false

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
        ): Boolean {
            nativeSelectorPatches.add(groupName to nodeName)
            return true
        }

        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? {
            queryLiveProxiesCalls++
            return liveProxiesResult
        }

        override suspend fun queryNativeGroupNames(): List<String> = emptyList()

        override suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot? = null

        override suspend fun selectControllerProxy(
            groupName: String,
            nodeName: String,
        ): Boolean {
            controllerSelectorPatches.add(groupName to nodeName)
            return true
        }

        override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? {
            groupDelayCalls.add(groupName)
            return testGroupDelayHandler?.invoke(groupName)
        }

        override suspend fun testControllerProxyDelay(proxyName: String): MihomoControllerClient.ProxyDelayResult =
            testProxyDelayHandler?.invoke(proxyName)
                ?: MihomoControllerClient.ProxyDelayResult.ControllerUnreachable

        override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

        override suspend fun measureDirectHttpDelay(): Int = directDelayResult

        override suspend fun measureTcpConnectDelay(
            host: String,
            port: Int,
        ): Int = tcpConnectDelays["$host:$port"] ?: -1

        override suspend fun getLiveConnections(): List<ConnectionItem>? {
            getLiveConnectionsCalls++
            return liveConnectionsResult
        }

        override suspend fun closeControllerConnection(id: String): Boolean {
            closedConnectionIds.add(id)
            return true
        }

        override suspend fun closeAllControllerConnections(): Boolean {
            closeAllConnectionsCalls++
            return closeAllConnectionsHandler?.invoke() ?: true
        }

        override suspend fun showToast(
            message: String,
            long: Boolean,
        ) {
            toasts.add(message)
        }
    }
}
