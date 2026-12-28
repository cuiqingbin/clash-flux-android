package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
import java.io.File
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
        val ok = MihomoCoreManager.applySessionOverrideLocked(settings) { _, _ ->
            throw IllegalStateException("simulated JNI override failure")
        }
        assertFalse("applySessionOverrideLocked must fail closed on Throwable", ok)
    }

    @Test
    fun loadConfigInternal_failsClosedRestoresPreviousYamlAndSkipsNativeLoadOnOverrideFailure() = runBlocking {
        val homeDir = tempFolder.newFolder("clash_home")
        val targetFile = File(homeDir, "config.yaml")
        val previousYaml = "port: 7890\nallow-lan: false\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
        targetFile.writeText(previousYaml)

        val profileFile = tempFolder.newFile("untrusted.yaml").apply {
            writeText(
                """
                external-controller: "0.0.0.0:9090"
                secret: "marker-untrusted-secret"
                allow-lan: true
                proxies: []
                rules:
                  - MATCH,DIRECT
                """.trimIndent()
            )
        }

        var nativeLoadCalls = 0
        val loaded = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = AppSettings(allowLan = false),
            writeOverride = { _, _ -> throw RuntimeException("override write error") },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )

        assertFalse("loadConfig must fail closed when override write fails", loaded)
        assertEquals("Bridge.nativeLoad must NOT be called when override fails", 0, nativeLoadCalls)
        assertEquals(previousYaml, targetFile.readText())
        assertNotNull(MihomoCoreManager.lastLoadError)
        assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
    }

    @Test
    fun loadConfigInternal_skipsRedundantReloadOnUnchangedFingerprintAndReloadsOnChanges() = runBlocking {
        val homeDir = tempFolder.newFolder("clash_home_fp")
        val profileFile = tempFolder.newFile("profile.yaml").apply {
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
                """.trimIndent()
            )
        }

        val settings = AppSettings(bypassLan = true, mixedPort = 7892, httpPort = 7890, socksPort = 7891)
        var nativeLoadCalls = 0
        var overrideCalls = 0

        val first = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = settings,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )
        assertTrue(first)
        assertEquals(1, nativeLoadCalls)
        assertEquals(1, overrideCalls)

        // Second call with identical file and settings must skip prepareRuntimeYaml & nativeLoad
        ClashConfigEditor.resetParseCountersForTesting()
        val second = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = settings,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )
        assertTrue(second)
        assertEquals("Unchanged fingerprint must skip nativeLoad", 1, nativeLoadCalls)
        assertEquals(1, overrideCalls)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(0, ClashConfigEditor.rulesParseCount.get())

        // forceReload = true must reload even when fingerprint matches
        val forced = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = settings,
            forceReload = true,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )
        assertTrue(forced)
        assertEquals(2, nativeLoadCalls)

        // Changing runtime settings (e.g. proxyMode or bypassLan) must invalidate fingerprint and reload
        val changedSettings = settings.copy(proxyMode = ProxyMode.Global)
        val afterSettingChange = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = changedSettings,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )
        assertTrue(afterSettingChange)
        assertEquals(3, nativeLoadCalls)

        // Deleting target config.yaml must force reload
        assertTrue(File(homeDir, "config.yaml").delete())
        val afterDeleteTarget = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = changedSettings,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = {
                nativeLoadCalls++
                true
            }
        )
        assertTrue(afterDeleteTarget)
        assertEquals(4, nativeLoadCalls)

        // Timeout clears fingerprint so subsequent load retries
        val timedOut = MihomoCoreManager.loadConfigInternal(
            configFile = profileFile,
            homeDir = homeDir,
            settings = changedSettings,
            forceReload = true,
            writeOverride = { _, _ -> overrideCalls++ },
            nativeLoad = { false }
        )
        assertFalse(timedOut)
        assertNull(MihomoCoreManager.getLastLoadedFingerprintForTesting())
    }
}
