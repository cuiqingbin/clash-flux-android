package com.clashflux.android.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun defaultSettings_matchExpectedBaseline() =
        runTest {
            val storeFile = File(tempFolder.root, "defaults.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { storeFile },
                )
            val repo = SettingsRepository(dataStore)

            val settings = repo.settingsFlow.first()
            assertFalse(settings.allowLan)
            assertFalse(settings.ipv6Enabled)
            assertFalse(settings.startOnBoot)
            assertTrue(settings.bypassLan)
            assertEquals("info", settings.logLevel)
            assertEquals(ProxyMode.Rule, settings.proxyMode)
            assertEquals(PerAppMode.ALL, settings.perAppMode)
            assertEquals(emptySet<String>(), settings.perAppPackages)
            assertTrue(settings.hideSystemApps)
            assertEquals(ThemeMode.SYSTEM, settings.themeMode)
            assertFalse(settings.dynamicColor)
            assertEquals(SettingsRepository.DEFAULT_MIXED_PORT, settings.mixedPort)
            assertEquals(SettingsRepository.DEFAULT_HTTP_PORT, settings.httpPort)
            assertEquals(SettingsRepository.DEFAULT_SOCKS_PORT, settings.socksPort)
            assertFalse(settings.autoUpdateProfiles)
        }

    @Test
    fun persistedUpdates_roundTripAcrossRepositoryMethods() =
        runTest {
            val storeFile = File(tempFolder.root, "roundtrip.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { storeFile },
                )
            val repo = SettingsRepository(dataStore)

            repo.setAllowLan(true)
            repo.setIpv6Enabled(true)
            repo.setStartOnBoot(true)
            repo.setBypassLan(false)
            repo.setLogLevel("  DEBUG ")
            repo.setProxyMode(ProxyMode.Global)
            repo.setProxyPorts(mixedPort = 17892, httpPort = 17890, socksPort = 17891)
            repo.setAutoUpdateProfiles(true)
            repo.setPerAppMode(PerAppMode.PROXY_SELECTED)
            repo.setPerAppPackages(setOf("com.example.a", "com.example.b"))
            repo.togglePerAppPackage("com.example.b")
            repo.togglePerAppPackage("com.example.c")
            repo.setHideSystemApps(false)
            repo.setThemeMode(ThemeMode.DARK)
            repo.setDynamicColor(true)

            val snapshot = repo.getSnapshot()
            assertTrue(snapshot.allowLan)
            assertTrue(snapshot.ipv6Enabled)
            assertTrue(snapshot.startOnBoot)
            assertFalse(snapshot.bypassLan)
            assertEquals("debug", snapshot.logLevel)
            assertEquals(ProxyMode.Global, snapshot.proxyMode)
            assertEquals(17892, snapshot.mixedPort)
            assertEquals(17890, snapshot.httpPort)
            assertEquals(17891, snapshot.socksPort)
            assertTrue(snapshot.autoUpdateProfiles)
            assertEquals(PerAppMode.PROXY_SELECTED, snapshot.perAppMode)
            assertEquals(setOf("com.example.a", "com.example.c"), snapshot.perAppPackages)
            assertFalse(snapshot.hideSystemApps)
            assertEquals(ThemeMode.DARK, snapshot.themeMode)
            assertTrue(snapshot.dynamicColor)
        }

    @Test
    fun normalizeHelpers_rejectInvalidPortsAndUnknownLogLevels() {
        assertEquals(
            SettingsRepository.DEFAULT_MIXED_PORT,
            SettingsRepository.normalizePort(80, SettingsRepository.DEFAULT_MIXED_PORT),
        )
        assertEquals(
            SettingsRepository.DEFAULT_HTTP_PORT,
            SettingsRepository.normalizePort(70000, SettingsRepository.DEFAULT_HTTP_PORT),
        )
        assertEquals(
            SettingsRepository.DEFAULT_SOCKS_PORT,
            SettingsRepository.normalizePort(
                MihomoControllerClient.CONTROLLER_PORT,
                SettingsRepository.DEFAULT_SOCKS_PORT,
            ),
        )
        assertEquals(
            18080,
            SettingsRepository.normalizePort(18080, SettingsRepository.DEFAULT_HTTP_PORT),
        )

        assertEquals("warning", SettingsRepository.normalizeLogLevelSetting(" WARNING "))
        assertEquals("info", SettingsRepository.normalizeLogLevelSetting("trace"))
        assertEquals("info", SettingsRepository.normalizeLogLevelSetting(null))
    }

    @Test
    fun vpnRouteSnapshot_differsFrom_ignoresNonRouteSettingsAndDetectsRouteDrift() {
        val base =
            AppSettings(
                perAppMode = PerAppMode.BYPASS_SELECTED,
                perAppPackages = setOf("com.example.app"),
                ipv6Enabled = true,
                bypassLan = true,
            )
        val snapshot =
            VpnRouteSnapshot(
                perAppMode = PerAppMode.BYPASS_SELECTED,
                perAppPackages = setOf("com.example.app"),
                ipv6Enabled = true,
                bypassLan = true,
            )

        assertFalse(
            snapshot.differsFrom(
                base.copy(
                    allowLan = true,
                    logLevel = "debug",
                    mixedPort = 17892,
                    themeMode = ThemeMode.DARK,
                ),
            ),
        )
        assertTrue(snapshot.differsFrom(base.copy(ipv6Enabled = false)))
        assertTrue(snapshot.differsFrom(base.copy(bypassLan = false)))
        assertTrue(snapshot.differsFrom(base.copy(perAppMode = PerAppMode.ALL)))
        assertTrue(snapshot.differsFrom(base.copy(perAppPackages = emptySet())))
    }

    @Test
    fun corruptPreferencesFile_recoversOnReadAllowsWritesAndPersistsAcrossReopen() =
        runBlocking {
            val storeFile = File(tempFolder.root, "corrupt_read_then_write.preferences_pb")
            storeFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x7F, 0x13, 0x37, 0x42))

            val firstJob = Job()
            val firstScope = CoroutineScope(firstJob + Dispatchers.IO)
            val firstDataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = createSettingsCorruptionHandler(),
                    scope = firstScope,
                    produceFile = { storeFile },
                )
            val firstRepo = SettingsRepository(firstDataStore)

            val defaultSnapshot = firstRepo.settingsFlow.first()
            assertFalse(defaultSnapshot.allowLan)
            assertEquals(SettingsRepository.DEFAULT_MIXED_PORT, defaultSnapshot.mixedPort)
            assertEquals(emptySet<String>(), defaultSnapshot.perAppPackages)

            firstRepo.setAllowLan(true)
            firstRepo.setProxyPorts(mixedPort = 18892, httpPort = 18890, socksPort = 18891)
            firstRepo.togglePerAppPackage("com.example.recovered")

            val updatedSnapshot = firstRepo.getSnapshot()
            assertTrue(updatedSnapshot.allowLan)
            assertEquals(18892, updatedSnapshot.mixedPort)
            assertEquals(18890, updatedSnapshot.httpPort)
            assertEquals(18891, updatedSnapshot.socksPort)
            assertEquals(setOf("com.example.recovered"), updatedSnapshot.perAppPackages)

            firstJob.cancelAndJoin()

            val secondJob = Job()
            val secondScope = CoroutineScope(secondJob + Dispatchers.IO)
            try {
                val reopenedDataStore =
                    PreferenceDataStoreFactory.create(
                        corruptionHandler = createSettingsCorruptionHandler(),
                        scope = secondScope,
                        produceFile = { storeFile },
                    )
                val reopenedRepo = SettingsRepository(reopenedDataStore)
                val persisted = reopenedRepo.getSnapshot()
                assertTrue(persisted.allowLan)
                assertEquals(18892, persisted.mixedPort)
                assertEquals(18890, persisted.httpPort)
                assertEquals(18891, persisted.socksPort)
                assertEquals(setOf("com.example.recovered"), persisted.perAppPackages)
            } finally {
                secondJob.cancelAndJoin()
            }
        }

    @Test
    fun corruptPreferencesFile_recoversOnDirectWriteWithoutPriorRead() =
        runTest {
            val storeFile = File(tempFolder.root, "corrupt_write_first.preferences_pb")
            storeFile.writeBytes("not-a-valid-protobuf-payload".toByteArray())

            val dataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = createSettingsCorruptionHandler(),
                    scope = backgroundScope,
                    produceFile = { storeFile },
                )
            val repo = SettingsRepository(dataStore)

            // 未先读取时直接触发写入，不应抛出 CorruptionException
            repo.setAllowLan(true)
            repo.setProxyPorts(mixedPort = 19892, httpPort = 19890, socksPort = 19891)
            repo.togglePerAppPackage("com.example.direct")

            val snapshot = repo.getSnapshot()
            assertTrue(snapshot.allowLan)
            assertEquals(19892, snapshot.mixedPort)
            assertEquals(19890, snapshot.httpPort)
            assertEquals(19891, snapshot.socksPort)
            assertEquals(setOf("com.example.direct"), snapshot.perAppPackages)
        }

    @Test
    fun setProxyPorts_throwsIllegalArgumentExceptionOnDuplicateOrControllerPortConflict() =
        runTest {
            val storeFile = File(tempFolder.root, "port_validation.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { storeFile },
                )
            val repo = SettingsRepository(dataStore)

            // 重复端口必须抛出 IllegalArgumentException
            val duplicateFailure =
                runCatching {
                    repo.setProxyPorts(mixedPort = 18000, httpPort = 18000, socksPort = 18001)
                }
            assertTrue(duplicateFailure.exceptionOrNull() is IllegalArgumentException)

            // 与控制端口冲突必须抛出 IllegalArgumentException
            val controllerConflict =
                runCatching {
                    repo.setProxyPorts(
                        mixedPort = MihomoControllerClient.CONTROLLER_PORT,
                        httpPort = 18000,
                        socksPort = 18001,
                    )
                }
            assertTrue(controllerConflict.exceptionOrNull() is IllegalArgumentException)
        }

    @Test
    fun safeEdit_propagatesDataStoreIoExceptionAndCancellationAcrossAllWriters() =
        runTest {
            var nextException: Throwable = java.io.IOException("disk write failed")
            val failingDataStore =
                object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
                    override val data =
                        kotlinx.coroutines.flow.flowOf(
                            androidx.datastore.preferences.core
                                .emptyPreferences(),
                        )

                    override suspend fun updateData(
                        transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
                    ): androidx.datastore.preferences.core.Preferences = throw nextException
                }
            val repo = SettingsRepository(failingDataStore)

            val allWriters: List<Pair<String, suspend () -> Unit>> =
                listOf(
                    "setAllowLan" to { repo.setAllowLan(true) },
                    "setIpv6Enabled" to { repo.setIpv6Enabled(true) },
                    "setStartOnBoot" to { repo.setStartOnBoot(true) },
                    "setBypassLan" to { repo.setBypassLan(false) },
                    "setLogLevel" to { repo.setLogLevel("debug") },
                    "setProxyMode" to { repo.setProxyMode(ProxyMode.Global) },
                    "setProxyPorts" to { repo.setProxyPorts(mixedPort = 18892, httpPort = 18890, socksPort = 18891) },
                    "setAutoUpdateProfiles" to { repo.setAutoUpdateProfiles(true) },
                    "setPerAppMode" to { repo.setPerAppMode(PerAppMode.PROXY_SELECTED) },
                    "togglePerAppPackage" to { repo.togglePerAppPackage("com.example.pkg") },
                    "setPerAppPackages" to { repo.setPerAppPackages(setOf("com.example.pkg")) },
                    "setHideSystemApps" to { repo.setHideSystemApps(false) },
                    "setThemeMode" to { repo.setThemeMode(ThemeMode.DARK) },
                    "setDynamicColor" to { repo.setDynamicColor(true) },
                )

            // 全部 14 个写入入口遇到 IOException 均须向上传播
            for ((name, writer) in allWriters) {
                val failure = runCatching { writer() }.exceptionOrNull()
                assertTrue("$name 应向上传播 IOException", failure is java.io.IOException)
            }

            // CancellationException 必须立即向上传播
            nextException = kotlinx.coroutines.CancellationException("cancelled write")
            var cancelled = false
            try {
                repo.setAllowLan(false)
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
            assertTrue("safeEdit 不得吞掉 CancellationException", cancelled)
        }
}
