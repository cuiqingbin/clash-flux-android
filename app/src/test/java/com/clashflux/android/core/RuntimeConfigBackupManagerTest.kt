package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [RuntimeConfigBackupManager] 的独立纯 JVM 单元测试，使用 [TemporaryFolder] 覆盖配置指纹、
 * 运行时暂存、备份创建、清理、恢复及默认配置生成的所有关键与异常分支。
 */
class RuntimeConfigBackupManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeRuntimeSettingsHash_changesOnlyForRuntimeRelevantFields() {
        val base = AppSettings()

        // 非运行时配置字段变化不应影响哈希
        val uiOnlyChanged =
            base.copy(
                themeMode = ThemeMode.DARK,
                dynamicColor = true,
                startOnBoot = true,
                autoUpdateProfiles = true,
            )
        assertEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(uiOnlyChanged),
        )

        // 运行时相关字段任一变化都应产生不同哈希
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(bypassLan = !base.bypassLan)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(mixedPort = base.mixedPort + 1)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(httpPort = base.httpPort + 1)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(socksPort = base.socksPort + 1)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(proxyMode = ProxyMode.Global)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(allowLan = !base.allowLan)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(ipv6Enabled = !base.ipv6Enabled)),
        )
        assertNotEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base),
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(base.copy(logLevel = "debug")),
        )
    }

    @Test
    fun buildConfigFingerprint_capturesCanonicalPathMetadataAndSettingsHash() {
        val configFile = tempFolder.newFile("profile.yaml")
        configFile.writeText("mode: rule\nproxies: []\n")
        val settings = AppSettings(bypassLan = false, mixedPort = 17892, logLevel = "warning")

        val fingerprint = RuntimeConfigBackupManager.buildConfigFingerprint(configFile, settings)

        assertEquals(configFile.canonicalPath, fingerprint.canonicalPath)
        assertEquals(configFile.length(), fingerprint.fileLength)
        assertEquals(configFile.lastModified(), fingerprint.lastModified)
        assertEquals(
            RuntimeConfigBackupManager.computeRuntimeSettingsHash(settings),
            fingerprint.runtimeSettingsHash,
        )
        assertFalse(fingerprint.bypassLan)
        assertFalse(fingerprint.ipv6Enabled)

        val ipv6Fingerprint = RuntimeConfigBackupManager.buildConfigFingerprint(configFile, settings.copy(ipv6Enabled = true))
        assertTrue(ipv6Fingerprint.ipv6Enabled)
    }

    @Test
    fun prepareAndStageRuntimeConfig_writesPreparedYamlOnSuccess() {
        val configFile = tempFolder.newFile("source.yaml")
        configFile.writeText(
            """
            mode: rule
            external-controller: 0.0.0.0:9090
            proxies: []
            rules:
              - MATCH,DIRECT
            """.trimIndent(),
        )
        val targetFile = File(tempFolder.root, "config.yaml")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("old-backup")
        val settings = AppSettings(bypassLan = true, mixedPort = 17892, httpPort = 17890, socksPort = 17891)

        val error =
            RuntimeConfigBackupManager.prepareAndStageRuntimeConfig(
                configFile = configFile,
                targetFile = targetFile,
                backupFile = backupFile,
                settings = settings,
            )

        assertNull(error)
        assertTrue(targetFile.exists())
        val staged = targetFile.readText()
        assertTrue(staged.contains("mixed-port: 17892"))
        assertTrue(staged.contains("port: 17890"))
        assertTrue(staged.contains("socks-port: 17891"))
        assertFalse(staged.contains("external-controller"))
        // 成功暂存时应保留备份文件，待核心启动成功后再由调用方清理
        assertTrue(backupFile.exists())
    }

    @Test
    fun prepareAndStageRuntimeConfig_returnsErrorAndCleansBackupWhenYamlIsBlank() {
        val configFile = tempFolder.newFile("blank.yaml")
        configFile.writeText("   \n\t\n  ")
        val targetFile = File(tempFolder.root, "config.yaml")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("previous-config")

        val error =
            RuntimeConfigBackupManager.prepareAndStageRuntimeConfig(
                configFile = configFile,
                targetFile = targetFile,
                backupFile = backupFile,
                settings = AppSettings(),
            )

        assertEquals("生成的运行时配置为空", error)
        assertFalse(backupFile.exists())
        assertFalse(targetFile.exists())
    }

    @Test
    fun prepareAndStageRuntimeConfig_catchesExceptionAndCleansBackup() {
        val missingConfigFile = File(tempFolder.root, "does-not-exist.yaml")
        val targetFile = File(tempFolder.root, "config.yaml")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("previous-config")

        val error =
            RuntimeConfigBackupManager.prepareAndStageRuntimeConfig(
                configFile = missingConfigFile,
                targetFile = targetFile,
                backupFile = backupFile,
                settings = AppSettings(),
            )

        assertNotNull(error)
        assertTrue(error!!.isNotBlank())
        assertFalse(backupFile.exists())
        assertFalse(targetFile.exists())
    }

    @Test
    fun prepareAndStageRuntimeConfig_cleansBackupAndRethrowsCancellationException() {
        val targetFile = File(tempFolder.root, "config.yaml")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("previous-config")
        val cancellingFile =
            object : File(tempFolder.root, "cancel.yaml") {
                override fun getPath(): String = throw CancellationException("simulated cancel")
            }

        try {
            RuntimeConfigBackupManager.prepareAndStageRuntimeConfig(
                configFile = cancellingFile,
                targetFile = targetFile,
                backupFile = backupFile,
                settings = AppSettings(),
            )
            fail("预期应重新抛出 CancellationException")
        } catch (expected: CancellationException) {
            assertEquals("simulated cancel", expected.message)
        }

        assertFalse(backupFile.exists())
        assertFalse(targetFile.exists())
    }

    @Test
    fun createRuntimeBackupFile_handlesMissingEmptyAndValidSourceFiles() {
        val missingTarget = File(tempFolder.root, "missing.yaml")
        val staleBackup = tempFolder.newFile("stale.bak")
        staleBackup.writeText("stale")

        assertFalse(RuntimeConfigBackupManager.createRuntimeBackupFile(missingTarget, staleBackup))
        assertFalse(staleBackup.exists())

        val emptyTarget = tempFolder.newFile("empty.yaml")
        val staleBackupForEmpty = tempFolder.newFile("stale2.bak")
        staleBackupForEmpty.writeText("stale2")

        assertFalse(RuntimeConfigBackupManager.createRuntimeBackupFile(emptyTarget, staleBackupForEmpty))
        assertFalse(staleBackupForEmpty.exists())

        val validTarget = tempFolder.newFile("valid.yaml")
        validTarget.writeText("mode: rule\n")
        val validBackup = File(tempFolder.root, "valid.bak")

        assertTrue(RuntimeConfigBackupManager.createRuntimeBackupFile(validTarget, validBackup))
        assertTrue(validBackup.exists())
        assertEquals("mode: rule\n", validBackup.readText())
    }

    @Test
    fun cleanupRuntimeBackupFile_deletesExistingAndIsIdempotentWhenMissing() {
        val backupFile = tempFolder.newFile("cleanup.bak")
        backupFile.writeText("backup")

        RuntimeConfigBackupManager.cleanupRuntimeBackupFile(backupFile)
        assertFalse(backupFile.exists())

        // 对不存在的文件再次调用应幂等且无异常
        RuntimeConfigBackupManager.cleanupRuntimeBackupFile(backupFile)
        assertFalse(backupFile.exists())
    }

    @Test
    fun restorePreviousConfig_handlesNoBackupMissingBackupAndEmptyBackup() {
        val targetFile = tempFolder.newFile("config.yaml")
        targetFile.writeText("current-content")

        // hasBackup = false：不覆盖目标，但清理备份文件
        val ignoredBackup = tempFolder.newFile("ignored.bak")
        ignoredBackup.writeText("old-content")
        RuntimeConfigBackupManager.restorePreviousConfig(targetFile, ignoredBackup, hasBackup = false)
        assertEquals("current-content", targetFile.readText())
        assertFalse(ignoredBackup.exists())

        // 备份文件缺失：不覆盖目标且无异常
        val missingBackup = File(tempFolder.root, "missing.bak")
        RuntimeConfigBackupManager.restorePreviousConfig(targetFile, missingBackup, hasBackup = true)
        assertEquals("current-content", targetFile.readText())

        // 备份文件为空：不覆盖目标并清理空备份
        val emptyBackup = tempFolder.newFile("empty.bak")
        RuntimeConfigBackupManager.restorePreviousConfig(targetFile, emptyBackup, hasBackup = true)
        assertEquals("current-content", targetFile.readText())
        assertFalse(emptyBackup.exists())
    }

    @Test
    fun restorePreviousConfig_restoresContentAndDeletesBackupOnSuccess() {
        val targetFile = tempFolder.newFile("config.yaml")
        targetFile.writeText("broken-content")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("known-good-content")

        RuntimeConfigBackupManager.restorePreviousConfig(targetFile, backupFile, hasBackup = true)

        assertEquals("known-good-content", targetFile.readText())
        assertFalse(backupFile.exists())
    }

    @Test
    fun restorePreviousConfig_preservesBackupWhenRestoreFails() {
        // 将目标文件的父路径构造为普通文件，使原子写入必定失败
        val blockingParentFile = tempFolder.newFile("not-a-directory")
        val unwritableTarget = File(blockingParentFile, "config.yaml")
        val backupFile = tempFolder.newFile("config.yaml.bak")
        backupFile.writeText("preserve-me")

        RuntimeConfigBackupManager.restorePreviousConfig(unwritableTarget, backupFile, hasBackup = true)

        assertTrue(backupFile.exists())
        assertEquals("preserve-me", backupFile.readText())
    }

    @Test
    fun getDefaultConfig_containsExpectedBaselineStructure() {
        val defaultConfig = RuntimeConfigBackupManager.getDefaultConfig()

        assertTrue(defaultConfig.contains("port: 7890"))
        assertTrue(defaultConfig.contains("socks-port: 7891"))
        assertTrue(defaultConfig.contains("mixed-port: 7892"))
        assertTrue(defaultConfig.contains("allow-lan: false"))
        assertTrue(defaultConfig.contains("mode: rule"))
        assertTrue(defaultConfig.contains("dns:"))
        assertTrue(defaultConfig.contains("proxies: []"))
        assertTrue(defaultConfig.contains("proxy-groups:"))
        assertTrue(defaultConfig.contains("rules:"))
        assertTrue(defaultConfig.contains("MATCH,🚀 节点选择"))
        assertNull(YamlDocumentCodec.validateYamlSyntax(defaultConfig))
    }
}
