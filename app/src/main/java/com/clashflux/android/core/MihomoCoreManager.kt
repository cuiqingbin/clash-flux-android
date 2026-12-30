package com.clashflux.android.core

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.util.Log
import com.clashflux.android.BuildConfig
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.LogEntry
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.bridge.LogcatInterface
import com.github.kr328.clash.core.bridge.TunInterface
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object MihomoCoreManager {

    internal data class InstalledAppEntry(
        val uid: Int,
        val packageName: String,
        val sharedUserId: String? = null
    )

    private const val TAG = "MihomoCoreManager"
    private const val IPV4_GATEWAY = TunNetworkConfig.IPV4_GATEWAY
    private const val IPV4_PORTAL = TunNetworkConfig.IPV4_PORTAL
    private const val IPV6_GATEWAY = TunNetworkConfig.IPV6_GATEWAY
    private const val IPV6_PORTAL = TunNetworkConfig.IPV6_PORTAL
    /**
     * `gvisor` handles the TCP/IP stack in Go userspace directly over `tunFd`, which works safely
     * alongside `addDisallowedApplication(packageName)` once `VpnService.Builder.setMtu(9000)`
     * matches the `MTU: 9000` hardcoded in `libclash.so`.
     */
    internal const val TUN_STACK = "gvisor"
    /**
     * Matches ClashMetaForAndroid `dnsHijacking = true` (`0.0.0.0:53`), intercepting all UDP/TCP
     * port-53 DNS traffic including apps that hardcode public DNS servers like 119.29.29.29 or 8.8.8.8.
     */
    internal const val TUN_DNS_HIJACK_ANY = "0.0.0.0"
    internal const val GEOIP_ASSET_NAME = "geoip.metadb"
    internal const val GEOSITE_ASSET_NAME = "geosite.dat"
    internal const val GEOSITE_TARGET_NAME = "GeoSite.dat"
    internal const val GEO_ASSETS_VERSION_FILE = "geo_assets.version"
    internal const val NATIVE_LOAD_TIMEOUT_MS = 20_000L
    internal const val INVALID_TUN_SESSION_TOKEN = 0L

    private val clockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val PLAIN_LOG_REGEX = Regex(
        """^\[?(debug|info|warn|warning|error|err)\]?\s*[:\-]?\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val coreMutex = Mutex()
    private val tunLock = Any()
    private val suspendLock = Any()
    private val appsSyncLock = Any()
    private val selectorLock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private val logSubscribed = AtomicBoolean(false)

    @Volatile
    private var isInitialized = false

    @Volatile
    private var tunActive = false

    @Volatile
    private var tunSessionToken: Long = INVALID_TUN_SESSION_TOKEN

    @Volatile
    private var coreSuspended = false

    internal data class LoadedConfigFingerprint(
        val canonicalPath: String,
        val fileLength: Long,
        val lastModified: Long,
        val runtimeSettingsHash: Int,
        val bypassLan: Boolean
    )

    @Volatile
    private var lastLoadedConfigPath: String? = null

    @Volatile
    private var lastLoadedFingerprint: LoadedConfigFingerprint? = null

    @Volatile
    private var lastNotifiedAppsPayload: String? = null

    @Volatile
    var lastLoadError: String? = null
        private set

    internal fun computeRuntimeSettingsHash(settings: AppSettings): Int {
        var result = settings.bypassLan.hashCode()
        result = 31 * result + settings.mixedPort
        result = 31 * result + settings.httpPort
        result = 31 * result + settings.socksPort
        result = 31 * result + settings.proxyMode.hashCode()
        result = 31 * result + settings.allowLan.hashCode()
        result = 31 * result + settings.ipv6Enabled.hashCode()
        result = 31 * result + settings.logLevel.hashCode()
        return result
    }

    internal fun buildConfigFingerprint(configFile: File, settings: AppSettings): LoadedConfigFingerprint {
        val canonicalPath = runCatching { configFile.canonicalPath }.getOrDefault(configFile.absolutePath)
        return LoadedConfigFingerprint(
            canonicalPath = canonicalPath,
            fileLength = configFile.length(),
            lastModified = configFile.lastModified(),
            runtimeSettingsHash = computeRuntimeSettingsHash(settings),
            bypassLan = settings.bypassLan
        )
    }

    internal fun getLastLoadedFingerprintForTesting(): LoadedConfigFingerprint? = lastLoadedFingerprint

    internal fun resetRuntimeStateForTesting() {
        isInitialized = false
        lastLoadedConfigPath = null
        lastLoadedFingerprint = null
        lastLoadError = null
        synchronized(tunLock) {
            tunActive = false
            tunSessionToken = INVALID_TUN_SESSION_TOKEN
        }
        synchronized(suspendLock) {
            coreSuspended = false
        }
    }

    internal fun isInitializedForTesting(): Boolean = isInitialized

    internal fun isTunActiveForTesting(): Boolean = synchronized(tunLock) { tunActive }

    internal fun currentTunSessionTokenForTesting(): Long = synchronized(tunLock) { tunSessionToken }

    internal fun isCoreSuspendedForTesting(): Boolean = synchronized(suspendLock) { coreSuspended }

    private val _logEvents = MutableSharedFlow<LogEntry>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val logEvents = _logEvents.asSharedFlow()

    suspend fun initCore(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val homeDir = File(appContext.filesDir, "clash")
        val assetVersion = "${BuildConfig.VERSION_CODE}-canonical-geosite"
        initCoreInternal(
            homeDir = homeDir,
            assetVersion = assetVersion,
            openAsset = { assetName -> appContext.assets.open(assetName) },
            nativeInit = { home ->
                Bridge.nativeInit(
                    home = home,
                    versionName = BuildConfig.VERSION_NAME,
                    sdkVersion = Build.VERSION.SDK_INT
                )
            },
            onSyncTimeZone = { syncTimeZone() },
            onSubscribeLogcat = { subscribeLogcatOnce() }
        )
    }

    internal suspend fun initCoreInternal(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream,
        nativeInit: (homePath: String) -> Unit,
        onSyncTimeZone: () -> Unit = {},
        onSubscribeLogcat: () -> Unit = {}
    ): Boolean {
        if (isInitialized) return true
        return coreMutex.withLock {
            if (isInitialized) return@withLock true

            homeDir.mkdirs()
            syncGeoAssets(homeDir, assetVersion, openAsset)

            val defaultConfigFile = File(homeDir, "config.yaml")
            if (!defaultConfigFile.exists()) {
                ProfileRepository.writeTextAtomic(defaultConfigFile, getDefaultConfig())
            }

            try {
                nativeInit(homeDir.absolutePath)
                onSyncTimeZone()
                onSubscribeLogcat()
                isInitialized = true
                lastLoadError = null
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastLoadError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核初始化失败"
                runCatching { Log.e(TAG, "Bridge.nativeInit failed", e) }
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

    /**
     * Pushes the installed UID -> package/sharedUserId mapping into Mihomo via
     * [Bridge.nativeNotifyInstalledAppChanged] (matching ClashMetaForAndroid `AppListCacheModule`),
     * enabling `PROCESS-NAME` rule matching and process-name reporting on Android.
     */
    fun syncInstalledApps(context: Context) {
        if (!isInitialized) return
        try {
            val pm = context.applicationContext.packageManager
            val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
            val entries = packages.mapNotNull { pkg ->
                val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                @Suppress("DEPRECATION")
                InstalledAppEntry(
                    uid = appInfo.uid,
                    packageName = pkg.packageName,
                    sharedUserId = pkg.sharedUserId
                )
            }
            val payload = formatInstalledAppsUidList(entries)
            if (notifyInstalledAppsIfChanged(payload)) {
                Log.d(TAG, "Synced ${entries.size} installed packages to Mihomo core")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "syncInstalledApps failed: ${e.message}")
        }
    }

    internal fun notifyInstalledAppsIfChanged(
        payload: String,
        notifyNative: (String) -> Unit = { Bridge.nativeNotifyInstalledAppChanged(it) }
    ): Boolean = synchronized(appsSyncLock) {
        if (payload == lastNotifiedAppsPayload) return false
        notifyNative(payload)
        lastNotifiedAppsPayload = payload
        true
    }

    internal fun resetLastNotifiedAppsPayloadForTest() {
        synchronized(appsSyncLock) {
            lastNotifiedAppsPayload = null
        }
    }

    internal fun formatInstalledAppsUidList(entries: List<InstalledAppEntry>): String {
        val sanitized = entries.mapNotNull { entry ->
            if (entry.uid < 0) return@mapNotNull null
            val cleanPkg = sanitizeAppToken(entry.packageName) ?: return@mapNotNull null
            val cleanShared = entry.sharedUserId?.let { sanitizeAppToken(it) }
            InstalledAppEntry(uid = entry.uid, packageName = cleanPkg, sharedUserId = cleanShared)
        }
        val uidToName = linkedMapOf<Int, String>()
        sanitized
            .groupBy { it.sharedUserId ?: it.packageName }
            .forEach { (groupKey, groupEntries) ->
                val resolvedName = if (groupEntries.size == 1) {
                    // Use the concrete package name when only one app claims a sharedUserId (e.g. Firefox).
                    groupEntries.first().packageName
                } else {
                    groupKey
                }
                val uid = groupEntries.first().uid
                uidToName.putIfAbsent(uid, resolvedName)
            }
        return uidToName.entries
            .sortedBy { it.key }
            .joinToString(",") { (uid, name) -> "$uid:$name" }
    }

    private fun sanitizeAppToken(raw: String): String? {
        val cleaned = raw.trim().filter { ch -> ch > ' ' && ch != ',' && ch != ':' }
        return cleaned.takeIf { it.isNotEmpty() }
    }

    internal fun onNativeLogReceived(message: String) {
        if (_logEvents.subscriptionCount.value == 0) return
        parseLogMessage(message)?.let { entry ->
            _logEvents.tryEmit(entry)
        }
    }

    private fun subscribeLogcatOnce() {
        if (!logSubscribed.compareAndSet(false, true)) return
        try {
            Bridge.nativeSubscribeLogcat(object : LogcatInterface {
                override fun received(message: String) {
                    onNativeLogReceived(message)
                }
            })
        } catch (e: Throwable) {
            logSubscribed.set(false)
            Log.w(TAG, "Bridge.nativeSubscribeLogcat failed: ${e.message}")
        }
    }

    suspend fun loadConfig(
        context: Context,
        configPath: String,
        forceReload: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val configFile = File(configPath)
        if (!configFile.exists() || configFile.length() == 0L) {
            lastLoadError = "配置文件不存在或为空"
            return@withContext false
        }

        initCore(appContext)
        if (!isInitialized) {
            if (lastLoadError.isNullOrBlank()) {
                lastLoadError = "内核未初始化"
            }
            return@withContext false
        }

        val settings = SettingsRepository.getInstance(appContext).getSnapshot()
        val homeDir = File(appContext.filesDir, "clash")
        loadConfigInternal(
            configFile = configFile,
            homeDir = homeDir,
            settings = settings,
            forceReload = forceReload
        )
    }

    internal suspend fun loadConfigInternal(
        configFile: File,
        homeDir: File,
        settings: AppSettings,
        forceReload: Boolean = false,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson ->
            Bridge.nativeWriteOverride(slot, overrideJson)
        },
        nativeLoad: suspend (String) -> Boolean = { homePath ->
            val deferred = CompletableDeferred<Unit>()
            Bridge.nativeLoad(deferred, homePath)
            withTimeoutOrNull(NATIVE_LOAD_TIMEOUT_MS) {
                deferred.await()
                true
            } == true
        }
    ): Boolean {
        if (!configFile.exists() || configFile.length() == 0L) {
            lastLoadError = "配置文件不存在或为空"
            return false
        }
        val targetFile = File(homeDir, "config.yaml")

        coreMutex.withLock {
            val fingerprint = buildConfigFingerprint(configFile, settings)
            if (!forceReload &&
                lastLoadedFingerprint == fingerprint &&
                targetFile.exists() &&
                targetFile.length() > 0L
            ) {
                lastLoadError = null
                runCatching { Log.d(TAG, "Skipping redundant core reload for unchanged config fingerprint") }
                return true
            }

            val backupFile = File(homeDir, "config.yaml.bak")
            val hasBackup = createRuntimeBackupFile(targetFile, backupFile)
            try {
                val rawText = configFile.readText()
                val runtimeYaml = ProfileRepository.prepareRuntimeYaml(
                    rawProfileYaml = rawText,
                    bypassLan = settings.bypassLan,
                    mixedPort = settings.mixedPort,
                    httpPort = settings.httpPort,
                    socksPort = settings.socksPort
                )
                if (runtimeYaml.isBlank()) {
                    cleanupRuntimeBackupFile(backupFile)
                    lastLoadError = "生成的运行时配置为空"
                    return false
                }
                ProfileRepository.writeTextAtomic(targetFile, runtimeYaml)
            } catch (e: CancellationException) {
                cleanupRuntimeBackupFile(backupFile)
                throw e
            } catch (e: Exception) {
                cleanupRuntimeBackupFile(backupFile)
                lastLoadedFingerprint = null
                lastLoadError = e.message ?: "生成运行时配置失败"
                runCatching { Log.e(TAG, "Failed preparing runtime config.yaml", e) }
                return false
            }

            return try {
                val overrideApplied = applySessionOverrideLocked(settings, writeOverride)
                if (!overrideApplied) {
                    restorePreviousConfig(targetFile, backupFile, hasBackup)
                    lastLoadedFingerprint = null
                    lastLoadError = "写入内核安全覆盖配置失败"
                    runCatching { Log.e(TAG, "Aborting Bridge.nativeLoad because session override failed") }
                    return false
                }

                val completed = nativeLoad(homeDir.absolutePath)
                if (completed) {
                    cleanupRuntimeBackupFile(backupFile)
                    lastLoadedConfigPath = configFile.path
                    lastLoadedFingerprint = fingerprint
                    lastLoadError = null
                    runCatching { Log.i(TAG, "Bridge.nativeLoad completed for ${homeDir.absolutePath}") }
                    true
                } else {
                    restorePreviousConfig(targetFile, backupFile, hasBackup)
                    lastLoadedFingerprint = null
                    lastLoadError = "内核加载配置超时 (${NATIVE_LOAD_TIMEOUT_MS / 1000}s)"
                    runCatching { Log.e(TAG, "Bridge.nativeLoad timed out after ${NATIVE_LOAD_TIMEOUT_MS}ms") }
                    false
                }
            } catch (e: CancellationException) {
                restorePreviousConfig(targetFile, backupFile, hasBackup)
                lastLoadedFingerprint = null
                throw e
            } catch (e: Throwable) {
                restorePreviousConfig(targetFile, backupFile, hasBackup)
                lastLoadedFingerprint = null
                lastLoadError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内核解析配置失败"
                runCatching { Log.e(TAG, "Bridge.nativeLoad error", e) }
                false
            }
        }
    }

    private fun createRuntimeBackupFile(targetFile: File, backupFile: File): Boolean {
        if (!targetFile.exists() || targetFile.length() == 0L) {
            cleanupRuntimeBackupFile(backupFile)
            return false
        }
        return runCatching {
            backupFile.parentFile?.mkdirs()
            targetFile.inputStream().use { input ->
                backupFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            backupFile.exists() && backupFile.length() > 0L
        }.getOrElse {
            cleanupRuntimeBackupFile(backupFile)
            false
        }
    }

    private fun cleanupRuntimeBackupFile(backupFile: File) {
        if (backupFile.exists()) {
            runCatching { backupFile.delete() }
        }
    }

    private fun restorePreviousConfig(targetFile: File, backupFile: File, hasBackup: Boolean) {
        if (!hasBackup || !backupFile.exists() || backupFile.length() == 0L) {
            cleanupRuntimeBackupFile(backupFile)
            return
        }
        runCatching {
            targetFile.parentFile?.mkdirs()
            val stagedRestore = File(targetFile.parentFile, "${targetFile.name}.restore.tmp")
            backupFile.inputStream().use { input ->
                stagedRestore.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (!stagedRestore.renameTo(targetFile)) {
                stagedRestore.inputStream().use { input ->
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                stagedRestore.delete()
            }
        }
        cleanupRuntimeBackupFile(backupFile)
    }

    suspend fun applySettingsUpdate(context: Context, settings: AppSettings): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        applySettingsUpdateInternal(
            settings = settings,
            ensureCoreInitialized = {
                initCore(appContext)
                isInitialized
            },
            writeOverride = { slot, overrideJson ->
                Bridge.nativeWriteOverride(slot, overrideJson)
            },
            patchController = { next ->
                MihomoControllerClient.patchConfig(
                    mode = next.proxyMode,
                    allowLan = next.allowLan,
                    ipv6 = next.ipv6Enabled,
                    logLevel = next.logLevel,
                    mixedPort = next.mixedPort,
                    port = next.httpPort,
                    socksPort = next.socksPort
                )
            },
            reloadFallbackConfig = { fallbackPath ->
                loadConfig(appContext, fallbackPath, forceReload = true)
            }
        )
    }

    internal suspend fun applySettingsUpdateInternal(
        settings: AppSettings,
        ensureCoreInitialized: suspend () -> Boolean,
        writeOverride: (Int, String) -> Unit = { slot, overrideJson ->
            Bridge.nativeWriteOverride(slot, overrideJson)
        },
        patchController: suspend (AppSettings) -> Boolean,
        reloadFallbackConfig: suspend (String) -> Boolean
    ): Boolean {
        if (!ensureCoreInitialized()) return false
        val overrideApplied = coreMutex.withLock {
            applySessionOverrideLocked(settings, writeOverride)
        }
        if (!overrideApplied) {
            lastLoadError = "写入内核安全覆盖配置失败"
            return false
        }
        val patched = patchController(settings)
        if (patched) {
            coreMutex.withLock {
                val current = lastLoadedFingerprint
                if (current != null) {
                    lastLoadedFingerprint = if (current.bypassLan == settings.bypassLan) {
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
        writeOverride: (Int, String) -> Unit = { slot, overrideJson ->
            Bridge.nativeWriteOverride(slot, overrideJson)
        }
    ): Boolean {
        return try {
            val overrideJson = MihomoControllerClient.buildOverrideJson(settings)
            writeOverride(1, overrideJson)
            true
        } catch (e: Throwable) {
            runCatching { Log.e(TAG, "Bridge.nativeWriteOverride failed: ${e.message}", e) }
            false
        }
    }

    fun startTun(vpnService: VpnService, fd: Int, ipv6Enabled: Boolean): Long {
        val serviceRef = WeakReference(vpnService)
        val connectivityManager = vpnService.applicationContext.getSystemService(ConnectivityManager::class.java)
        val tunInterface = object : TunInterface {
            override fun markSocket(fd: Int) {
                serviceRef.get()?.protect(fd)
            }

            override fun querySocketUid(protocol: Int, source: String, target: String): Int {
                return resolveSocketUid(connectivityManager, protocol, source, target)
            }
        }

        val gateway = if (ipv6Enabled) "$IPV4_GATEWAY,$IPV6_GATEWAY" else IPV4_GATEWAY
        val portal = if (ipv6Enabled) "$IPV4_PORTAL,$IPV6_PORTAL" else IPV4_PORTAL
        val dns = TUN_DNS_HIJACK_ANY

        return startTunWithToken {
            runCatching { Log.d(TAG, "Starting TUN: fd=$fd, ipv6=$ipv6Enabled, stack=$TUN_STACK, dns=$dns") }
            Bridge.nativeStartTun(
                fd = fd,
                stack = TUN_STACK,
                gateway = gateway,
                portal = portal,
                dns = dns,
                tunInterface = tunInterface
            )
        }
    }

    internal fun startTunWithToken(nativeStart: () -> Unit): Long = synchronized(tunLock) {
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

    fun stopTun(expectedToken: Long? = null): Boolean {
        return stopTunWithToken(expectedToken) {
            Bridge.nativeStopTun()
        }
    }

    internal fun stopTunWithToken(
        expectedToken: Long? = null,
        nativeStop: () -> Unit
    ): Boolean = synchronized(tunLock) {
        if (!tunActive) return false
        if (expectedToken != null && expectedToken != tunSessionToken) {
            return false
        }
        tunActive = false
        try {
            nativeStop()
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "nativeStopTun failed: ${e.message}") }
        }
        true
    }

    fun suspendCore(suspend: Boolean): Boolean {
        return suspendCoreInternal(suspend = suspend)
    }

    internal fun suspendCoreInternal(
        suspend: Boolean,
        initialized: Boolean = isInitialized,
        nativeSuspend: (Boolean) -> Unit = { Bridge.nativeSuspend(it) }
    ): Boolean = synchronized(suspendLock) {
        if (!initialized) return false
        if (coreSuspended == suspend) return false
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
    fun patchSelector(group: String, name: String): Boolean {
        return patchSelectorInternal(group = group, name = name)
    }

    internal fun patchSelectorInternal(
        group: String,
        name: String,
        initialized: Boolean = isInitialized,
        nativePatch: (String, String) -> Boolean = { g, n -> Bridge.nativePatchSelector(g, n) }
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

    fun getCoreVersion(): String {
        return try {
            Bridge.nativeCoreVersion()
        } catch (_: Throwable) {
            "Mihomo Core (Embedded)"
        }
    }

    fun queryTraffic(): Pair<Long, Long> {
        return try {
            val raw = Bridge.nativeQueryTrafficNow()
            val upRaw = raw ushr 32
            val downRaw = raw and 0xFFFFFFFFL
            Pair(decodeScaledTraffic(upRaw), decodeScaledTraffic(downRaw))
        } catch (_: Throwable) {
            Pair(0L, 0L)
        }
    }

    fun queryTotalTraffic(): Pair<Long, Long> {
        return try {
            val raw = Bridge.nativeQueryTrafficTotal()
            val upRaw = raw ushr 32
            val downRaw = raw and 0xFFFFFFFFL
            Pair(decodeScaledTraffic(upRaw), decodeScaledTraffic(downRaw))
        } catch (_: Throwable) {
            Pair(0L, 0L)
        }
    }

    private fun resolveSocketUid(
        cm: ConnectivityManager?,
        protocol: Int,
        source: String,
        target: String
    ): Int {
        if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return try {
            val srcAddr = parseInetSocketAddress(source) ?: return -1
            val dstAddr = parseInetSocketAddress(target) ?: return -1
            val uid = cm.getConnectionOwnerUid(protocol, srcAddr, dstAddr)
            if (uid == Process.INVALID_UID) -1 else uid
        } catch (_: Throwable) {
            -1
        }
    }

    internal fun parseInetSocketAddress(endpoint: String): InetSocketAddress? {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return null
        val (host, portStr) = if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx == -1) return null
            val h = trimmed.substring(1, closeIdx)
            val colonIdx = trimmed.indexOf(':', closeIdx)
            if (colonIdx == -1) return null
            h to trimmed.substring(colonIdx + 1)
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx <= 0) return null
            trimmed.substring(0, colonIdx) to trimmed.substring(colonIdx + 1)
        }
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 0..65535) return null
        return InetSocketAddress(InetAddress.getByName(host), port)
    }

    private fun currentClockTime(): String = LocalTime.now().format(clockFormatter)

    internal fun parseLogMessage(raw: String): LogEntry? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            try {
                val obj: JsonObject = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
                val rawLevel = (obj["level"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["type"] as? JsonPrimitive)?.contentOrNull
                    ?: "info"
                val payload = (obj["payload"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["message"] as? JsonPrimitive)?.contentOrNull
                    ?: trimmed
                if (payload.isBlank() || payload.contains("Skip once health check")) return null
                val rawTime = (obj["time"] as? JsonPrimitive)?.contentOrNull
                val time = formatLogTimeOrNull(rawTime) ?: currentClockTime()
                return LogEntry(
                    type = normalizeLogLevel(rawLevel),
                    payload = payload.trim(),
                    timeText = time
                )
            } catch (_: Exception) {
                // Fall through to plain text parser
            }
        }

        val bracketMatch = PLAIN_LOG_REGEX.find(trimmed)
        val level = if (bracketMatch != null) normalizeLogLevel(bracketMatch.groupValues[1]) else "INFO"
        val payload = if (bracketMatch != null) bracketMatch.groupValues[2].trim() else trimmed
        if (payload.isEmpty() || payload.contains("Skip once health check")) return null
        return LogEntry(type = level, payload = payload, timeText = currentClockTime())
    }

    internal fun formatLogTime(
        rawTime: String?,
        fallback: String,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        return formatLogTimeOrNull(rawTime, zoneId) ?: fallback
    }

    private fun formatLogTimeOrNull(
        rawTime: String?,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String? {
        return formatClockTime(
            raw = rawTime,
            zoneId = zoneId,
            acceptNumericEpoch = true,
            fallbackTruncateLength = null
        )
    }

    private fun normalizeLogLevel(raw: String): String {
        return when (raw.trim().lowercase()) {
            "err", "error", "fatal" -> "ERROR"
            "warn", "warning" -> "WARN"
            "debug" -> "DEBUG"
            else -> "INFO"
        }
    }

    internal fun decodeScaledTraffic(v: Long): Long {
        val tag = ((v ushr 30) and 0x3L).toInt()
        val value = v and 0x3FFFFFFFL
        return when (tag) {
            3 -> (value shl 30) / 100L
            2 -> (value shl 20) / 100L
            1 -> (value shl 10) / 100L
            else -> value
        }
    }

    /**
     * Installs bundled GeoIP (`geoip.metadb`) and GeoSite (`GeoSite.dat`) assets into [homeDir]
     * using atomic writes. Mihomo's `memconservative` loader opens `GeoSite.dat` by exact case,
     * so writing canonical `GeoSite.dat` (and removing any stale lowercase `geosite.dat`) prevents
     * first-load `Verify` failures and slow GitHub re-downloads on Android's case-sensitive storage.
     */
    internal fun syncGeoAssets(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream
    ): Boolean {
        homeDir.mkdirs()
        val versionFile = File(homeDir, GEO_ASSETS_VERSION_FILE)
        val forceRefreshGeo = runCatching { versionFile.readText().trim() != assetVersion }.getOrDefault(true)

        val geoipTarget = File(homeDir, GEOIP_ASSET_NAME)
        val geositeTarget = File(homeDir, GEOSITE_TARGET_NAME)

        val geoipOk = copyAssetIfNeeded(
            assetName = GEOIP_ASSET_NAME,
            destFile = geoipTarget,
            overwrite = forceRefreshGeo,
            openAsset = openAsset
        )
        val geositeOk = copyAssetIfNeeded(
            assetName = GEOSITE_ASSET_NAME,
            destFile = geositeTarget,
            overwrite = forceRefreshGeo,
            openAsset = openAsset
        )

        if (geositeOk && geositeTarget.exists() && geositeTarget.length() > 0L) {
            val legacyLowercase = File(homeDir, GEOSITE_ASSET_NAME)
            val isDistinctFile = runCatching {
                legacyLowercase.exists() && !Files.isSameFile(legacyLowercase.toPath(), geositeTarget.toPath())
            }.getOrDefault(false)
            if (isDistinctFile) {
                runCatching { legacyLowercase.delete() }
            }
        }

        if (forceRefreshGeo && geoipOk && geositeOk) {
            runCatching { ProfileRepository.writeTextAtomic(versionFile, assetVersion) }
        }
        return geoipOk && geositeOk
    }

    internal fun copyAssetIfNeeded(
        assetName: String,
        destFile: File,
        overwrite: Boolean = false,
        openAsset: (String) -> InputStream
    ): Boolean {
        if (!overwrite && destFile.exists() && destFile.length() > 0L) return true
        val parentDir = destFile.parentFile
        val tmpFile = File(parentDir, "${destFile.name}.${UUID.randomUUID()}.tmp")
        return try {
            parentDir?.mkdirs()
            openAsset(assetName).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    input.copyTo(output)
                }
            }
            if (!tmpFile.exists() || tmpFile.length() == 0L) {
                runCatching { tmpFile.delete() }
                return false
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            true
        } catch (e: Throwable) {
            runCatching { tmpFile.delete() }
            runCatching { Log.w(TAG, "copyAssetIfNeeded($assetName) failed: ${e.message}") }
            false
        } finally {
            if (tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun getDefaultConfig(): String {
        return buildString {
            appendLine("port: 7890")
            appendLine("socks-port: 7891")
            appendLine("mixed-port: 7892")
            appendLine("allow-lan: false")
            appendLine("mode: rule")
            appendLine("log-level: info")
            appendLine("unified-delay: true")
            appendLine("tcp-concurrent: true")
            appendLine(ClashConfigEditor.buildDefaultMobileDnsSection())
            appendLine("proxies: []")
            appendLine("proxy-groups:")
            appendLine("  - name: 🚀 节点选择")
            appendLine("    type: select")
            appendLine("    proxies:")
            appendLine("      - DIRECT")
            appendLine("rules:")
            append("  - MATCH,🚀 节点选择")
        }
    }
}
