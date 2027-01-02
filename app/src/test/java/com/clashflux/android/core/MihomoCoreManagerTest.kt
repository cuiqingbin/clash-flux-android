package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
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
import java.util.concurrent.Executors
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
                    },
                )

            assertFalse("loadConfig must fail closed when override write fails", loaded)
            assertEquals("Bridge.nativeLoad must NOT be called when override fails", 0, nativeLoadCalls)
            assertEquals(previousYaml, targetFile.readText())
            assertNotNull(MihomoCoreManager.lastLoadError)
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
        }

    @Test
    fun loadConfigInternal_skipsRedundantReloadOnUnchangedFingerprintAndReloadsOnChanges() =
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
                    },
                )
            assertTrue(afterDeleteTarget)
            assertEquals(4, nativeLoadCalls)

            // Timeout clears fingerprint so subsequent load retries
            val timedOut =
                MihomoCoreManager.loadConfigInternal(
                    configFile = profileFile,
                    homeDir = homeDir,
                    settings = changedSettings,
                    forceReload = true,
                    writeOverride = { _, _ -> overrideCalls++ },
                    nativeLoad = { false },
                )
            assertFalse(timedOut)
            assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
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
                    nativeLoad = { true },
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
                    nativeLoad = {
                        nativeLoadCalls++
                        true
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
                    nativeLoad = { false },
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
                    nativeLoad = { true },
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
                assertEquals("Mihomo v1.19.0", MihomoCoreManager.getCoreVersion())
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
}
