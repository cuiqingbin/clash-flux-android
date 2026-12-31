package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 负责应用设置流管理、内核运行时设置串行应用、端口校验与 Geo 数据库更新。
 */
internal class SettingsCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val coreEnv: CoreControlEnvironment,
    private val feedbackEnv: UiFeedbackEnvironment,
    private val isVpnRunning: () -> Boolean,
    private val activeProfilePath: () -> String?,
    private val fileExists: (String) -> Boolean,
    private val onSyncSelectors: suspend () -> Unit,
    private val onCloseAllConnections: suspend () -> Unit
) {
    val settingsState: StateFlow<AppSettings> = settingsStore.settingsFlow
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    val selectedMode: StateFlow<ProxyMode> = settingsState
        .map { it.proxyMode }
        .stateIn(scope, SharingStarted.Eagerly, ProxyMode.Rule)

    private val _isUpdatingGeo = MutableStateFlow(false)
    val isUpdatingGeo: StateFlow<Boolean> = _isUpdatingGeo.asStateFlow()

    private val settingsApplyMutex = Mutex()

    fun setProxyMode(mode: ProxyMode) {
        scope.launch(ioDispatcher) {
            settingsApplyMutex.withLock {
                val previousMode = settingsStore.getSnapshot().proxyMode
                settingsStore.setProxyMode(mode)
                applyRuntimeSettingsLocked()
                onSyncSelectors()
                if (previousMode != mode) {
                    onCloseAllConnections()
                }
            }
        }
    }

    fun setAllowLan(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            settingsApplyMutex.withLock {
                settingsStore.setAllowLan(enabled)
                applyRuntimeSettingsLocked()
            }
        }
    }

    fun setIpv6Enabled(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            settingsApplyMutex.withLock {
                settingsStore.setIpv6Enabled(enabled)
                applyRuntimeSettingsLocked()
            }
            if (isVpnRunning()) {
                feedbackEnv.showToast("IPv6 设置已保存，重连 VPN 后更新隧道路由")
            }
        }
    }

    fun setLogLevel(level: String) {
        val normalized = SettingsRepository.normalizeLogLevelSetting(level)
        scope.launch(ioDispatcher) {
            settingsApplyMutex.withLock {
                settingsStore.setLogLevel(normalized)
                applyRuntimeSettingsLocked()
            }
        }
    }

    fun setStartOnBoot(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            settingsStore.setStartOnBoot(enabled)
        }
    }

    fun setAutoUpdateProfiles(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            settingsStore.setAutoUpdateProfiles(enabled)
        }
    }

    suspend fun setProxyPorts(mixedPort: Int, httpPort: Int, socksPort: Int): Result<Unit> {
        val invalid = listOf(mixedPort, httpPort, socksPort).any { it !in 1024..65535 }
        if (invalid) {
            val err = IllegalArgumentException("端口必须在 1024 到 65535 之间")
            feedbackEnv.showToast(err.message!!)
            return Result.failure(err)
        }
        if (setOf(mixedPort, httpPort, socksPort).size != 3) {
            val err = IllegalArgumentException("混合端口、HTTP 端口与 SOCKS5 端口不能重复")
            feedbackEnv.showToast(err.message!!)
            return Result.failure(err)
        }
        if (MihomoControllerClient.CONTROLLER_PORT in listOf(mixedPort, httpPort, socksPort)) {
            val err = IllegalArgumentException("代理端口不能与控制端口 (${MihomoControllerClient.CONTROLLER_PORT}) 冲突")
            feedbackEnv.showToast(err.message!!)
            return Result.failure(err)
        }

        return scope.async(ioDispatcher) {
            settingsApplyMutex.withLock {
                settingsStore.setProxyPorts(mixedPort, httpPort, socksPort)
                applyRuntimeSettingsLocked()
            }
            feedbackEnv.showToast("代理端口已更新 ($mixedPort / $httpPort / $socksPort)")
            Result.success(Unit)
        }.await()
    }

    fun setBypassLan(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            var reloadFailed = false
            settingsApplyMutex.withLock {
                settingsStore.setBypassLan(enabled)
                val selectedPath = activeProfilePath()
                if (selectedPath != null && fileExists(selectedPath)) {
                    val loaded = coreEnv.loadCoreConfig(selectedPath)
                    if (!loaded) {
                        reloadFailed = true
                    } else {
                        onSyncSelectors()
                    }
                }
            }
            if (reloadFailed) {
                feedbackEnv.showToast("规则重载失败，请检查当前配置", long = true)
                return@launch
            }
            if (isVpnRunning()) {
                feedbackEnv.showToast("绕过局域网规则已更新，重连 VPN 后更新系统路由")
            }
        }
    }

    fun setPerAppMode(mode: PerAppMode) {
        scope.launch(ioDispatcher) {
            settingsStore.setPerAppMode(mode)
        }
    }

    fun togglePerAppPackage(packageName: String) {
        scope.launch(ioDispatcher) {
            settingsStore.togglePerAppPackage(packageName)
        }
    }

    fun setPerAppPackages(packages: Set<String>) {
        scope.launch(ioDispatcher) {
            settingsStore.setPerAppPackages(packages)
        }
    }

    fun setHideSystemApps(hide: Boolean) {
        scope.launch(ioDispatcher) {
            settingsStore.setHideSystemApps(hide)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        scope.launch(ioDispatcher) {
            settingsStore.setThemeMode(mode)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            settingsStore.setDynamicColor(enabled)
        }
    }

    fun updateGeoDatabase() {
        if (!_isUpdatingGeo.compareAndSet(expect = false, update = true)) return
        val job = scope.launch(ioDispatcher) {
            try {
                feedbackEnv.showToast("正在请求内核更新 Geo 数据库...")
                val ok = coreEnv.updateGeoDatabase()
                feedbackEnv.showToast(
                    if (ok) "GeoIP / GeoSite 数据库已更新" else "Geo 更新失败，请确认配置已加载且网络畅通",
                    long = !ok
                )
            } finally {
                _isUpdatingGeo.value = false
            }
        }
        job.invokeOnCompletion { _isUpdatingGeo.value = false }
    }

    private suspend fun applyRuntimeSettingsLocked() {
        val updated = settingsStore.getSnapshot()
        val applied = coreEnv.applySettingsUpdate(updated)
        if (!applied) {
            val activePath = activeProfilePath()
            if (activePath != null && fileExists(activePath)) {
                coreEnv.loadCoreConfig(activePath)
            }
        }
    }
}
