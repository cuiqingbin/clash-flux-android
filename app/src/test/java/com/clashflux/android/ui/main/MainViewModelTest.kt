package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    private class MinimalSettingsStore(
        initial: AppSettings = AppSettings(),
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
            flow.update { s ->
                val next =
                    s.perAppPackages.toMutableSet().apply {
                        if (!add(packageName)) remove(packageName)
                    }
                s.copy(perAppPackages = next)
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

    private class MinimalProfileStore(
        initial: List<Profile>,
    ) : ProfileStore {
        private var profiles = initial
        var loadCalls = 0

        override suspend fun loadProfiles(): List<Profile> {
            loadCalls++
            return profiles
        }

        override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> = Result.success(profiles to profiles.firstOrNull())

        override suspend fun addProfile(
            nameInput: String,
            rawInput: String,
        ) = Result.failure<Pair<List<Profile>, Profile>>(UnsupportedOperationException())

        override suspend fun importLocalYamlProfile(
            nameInput: String,
            yamlText: String,
        ) = Result.failure<Pair<List<Profile>, Profile>>(UnsupportedOperationException())

        override suspend fun updateProfile(profileId: String) = Result.failure<Pair<List<Profile>, Profile>>(UnsupportedOperationException())

        override suspend fun editProfileInfo(
            profileId: String,
            name: String,
            url: String,
        ): Result<List<Profile>> = Result.success(profiles)

        override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> = Result.success(profiles to null)

        override suspend fun readProfileYaml(profileId: String) = ""

        override suspend fun writeProfileYaml(
            profileId: String,
            content: String,
        ): Result<Profile?> = Result.success(null)

        override suspend fun hasProfileBackup(profileId: String) = false

        override suspend fun restoreProfileBackup(profileId: String) = Result.failure<Profile>(UnsupportedOperationException())
    }

    private class MinimalEnv : MainRuntimeEnvironment {
        val serviceStateFlow = MutableStateFlow(ConnectionStatus.Disconnected)
        override val serviceState = serviceStateFlow
        override val appliedRouteSnapshot = MutableStateFlow<VpnRouteSnapshot?>(null)
        override val serviceErrors = MutableStateFlow<String?>(null)
        override val logEvents = MutableSharedFlow<LogEntry>()
        override val isVpnRunning: Boolean get() = serviceStateFlow.value == ConnectionStatus.Connected

        var startCalls = 0
        var stopCalls = 0
        var closedAllCalls = 0
        val closedIds = mutableListOf<String>()

        override fun clearServiceError() = Unit

        override fun ensureTotalTrafficLoaded() = Unit

        override fun startVpn() {
            startCalls++
        }

        override fun stopVpn() {
            stopCalls++
        }

        override fun restartVpn() = Unit

        override suspend fun initCore() = Unit

        override suspend fun loadCoreConfig(path: String) = true

        override fun lastCoreLoadError(): String? = null

        override suspend fun applySettingsUpdate(settings: AppSettings) = true

        override suspend fun updateGeoDatabase() = true

        override fun getSelectorChoice(groupName: String): String? = null

        override fun putSelectorChoice(
            groupName: String,
            nodeName: String,
        ) = Unit

        override fun patchNativeSelector(
            groupName: String,
            nodeName: String,
        ) = true

        override suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>? = null

        override suspend fun queryNativeGroupNames(): List<String> = emptyList()

        override suspend fun queryNativeGroupSnapshot(groupName: String) = null

        override suspend fun selectControllerProxy(
            groupName: String,
            nodeName: String,
        ) = true

        override suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>? = null

        override suspend fun testControllerProxyDelay(proxyName: String) = MihomoControllerClient.ProxyDelayResult.ProbeFailed

        override suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int> = emptyMap()

        override suspend fun measureDirectHttpDelay() = -1

        override suspend fun measureTcpConnectDelay(
            host: String,
            port: Int,
        ) = -1

        override suspend fun getLiveConnections(): List<ConnectionItem>? = emptyList()

        override suspend fun closeControllerConnection(id: String): Boolean {
            closedIds.add(id)
            return true
        }

        override suspend fun closeAllControllerConnections(): Boolean {
            closedAllCalls++
            return true
        }

        override suspend fun showToast(
            message: String,
            long: Boolean,
        ) = Unit
    }

    @Test
    fun `MainViewModelDelegate auto-starts coordinator exposes state flows and forwards actions`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val p1 = Profile(id = "p1", name = "Default", url = "", filePath = "/fake/p1.yaml", isSelected = true)
            val settingsStore = MinimalSettingsStore()
            val profileStore = MinimalProfileStore(listOf(p1))
            val env = MinimalEnv()
            val coordinator =
                MainCoordinator(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    settingsStore = settingsStore,
                    profileStore = profileStore,
                    env = env,
                    fileExists = { true },
                    readFileText = { "proxies: []\nrules:\n  - MATCH,DIRECT\n" },
                )

            val delegate = MainViewModelDelegate(coordinator, autoStart = true)
            runCurrent()

            // init triggers coordinator.start(autoLoadSavedProfiles = true)
            assertTrue(profileStore.loadCalls >= 1)
            assertSame(coordinator.status, delegate.status)
            assertSame(coordinator.settingsState, delegate.settingsState)
            assertSame(coordinator.profiles, delegate.profiles)
            assertSame(coordinator.proxyGroups, delegate.proxyGroups)
            assertSame(coordinator.connections, delegate.connections)
            assertSame(coordinator.logs, delegate.logs)

            // Action forwarding
            delegate.startVpnService()
            assertEquals(1, env.startCalls)
            delegate.stopVpnService()
            assertEquals(1, env.stopCalls)

            delegate.setThemeMode(ThemeMode.DARK)
            delegate.setDynamicColor(false)
            delegate.setPerAppMode(PerAppMode.BYPASS_SELECTED)
            delegate.closeConnection("conn-99")
            delegate.closeAllConnections()
            runCurrent()

            assertEquals(ThemeMode.DARK, settingsStore.getSnapshot().themeMode)
            assertEquals(false, settingsStore.getSnapshot().dynamicColor)
            assertEquals(PerAppMode.BYPASS_SELECTED, settingsStore.getSnapshot().perAppMode)
            assertEquals(listOf("conn-99"), env.closedIds)
            assertEquals(1, env.closedAllCalls)
        }

    @Test
    fun `ProbeClientCache returns base client for null reuses client for same key and rebuilds on change`() {
        val baseClient = OkHttpClient()
        var buildCount = 0
        val cache =
            ProbeClientCache<String>(baseClient) { base, _ ->
                buildCount++
                base.newBuilder().build()
            }

        assertSame(baseClient, cache.resolve(null))
        assertEquals(0, buildCount)

        val net1A = cache.resolve("net-1")
        val net1B = cache.resolve("net-1")
        assertNotSame(baseClient, net1A)
        assertSame(net1A, net1B)
        assertEquals(1, buildCount)

        val net2 = cache.resolve("net-2")
        assertNotSame(net1A, net2)
        assertEquals(2, buildCount)
    }
}
