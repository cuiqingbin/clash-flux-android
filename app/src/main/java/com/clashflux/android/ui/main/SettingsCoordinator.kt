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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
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
 * 负责应用设置流管理、内核运行时设置最新优先合并与锁外执行、端口校验及 Geo 数据库更新。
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
    private enum class RuntimeSettingKey {
        PROXY_MODE,
        ALLOW_LAN,
        IPV6_ENABLED,
        LOG_LEVEL,
        BYPASS_LAN,
    }

    private data class PendingRuntimeMutation<T>(
        val key: RuntimeSettingKey,
        val newValue: T,
        val readField: (AppSettings) -> T,
        val applyToSettings: (AppSettings, T) -> AppSettings,
        val writeField: suspend (T) -> Unit,
        val failureToast: String,
        val requiresCoreReload: Boolean = false,
        val syncSelectorsOnSuccess: Boolean = false,
        val closeConnectionsOnChange: Boolean = false,
        val vpnRunningToast: String? = null,
    ) {
        fun applyTarget(base: AppSettings): AppSettings = applyToSettings(base, newValue)

        suspend fun persistNewValue() {
            writeField(newValue)
        }

        suspend fun rollbackTo(baseline: AppSettings) {
            writeField(readField(baseline))
        }

        fun changedFrom(baseline: AppSettings): Boolean = readField(baseline) != newValue
    }

    private data class PendingPortUpdate(
        val mixedPort: Int,
        val httpPort: Int,
        val socksPort: Int,
        val completion: CompletableDeferred<Result<Unit>> = CompletableDeferred(),
    )

    private sealed interface WorkerBatch {
        data class RuntimeMutations(
            val mutations: List<PendingRuntimeMutation<*>>,
        ) : WorkerBatch

        data class PortUpdate(
            val update: PendingPortUpdate,
        ) : WorkerBatch
    }

    val settingsState: StateFlow<AppSettings> =
        settingsStore.settingsFlow
            .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    val selectedMode: StateFlow<ProxyMode> =
        settingsState
            .map { it.proxyMode }
            .stateIn(scope, SharingStarted.Eagerly, ProxyMode.Rule)

    private val _isUpdatingGeo = MutableStateFlow(false)
    val isUpdatingGeo: StateFlow<Boolean> = _isUpdatingGeo.asStateFlow()

    /**
     * 仅保护内存中的待处理设置状态与 worker 活跃标志，严禁在持锁状态下执行任何磁盘、HTTP 或 JNI I/O。
     */
    private val settingsApplyMutex = Mutex()
    private val pendingRuntimeMutations = LinkedHashMap<RuntimeSettingKey, PendingRuntimeMutation<*>>()
    private val pendingPortUpdates = ArrayDeque<PendingPortUpdate>()
    private var isWorkerRunning = false

    /**
     * 独立的后置副作用（策略组同步、关闭活跃连接）最新优先合并锁，完全解耦于设置应用管线。
     */
    private val sideEffectMutex = Mutex()
    private var pendingSyncSelectors = false
    private var pendingCloseAllConnections = false
    private var isSideEffectWorkerRunning = false

    fun setProxyMode(mode: ProxyMode) {
        enqueueRuntimeSetting(
            PendingRuntimeMutation(
                key = RuntimeSettingKey.PROXY_MODE,
                newValue = mode,
                readField = { it.proxyMode },
                applyToSettings = { settings, value -> settings.copy(proxyMode = value) },
                writeField = { settingsStore.setProxyMode(it) },
                failureToast = "代理模式应用失败，已恢复原设置",
                syncSelectorsOnSuccess = true,
                closeConnectionsOnChange = true,
            ),
        )
    }

    fun setAllowLan(enabled: Boolean) {
        enqueueRuntimeSetting(
            PendingRuntimeMutation(
                key = RuntimeSettingKey.ALLOW_LAN,
                newValue = enabled,
                readField = { it.allowLan },
                applyToSettings = { settings, value -> settings.copy(allowLan = value) },
                writeField = { settingsStore.setAllowLan(it) },
                failureToast = "局域网共享设置应用失败，已恢复原设置",
            ),
        )
    }

    fun setIpv6Enabled(enabled: Boolean) {
        enqueueRuntimeSetting(
            PendingRuntimeMutation(
                key = RuntimeSettingKey.IPV6_ENABLED,
                newValue = enabled,
                readField = { it.ipv6Enabled },
                applyToSettings = { settings, value -> settings.copy(ipv6Enabled = value) },
                writeField = { settingsStore.setIpv6Enabled(it) },
                failureToast = "IPv6 设置应用失败，已恢复原设置",
                vpnRunningToast = "IPv6 设置已保存，重连 VPN 后更新隧道路由",
            ),
        )
    }

    fun setLogLevel(level: String) {
        val normalized = SettingsRepository.normalizeLogLevelSetting(level)
        enqueueRuntimeSetting(
            PendingRuntimeMutation(
                key = RuntimeSettingKey.LOG_LEVEL,
                newValue = normalized,
                readField = { it.logLevel },
                applyToSettings = { settings, value -> settings.copy(logLevel = value) },
                writeField = { settingsStore.setLogLevel(it) },
                failureToast = "日志级别设置应用失败，已恢复原设置",
            ),
        )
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

        val portUpdate = PendingPortUpdate(mixedPort = mixedPort, httpPort = httpPort, socksPort = socksPort)
        val shouldStartWorker =
            settingsApplyMutex.withLock {
                pendingPortUpdates.addLast(portUpdate)
                if (isWorkerRunning) {
                    false
                } else {
                    isWorkerRunning = true
                    true
                }
            }
        if (shouldStartWorker) {
            launchSettingsApplyWorker()
        }
        return portUpdate.completion.await()
    }

    fun setBypassLan(enabled: Boolean) {
        enqueueRuntimeSetting(
            PendingRuntimeMutation(
                key = RuntimeSettingKey.BYPASS_LAN,
                newValue = enabled,
                readField = { it.bypassLan },
                applyToSettings = { settings, value -> settings.copy(bypassLan = value) },
                writeField = { settingsStore.setBypassLan(it) },
                failureToast = "规则重载失败，已恢复原设置，请检查当前配置",
                requiresCoreReload = true,
                syncSelectorsOnSuccess = true,
                vpnRunningToast = "绕过局域网规则已更新，重连 VPN 后更新系统路由",
            ),
        )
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

    /**
     * 统一收敛五处运行时设置变更的入队入口：仅在短锁内以最新优先方式覆写待处理字段并按需拉起单 worker。
     */
    private fun <T> enqueueRuntimeSetting(mutation: PendingRuntimeMutation<T>) {
        scope.launch(ioDispatcher) {
            val shouldStartWorker =
                settingsApplyMutex.withLock {
                    pendingRuntimeMutations[mutation.key] = mutation
                    if (isWorkerRunning) {
                        false
                    } else {
                        isWorkerRunning = true
                        true
                    }
                }
            if (shouldStartWorker) {
                launchSettingsApplyWorker()
            }
        }
    }

    private fun launchSettingsApplyWorker() {
        scope.launch(ioDispatcher) {
            runSettingsApplyWorker()
        }
    }

    private suspend fun runSettingsApplyWorker() {
        var shouldRestart = false
        try {
            while (true) {
                val batch =
                    settingsApplyMutex.withLock {
                        when {
                            pendingRuntimeMutations.isNotEmpty() -> {
                                val drained = pendingRuntimeMutations.values.toList()
                                pendingRuntimeMutations.clear()
                                WorkerBatch.RuntimeMutations(drained)
                            }

                            pendingPortUpdates.isNotEmpty() -> {
                                WorkerBatch.PortUpdate(pendingPortUpdates.removeFirst())
                            }

                            else -> {
                                isWorkerRunning = false
                                null
                            }
                        }
                    } ?: return

                when (batch) {
                    is WorkerBatch.RuntimeMutations -> processRuntimeMutationBatch(batch.mutations)
                    is WorkerBatch.PortUpdate -> processPortUpdate(batch.update)
                }
            }
        } finally {
            withContext(NonCancellable) {
                settingsApplyMutex.withLock {
                    if (isWorkerRunning) {
                        if (pendingRuntimeMutations.isNotEmpty() || pendingPortUpdates.isNotEmpty()) {
                            shouldRestart = true
                        } else {
                            isWorkerRunning = false
                        }
                    }
                }
            }
            if (shouldRestart) {
                launchSettingsApplyWorker()
            }
        }
    }

    private suspend fun processRuntimeMutationBatch(mutations: List<PendingRuntimeMutation<*>>) {
        val hotPatchMutations = mutations.filter { !it.requiresCoreReload }
        val reloadMutations = mutations.filter { it.requiresCoreReload }

        var baseline = runSuspendCatching { settingsStore.getSnapshot() }.getOrNull()
        if (baseline == null) {
            mutations.forEach { mutation ->
                runSuspendCatching { feedbackEnv.showToast(mutation.failureToast, long = true) }
            }
            return
        }

        if (hotPatchMutations.isNotEmpty()) {
            val nextBaseline = applyHotPatchMutations(baseline, hotPatchMutations)
            if (nextBaseline != null) {
                baseline = nextBaseline
            }
        }

        if (reloadMutations.isNotEmpty()) {
            applyReloadMutations(baseline, reloadMutations)
        }
    }

    private suspend fun applyHotPatchMutations(
        baseline: AppSettings,
        mutations: List<PendingRuntimeMutation<*>>,
    ): AppSettings? {
        val persisted = mutableListOf<PendingRuntimeMutation<*>>()
        var targetSettings = baseline
        var persistFailed = false
        for (mutation in mutations) {
            val writeResult = runSuspendCatching { mutation.persistNewValue() }
            if (writeResult.isFailure) {
                persistFailed = true
                break
            }
            persisted.add(mutation)
            targetSettings = mutation.applyTarget(targetSettings)
        }
        if (persistFailed) {
            rollbackMutations(persisted, baseline)
            mutations.forEach { mutation ->
                runSuspendCatching { feedbackEnv.showToast(mutation.failureToast, long = true) }
            }
            return null
        }

        val applied =
            runSuspendCatching { applyRuntimeSettings(targetSettings) }
                .getOrDefault(false)
        if (!applied) {
            rollbackMutations(persisted, baseline)
            mutations.forEach { mutation ->
                runSuspendCatching { feedbackEnv.showToast(mutation.failureToast, long = true) }
            }
            return null
        }

        val syncSelectors = mutations.any { it.syncSelectorsOnSuccess }
        val closeConnections = mutations.any { it.closeConnectionsOnChange && it.changedFrom(baseline) }
        schedulePostApplySideEffects(
            syncSelectors = syncSelectors,
            closeAllConnections = closeConnections,
        )

        if (isVpnRunning()) {
            mutations.forEach { mutation ->
                mutation.vpnRunningToast?.let { toast ->
                    runSuspendCatching { feedbackEnv.showToast(toast) }
                }
            }
        }
        return targetSettings
    }

    private suspend fun applyReloadMutations(
        baseline: AppSettings,
        mutations: List<PendingRuntimeMutation<*>>,
    ) {
        val persisted = mutableListOf<PendingRuntimeMutation<*>>()
        var persistFailed = false
        for (mutation in mutations) {
            val writeResult = runSuspendCatching { mutation.persistNewValue() }
            if (writeResult.isFailure) {
                persistFailed = true
                break
            }
            persisted.add(mutation)
        }
        if (persistFailed) {
            rollbackMutations(persisted, baseline)
            mutations.forEach { mutation ->
                runSuspendCatching { feedbackEnv.showToast(mutation.failureToast, long = true) }
            }
            return
        }

        val selectedPath = activeProfilePath()
        val hasActiveConfig = selectedPath != null && fileExists(selectedPath)
        if (hasActiveConfig) {
            val loaded =
                runSuspendCatching { coreEnv.loadCoreConfig(selectedPath) }
                    .getOrDefault(false)
            if (!loaded) {
                rollbackMutations(persisted, baseline)
                mutations.forEach { mutation ->
                    runSuspendCatching { feedbackEnv.showToast(mutation.failureToast, long = true) }
                }
                return
            }
            if (mutations.any { it.syncSelectorsOnSuccess }) {
                schedulePostApplySideEffects(syncSelectors = true, closeAllConnections = false)
            }
        }

        if (isVpnRunning()) {
            mutations.forEach { mutation ->
                mutation.vpnRunningToast?.let { toast ->
                    runSuspendCatching { feedbackEnv.showToast(toast) }
                }
            }
        }
    }

    private suspend fun processPortUpdate(portUpdate: PendingPortUpdate) {
        val baseline = runSuspendCatching { settingsStore.getSnapshot() }.getOrNull()
        if (baseline == null) {
            val err = IllegalStateException("代理端口应用失败，已恢复原端口设置")
            runSuspendCatching { feedbackEnv.showToast(err.message!!, long = true) }
            portUpdate.completion.complete(Result.failure(err))
            return
        }

        val writeOk =
            runSuspendCatching {
                settingsStore.setProxyPorts(portUpdate.mixedPort, portUpdate.httpPort, portUpdate.socksPort)
            }.isSuccess
        if (!writeOk) {
            val err = IllegalStateException("代理端口应用失败，已恢复原端口设置")
            runSuspendCatching { feedbackEnv.showToast(err.message!!, long = true) }
            portUpdate.completion.complete(Result.failure(err))
            return
        }

        val targetSettings =
            baseline.copy(
                mixedPort = portUpdate.mixedPort,
                httpPort = portUpdate.httpPort,
                socksPort = portUpdate.socksPort,
            )

        val applied =
            try {
                runSuspendCatching { applyRuntimeSettings(targetSettings) }
                    .getOrDefault(false)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    runSuspendCatching {
                        settingsStore.setProxyPorts(
                            baseline.mixedPort,
                            baseline.httpPort,
                            baseline.socksPort,
                        )
                    }
                }
                portUpdate.completion.completeExceptionally(e)
                throw e
            }

        if (applied) {
            runSuspendCatching {
                feedbackEnv.showToast(
                    "代理端口已更新 (${portUpdate.mixedPort} / ${portUpdate.httpPort} / ${portUpdate.socksPort})",
                )
            }
            portUpdate.completion.complete(Result.success(Unit))
        } else {
            withContext(NonCancellable) {
                runSuspendCatching {
                    settingsStore.setProxyPorts(
                        baseline.mixedPort,
                        baseline.httpPort,
                        baseline.socksPort,
                    )
                }
            }
            val err = IllegalStateException("代理端口应用失败，已恢复原端口设置")
            runSuspendCatching { feedbackEnv.showToast(err.message!!, long = true) }
            portUpdate.completion.complete(Result.failure(err))
        }
    }

    private suspend fun rollbackMutations(
        mutations: List<PendingRuntimeMutation<*>>,
        baseline: AppSettings,
    ) {
        if (mutations.isEmpty()) return
        withContext(NonCancellable) {
            mutations.forEach { mutation ->
                runSuspendCatching { mutation.rollbackTo(baseline) }
            }
        }
    }

    private fun schedulePostApplySideEffects(
        syncSelectors: Boolean,
        closeAllConnections: Boolean,
    ) {
        if (!syncSelectors && !closeAllConnections) return
        scope.launch(ioDispatcher) {
            val shouldStartWorker =
                sideEffectMutex.withLock {
                    if (syncSelectors) pendingSyncSelectors = true
                    if (closeAllConnections) pendingCloseAllConnections = true
                    if (isSideEffectWorkerRunning) {
                        false
                    } else {
                        isSideEffectWorkerRunning = true
                        true
                    }
                }
            if (shouldStartWorker) {
                runPostApplySideEffectWorker()
            }
        }
    }

    private suspend fun runPostApplySideEffectWorker() {
        var shouldRestart = false
        try {
            while (true) {
                val (doSync, doClose) =
                    sideEffectMutex.withLock {
                        val sync = pendingSyncSelectors
                        val close = pendingCloseAllConnections
                        pendingSyncSelectors = false
                        pendingCloseAllConnections = false
                        if (!sync && !close) {
                            isSideEffectWorkerRunning = false
                            return
                        }
                        sync to close
                    }
                if (doSync) {
                    runSuspendCatching { onSyncSelectors() }
                }
                if (doClose) {
                    runSuspendCatching { onCloseAllConnections() }
                }
            }
        } finally {
            withContext(NonCancellable) {
                sideEffectMutex.withLock {
                    if (isSideEffectWorkerRunning) {
                        if (pendingSyncSelectors || pendingCloseAllConnections) {
                            shouldRestart = true
                        } else {
                            isSideEffectWorkerRunning = false
                        }
                    }
                }
            }
            if (shouldRestart) {
                scope.launch(ioDispatcher) {
                    runPostApplySideEffectWorker()
                }
            }
        }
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

    private suspend fun applyRuntimeSettings(targetSettings: AppSettings): Boolean {
        val activePath = activeProfilePath()?.takeIf { fileExists(it) }
        val applied = coreEnv.applySettingsUpdate(targetSettings, fallbackConfigPath = activePath)
        if (applied) return true
        return activePath == null
    }
}
