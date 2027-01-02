package com.clashflux.android.core

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.clashflux.android.BuildConfig
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.LogEntry
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.bridge.LogcatInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Mihomo 内核生命周期、配置加载、TUN 控制与 JNI 桥接门面。
 *
 * 具体子域职责已拆分至同包 `internal` 协作者：[GeoAssetInstaller]、[InstalledAppsUidSync]、
 * [MihomoLogParser]、[MihomoSocketAndTrafficCodec]、[RuntimeConfigBackupManager]。
 */
object MihomoCoreManager {
    internal data class InstalledAppEntry(
        val uid: Int,
        val packageName: String,
        val sharedUserId: String? = null,
    )

    internal data class LoadedConfigFingerprint(
        val canonicalPath: String,
        val fileLength: Long,
        val lastModified: Long,
        val runtimeSettingsHash: Int,
        val bypassLan: Boolean,
        val ipv6Enabled: Boolean,
    )

    private const val TAG = "MihomoCoreManager"
    internal const val TUN_STACK = "gvisor"
    internal const val TUN_DNS_HIJACK_ANY = "0.0.0.0"
    internal const val GEOIP_ASSET_NAME = GeoAssetInstaller.GEOIP_ASSET_NAME
    internal const val GEOSITE_ASSET_NAME = GeoAssetInstaller.GEOSITE_ASSET_NAME
    internal const val GEOSITE_TARGET_NAME = GeoAssetInstaller.GEOSITE_TARGET_NAME
    internal const val GEO_ASSETS_VERSION_FILE = GeoAssetInstaller.GEO_ASSETS_VERSION_FILE
    const val FALLBACK_CORE_VERSION = "Mihomo Core (Embedded)"
    internal const val NATIVE_LOAD_TIMEOUT_MS = 20_000L
    internal const val IN_FLIGHT_DRAIN_TIMEOUT_MS = 5_000L
    internal const val INVALID_TUN_SESSION_TOKEN = 0L

    private class InFlightNativeLoad(
        val deferred: CompletableDeferred<Unit>,
        val homeDir: File,
        val configFile: File,
        val targetFile: File,
        val backupFile: File,
        val hasBackup: Boolean,
        val fingerprint: LoadedConfigFingerprint,
        val settings: AppSettings,
        val previousSettings: AppSettings?,
        val writeOverride: (Int, String) -> Unit,
        val startNativeLoad: (String) -> CompletableDeferred<Unit>,
        val loadTimeoutMs: Long,
        val drainTimeoutMs: Long,
        val cleanupDispatcher: CoroutineDispatcher,
        val isRecoveryRollback: Boolean = false,
    ) {
        val abandoned = AtomicBoolean(false)
        val completionCause = AtomicReference<Throwable?>(null)
        var finalized: Boolean = false
        var finalizedSuccess: Boolean = false
    }

    private val geoAssetsMutex = Mutex()
    private val coreMutex = Mutex()
    private val coreVersionMutex = Mutex()
    private val tunLock = Any()
    private val suspendLock = Any()
    private val selectorLock = Any()
    private val logSubscribed = AtomicBoolean(false)

    @Volatile private var isInitialized = false

    @Volatile private var tunActive = false

    @Volatile private var tunSessionToken: Long = INVALID_TUN_SESSION_TOKEN

    @Volatile private var coreSuspended = false

    @Volatile private var lastLoadedConfigPath: String? = null

    @Volatile private var lastLoadedFingerprint: LoadedConfigFingerprint? = null

    @Volatile private var lastAppliedSettings: AppSettings? = null

    @Volatile private var inFlightNativeLoad: InFlightNativeLoad? = null

    @Volatile private var cachedCoreVersion: String? = null

    @Volatile var lastLoadError: String? = null
        private set

    private val _logEvents =
        MutableSharedFlow<LogEntry>(
            replay = 0,
            extraBufferCapacity = 128,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val logEvents = _logEvents.asSharedFlow()

    internal fun computeRuntimeSettingsHash(settings: AppSettings): Int = RuntimeConfigBackupManager.computeRuntimeSettingsHash(settings)

    internal fun buildConfigFingerprint(
        configFile: File,
        settings: AppSettings,
    ): LoadedConfigFingerprint = RuntimeConfigBackupManager.buildConfigFingerprint(configFile, settings)

    internal fun getLastLoadedFingerprintForTesting(): LoadedConfigFingerprint? = lastLoadedFingerprint

    internal fun isInitializedForTesting(): Boolean = isInitialized

    internal fun isTunActiveForTesting(): Boolean = synchronized(tunLock) { tunActive }

    internal fun currentTunSessionTokenForTesting(): Long = synchronized(tunLock) { tunSessionToken }

    internal fun isCoreSuspendedForTesting(): Boolean = synchronized(suspendLock) { coreSuspended }

    internal fun resetRuntimeStateForTesting() {
        isInitialized = false
        lastLoadedConfigPath = null
        lastLoadedFingerprint = null
        lastAppliedSettings = null
        inFlightNativeLoad = null
        cachedCoreVersion = null
        lastLoadError = null
        synchronized(tunLock) {
            tunActive = false
            tunSessionToken = INVALID_TUN_SESSION_TOKEN
        }
        synchronized(suspendLock) { coreSuspended = false }
    }

    suspend fun initCore(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            initCoreInternal(
                homeDir = File(appContext.filesDir, "clash"),
                assetVersion = "${BuildConfig.VERSION_CODE}-canonical-geosite",
                openAsset = { assetName -> appContext.assets.open(assetName) },
                nativeInit = { home ->
                    Bridge.nativeInit(home = home, versionName = BuildConfig.VERSION_NAME, sdkVersion = Build.VERSION.SDK_INT)
                },
                onSyncTimeZone = { syncTimeZone() },
                onSubscribeLogcat = { subscribeLogcatOnce() },
                nativeVersion = { Bridge.nativeCoreVersion() },
            )
        }

    internal suspend fun initCoreInternal(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream,
        nativeInit: (homePath: String) -> Unit,
        onSyncTimeZone: () -> Unit = {},
        onSubscribeLogcat: () -> Unit = {},
        nativeVersion: (() -> String)? = null,
        geoIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean {
        if (isInitialized) return true
        // 阶段一：在独立 geoAssetsMutex 内完成目录准备、并行 Geo 资源同步与默认配置写入，避免阻塞 coreMutex
        val assetsReady =
            geoAssetsMutex.withLock {
                if (isInitialized) return@withLock true
                try {
                    if (!homeDir.exists()) {
                        homeDir.mkdirs()
                    }
                    if (!homeDir.isDirectory) {
                        throw IOException("内核主目录不可用: ${homeDir.absolutePath}")
                    }
                    val geoSynced =
                        GeoAssetInstaller.syncGeoAssetsParallel(
                            homeDir = homeDir,
                            assetVersion = assetVersion,
                            openAsset = openAsset,
                            ioDispatcher = geoIoDispatcher,
                        )
                    if (!geoSynced) {
                        runCatching { Log.w(TAG, "Geo 资源同步未完全成功，继续执行内核初始化") }
                    }
                    val defaultConfigFile = File(homeDir, "config.yaml")
                    if (!defaultConfigFile.exists()) {
                        AtomicFileOps.writeTextAtomic(defaultConfigFile, RuntimeConfigBackupManager.getDefaultConfig())
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastLoadError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核初始化失败"
                    runCatching { Log.e(TAG, "initCoreInternal failed while preparing assets", e) }
                    false
                }
            }
        if (!assetsReady) return false
        if (isInitialized) return true

        // 阶段二：释放 geoAssetsMutex 后再获取 coreMutex 执行原生初始化，严禁两锁嵌套
        return coreMutex.withLock {
            if (isInitialized) return@withLock true
            try {
                nativeInit(homeDir.absolutePath)
                onSyncTimeZone()
                onSubscribeLogcat()
                if (cachedCoreVersion == null && nativeVersion != null) {
                    runCatching { nativeVersion().trim() }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { cachedCoreVersion = it }
                }
                isInitialized = true
                lastLoadError = null
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastLoadError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核初始化失败"
                runCatching { Log.e(TAG, "initCoreInternal failed", e) }
                false
            }
        }
    }

    fun syncTimeZone(timeZone: TimeZone = TimeZone.getDefault()) {
        try {
            Bridge.nativeNotifyTimeZoneChanged(timeZone.id, timeZone.rawOffset / 1000)
        } catch (e: Throwable) {
            Log.w(TAG, "Bridge.nativeNotifyTimeZoneChanged failed: ${e.message}")
        }
    }

    fun syncInstalledApps(context: Context) {
        InstalledAppsUidSync.syncInstalledApps(context, isCoreInitialized = isInitialized)
    }

    internal fun notifyInstalledAppsIfChanged(
        payload: String,
        notifyNative: (String) -> Unit = { Bridge.nativeNotifyInstalledAppChanged(it) },
    ): Boolean = InstalledAppsUidSync.notifyInstalledAppsIfChanged(payload, notifyNative)

    internal fun resetLastNotifiedAppsPayloadForTest() = InstalledAppsUidSync.resetLastNotifiedAppsPayloadForTest()

    internal fun formatInstalledAppsUidList(entries: List<InstalledAppEntry>): String = InstalledAppsUidSync.formatInstalledAppsUidList(entries)

    internal fun onNativeLogReceived(message: String) {
        if (_logEvents.subscriptionCount.value == 0) return
        MihomoLogParser.parseLogMessage(message)?.let { _logEvents.tryEmit(it) }
    }

    private fun subscribeLogcatOnce() {
        if (!logSubscribed.compareAndSet(false, true)) return
        try {
            Bridge.nativeSubscribeLogcat(
                object : LogcatInterface {
                    override fun received(message: String) = onNativeLogReceived(message)
                },
            )
        } catch (e: Throwable) {
            logSubscribed.set(false)
            Log.w(TAG, "Bridge.nativeSubscribeLogcat failed: ${e.message}")
        }
    }

    suspend fun loadConfig(
        context: Context,
        configPath: String,
        forceReload: Boolean = false,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            loadConfigWithDeps(
                configFile = File(configPath),
                homeDir = File(appContext.filesDir, "clash"),
                forceReload = forceReload,
                ensureInitCore = { initCore(appContext) },
                isCoreInitialized = { isInitialized },
                readSettingsSnapshot = { SettingsRepository.getInstance(appContext).getSnapshot() },
            )
        }

    internal suspend fun loadConfigWithDeps(
        configFile: File,
        homeDir: File,
        forceReload: Boolean = false,
        ensureInitCore: suspend () -> Boolean,
        isCoreInitialized: () -> Boolean = { isInitialized },
        readSettingsSnapshot: suspend () -> AppSettings,
        loadInternal: suspend (File, File, AppSettings, Boolean) -> Boolean = { file, dir, settings, force ->
            loadConfigInternal(
                configFile = file,
                homeDir = dir,
                settings = settings,
                forceReload = force,
            )
        },
    ): Boolean =
        try {
            if (!configFile.exists() || configFile.length() == 0L) {
                lastLoadError = "配置文件不存在或为空"
                false
            } else {
                val initOk = ensureInitCore()
                if (!initOk || !isCoreInitialized()) {
                    if (lastLoadError.isNullOrBlank()) lastLoadError = "内核未初始化"
                    false
                } else {
                    val settings = readSettingsSnapshot()
                    loadInternal(configFile, homeDir, settings, forceReload)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            lastLoadError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "加载配置失败"
            runCatching { Log.e(TAG, "loadConfig failed", e) }
            false
        }

    internal suspend fun loadConfigInternal(
        configFile: File,
        homeDir: File,
        settings: AppSettings,
        forceReload: Boolean = false,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson -> Bridge.nativeWriteOverride(slot, overrideJson) },
        startNativeLoad: (String) -> CompletableDeferred<Unit> = { homePath ->
            CompletableDeferred<Unit>().also { deferred ->
                Bridge.nativeLoad(deferred, homePath)
            }
        },
        loadTimeoutMs: Long = NATIVE_LOAD_TIMEOUT_MS,
        drainTimeoutMs: Long = IN_FLIGHT_DRAIN_TIMEOUT_MS,
        cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean {
        if (!configFile.exists() || configFile.length() == 0L) {
            lastLoadError = "配置文件不存在或为空"
            return false
        }
        val targetFile = File(homeDir, "config.yaml")

        // 阶段一：持锁排空在途原生加载、备份暂存配置、写入 override slot 1 并启动新的原生加载
        val handle: InFlightNativeLoad =
            coreMutex.withLock {
                if (!drainInFlightNativeLoadLocked(drainTimeoutMs = drainTimeoutMs, supersededByNewLoad = true)) {
                    return false
                }

                val fingerprint = buildConfigFingerprint(configFile, settings)
                if (!forceReload && lastLoadedFingerprint == fingerprint && targetFile.exists() && targetFile.length() > 0L) {
                    lastLoadError = null
                    runCatching { Log.d(TAG, "Skipping redundant core reload for unchanged config fingerprint") }
                    return true
                }

                val backupFile = File(homeDir, "config.yaml.bak")
                val hasBackup = RuntimeConfigBackupManager.createRuntimeBackupFile(targetFile, backupFile)
                val prepareError =
                    RuntimeConfigBackupManager.prepareAndStageRuntimeConfig(
                        configFile = configFile,
                        targetFile = targetFile,
                        backupFile = backupFile,
                        settings = settings,
                    )
                if (prepareError != null) {
                    if (prepareError != "生成的运行时配置为空") lastLoadedFingerprint = null
                    lastLoadError = prepareError
                    return false
                }

                fun rollbackBeforeStart(
                    errorMessage: String,
                    logMessage: String,
                    error: Throwable? = null,
                ): Boolean {
                    RuntimeConfigBackupManager.restorePreviousConfig(targetFile, backupFile, hasBackup)
                    lastLoadedFingerprint = null
                    lastLoadError = errorMessage
                    runCatching { if (error != null) Log.e(TAG, logMessage, error) else Log.e(TAG, logMessage) }
                    return false
                }

                if (!applySessionOverrideLocked(settings, writeOverride)) {
                    return rollbackBeforeStart("写入内核安全覆盖配置失败", "Aborting Bridge.nativeLoad because session override failed")
                }

                val previousSettings = lastAppliedSettings
                val deferred =
                    try {
                        startNativeLoad(homeDir.absolutePath)
                    } catch (e: CancellationException) {
                        RuntimeConfigBackupManager.restorePreviousConfig(targetFile, backupFile, hasBackup)
                        lastLoadedFingerprint = null
                        throw e
                    } catch (e: Throwable) {
                        return rollbackBeforeStart(
                            e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核解析配置失败",
                            "Bridge.nativeLoad failed to start",
                            e,
                        )
                    }

                val nextHandle =
                    InFlightNativeLoad(
                        deferred = deferred,
                        homeDir = homeDir,
                        configFile = configFile,
                        targetFile = targetFile,
                        backupFile = backupFile,
                        hasBackup = hasBackup,
                        fingerprint = fingerprint,
                        settings = settings,
                        previousSettings = previousSettings,
                        writeOverride = writeOverride,
                        startNativeLoad = startNativeLoad,
                        loadTimeoutMs = loadTimeoutMs,
                        drainTimeoutMs = drainTimeoutMs,
                        cleanupDispatcher = cleanupDispatcher,
                    )
                inFlightNativeLoad = nextHandle
                deferred.invokeOnCompletion { cause ->
                    nextHandle.completionCause.set(cause)
                    scheduleInFlightFinalization(nextHandle)
                }
                nextHandle
            }

        // 阶段二：释放 coreMutex，在有界超时内等待在途原生加载完成
        return try {
            val completed =
                withTimeoutOrNull(loadTimeoutMs) {
                    handle.deferred.await()
                    true
                }
            if (completed == true) {
                // 阶段三：持锁执行幂等收尾，清理备份并更新指纹
                withContext(NonCancellable) {
                    coreMutex.withLock {
                        finalizeInFlightLoadLocked(handle, supersededByNewLoad = false)
                    }
                }
            } else {
                // 超时分支在 NonCancellable + coreMutex 内以 !handle.finalized 守卫，防止覆盖已完成的收尾状态
                withContext(NonCancellable) {
                    coreMutex.withLock {
                        if (handle.finalized) {
                            handle.finalizedSuccess
                        } else {
                            // 超时仅标记放弃并清空指纹，严禁在原生任务未结束前覆写磁盘配置
                            handle.abandoned.set(true)
                            lastLoadedFingerprint = null
                            val timeoutSeconds = (loadTimeoutMs / 1000L).coerceAtLeast(1L)
                            lastLoadError = "内核加载配置超时 (${timeoutSeconds}s)"
                            runCatching { Log.e(TAG, "Bridge.nativeLoad timed out after ${loadTimeoutMs}ms") }
                            false
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // 取消分支在 NonCancellable + coreMutex 内以 !handle.finalized 守卫，锁外原样重抛 CancellationException
            withContext(NonCancellable) {
                coreMutex.withLock {
                    if (!handle.finalized) {
                        handle.abandoned.set(true)
                        lastLoadedFingerprint = null
                    }
                }
            }
            throw e
        } catch (e: Throwable) {
            // 原生任务以异常结束，持锁执行幂等回滚与错误记录
            handle.completionCause.compareAndSet(null, e)
            withContext(NonCancellable) {
                coreMutex.withLock {
                    finalizeInFlightLoadLocked(handle, supersededByNewLoad = false)
                }
            }
            false
        }
    }

    private fun scheduleInFlightFinalization(handle: InFlightNativeLoad) {
        CoroutineScope(SupervisorJob() + handle.cleanupDispatcher).launch {
            coreMutex.withLock {
                finalizeInFlightLoadLocked(handle, supersededByNewLoad = false)
            }
        }
    }

    /**
     * 必须在持有 [coreMutex] 时调用。有界等待当前在途原生加载完成并执行幂等收尾。
     * 返回 `false` 表示原生加载持续阻塞导致排空超时，调用方不得修改磁盘文件或 override 槽位。
     */
    private suspend fun drainInFlightNativeLoadLocked(
        drainTimeoutMs: Long,
        supersededByNewLoad: Boolean,
    ): Boolean {
        val deadlineNanos = System.nanoTime() + drainTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            val current = inFlightNativeLoad ?: return true
            if (!current.deferred.isCompleted) {
                val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                val drained =
                    withTimeoutOrNull(remainingMs) {
                        // join() 仅等待任务结束而不抛出被等待任务的异常，同时正确传播当前协程取消
                        current.deferred.join()
                        true
                    } == true
                if (!drained) {
                    lastLoadError = "前一次内核配置加载仍在执行，等待超时"
                    runCatching { Log.w(TAG, "Timed out draining in-flight Bridge.nativeLoad after ${drainTimeoutMs}ms") }
                    return false
                }
            }
            finalizeInFlightLoadLocked(current, supersededByNewLoad = supersededByNewLoad)
            // 若未触发新的恢复加载则排空完成；否则继续在剩余预算内等待非递归恢复加载结束
            if (inFlightNativeLoad == null) {
                return true
            }
        }
    }

    /**
     * 必须在持有 [coreMutex] 时调用。对已完成的 [handle] 执行幂等收尾、延迟回滚与迟到对账。
     */
    private fun finalizeInFlightLoadLocked(
        handle: InFlightNativeLoad,
        supersededByNewLoad: Boolean,
    ): Boolean {
        if (handle.finalized) {
            return handle.finalizedSuccess
        }
        handle.finalized = true
        if (inFlightNativeLoad === handle) {
            inFlightNativeLoad = null
        }

        val completionError =
            handle.completionCause.get()
                ?: resolveDeferredCompletionError(handle.deferred)
        if (completionError != null) {
            if (!handle.isRecoveryRollback) {
                RuntimeConfigBackupManager.restorePreviousConfig(handle.targetFile, handle.backupFile, handle.hasBackup)
                if (!handle.abandoned.get()) {
                    lastLoadError = completionError.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核解析配置失败"
                }
            }
            lastLoadedFingerprint = null
            runCatching { Log.e(TAG, "Bridge.nativeLoad error", completionError) }
            handle.finalizedSuccess = false
            return false
        }

        // 恢复回滚加载自身完成时保持指纹为空，禁止递归恢复
        if (handle.isRecoveryRollback) {
            lastLoadedFingerprint = null
            handle.finalizedSuccess = false
            return false
        }

        if (!handle.abandoned.get()) {
            RuntimeConfigBackupManager.cleanupRuntimeBackupFile(handle.backupFile)
            lastLoadedConfigPath = handle.configFile.path
            lastLoadedFingerprint = handle.fingerprint
            lastAppliedSettings = handle.settings
            lastLoadError = null
            runCatching { Log.i(TAG, "Bridge.nativeLoad completed for ${handle.homeDir.absolutePath}") }
            handle.finalizedSuccess = true
            return true
        }

        // 已放弃（超时或取消）的原生加载迟到正常完成：先恢复磁盘备份并清空指纹
        RuntimeConfigBackupManager.restorePreviousConfig(handle.targetFile, handle.backupFile, handle.hasBackup)
        lastLoadedFingerprint = null
        handle.finalizedSuccess = false

        // 若未被新的 loadConfig 接管且存在有效备份，发起一次非递归恢复加载重新对齐内核状态
        if (!supersededByNewLoad && handle.hasBackup && handle.targetFile.exists() && handle.targetFile.length() > 0L) {
            handle.previousSettings?.let { prevSettings ->
                applySessionOverrideLocked(prevSettings, handle.writeOverride)
            }
            val recoveryDeferred =
                try {
                    handle.startNativeLoad(handle.homeDir.absolutePath)
                } catch (e: Throwable) {
                    runCatching { Log.e(TAG, "Recovery Bridge.nativeLoad failed to start", e) }
                    null
                }
            if (recoveryDeferred != null) {
                val recoveryHandle =
                    InFlightNativeLoad(
                        deferred = recoveryDeferred,
                        homeDir = handle.homeDir,
                        configFile = handle.configFile,
                        targetFile = handle.targetFile,
                        backupFile = handle.backupFile,
                        hasBackup = false,
                        fingerprint = handle.fingerprint,
                        settings = handle.previousSettings ?: handle.settings,
                        previousSettings = null,
                        writeOverride = handle.writeOverride,
                        startNativeLoad = handle.startNativeLoad,
                        loadTimeoutMs = handle.loadTimeoutMs,
                        drainTimeoutMs = handle.drainTimeoutMs,
                        cleanupDispatcher = handle.cleanupDispatcher,
                        isRecoveryRollback = true,
                    )
                inFlightNativeLoad = recoveryHandle
                recoveryDeferred.invokeOnCompletion { cause ->
                    recoveryHandle.completionCause.set(cause)
                    scheduleInFlightFinalization(recoveryHandle)
                }
            }
        }
        return false
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun resolveDeferredCompletionError(deferred: CompletableDeferred<Unit>): Throwable? {
        if (!deferred.isCompleted) return null
        return deferred.getCompletionExceptionOrNull()
            ?: runCatching { deferred.getCompleted() }.exceptionOrNull()
    }

    suspend fun applySettingsUpdate(
        context: Context,
        settings: AppSettings,
        fallbackConfigPath: String? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            applySettingsUpdateInternal(
                settings = settings,
                ensureCoreInitialized = {
                    initCore(appContext)
                    isInitialized
                },
                writeOverride = { slot, overrideJson -> Bridge.nativeWriteOverride(slot, overrideJson) },
                patchController = { next ->
                    MihomoControllerClient.patchConfig(
                        mode = next.proxyMode,
                        allowLan = next.allowLan,
                        ipv6 = next.ipv6Enabled,
                        logLevel = next.logLevel,
                        mixedPort = next.mixedPort,
                        port = next.httpPort,
                        socksPort = next.socksPort,
                    )
                },
                reloadFallbackConfig = { fallbackPath -> loadConfig(appContext, fallbackPath, forceReload = true) },
                fallbackConfigPath = fallbackConfigPath,
            )
        }

    internal suspend fun applySettingsUpdateInternal(
        settings: AppSettings,
        ensureCoreInitialized: suspend () -> Boolean,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson -> Bridge.nativeWriteOverride(slot, overrideJson) },
        patchController: suspend (AppSettings) -> Boolean,
        reloadFallbackConfig: suspend (String) -> Boolean,
        drainTimeoutMs: Long = IN_FLIGHT_DRAIN_TIMEOUT_MS,
        fallbackConfigPath: String? = null,
    ): Boolean {
        if (!ensureCoreInitialized()) return false
        val overrideApplied =
            coreMutex.withLock {
                if (!drainInFlightNativeLoadLocked(drainTimeoutMs = drainTimeoutMs, supersededByNewLoad = false)) {
                    return@withLock false
                }
                if (!applySessionOverrideLocked(settings, writeOverride)) {
                    lastLoadError = "写入内核安全覆盖配置失败"
                    return@withLock false
                }
                lastAppliedSettings = settings
                true
            }
        if (!overrideApplied) {
            return false
        }
        if (patchController(settings)) {
            coreMutex.withLock {
                val current = lastLoadedFingerprint
                if (current != null) {
                    lastLoadedFingerprint =
                        if (current.bypassLan == settings.bypassLan && current.ipv6Enabled == settings.ipv6Enabled) {
                            current.copy(runtimeSettingsHash = computeRuntimeSettingsHash(settings))
                        } else {
                            null
                        }
                }
            }
            return true
        }
        val resolvedFallbackPath =
            lastLoadedConfigPath?.takeIf { it.isNotBlank() }
                ?: fallbackConfigPath?.takeIf { it.isNotBlank() }
        if (!resolvedFallbackPath.isNullOrBlank()) {
            runCatching { Log.w(TAG, "Controller patchConfig failed; reloading active config to apply override") }
            return reloadFallbackConfig(resolvedFallbackPath)
        }
        return false
    }

    suspend fun updateGeoDatabase(): Boolean = MihomoControllerClient.updateGeoDatabase()

    internal fun applySessionOverrideLocked(
        settings: AppSettings,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson -> Bridge.nativeWriteOverride(slot, overrideJson) },
    ): Boolean =
        try {
            writeOverride(1, MihomoControllerClient.buildOverrideJson(settings))
            true
        } catch (e: Throwable) {
            runCatching { Log.e(TAG, "Bridge.nativeWriteOverride failed: ${e.message}", e) }
            false
        }

    fun startTun(
        vpnService: VpnService,
        fd: Int,
        ipv6Enabled: Boolean,
    ): Long {
        val tunInterface = MihomoSocketAndTrafficCodec.createTunInterface(vpnService)
        val gateway = if (ipv6Enabled) "${TunNetworkConfig.IPV4_GATEWAY},${TunNetworkConfig.IPV6_GATEWAY}" else TunNetworkConfig.IPV4_GATEWAY
        val portal = if (ipv6Enabled) "${TunNetworkConfig.IPV4_PORTAL},${TunNetworkConfig.IPV6_PORTAL}" else TunNetworkConfig.IPV4_PORTAL
        return startTunWithToken {
            runCatching { Log.d(TAG, "Starting TUN: fd=$fd, ipv6=$ipv6Enabled, stack=$TUN_STACK, dns=$TUN_DNS_HIJACK_ANY") }
            Bridge.nativeStartTun(fd, TUN_STACK, gateway, portal, TUN_DNS_HIJACK_ANY, tunInterface)
        }
    }

    internal fun startTunWithToken(nativeStart: () -> Unit): Long =
        synchronized(tunLock) {
            try {
                nativeStart()
                tunActive = true
                val nextToken = tunSessionToken + 1L
                tunSessionToken = nextToken
                nextToken
            } catch (e: Throwable) {
                tunActive = false
                runCatching { Log.e(TAG, "nativeStartTun failed", e) }
                INVALID_TUN_SESSION_TOKEN
            }
        }

    fun stopTun(expectedToken: Long? = null): Boolean = stopTunWithToken(expectedToken) { Bridge.nativeStopTun() }

    internal fun stopTunWithToken(
        expectedToken: Long? = null,
        nativeStop: () -> Unit,
    ): Boolean =
        synchronized(tunLock) {
            if (!tunActive || (expectedToken != null && expectedToken != tunSessionToken)) return false
            tunActive = false
            try {
                nativeStop()
            } catch (e: Throwable) {
                runCatching { Log.w(TAG, "nativeStopTun failed: ${e.message}") }
            }
            true
        }

    fun suspendCore(suspend: Boolean): Boolean = suspendCoreInternal(suspend = suspend)

    internal fun suspendCoreInternal(
        suspend: Boolean,
        initialized: Boolean = isInitialized,
        nativeSuspend: (Boolean) -> Unit = { Bridge.nativeSuspend(it) },
    ): Boolean =
        synchronized(suspendLock) {
            if (!initialized || coreSuspended == suspend) return false
            try {
                nativeSuspend(suspend)
                coreSuspended = suspend
                true
            } catch (e: Throwable) {
                runCatching { Log.w(TAG, "Bridge.nativeSuspend($suspend) failed: ${e.message}") }
                false
            }
        }

    fun notifyDnsChanged(dnsServers: List<String>) {
        if (!isInitialized) return
        try {
            Bridge.nativeNotifyDnsChanged(dnsServers.joinToString(","))
        } catch (e: Throwable) {
            Log.w(TAG, "nativeNotifyDnsChanged failed: ${e.message}")
        }
    }

    /**
     * 将策略组选择同步至 Mihomo 内核，统一收敛底层 `Bridge.nativePatchSelector` JNI 调用。
     */
    fun patchSelector(
        group: String,
        name: String,
    ): Boolean = patchSelectorInternal(group = group, name = name)

    internal fun patchSelectorInternal(
        group: String,
        name: String,
        initialized: Boolean = isInitialized,
        nativePatch: (String, String) -> Boolean = { g, n -> Bridge.nativePatchSelector(g, n) },
    ): Boolean {
        if (!initialized || group.isBlank() || name.isBlank()) return false
        return synchronized(selectorLock) {
            try {
                nativePatch(group, name)
            } catch (e: Throwable) {
                runCatching { Log.w(TAG, "Bridge.nativePatchSelector($group -> $name) failed: ${e.message}") }
                false
            }
        }
    }

    fun getCachedCoreVersion(): String? = cachedCoreVersion

    suspend fun getCoreVersionAsync(): String = getCoreVersionInternal()

    internal suspend fun getCoreVersionInternal(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        nativeVersion: () -> String = { Bridge.nativeCoreVersion() },
    ): String {
        cachedCoreVersion?.let { return it }
        return coreVersionMutex.withLock {
            cachedCoreVersion?.let { return@withLock it }
            withContext(ioDispatcher) {
                try {
                    val version = nativeVersion().trim()
                    if (version.isNotEmpty()) {
                        cachedCoreVersion = version
                        version
                    } else {
                        FALLBACK_CORE_VERSION
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    FALLBACK_CORE_VERSION
                }
            }
        }
    }

    fun queryTraffic(): Pair<Long, Long> =
        try {
            MihomoSocketAndTrafficCodec.decodePackedTrafficPair(Bridge.nativeQueryTrafficNow())
        } catch (_: Throwable) {
            Pair(0L, 0L)
        }

    fun queryTotalTraffic(): Pair<Long, Long> =
        try {
            MihomoSocketAndTrafficCodec.decodePackedTrafficPair(Bridge.nativeQueryTrafficTotal())
        } catch (_: Throwable) {
            Pair(0L, 0L)
        }

    internal fun parseInetSocketAddress(endpoint: String): InetSocketAddress? = MihomoSocketAndTrafficCodec.parseInetSocketAddress(endpoint)

    internal fun parseLogMessage(raw: String): LogEntry? = MihomoLogParser.parseLogMessage(raw)

    internal fun formatLogTime(
        rawTime: String?,
        fallback: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = MihomoLogParser.formatLogTime(rawTime, fallback, zoneId)

    internal fun decodeScaledTraffic(v: Long): Long = MihomoSocketAndTrafficCodec.decodeScaledTraffic(v)

    internal fun syncGeoAssets(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream,
    ): Boolean = GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion, openAsset)

    internal fun copyAssetIfNeeded(
        assetName: String,
        destFile: File,
        overwrite: Boolean = false,
        openAsset: (String) -> InputStream,
    ): Boolean = GeoAssetInstaller.copyAssetIfNeeded(assetName, destFile, overwrite, openAsset)
}
