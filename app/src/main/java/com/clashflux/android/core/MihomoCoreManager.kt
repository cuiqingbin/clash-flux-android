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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    internal const val INVALID_TUN_SESSION_TOKEN = 0L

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
    ): Boolean {
        if (isInitialized) return true
        return coreMutex.withLock {
            if (isInitialized) return@withLock true
            try {
                if (!homeDir.exists()) {
                    homeDir.mkdirs()
                }
                if (!homeDir.isDirectory) {
                    throw IOException("内核主目录不可用: ${homeDir.absolutePath}")
                }
                val geoSynced = GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion, openAsset)
                if (!geoSynced) {
                    runCatching { Log.w(TAG, "Geo 资源同步未完全成功，继续执行内核初始化") }
                }
                val defaultConfigFile = File(homeDir, "config.yaml")
                if (!defaultConfigFile.exists()) {
                    AtomicFileOps.writeTextAtomic(defaultConfigFile, RuntimeConfigBackupManager.getDefaultConfig())
                }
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
        nativeLoad: suspend (String) -> Boolean = { homePath ->
            val deferred = CompletableDeferred<Unit>()
            Bridge.nativeLoad(deferred, homePath)
            withTimeoutOrNull(NATIVE_LOAD_TIMEOUT_MS) {
                deferred.await()
                true
            } == true
        },
    ): Boolean {
        if (!configFile.exists() || configFile.length() == 0L) {
            lastLoadError = "配置文件不存在或为空"
            return false
        }
        val targetFile = File(homeDir, "config.yaml")

        coreMutex.withLock {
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

            fun rollbackAndFail(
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
            return try {
                if (!applySessionOverrideLocked(settings, writeOverride)) {
                    return rollbackAndFail("写入内核安全覆盖配置失败", "Aborting Bridge.nativeLoad because session override failed")
                }
                if (nativeLoad(homeDir.absolutePath)) {
                    RuntimeConfigBackupManager.cleanupRuntimeBackupFile(backupFile)
                    lastLoadedConfigPath = configFile.path
                    lastLoadedFingerprint = fingerprint
                    lastLoadError = null
                    runCatching { Log.i(TAG, "Bridge.nativeLoad completed for ${homeDir.absolutePath}") }
                    true
                } else {
                    rollbackAndFail("内核加载配置超时 (${NATIVE_LOAD_TIMEOUT_MS / 1000}s)", "Bridge.nativeLoad timed out after ${NATIVE_LOAD_TIMEOUT_MS}ms")
                }
            } catch (e: CancellationException) {
                RuntimeConfigBackupManager.restorePreviousConfig(targetFile, backupFile, hasBackup)
                lastLoadedFingerprint = null
                throw e
            } catch (e: Throwable) {
                rollbackAndFail(e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核解析配置失败", "Bridge.nativeLoad error", e)
            }
        }
    }

    suspend fun applySettingsUpdate(
        context: Context,
        settings: AppSettings,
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
            )
        }

    internal suspend fun applySettingsUpdateInternal(
        settings: AppSettings,
        ensureCoreInitialized: suspend () -> Boolean,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson -> Bridge.nativeWriteOverride(slot, overrideJson) },
        patchController: suspend (AppSettings) -> Boolean,
        reloadFallbackConfig: suspend (String) -> Boolean,
    ): Boolean {
        if (!ensureCoreInitialized()) return false
        val overrideApplied = coreMutex.withLock { applySessionOverrideLocked(settings, writeOverride) }
        if (!overrideApplied) {
            lastLoadError = "写入内核安全覆盖配置失败"
            return false
        }
        if (patchController(settings)) {
            coreMutex.withLock {
                val current = lastLoadedFingerprint
                if (current != null) {
                    lastLoadedFingerprint =
                        if (current.bypassLan == settings.bypassLan) {
                            current.copy(runtimeSettingsHash = computeRuntimeSettingsHash(settings))
                        } else {
                            null
                        }
                }
            }
            return true
        }
        val fallbackPath = lastLoadedConfigPath
        if (!fallbackPath.isNullOrBlank()) {
            runCatching { Log.w(TAG, "Controller patchConfig failed; reloading active config to apply override") }
            return reloadFallbackConfig(fallbackPath)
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

    fun getCoreVersion(): String {
        cachedCoreVersion?.let { return it }
        return try {
            val version = Bridge.nativeCoreVersion().trim()
            if (version.isNotEmpty()) {
                cachedCoreVersion = version
                version
            } else {
                FALLBACK_CORE_VERSION
            }
        } catch (_: Throwable) {
            FALLBACK_CORE_VERSION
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
