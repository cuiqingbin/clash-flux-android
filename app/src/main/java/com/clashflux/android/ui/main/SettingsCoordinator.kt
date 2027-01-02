package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.data.SettingsStore
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext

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
    private val onCloseAllConnections: suspend () -> Unit,
) {
    val settingsState: StateFlow<AppSettings> =
        settingsStore.settingsFlow
            .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    val selectedMode: StateFlow<ProxyMode> =
        settingsState
            .map { it.proxyMode }
            .stateIn(scope, SharingStarted.Eagerly, ProxyMode.Rule)

    private val _isUpdatingGeo = MutableStateFlow(false)
    val isUpdatingGeo: StateFlow<Boolean> = _isUpdatingGeo.asStateFlow()

    private val settingsApplyMutex = Mutex()

    fun setProxyMode(mode: ProxyMode) {
        scope.launch(ioDispatcher) {
            var applyFailed = false
            runSuspendCatching {
                settingsApplyMutex.withLock {
                    val previousMode = settingsStore.getSnapshot().proxyMode
                    settingsStore.setProxyMode(mode)
                    val applied =
                        runSuspendCatching { applyRuntimeSettingsLocked() }
                            .getOrDefault(false)
                    if (!applied) {
                        applyFailed = true
                        withContext(NonCancellable) {
                            runSuspendCatching { settingsStore.setProxyMode(previousMode) }
                        }
                        return@withLock
                    }
                    runSuspendCatching { onSyncSelectors() }
                    if (previousMode != mode) {
                        runSuspendCatching { onCloseAllConnections() }
                    }
                }
            }.onFailure {
                applyFailed = true
            }
            if (applyFailed) {
                runSuspendCatching {
                    feedbackEnv.showToast("代理模式应用失败，已恢复原设置", long = true)
                }
            }
        }
    }

    fun setAllowLan(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            var applyFailed = false
            runSuspendCatching {
                settingsApplyMutex.withLock {
                    val previous = settingsStore.getSnapshot().allowLan
                    settingsStore.setAllowLan(enabled)
                    val applied =
                        runSuspendCatching { applyRuntimeSettingsLocked() }
                            .getOrDefault(false)
                    if (!applied) {
                        applyFailed = true
                        withContext(NonCancellable) {
                            runSuspendCatching { settingsStore.setAllowLan(previous) }
                        }
                    }
                }
            }.onFailure {
                applyFailed = true
            }
            if (applyFailed) {
                runSuspendCatching {
                    feedbackEnv.showToast("局域网共享设置应用失败，已恢复原设置", long = true)
                }
            }
        }
    }

    fun setIpv6Enabled(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            var applyFailed = false
            runSuspendCatching {
                settingsApplyMutex.withLock {
                    val previous = settingsStore.getSnapshot().ipv6Enabled
                    settingsStore.setIpv6Enabled(enabled)
                    val applied =
                        runSuspendCatching { applyRuntimeSettingsLocked() }
                            .getOrDefault(false)
                    if (!applied) {
                        applyFailed = true
                        withContext(NonCancellable) {
                            runSuspendCatching { settingsStore.setIpv6Enabled(previous) }
                        }
                    }
                }
            }.onFailure {
                applyFailed = true
            }
            if (applyFailed) {
                runSuspendCatching {
                    feedbackEnv.showToast("IPv6 设置应用失败，已恢复原设置", long = true)
                }
                return@launch
            }
            if (isVpnRunning()) {
                runSuspendCatching {
                    feedbackEnv.showToast("IPv6 设置已保存，重连 VPN 后更新隧道路由")
                }
            }
        }
    }

    fun setLogLevel(level: String) {
        val normalized = SettingsRepository.normalizeLogLevelSetting(level)
        scope.launch(ioDispatcher) {
            var applyFailed = false
            runSuspendCatching {
                settingsApplyMutex.withLock {
                    val previous = settingsStore.getSnapshot().logLevel
                    settingsStore.setLogLevel(normalized)
                    val applied =
                        runSuspendCatching { applyRuntimeSettingsLocked() }
                            .getOrDefault(false)
                    if (!applied) {
                        applyFailed = true
                        withContext(NonCancellable) {
                            runSuspendCatching { settingsStore.setLogLevel(previous) }
                        }
                    }
                }
            }.onFailure {
                applyFailed = true
            }
            if (applyFailed) {
                runSuspendCatching {
                    feedbackEnv.showToast("日志级别设置应用失败，已恢复原设置", long = true)
                }
            }
        }
    }

    fun setStartOnBoot(enabled: Boolean) {
        launchSettingsPersist {
            settingsStore.setStartOnBoot(enabled)
        }
    }

    fun setAutoUpdateProfiles(enabled: Boolean) {
        launchSettingsPersist {
            settingsStore.setAutoUpdateProfiles(enabled)
        }
    }

    suspend fun setProxyPorts(
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): Result<Unit> {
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

        return scope
            .async(ioDispatcher) {
                val applied =
                    runSuspendCatching {
                        settingsApplyMutex.withLock {
                            val previous = settingsStore.getSnapshot()
                            settingsStore.setProxyPorts(mixedPort, httpPort, socksPort)
                            val ok =
                                try {
                                    runSuspendCatching { applyRuntimeSettingsLocked() }
                                        .getOrDefault(false)
                                } catch (e: CancellationException) {
                                    withContext(NonCancellable) {
                                        runSuspendCatching {
                                            settingsStore.setProxyPorts(
                                                previous.mixedPort,
                                                previous.httpPort,
                                                previous.socksPort,
                                            )
                                        }
                                    }
                                    throw e
                                }
                            if (!ok) {
                                withContext(NonCancellable) {
                                    runSuspendCatching {
                                        settingsStore.setProxyPorts(
                                            previous.mixedPort,
                                            previous.httpPort,
                                            previous.socksPort,
                                        )
                                    }
                                }
                            }
                            ok
                        }
                    }.getOrDefault(false)
                if (applied) {
                    feedbackEnv.showToast("代理端口已更新 ($mixedPort / $httpPort / $socksPort)")
                    Result.success(Unit)
                } else {
                    val err = IllegalStateException("代理端口应用失败，已恢复原端口设置")
                    feedbackEnv.showToast(err.message!!, long = true)
                    Result.failure(err)
                }
            }.await()
    }

    fun setBypassLan(enabled: Boolean) {
        scope.launch(ioDispatcher) {
            var reloadFailed = false
            runSuspendCatching {
                settingsApplyMutex.withLock {
                    val previous = settingsStore.getSnapshot().bypassLan
                    settingsStore.setBypassLan(enabled)
                    val selectedPath = activeProfilePath()
                    if (selectedPath != null && fileExists(selectedPath)) {
                        val loaded =
                            runSuspendCatching { coreEnv.loadCoreConfig(selectedPath) }
                                .getOrDefault(false)
                        if (!loaded) {
                            reloadFailed = true
                            withContext(NonCancellable) {
                                runSuspendCatching { settingsStore.setBypassLan(previous) }
                            }
                        } else {
                            runSuspendCatching { onSyncSelectors() }
                        }
                    }
                }
            }.onFailure {
                reloadFailed = true
            }
            if (reloadFailed) {
                runSuspendCatching {
                    feedbackEnv.showToast("规则重载失败，已恢复原设置，请检查当前配置", long = true)
                }
                return@launch
            }
            if (isVpnRunning()) {
                runSuspendCatching {
                    feedbackEnv.showToast("绕过局域网规则已更新，重连 VPN 后更新系统路由")
                }
            }
        }
    }

    fun setPerAppMode(mode: PerAppMode) {
        launchSettingsPersist {
            settingsStore.setPerAppMode(mode)
        }
    }

    fun togglePerAppPackage(packageName: String) {
        launchSettingsPersist {
            settingsStore.togglePerAppPackage(packageName)
        }
    }

    fun setPerAppPackages(packages: Set<String>) {
        launchSettingsPersist {
            settingsStore.setPerAppPackages(packages)
        }
    }

    fun setHideSystemApps(hide: Boolean) {
        launchSettingsPersist {
            settingsStore.setHideSystemApps(hide)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        launchSettingsPersist {
            settingsStore.setThemeMode(mode)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        launchSettingsPersist {
            settingsStore.setDynamicColor(enabled)
        }
    }

    fun updateGeoDatabase() {
        if (!_isUpdatingGeo.compareAndSet(expect = false, update = true)) return
        val job =
            scope.launch(ioDispatcher) {
                try {
                    runSuspendCatching {
                        feedbackEnv.showToast("正在请求内核更新 Geo 数据库...")
                    }
                    val ok = runSuspendCatching { coreEnv.updateGeoDatabase() }.getOrDefault(false)
                    runSuspendCatching {
                        feedbackEnv.showToast(
                            if (ok) "GeoIP / GeoSite 数据库已更新" else "Geo 更新失败，请确认配置已加载且网络畅通",
                            long = !ok,
                        )
                    }
                } finally {
                    _isUpdatingGeo.value = false
                }
            }
        job.invokeOnCompletion { _isUpdatingGeo.value = false }
    }

    private fun launchSettingsPersist(action: suspend () -> Unit) {
        scope.launch(ioDispatcher) {
            runSuspendCatching {
                action()
            }.onFailure {
                runSuspendCatching {
                    feedbackEnv.showToast("保存设置失败，请稍后重试", long = true)
                }
            }
        }
    }

    private suspend fun applyRuntimeSettingsLocked(): Boolean {
        val updated = settingsStore.getSnapshot()
        val applied = coreEnv.applySettingsUpdate(updated)
        if (applied) return true
        val activePath = activeProfilePath()
        return if (activePath != null && fileExists(activePath)) {
            coreEnv.loadCoreConfig(activePath)
        } else {
            true
        }
    }
}
