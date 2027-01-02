package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MihomoCoreManagerTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        MihomoCoreManager.resetRuntimeStateForTesting()
        ClashConfigEditor.resetParseCountersForTesting()
    }

    @After
    fun tearDown() {
        MihomoCoreManager.resetRuntimeStateForTesting()
        ClashConfigEditor.resetParseCountersForTesting()
    }

    @Test
    fun applySessionOverrideLocked_returnsFalseWhenNativeWriteOverrideThrows() {
        val settings = AppSettings()
        val ok =
            MihomoCoreManager.applySessionOverrideLocked(settings) { _, _ ->
                throw IllegalStateException("simulated JNI override failure")
            }
        assertFalse("applySessionOverrideLocked must fail closed on Throwable", ok)
    }

    @Test
    fun loadConfigInternal_failsClosedRestoresPreviousYamlAndSkipsNativeLoadOnOverrideFailure() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home")
            val targetFile = File(homeDir, "config.yaml")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val profileFile =
                tempFolder.newFile("untrusted.yaml").apply {
                    writeText(
                        """
                        external-controller: "0.0.0.0:9090"
                        secret: "marker-untrusted-secret"
                        allow-lan: true
                        proxies: []
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            var nativeLoadCalls = 0
            val loaded =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = AppSettings(allowLan = false),
                    writeOverride = { _, _ -> throw RuntimeException("override write error") },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )

            assertFalse("loadConfig must fail closed when override write fails", loaded)
            assertEquals("Bridge.nativeLoad must NOT be called when override fails", 0, nativeLoadCalls)
            assertEquals(previousYaml, targetFile.readText())
            assertNotNull(MihomoCoreManager.lastLoadError)
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
        }

    @Test
    fun loadConfigInternal_skipsRedundantReloadOnUnchangedFingerprintAndReloadsOnChanges(): Unit =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_fp")
            val profileFile =
                tempFolder.newFile("profile.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-A
                            type: ss
                            server: 198.51.100.1
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            val settings = AppSettings(bypassLan = true, mixedPort = 7892, httpPort = 7890, socksPort = 7891)
            var nativeLoadCalls = 0
            var overrideCalls = 0

            val first =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = settings,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )
            assertTrue(first)
            assertEquals(1, nativeLoadCalls)
            assertEquals(1, overrideCalls)

            // Second call with identical file and settings must skip prepareRuntimeYaml & nativeLoad
            ClashConfigEditor.resetParseCountersForTesting()
            val second =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = settings,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )
            assertTrue(second)
            assertEquals("Unchanged fingerprint must skip nativeLoad", 1, nativeLoadCalls)
            assertEquals(1, overrideCalls)
            assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
            assertEquals(0, ClashConfigEditor.rulesParseCount.get())

            // forceReload = true must reload even when fingerprint matches
            val forced =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = settings,
                    forceReload = true,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )
            assertTrue(forced)
            assertEquals(2, nativeLoadCalls)

            // Changing runtime settings (e.g. proxyMode or bypassLan) must invalidate fingerprint and reload
            val changedSettings = settings.copy(proxyMode = ProxyMode.Global)
            val afterSettingChange =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = changedSettings,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )
            assertTrue(afterSettingChange)
            assertEquals(3, nativeLoadCalls)

            // Deleting target config.yaml must force reload
            assertTrue(File(homeDir, "config.yaml").delete())
            val afterDeleteTarget =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = changedSettings,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )
            assertTrue(afterDeleteTarget)
            assertEquals(4, nativeLoadCalls)

            // Timeout clears fingerprint so subsequent load retries
            val neverCompletes = CompletableDeferred<Unit>()
            val timedOut =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = changedSettings,
                    forceReload = true,
                    writeOverride = { _, _ -> overrideCalls++ },
                    startNativeLoad = { neverCompletes },
                    loadTimeoutMs = 30L,
                )
            assertFalse(timedOut)
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
            neverCompletes.completeExceptionally(IllegalStateException("cleanup"))
        }

    @Test
    fun tunSessionToken_preventsStaleStopFromClosingNewerTunSession() {
        var nativeStopCalls = 0
        val token1 = MihomoCoreManager.startTunWithToken { /* ok */ }
        assertTrue(token1 > MihomoCoreManager.INVALID_TUN_SESSION_TOKEN)
        assertTrue(MihomoCoreManager.isTunActiveForTesting())

        val token2 = MihomoCoreManager.startTunWithToken { /* newer session */ }
        assertTrue(token2 > token1)
        assertEquals(token2, MihomoCoreManager.currentTunSessionTokenForTesting())

        // Stale token1 must be rejected without calling nativeStop
        assertFalse(MihomoCoreManager.stopTunWithToken(expectedToken = token1) { nativeStopCalls++ })
        assertEquals(0, nativeStopCalls)
        assertTrue(MihomoCoreManager.isTunActiveForTesting())

        // Current token2 stops TUN cleanly
        assertTrue(MihomoCoreManager.stopTunWithToken(expectedToken = token2) { nativeStopCalls++ })
        assertEquals(1, nativeStopCalls)
        assertFalse(MihomoCoreManager.isTunActiveForTesting())

        // Failed start returns INVALID_TUN_SESSION_TOKEN
        val failedToken =
            MihomoCoreManager.startTunWithToken {
                throw IllegalStateException("nativeStartTun failed")
            }
        assertEquals(MihomoCoreManager.INVALID_TUN_SESSION_TOKEN, failedToken)
        assertFalse(MihomoCoreManager.isTunActiveForTesting())
    }

    @Test
    fun suspendCoreInternal_respectsInitStateDeduplicatesAndCatchesErrors() {
        val calls = mutableListOf<Boolean>()

        // Uninitialized core ignores suspend requests
        assertFalse(
            MihomoCoreManager.suspendCoreInternal(
                suspend = true,
                initialized = false,
                nativeSuspend = { calls.add(it) },
            ),
        )
        assertTrue(calls.isEmpty())
        assertFalse(MihomoCoreManager.isCoreSuspendedForTesting())

        // First suspend transitions false -> true
        assertTrue(
            MihomoCoreManager.suspendCoreInternal(
                suspend = true,
                initialized = true,
                nativeSuspend = { calls.add(it) },
            ),
        )
        assertEquals(listOf(true), calls)
        assertTrue(MihomoCoreManager.isCoreSuspendedForTesting())

        // Duplicate suspend(true) is deduplicated
        assertFalse(
            MihomoCoreManager.suspendCoreInternal(
                suspend = true,
                initialized = true,
                nativeSuspend = { calls.add(it) },
            ),
        )
        assertEquals(listOf(true), calls)

        // Exception during resume leaves state unchanged and does not throw
        assertFalse(
            MihomoCoreManager.suspendCoreInternal(
                suspend = false,
                initialized = true,
                nativeSuspend = { throw RuntimeException("JNI error") },
            ),
        )
        assertTrue(MihomoCoreManager.isCoreSuspendedForTesting())

        // Valid resume transitions true -> false
        assertTrue(
            MihomoCoreManager.suspendCoreInternal(
                suspend = false,
                initialized = true,
                nativeSuspend = { calls.add(it) },
            ),
        )
        assertEquals(listOf(true, false), calls)
        assertFalse(MihomoCoreManager.isCoreSuspendedForTesting())
    }

    @Test
    fun syncGeoAssets_preservesExistingFileAndSkipsVersionWriteWhenCopyFails() {
        val homeDir = tempFolder.newFolder("geo_home")
        val geoipFile =
            File(homeDir, MihomoCoreManager.GEOIP_ASSET_NAME).apply {
                writeText("old-geoip-bytes")
            }
        val geositeFile =
            File(homeDir, MihomoCoreManager.GEOSITE_TARGET_NAME).apply {
                writeText("old-geosite-bytes")
            }
        val versionFile =
            File(homeDir, MihomoCoreManager.GEO_ASSETS_VERSION_FILE).apply {
                writeText("v1")
            }

        val ok =
            MihomoCoreManager.syncGeoAssets(homeDir, assetVersion = "v2") { assetName ->
                if (assetName == MihomoCoreManager.GEOSITE_ASSET_NAME) {
                    throw java.io.IOException("Simulated disk full")
                }
                "new-geoip-bytes".byteInputStream()
            }

        assertFalse("syncGeoAssets must return false when any asset copy fails", ok)
        assertEquals("new-geoip-bytes", geoipFile.readText())
        assertEquals("old-geosite-bytes", geositeFile.readText())
        assertEquals("v1", versionFile.readText())
    }

    @Test
    fun decodeScaledTraffic_decodesAllScaleTagsAndBoundaries() {
        assertEquals(0L, MihomoCoreManager.decodeScaledTraffic(0L))
        assertEquals(512L, MihomoCoreManager.decodeScaledTraffic(512L))
        assertEquals(3L * 1024L, MihomoCoreManager.decodeScaledTraffic((1L shl 30) or 300L))
        assertEquals(4L * 1024L * 1024L, MihomoCoreManager.decodeScaledTraffic((2L shl 30) or 400L))
        assertEquals(2L * 1024L * 1024L * 1024L, MihomoCoreManager.decodeScaledTraffic((3L shl 30) or 200L))
    }

    @Test
    fun initCoreInternal_isIdempotentCreatesDefaultConfigAndPropagatesCancellation() =
        runBlocking {
            val homeDir = tempFolder.newFolder("init_home")
            var initCalls = 0
            var tzCalls = 0
            var logSubscriberCalls = 0

            val ok1 =
                MihomoCoreManager.initCoreInternal(
                    homeDir = homeDir,
                    assetVersion = "1-canonical-geosite",
                    openAsset = { name -> "asset-$name".byteInputStream() },
                    nativeInit = { initCalls++ },
                    onSyncTimeZone = { tzCalls++ },
                    onSubscribeLogcat = { logSubscriberCalls++ },
                )
            assertTrue(ok1)
            assertTrue(MihomoCoreManager.isInitializedForTesting())
            assertTrue(File(homeDir, "config.yaml").exists())
            assertEquals(1, initCalls)
            assertEquals(1, tzCalls)
            assertEquals(1, logSubscriberCalls)

            // Second call is idempotent
            val ok2 =
                MihomoCoreManager.initCoreInternal(
                    homeDir = homeDir,
                    assetVersion = "1-canonical-geosite",
                    openAsset = { name -> "asset-$name".byteInputStream() },
                    nativeInit = { initCalls++ },
                    onSyncTimeZone = { tzCalls++ },
                    onSubscribeLogcat = { logSubscriberCalls++ },
                )
            assertTrue(ok2)
            assertEquals(1, initCalls)

            // Failure leaves isInitialized = false
            MihomoCoreManager.resetRuntimeStateForTesting()
            val failed =
                MihomoCoreManager.initCoreInternal(
                    homeDir = homeDir,
                    assetVersion = "1-canonical-geosite",
                    openAsset = { name -> "asset-$name".byteInputStream() },
                    nativeInit = { throw IllegalStateException("JNI init failed") },
                )
            assertFalse(failed)
            assertFalse(MihomoCoreManager.isInitializedForTesting())

            // CancellationException propagates
            var cancelled = false
            try {
                MihomoCoreManager.initCoreInternal(
                    homeDir = homeDir,
                    assetVersion = "1-canonical-geosite",
                    openAsset = { name -> "asset-$name".byteInputStream() },
                    nativeInit = { throw kotlinx.coroutines.CancellationException("cancelled") },
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }

    @Test
    fun applySettingsUpdateInternal_handlesUninitializedOverrideFailureHotPatchAndReloadFallbacks() =
        runBlocking {
            val settings = AppSettings(bypassLan = true)

            // Uninitialized returns false
            assertFalse(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings,
                    ensureCoreInitialized = { false },
                    writeOverride = { _, _ -> },
                    patchController = { true },
                    reloadFallbackConfig = { true },
                ),
            )

            // Override failure fails closed
            assertFalse(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings,
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> throw RuntimeException("override error") },
                    patchController = { true },
                    reloadFallbackConfig = { true },
                ),
            )

            // Load a profile so lastLoadedConfigPath & fingerprint are populated
            val homeDir = tempFolder.newFolder("apply_settings_home")
            val profileFile =
                tempFolder.newFile("p.yaml").apply {
                    writeText("proxies: []\nrules:\n  - MATCH,DIRECT\n")
                }
            assertTrue(
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = settings,
                    writeOverride = { _, _ -> },
                    startNativeLoad = { CompletableDeferred(Unit) },
                ),
            )

            // Hot-patch succeeds and bypassLan unchanged -> no reload needed, fingerprint updated
            var reloadCalls = 0
            assertTrue(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings.copy(allowLan = true),
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { true },
                    reloadFallbackConfig = {
                        reloadCalls++
                        true
                    },
                ),
            )
            assertEquals(0, reloadCalls)
            assertNotNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())

            // Hot-patch fails -> triggers fallback reload
            val reloadedPaths = mutableListOf<String>()
            assertTrue(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings,
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { false },
                    reloadFallbackConfig = { path ->
                        reloadedPaths.add(path)
                        reloadCalls++
                        true
                    },
                ),
            )
            assertEquals(1, reloadCalls)
            assertEquals(listOf(profileFile.path), reloadedPaths)

            // Hot-patch fails and fallback reload returns false -> returns false
            assertFalse(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings,
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { false },
                    reloadFallbackConfig = { false },
                ),
            )

            // When bypassLan changes during hot-patch, fingerprint is invalidated so next load reloads
            assertTrue(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = settings.copy(bypassLan = false),
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { true },
                    reloadFallbackConfig = { true },
                ),
            )
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
        }

    @Test
    fun copyAssetIfNeeded_rejectsZeroByteAssetAndHandlesOverwriteAndIoError() {
        val dir = tempFolder.newFolder("copy_asset_test")
        val target = File(dir, "GeoSite.dat")
        target.writeText("existing-content")

        // Skip when already exists and overwrite = false
        var opens = 0
        assertTrue(
            MihomoCoreManager.copyAssetIfNeeded(
                assetName = "geosite.dat",
                destFile = target,
                overwrite = false,
            ) {
                opens++
                "new".byteInputStream()
            },
        )
        assertEquals(0, opens)
        assertEquals("existing-content", target.readText())

        // Zero-byte asset returns false and preserves existing file
        assertFalse(
            MihomoCoreManager.copyAssetIfNeeded(
                assetName = "geosite.dat",
                destFile = target,
                overwrite = true,
            ) {
                ByteArray(0).inputStream()
            },
        )
        assertEquals("existing-content", target.readText())

        // IOException returns false and preserves existing file
        assertFalse(
            MihomoCoreManager.copyAssetIfNeeded(
                assetName = "geosite.dat",
                destFile = target,
                overwrite = true,
            ) {
                throw java.io.IOException("read failed")
            },
        )
        assertEquals("existing-content", target.readText())

        // Valid overwrite succeeds
        assertTrue(
            MihomoCoreManager.copyAssetIfNeeded(
                assetName = "geosite.dat",
                destFile = target,
                overwrite = true,
            ) {
                "updated-bytes".byteInputStream()
            },
        )
        assertEquals("updated-bytes", target.readText())
    }

    @Test
    fun loadConfigInternal_preservesExistingConfigAndReturnsFalseWhenRuntimeSanitizationFailsClosed() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_fail_closed")
            val targetFile = File(homeDir, "config.yaml")
            val existingSafeYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(existingSafeYaml)

            val aliases = List(51) { "*m" }.joinToString(", ")
            val maliciousProfile =
                tempFolder.newFile("alias_bomb.yaml").apply {
                    writeText(
                        """
                        {
                          proxies: [{ name: "test", type: ss, server: "1.1.1.1", port: 443, cipher: aes-128-gcm, password: "p" }],
                          x-anchor: &m { k: v },
                          x-pad: [$aliases],
                          hosts: { marker.example: "127.0.0.1" }
                        }
                        """.trimIndent(),
                    )
                }

            var nativeLoadCalls = 0
            val loaded =
                MihomoCoreManager.loadConfigInternal(
                    configFile = maliciousProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                )

            assertFalse("当运行时净化 fail-closed 失败时 loadConfigInternal 必须返回 false", loaded)
            assertEquals("fail-closed 拒绝后不得调用 nativeLoad", 0, nativeLoadCalls)
            assertEquals("既有安全 config.yaml 必须保持原样不被覆盖", existingSafeYaml, targetFile.readText())
            assertNotNull("lastLoadError 必须记录失败原因", MihomoCoreManager.lastLoadError)
            assertTrue(MihomoCoreManager.lastLoadError.orEmpty().contains("安全解析"))
        }

    @Test
    fun loadConfigInternal_usesDiskBackupToRestoreOnNativeLoadFailureAndCleansUpOnSuccess() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_disk_bak")
            val targetFile = File(homeDir, "config.yaml")
            val backupFile = File(homeDir, "config.yaml.bak")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val newProfile =
                tempFolder.newFile("new_profile.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-DiskBak
                            type: ss
                            server: 198.51.100.2
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            // Failure in nativeLoad must restore previous config.yaml from disk backup and clean up .bak
            val failedLoad =
                MihomoCoreManager.loadConfigInternal(
                    configFile = newProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = {
                        CompletableDeferred<Unit>().apply {
                            completeExceptionally(IllegalStateException("invalid config"))
                        }
                    },
                )
            assertFalse(failedLoad)
            assertEquals(previousYaml, targetFile.readText())
            assertFalse("config.yaml.bak 应在回滚后被清理", backupFile.exists())

            // Subsequent successful load must overwrite config.yaml and clean up .bak
            val okLoad =
                MihomoCoreManager.loadConfigInternal(
                    configFile = newProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = { CompletableDeferred(Unit) },
                )
            assertTrue(okLoad)
            assertTrue(targetFile.readText().contains("Node-DiskBak"))
            assertFalse("config.yaml.bak 应在加载成功后被清理", backupFile.exists())
        }

    @Test
    fun getCoreVersionInternal_dispatchesToIoCachesNonBlankSkipsFailureCachingAndPropagatesCancellation() =
        runBlocking {
            assertNull(MihomoCoreManager.getCachedCoreVersion())

            val executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "test-core-version-io")
                }
            val ioDispatcher = executor.asCoroutineDispatcher()
            try {
                // 1. 空白字符串返回回退值且不缓存
                val blankResult =
                    MihomoCoreManager.getCoreVersionInternal(
                        ioDispatcher = ioDispatcher,
                        nativeVersion = { "   " },
                    )
                assertEquals(MihomoCoreManager.FALLBACK_CORE_VERSION, blankResult)
                assertNull("空白版本号不得写入缓存", MihomoCoreManager.getCachedCoreVersion())

                // 2. 非取消异常返回回退值且不缓存
                val failedResult =
                    MihomoCoreManager.getCoreVersionInternal(
                        ioDispatcher = ioDispatcher,
                        nativeVersion = { throw UnsatisfiedLinkError("libclash not loaded") },
                    )
                assertEquals(MihomoCoreManager.FALLBACK_CORE_VERSION, failedResult)
                assertNull("失败回退值不得写入缓存", MihomoCoreManager.getCachedCoreVersion())

                // 3. CancellationException 必须向外传播且不缓存
                var cancelled = false
                try {
                    MihomoCoreManager.getCoreVersionInternal(
                        ioDispatcher = ioDispatcher,
                        nativeVersion = { throw CancellationException("cancelled") },
                    )
                } catch (_: CancellationException) {
                    cancelled = true
                }
                assertTrue("CancellationException 必须继续向上传播", cancelled)
                assertNull(MihomoCoreManager.getCachedCoreVersion())

                // 4. 冷缓存时切换到 ioDispatcher 执行并缓存结果，重复调用命中缓存
                val nativeCalls = AtomicInteger(0)
                val threadName = AtomicReference<String?>(null)
                val first =
                    MihomoCoreManager.getCoreVersionInternal(
                        ioDispatcher = ioDispatcher,
                        nativeVersion = {
                            nativeCalls.incrementAndGet()
                            threadName.set(Thread.currentThread().name)
                            "  Mihomo v1.19.0  "
                        },
                    )
                assertEquals("Mihomo v1.19.0", first)
                assertTrue(
                    "Expected execution on injected ioDispatcher thread, got ${threadName.get()}",
                    threadName.get().orEmpty().startsWith("test-core-version-io"),
                )
                assertEquals("Mihomo v1.19.0", MihomoCoreManager.getCachedCoreVersion())
                assertEquals("Mihomo v1.19.0", MihomoCoreManager.getCoreVersionAsync())
                assertEquals(1, nativeCalls.get())

                val second =
                    MihomoCoreManager.getCoreVersionInternal(
                        ioDispatcher = ioDispatcher,
                        nativeVersion = {
                            nativeCalls.incrementAndGet()
                            "should-not-be-called"
                        },
                    )
                assertEquals("Mihomo v1.19.0", second)
                assertEquals("缓存命中后不应再次调用 JNI", 1, nativeCalls.get())

                // 5. resetRuntimeStateForTesting 清空版本缓存，initCoreInternal 成功后预热缓存
                MihomoCoreManager.resetRuntimeStateForTesting()
                assertNull(MihomoCoreManager.getCachedCoreVersion())

                val homeDir = tempFolder.newFolder("warm_version_home")
                val initOk =
                    MihomoCoreManager.initCoreInternal(
                        homeDir = homeDir,
                        assetVersion = "1-canonical-geosite",
                        openAsset = { name -> "asset-$name".byteInputStream() },
                        nativeInit = { },
                        nativeVersion = { "Mihomo v1.19.1-warm" },
                    )
                assertTrue(initOk)
                assertEquals("Mihomo v1.19.1-warm", MihomoCoreManager.getCachedCoreVersion())
            } finally {
                ioDispatcher.close()
            }
        }

    @Test
    fun syncGeoAssets_returnsFalseWithoutThrowingWhenHomeDirIsOccupiedByRegularFile() {
        val occupiedFile = tempFolder.newFile("not_a_directory")
        val ok =
            MihomoCoreManager.syncGeoAssets(
                homeDir = occupiedFile,
                assetVersion = "v1",
                openAsset = { "bytes".byteInputStream() },
            )
        assertFalse("当 homeDir 被普通文件占用时 syncGeoAssets 必须返回 false 而非抛出异常", ok)
    }

    @Test
    fun initCoreInternal_handlesUnusableHomeDirAndGeoSyncFailureWithoutEscapingIoException() =
        runBlocking {
            // 1. homeDir 被普通文件占用 -> 捕获 IOException，记录 lastLoadError，isInitialized 保持 false，不遗留 .tmp
            val occupiedFile = tempFolder.newFile("occupied_home_file")
            var nativeInitCalls = 0
            val failed =
                MihomoCoreManager.initCoreInternal(
                    homeDir = occupiedFile,
                    assetVersion = "1-test",
                    openAsset = { "bytes".byteInputStream() },
                    nativeInit = { nativeInitCalls++ },
                )
            assertFalse(failed)
            assertFalse(MihomoCoreManager.isInitializedForTesting())
            assertEquals(0, nativeInitCalls)
            assertTrue(MihomoCoreManager.lastLoadError.orEmpty().contains("内核主目录不可用"))

            // 2. syncGeoAssets 返回 false 时仅记录告警并继续完成内核初始化
            val homeDir = tempFolder.newFolder("geo_fail_init_home")
            val okWithGeoFail =
                MihomoCoreManager.initCoreInternal(
                    homeDir = homeDir,
                    assetVersion = "1-test",
                    openAsset = { throw java.io.IOException("simulated asset read failure") },
                    nativeInit = { nativeInitCalls++ },
                )
            assertTrue(okWithGeoFail)
            assertTrue(MihomoCoreManager.isInitializedForTesting())
            assertEquals(1, nativeInitCalls)
            assertTrue(File(homeDir, "config.yaml").exists())
        }

    @Test
    fun loadConfigWithDeps_catchesInitAndSettingsExceptionsAndPropagatesCancellation() =
        runBlocking {
            val homeDir = tempFolder.newFolder("load_deps_home")
            val profileFile =
                tempFolder.newFile("valid_profile.yaml").apply {
                    writeText("proxies: []\nrules:\n  - MATCH,DIRECT\n")
                }

            // 1. ensureInitCore 抛出非取消异常 -> 返回 false 并记录 lastLoadError
            val initThrowResult =
                MihomoCoreManager.loadConfigWithDeps(
                    configFile = profileFile,
                    homeDir = homeDir,
                    ensureInitCore = { throw java.io.IOException("disk full on initCore") },
                    isCoreInitialized = { true },
                    readSettingsSnapshot = { AppSettings() },
                    loadInternal = { _, _, _, _ -> true },
                )
            assertFalse(initThrowResult)
            assertEquals("disk full on initCore", MihomoCoreManager.lastLoadError)

            // 2. readSettingsSnapshot 抛出非取消异常 -> 返回 false 并记录 lastLoadError
            val settingsThrowResult =
                MihomoCoreManager.loadConfigWithDeps(
                    configFile = profileFile,
                    homeDir = homeDir,
                    ensureInitCore = { true },
                    isCoreInitialized = { true },
                    readSettingsSnapshot = { throw IllegalStateException("datastore unavailable") },
                    loadInternal = { _, _, _, _ -> true },
                )
            assertFalse(settingsThrowResult)
            assertEquals("datastore unavailable", MihomoCoreManager.lastLoadError)

            // 3. CancellationException 必须原样透传
            var cancelled = false
            try {
                MihomoCoreManager.loadConfigWithDeps(
                    configFile = profileFile,
                    homeDir = homeDir,
                    ensureInitCore = { true },
                    isCoreInitialized = { true },
                    readSettingsSnapshot = { throw CancellationException("cancelled during settings read") },
                    loadInternal = { _, _, _, _ -> true },
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("CancellationException 必须向上传播", cancelled)
        }

    @Test
    fun loadConfigInternal_timeoutDefersRollbackUntilLateCompletionAndReconcilesCore() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_late_timeout")
            val targetFile = File(homeDir, "config.yaml")
            val backupFile = File(homeDir, "config.yaml.bak")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val newProfile =
                tempFolder.newFile("slow_profile.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Slow
                            type: ss
                            server: 198.51.100.10
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            val firstDeferred = CompletableDeferred<Unit>()
            val recoveryStarted = CompletableDeferred<Unit>()
            val recoveryDeferred = CompletableDeferred<Unit>()
            val nativeLoadCalls = AtomicInteger(0)

            val timedOut =
                MihomoCoreManager.loadConfigInternal(
                    configFile = newProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = {
                        when (nativeLoadCalls.incrementAndGet()) {
                            1 -> {
                                firstDeferred
                            }

                            else -> {
                                recoveryStarted.complete(Unit)
                                recoveryDeferred
                            }
                        }
                    },
                    loadTimeoutMs = 40L,
                    drainTimeoutMs = 200L,
                    cleanupDispatcher = Dispatchers.IO,
                )

            assertFalse("超时后 loadConfigInternal 应返回 false", timedOut)
            assertNull("超时后指纹必须清空", MihomoCoreManager.getLastLoadedFingerprintForTesting())
            assertTrue("在途原生加载未结束前不得提前回滚覆写 config.yaml", targetFile.readText().contains("Node-Slow"))
            assertTrue("在途原生加载未结束前备份文件必须保留", backupFile.exists())

            // 模拟被放弃的原生加载迟到正常完成：应自动恢复磁盘备份并发起一次非递归恢复加载
            firstDeferred.complete(Unit)
            recoveryStarted.await()
            assertEquals("迟到完成后应恢复旧版 config.yaml", previousYaml, targetFile.readText())
            assertFalse("迟到恢复后应清理 config.yaml.bak", backupFile.exists())
            assertEquals("迟到完成后应触发一次恢复加载重新对齐内核", 2, nativeLoadCalls.get())

            // 恢复加载完成后不得触发递归恢复加载，且指纹保持为空
            recoveryDeferred.complete(Unit)
            delay(50)
            assertEquals("恢复加载完成后不得递归触发新的原生加载", 2, nativeLoadCalls.get())
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
        }

    @Test
    fun loadConfigInternal_cancellationSerializesSubsequentLoadWithoutOverlappingNativeCalls() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_cancel_drain")
            val targetFile = File(homeDir, "config.yaml")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val profileA =
                tempFolder.newFile("profile_a.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-A-Cancel
                            type: ss
                            server: 198.51.100.11
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }
            val profileB =
                tempFolder.newFile("profile_b.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-B-Next
                            type: ss
                            server: 198.51.100.12
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            val firstStarted = CompletableDeferred<Unit>()
            val firstDeferred = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val activeNativeLoads = AtomicInteger(0)
            val maxConcurrentNativeLoads = AtomicInteger(0)
            val totalNativeCalls = AtomicInteger(0)

            val jobA =
                launch(Dispatchers.IO) {
                    MihomoCoreManager.loadConfigInternal(
                        configFile = profileA,
                        homeDir = homeDir,
                        settings = AppSettings(),
                        writeOverride = { _, _ -> },
                        startNativeLoad = {
                            totalNativeCalls.incrementAndGet()
                            val concurrent = activeNativeLoads.incrementAndGet()
                            maxConcurrentNativeLoads.accumulateAndGet(concurrent, ::maxOf)
                            firstStarted.complete(Unit)
                            firstDeferred.invokeOnCompletion { activeNativeLoads.decrementAndGet() }
                            firstDeferred
                        },
                        loadTimeoutMs = 5_000L,
                        drainTimeoutMs = 1_000L,
                    )
                }

            firstStarted.await()
            jobA.cancel()
            jobA.join()
            // 取消后在途任务仍未完成，不得提前覆写磁盘
            assertTrue(targetFile.readText().contains("Node-A-Cancel"))

            // 立即发起新的 loadConfig(profileB)，必须串行等待 firstDeferred 结束而不重叠调用 startNativeLoad
            val jobB =
                async(Dispatchers.IO) {
                    MihomoCoreManager.loadConfigInternal(
                        configFile = profileB,
                        homeDir = homeDir,
                        settings = AppSettings(),
                        writeOverride = { _, _ -> },
                        startNativeLoad = {
                            totalNativeCalls.incrementAndGet()
                            val concurrent = activeNativeLoads.incrementAndGet()
                            maxConcurrentNativeLoads.accumulateAndGet(concurrent, ::maxOf)
                            secondStarted.complete(Unit)
                            CompletableDeferred(Unit).also {
                                activeNativeLoads.decrementAndGet()
                            }
                        },
                        loadTimeoutMs = 5_000L,
                        drainTimeoutMs = 1_000L,
                    )
                }

            delay(50)
            assertFalse("旧原生加载未结束前不得发起新 startNativeLoad", secondStarted.isCompleted)
            assertEquals(1, totalNativeCalls.get())

            // 释放旧原生加载后，新加载应立即接管并成功提交 profileB（不触发多余恢复加载）
            firstDeferred.complete(Unit)
            assertTrue("排空后新配置加载必须成功", jobB.await())
            assertEquals("原生加载最大并发度必须严格为 1", 1, maxConcurrentNativeLoads.get())
            assertEquals("被新加载接管时应恰好执行 2 次 startNativeLoad", 2, totalNativeCalls.get())
            assertTrue(targetFile.readText().contains("Node-B-Next"))
        }

    @Test
    fun stuckNativeLoad_causesSubsequentLoadAndSettingsUpdateToFailFastWithoutMutatingDiskOrOverride() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_stuck_drain")
            val targetFile = File(homeDir, "config.yaml")
            val backupFile = File(homeDir, "config.yaml.bak")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val profileA =
                tempFolder.newFile("stuck_a.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Stuck-A
                            type: ss
                            server: 198.51.100.21
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }
            val profileB =
                tempFolder.newFile("stuck_b.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Stuck-B
                            type: ss
                            server: 198.51.100.22
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            val stuckDeferred = CompletableDeferred<Unit>()
            val overrideWrites = AtomicInteger(0)
            val nativeLoadCalls = AtomicInteger(0)

            val firstResult =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileA,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> overrideWrites.incrementAndGet() },
                    startNativeLoad = {
                        nativeLoadCalls.incrementAndGet()
                        stuckDeferred
                    },
                    loadTimeoutMs = 30L,
                    drainTimeoutMs = 40L,
                )
            assertFalse(firstResult)
            val yamlAfterFirst = targetFile.readText()
            assertEquals(1, overrideWrites.get())
            assertEquals(1, nativeLoadCalls.get())

            // 1. 后续 loadConfig 在 drainTimeoutMs 内快速失败，且不得修改磁盘配置或 override slot 1
            val secondResult =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileB,
                    homeDir = homeDir,
                    settings = AppSettings(allowLan = true),
                    writeOverride = { _, _ -> overrideWrites.incrementAndGet() },
                    startNativeLoad = {
                        nativeLoadCalls.incrementAndGet()
                        CompletableDeferred(Unit)
                    },
                    loadTimeoutMs = 500L,
                    drainTimeoutMs = 40L,
                )
            assertFalse("原生挂起时后续 loadConfig 必须快速失败", secondResult)
            assertEquals("排空超时时不得覆写磁盘 config.yaml", yamlAfterFirst, targetFile.readText())
            assertTrue("排空超时时必须保留现有磁盘备份", backupFile.exists())
            assertEquals("排空超时时不得写入 override slot 1", 1, overrideWrites.get())
            assertEquals("排空超时时不得发起新 startNativeLoad", 1, nativeLoadCalls.get())
            assertNotNull(MihomoCoreManager.lastLoadError)

            // 2. 后续 applySettingsUpdate 在 drainTimeoutMs 内快速失败，且不得写入 override slot 1
            var patchCalls = 0
            val settingsResult =
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = AppSettings(allowLan = true),
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> overrideWrites.incrementAndGet() },
                    patchController = {
                        patchCalls++
                        true
                    },
                    reloadFallbackConfig = { true },
                    drainTimeoutMs = 40L,
                )
            assertFalse("原生挂起时 applySettingsUpdate 必须快速失败", settingsResult)
            assertEquals("排空超时时 applySettingsUpdate 不得写入 override slot 1", 1, overrideWrites.get())
            assertEquals(0, patchCalls)
            assertNotNull(MihomoCoreManager.lastLoadError)
        }

    @Test
    fun finalizeInFlightLoadLocked_detectsFailedDeferredEvenWhenCompletionCauseUnset() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_race_cause_null")
            val targetFile = File(homeDir, "config.yaml")
            val backupFile = File(homeDir, "config.yaml.bak")
            val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            targetFile.writeText(previousYaml)

            val brokenProfile =
                tempFolder.newFile("broken_race.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Broken
                            type: ss
                            server: 198.51.100.31
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }
            val nextProfile =
                tempFolder.newFile("next_race.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Next
                            type: ss
                            server: 198.51.100.32
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            // 1. 直接验证 resolveDeferredCompletionError 在 completionCause 尚未写入时也能从已异常完成的 deferred 提取权威异常
            val failedDeferred = CompletableDeferred<Unit>()
            failedDeferred.completeExceptionally(IllegalStateException("native parse boom"))
            val resolvedError = MihomoCoreManager.resolveDeferredCompletionError(failedDeferred)
            assertTrue(resolvedError is IllegalStateException)
            assertEquals("native parse boom", resolvedError?.message)
            assertNull(MihomoCoreManager.resolveDeferredCompletionError(CompletableDeferred(Unit)))
            assertNull(MihomoCoreManager.resolveDeferredCompletionError(CompletableDeferred()))

            // 2. 模拟超时后在途原生加载异常完成，随后被新加载排空收尾：必须识别异常并顺利切换到 nextProfile
            val inFlightDeferred = CompletableDeferred<Unit>()
            val timedOut =
                MihomoCoreManager.loadConfigInternal(
                    configFile = brokenProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = { inFlightDeferred },
                    loadTimeoutMs = 30L,
                    drainTimeoutMs = 200L,
                )
            assertFalse(timedOut)
            assertTrue(backupFile.exists())

            inFlightDeferred.completeExceptionally(IllegalStateException("native parse boom"))

            val nextOk =
                MihomoCoreManager.loadConfigInternal(
                    configFile = nextProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = { CompletableDeferred(Unit) },
                    loadTimeoutMs = 1_000L,
                    drainTimeoutMs = 200L,
                )
            assertTrue(nextOk)
            assertTrue(targetFile.readText().contains("Node-Next"))
            assertFalse(backupFile.exists())

            // 3. 验证未放弃场景下异常完成的 deferred 收尾时必须恢复备份、记录错误且拒绝提交指纹
            MihomoCoreManager.resetRuntimeStateForTesting()
            targetFile.writeText(previousYaml)
            val immediateFail = CompletableDeferred<Unit>()
            immediateFail.completeExceptionally(IllegalStateException("immediate parse fail"))
            val directDrainOk =
                MihomoCoreManager.loadConfigInternal(
                    configFile = brokenProfile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = { immediateFail },
                    loadTimeoutMs = 500L,
                    drainTimeoutMs = 200L,
                )
            assertFalse("异常完成的 deferred 绝不可误判为成功", directDrainOk)
            assertNull("异常完成不得提交配置指纹", MihomoCoreManager.getLastLoadedFingerprintForTesting())
            assertEquals("异常完成必须回滚恢复旧 config.yaml", previousYaml, targetFile.readText())
            assertFalse("回滚完成后应清理 .bak", backupFile.exists())
            assertEquals("immediate parse fail", MihomoCoreManager.lastLoadError)
        }

    @Test
    fun loadConfigInternal_timeoutAndCancelDoNotOverwriteAlreadyFinalizedState() =
        runBlocking {
            val homeDir = tempFolder.newFolder("clash_home_finalized_boundary")
            val profile =
                tempFolder.newFile("boundary.yaml").apply {
                    writeText(
                        """
                        proxies:
                          - name: Node-Boundary
                            type: ss
                            server: 198.51.100.41
                            port: 8388
                            cipher: aes-128-gcm
                            password: pwd
                        rules:
                          - MATCH,DIRECT
                        """.trimIndent(),
                    )
                }

            // 1. 已完成的 deferred 配合 Unconfined cleanupDispatcher 与 0ms 超时边界：
            // 后台收尾先提交指纹，超时分支看到 handle.finalized == true 必须返回 true 且保留指纹
            val alreadyCompleted = CompletableDeferred(Unit)
            val boundaryResult =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profile,
                    homeDir = homeDir,
                    settings = AppSettings(),
                    writeOverride = { _, _ -> },
                    startNativeLoad = { alreadyCompleted },
                    loadTimeoutMs = 0L,
                    drainTimeoutMs = 200L,
                    cleanupDispatcher = Dispatchers.Unconfined,
                )
            assertTrue("已在超时边界前完成收尾时应返回 true", boundaryResult)
            val committedFingerprint = MihomoCoreManager.getLastLoadedFingerprintForTesting()
            assertNotNull("已提交指纹不得被超时分支清空", committedFingerprint)
            assertNull("已成功收尾不得被超时错误文案覆盖", MihomoCoreManager.lastLoadError)

            // 2. 取消发生在收尾完成后：CancellationException 必须传播且不得清空已提交指纹
            MihomoCoreManager.resetRuntimeStateForTesting()
            val deferredForCancel = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val job =
                launch(Dispatchers.Default) {
                    MihomoCoreManager.loadConfigInternal(
                        configFile = profile,
                        homeDir = homeDir,
                        settings = AppSettings(),
                        writeOverride = { _, _ -> },
                        startNativeLoad = {
                            started.complete(Unit)
                            deferredForCancel
                        },
                        loadTimeoutMs = 5_000L,
                        drainTimeoutMs = 200L,
                        cleanupDispatcher = Dispatchers.Unconfined,
                    )
                }
            started.await()
            // 先正常完成并立即经 Unconfined 完成收尾，再取消外层协程
            deferredForCancel.complete(Unit)
            job.cancel()
            job.join()
            assertNotNull("收尾完成后的取消不得清空已提交指纹", MihomoCoreManager.getLastLoadedFingerprintForTesting())
        }

    @Test
    fun applySettingsUpdateInternal_invalidatesFingerprintOnIpv6ChangeAndUsesFallbackConfigPathOnce() =
        runBlocking {
            val homeDir = tempFolder.newFolder("apply_settings_ipv6_home")
            val profileFile =
                tempFolder.newFile("ipv6_profile.yaml").apply {
                    writeText("proxies: []\nrules:\n  - MATCH,DIRECT\n")
                }
            val baseSettings = AppSettings(bypassLan = true, ipv6Enabled = false)
            var nativeLoadCalls = 0
            assertTrue(
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = baseSettings,
                    writeOverride = { _, _ -> },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                ),
            )
            assertEquals(1, nativeLoadCalls)
            assertFalse(MihomoCoreManager.getLastLoadedFingerprintForTesting()!!.ipv6Enabled)

            // ipv6Enabled 变更时热更新返回 true，但必须主动置空指纹以便重连 VPN 触发原生重载
            val ipv6Settings = baseSettings.copy(ipv6Enabled = true)
            assertTrue(
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = ipv6Settings,
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { true },
                    reloadFallbackConfig = { true },
                ),
            )
            assertNull("ipv6Enabled 变更后必须失效 lastLoadedFingerprint", MihomoCoreManager.getLastLoadedFingerprintForTesting())

            // 随后以 forceReload = false 模拟重连 VPN，必须触发 startNativeLoad
            assertTrue(
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = ipv6Settings,
                    forceReload = false,
                    writeOverride = { _, _ -> },
                    startNativeLoad = {
                        nativeLoadCalls++
                        CompletableDeferred(Unit)
                    },
                ),
            )
            assertEquals("重连 VPN 时必须重新触发原生加载以生效 dns.ipv6", 2, nativeLoadCalls)
            assertTrue(MihomoCoreManager.getLastLoadedFingerprintForTesting()!!.ipv6Enabled)

            // 当 lastLoadedConfigPath 为空但传入 fallbackConfigPath 时，热更新失败应回退重载一次
            MihomoCoreManager.resetRuntimeStateForTesting()
            val fallbackPaths = mutableListOf<String>()
            val fallbackOk =
                MihomoCoreManager.applySettingsUpdateInternal(
                    settings = ipv6Settings,
                    ensureCoreInitialized = { true },
                    writeOverride = { _, _ -> },
                    patchController = { false },
                    reloadFallbackConfig = { path ->
                        fallbackPaths.add(path)
                        true
                    },
                    fallbackConfigPath = profileFile.path,
                )
            assertTrue(fallbackOk)
            assertEquals(listOf(profileFile.path), fallbackPaths)
        }

    @Test
    fun initCoreInternal_geoAssetsSyncDoesNotBlockCoreMutex() =
        runBlocking {
            val homeDir = tempFolder.newFolder("geo_non_blocking_home")
            val geoStarted = CountDownLatch(1)
            val releaseGeo = CountDownLatch(1)

            val initJob =
                async(Dispatchers.IO) {
                    MihomoCoreManager.initCoreInternal(
                        homeDir = homeDir,
                        assetVersion = "v-non-block",
                        openAsset = { name ->
                            geoStarted.countDown()
                            assertTrue(releaseGeo.await(5, TimeUnit.SECONDS))
                            "data-$name".byteInputStream()
                        },
                        nativeInit = {},
                    )
                }

            assertTrue("initCoreInternal 应进入 Geo 资源同步阶段", geoStarted.await(5, TimeUnit.SECONDS))

            // 在 Geo 资源同步持 geoAssetsMutex 期间，竞争 coreMutex 的 applySettingsUpdateInternal 不得被阻塞
            val overrideWritten = CompletableDeferred<Boolean>()
            val settingsJob =
                launch(Dispatchers.IO) {
                    val ok =
                        MihomoCoreManager.applySettingsUpdateInternal(
                            settings = AppSettings(allowLan = true),
                            ensureCoreInitialized = { true },
                            writeOverride = { _, _ -> },
                            patchController = { true },
                            reloadFallbackConfig = { true },
                        )
                    overrideWritten.complete(ok)
                }

            val settingsOk =
                kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    overrideWritten.await()
                }
            assertEquals("Geo 同步期间 coreMutex 不应被阻塞", true, settingsOk)
            settingsJob.join()

            releaseGeo.countDown()
            assertTrue(initJob.await())
        }
}
