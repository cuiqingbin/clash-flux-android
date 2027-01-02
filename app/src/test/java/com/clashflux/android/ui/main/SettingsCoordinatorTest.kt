package com.clashflux.android.ui.main

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsCoordinatorTest {
    @Test
    fun `setBypassLan reloads active config syncs selectors and shows vpn reconnect toast when running`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TestSettingsStore(AppSettings(bypassLan = false))
            val toasts = mutableListOf<String>()
            val loadedPaths = mutableListOf<String>()
            var syncSelectorsCalls = 0
            var vpnRunning = false

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = toasts,
                    isVpnRunning = { vpnRunning },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onLoadCoreConfig = { path ->
                        loadedPaths.add(path)
                        true
                    },
                    onSyncSelectors = { syncSelectorsCalls++ },
                )

            // VPN stopped -> reloads config & syncs selectors, no reconnect toast
            coordinator.setBypassLan(true)
            runCurrent()
            assertTrue(store.getSnapshot().bypassLan)
            assertEquals(listOf("/fake/active.yaml"), loadedPaths)
            assertEquals(1, syncSelectorsCalls)
            assertTrue(toasts.isEmpty())

            // VPN running -> reloads config, syncs selectors, and shows reconnect toast
            vpnRunning = true
            coordinator.setBypassLan(false)
            runCurrent()
            assertFalse(store.getSnapshot().bypassLan)
            assertEquals(2, loadedPaths.size)
            assertEquals(2, syncSelectorsCalls)
            assertEquals(listOf("绕过局域网规则已更新，重连 VPN 后更新系统路由"), toasts)
        }

    @Test
    fun `setBypassLan rolls back setting and skips selector sync when core reload fails`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TestSettingsStore(AppSettings(bypassLan = true))
            val toasts = mutableListOf<String>()
            var syncSelectorsCalls = 0

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = toasts,
                    isVpnRunning = { true },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onLoadCoreConfig = { false },
                    onSyncSelectors = { syncSelectorsCalls++ },
                )

            coordinator.setBypassLan(false)
            runCurrent()

            assertTrue("bypassLan must roll back to previous value on reload failure", store.getSnapshot().bypassLan)
            assertEquals(0, syncSelectorsCalls)
            assertEquals(listOf("规则重载失败，已恢复原设置，请检查当前配置"), toasts)
        }

    @Test
    fun `setLogLevel normalizes value and rolls back on apply failure`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TestSettingsStore(AppSettings(logLevel = "info"))
            val toasts = mutableListOf<String>()
            var applySucceeds = true

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = toasts,
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onApplySettings = { applySucceeds },
                    onLoadCoreConfig = { applySucceeds },
                )

            coordinator.setLogLevel("DEBUG")
            runCurrent()
            assertEquals("debug", store.getSnapshot().logLevel)
            assertTrue(toasts.isEmpty())

            applySucceeds = false
            coordinator.setLogLevel("warning")
            runCurrent()
            assertEquals("debug", store.getSnapshot().logLevel)
            assertEquals(listOf("日志级别设置应用失败，已恢复原设置"), toasts)
        }

    @Test
    fun `persistence setters write all preference fields to settings store`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TestSettingsStore(AppSettings())
            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = mutableListOf(),
                )

            coordinator.setStartOnBoot(true)
            coordinator.setAutoUpdateProfiles(true)
            coordinator.setPerAppMode(PerAppMode.PROXY_SELECTED)
            coordinator.togglePerAppPackage("com.example.one")
            coordinator.togglePerAppPackage("com.example.two")
            coordinator.togglePerAppPackage("com.example.one") // toggle off
            runCurrent()

            var snap = store.getSnapshot()
            assertTrue(snap.startOnBoot)
            assertTrue(snap.autoUpdateProfiles)
            assertEquals(PerAppMode.PROXY_SELECTED, snap.perAppMode)
            assertEquals(setOf("com.example.two"), snap.perAppPackages)

            coordinator.setPerAppPackages(setOf("com.example.a", "com.example.b"))
            coordinator.setHideSystemApps(false)
            coordinator.setThemeMode(ThemeMode.DARK)
            coordinator.setDynamicColor(false)
            runCurrent()

            snap = store.getSnapshot()
            assertEquals(setOf("com.example.a", "com.example.b"), snap.perAppPackages)
            assertFalse(snap.hideSystemApps)
            assertEquals(ThemeMode.DARK, snap.themeMode)
            assertFalse(snap.dynamicColor)
        }

    @Test
    fun `runtime setters roll back release mutex and show toast when core throws`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                TestSettingsStore(
                    AppSettings(
                        proxyMode = ProxyMode.Rule,
                        allowLan = false,
                        ipv6Enabled = false,
                        logLevel = "info",
                        bypassLan = true,
                        mixedPort = 7892,
                        httpPort = 7890,
                        socksPort = 7891,
                    ),
                )
            val toasts = mutableListOf<String>()
            var throwOnCore = true

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = toasts,
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onApplySettings = {
                        if (throwOnCore) throw IllegalStateException("core apply boom")
                        true
                    },
                    onLoadCoreConfig = {
                        if (throwOnCore) throw IllegalStateException("core load boom")
                        true
                    },
                )

            coordinator.setProxyMode(ProxyMode.Global)
            coordinator.setAllowLan(true)
            coordinator.setIpv6Enabled(true)
            coordinator.setLogLevel("debug")
            coordinator.setBypassLan(false)
            runCurrent()

            val portResult = coordinator.setProxyPorts(8892, 8890, 8891)
            assertTrue(portResult.isFailure)

            val snap = store.getSnapshot()
            assertEquals(ProxyMode.Rule, snap.proxyMode)
            assertFalse(snap.allowLan)
            assertFalse(snap.ipv6Enabled)
            assertEquals("info", snap.logLevel)
            assertTrue(snap.bypassLan)
            assertEquals(7892, snap.mixedPort)
            assertEquals(7890, snap.httpPort)
            assertEquals(7891, snap.socksPort)
            assertTrue("各异常路径均应给出失败提示", toasts.size >= 5)

            // 确认互斥锁已释放且作用域未取消，后续正常修改可成功执行
            throwOnCore = false
            coordinator.setAllowLan(true)
            runCurrent()
            assertTrue(store.getSnapshot().allowLan)
        }

    @Test
    fun `persistence setter failure shows toast without cancelling scope and setProxyPorts propagates cancellation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                TestSettingsStore(AppSettings(startOnBoot = false, themeMode = ThemeMode.SYSTEM)).apply {
                    throwOnSetStartOnBoot = IllegalStateException("datastore write failed")
                }
            val toasts = mutableListOf<String>()
            var cancelOnApply = false

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = store,
                    toasts = toasts,
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onApplySettings = {
                        if (cancelOnApply) throw CancellationException("cancelled")
                        true
                    },
                )

            coordinator.setStartOnBoot(true)
            runCurrent()
            assertTrue(toasts.any { it.contains("保存设置失败") })

            // 作用域存活，后续持久化设置正常工作
            coordinator.setThemeMode(ThemeMode.DARK)
            runCurrent()
            assertEquals(ThemeMode.DARK, store.getSnapshot().themeMode)

            // setProxyPorts 遇 CancellationException 必须透传、回滚端口且不弹误报提示
            toasts.clear()
            cancelOnApply = true
            val cancelled = runCatching { coordinator.setProxyPorts(8892, 8890, 8891) }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
            assertEquals(7892, store.getSnapshot().mixedPort)
            assertTrue(toasts.isEmpty())
        }

    @Test
    fun `real SettingsRepository IOException triggers failure toast without cancelling scope`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val dataStore = ControllablePreferencesDataStore(failWrites = true)
            val repository = SettingsRepository(dataStore)
            val toasts = mutableListOf<String>()

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = repository,
                    toasts = toasts,
                )

            coordinator.setStartOnBoot(true)
            runCurrent()
            assertTrue("应提示保存设置失败", toasts.any { it.contains("保存设置失败") })
            assertFalse(repository.getSnapshot().startOnBoot)

            // 磁盘恢复可写后，协调器作用域仍存活且后续写入生效
            dataStore.failWrites = false
            toasts.clear()
            coordinator.setThemeMode(ThemeMode.DARK)
            runCurrent()
            assertEquals(ThemeMode.DARK, repository.getSnapshot().themeMode)
            assertTrue(toasts.isEmpty())
        }

    @Test
    fun `real SettingsRepository IOException on setProxyPorts returns failure without calling core or showing success toast`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val dataStore = ControllablePreferencesDataStore(failWrites = true)
            val repository = SettingsRepository(dataStore)
            val toasts = mutableListOf<String>()
            var applySettingsCalls = 0
            var loadCoreConfigCalls = 0

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = repository,
                    toasts = toasts,
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onApplySettings = {
                        applySettingsCalls++
                        true
                    },
                    onLoadCoreConfig = {
                        loadCoreConfigCalls++
                        true
                    },
                )

            val result = coordinator.setProxyPorts(18892, 18890, 18891)
            assertTrue("持久化失败时 setProxyPorts 必须返回 Result.failure", result.isFailure)
            assertEquals(0, applySettingsCalls)
            assertEquals(0, loadCoreConfigCalls)
            assertFalse("不得弹出成功更新端口提示", toasts.any { it.contains("代理端口已更新") })
            assertTrue("应弹出端口应用失败提示", toasts.any { it.contains("代理端口应用失败") })

            // 确认互斥锁已释放，恢复可写后可正常更新端口
            dataStore.failWrites = false
            toasts.clear()
            val retryResult = coordinator.setProxyPorts(18892, 18890, 18891)
            assertTrue(retryResult.isSuccess)
            assertEquals(1, applySettingsCalls)
            assertEquals(18892, repository.getSnapshot().mixedPort)
        }

    @Test
    fun `real SettingsRepository IOException on setIpv6Enabled and setBypassLan while VPN running avoids false success toast`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val dataStore = ControllablePreferencesDataStore(failWrites = true)
            val repository = SettingsRepository(dataStore)
            val toasts = mutableListOf<String>()
            var applySettingsCalls = 0
            var loadCoreConfigCalls = 0

            val coordinator =
                buildCoordinator(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    store = repository,
                    toasts = toasts,
                    isVpnRunning = { true },
                    activeProfilePath = { "/fake/active.yaml" },
                    fileExists = { true },
                    onApplySettings = {
                        applySettingsCalls++
                        true
                    },
                    onLoadCoreConfig = {
                        loadCoreConfigCalls++
                        true
                    },
                )

            coordinator.setIpv6Enabled(true)
            coordinator.setBypassLan(false)
            runCurrent()

            assertEquals(0, applySettingsCalls)
            assertEquals(0, loadCoreConfigCalls)
            assertTrue("IPv6 写入失败应弹出失败提示", toasts.any { it.contains("IPv6 设置应用失败") })
            assertTrue("绕过局域网写入失败应弹出失败提示", toasts.any { it.contains("规则重载失败") })
            assertFalse("不得弹出已保存提示", toasts.any { it.contains("已保存") })
            assertFalse("不得弹出已更新提示", toasts.any { it.contains("已更新") })

            // 恢复可写后互斥锁正常可用
            dataStore.failWrites = false
            toasts.clear()
            coordinator.setIpv6Enabled(true)
            runCurrent()
            assertTrue(repository.getSnapshot().ipv6Enabled)
            assertEquals(1, applySettingsCalls)
        }

    private fun buildCoordinator(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        store: SettingsStore,
        toasts: MutableList<String>,
        isVpnRunning: () -> Boolean = { false },
        activeProfilePath: () -> String? = { null },
        fileExists: (String) -> Boolean = { false },
        onApplySettings: suspend (AppSettings) -> Boolean = { true },
        onLoadCoreConfig: suspend (String) -> Boolean = { true },
        onSyncSelectors: suspend () -> Unit = {},
    ): SettingsCoordinator {
        val coreEnv =
            object : CoreControlEnvironment {
                override suspend fun initCore() = Unit

                override suspend fun loadCoreConfig(path: String): Boolean = onLoadCoreConfig(path)

                override suspend fun applySettingsUpdate(settings: AppSettings): Boolean = onApplySettings(settings)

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
        return SettingsCoordinator(
            scope = scope,
            ioDispatcher = dispatcher,
            settingsStore = store,
            coreEnv = coreEnv,
            feedbackEnv = feedbackEnv,
            isVpnRunning = isVpnRunning,
            activeProfilePath = activeProfilePath,
            fileExists = fileExists,
            onSyncSelectors = onSyncSelectors,
            onCloseAllConnections = {},
        )
    }

    private class TestSettingsStore(
        initial: AppSettings,
    ) : SettingsStore {
        private val flow = MutableStateFlow(initial)
        override val settingsFlow: Flow<AppSettings> = flow
        var throwOnSetStartOnBoot: Throwable? = null

        override suspend fun getSnapshot(): AppSettings = flow.value

        override suspend fun setAllowLan(enabled: Boolean) {
            flow.update { it.copy(allowLan = enabled) }
        }

        override suspend fun setIpv6Enabled(enabled: Boolean) {
            flow.update { it.copy(ipv6Enabled = enabled) }
        }

        override suspend fun setStartOnBoot(enabled: Boolean) {
            throwOnSetStartOnBoot?.let { throw it }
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

    private class ControllablePreferencesDataStore(
        var failWrites: Boolean = false,
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failWrites) {
                throw IOException("simulated disk write failure")
            }
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }
}
