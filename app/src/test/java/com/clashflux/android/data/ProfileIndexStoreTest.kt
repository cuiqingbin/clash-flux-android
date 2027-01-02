package com.clashflux.android.data

import com.clashflux.android.model.Profile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProfileIndexStoreTest {
    private lateinit var tempDir: File
    private lateinit var store: ProfileIndexStore

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("profile-index-store-test-").toFile()
        store = ProfileIndexStore(tempDir)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `rollbackUpdatedYaml restores previousYaml whether backup exists or is absent and safely handles null`() {
        val yamlFile = File(store.profilesDir, "p1.yaml")
        val backupFile = store.backupFileFor(yamlFile)

        // Case 1: .bak exists alongside target file
        yamlFile.writeText("port: 7890\n")
        store.createBackupIfPresent(yamlFile, nextContent = "port: 7891\n")
        assertTrue(backupFile.exists())
        yamlFile.writeText("port: 7891\n")
        store.rollbackUpdatedYaml(yamlFile, previousYaml = "port: 7890\n")
        assertEquals("port: 7890\n", yamlFile.readText())

        // Case 2: .bak is absent, falls back to writing previousYaml
        assertTrue(backupFile.delete())
        assertFalse(backupFile.exists())
        yamlFile.writeText("port: 9999\n")
        store.rollbackUpdatedYaml(yamlFile, previousYaml = "port: 7890\n")
        assertEquals("port: 7890\n", yamlFile.readText())

        // Case 3: previousYaml is null -> deletes target file
        store.rollbackUpdatedYaml(yamlFile, previousYaml = null)
        assertFalse(yamlFile.exists())

        // Case 4: neither target file nor .bak exists and previousYaml is null -> safe no-op
        store.rollbackUpdatedYaml(yamlFile, previousYaml = null)
        assertFalse(yamlFile.exists())
        assertFalse(backupFile.exists())
    }

    @Test
    fun `snapshotYamlFile and createBackupIfPresent handle missing identical and modified files`() {
        val target = File(store.profilesDir, "snap.yaml")
        val missingSnap = store.snapshotYamlFile(target)
        assertFalse(missingSnap.exists)
        assertFalse(missingSnap.isFile)
        assertEquals(0L, missingSnap.length)

        // Missing file -> createBackupIfPresent is a no-op
        store.createBackupIfPresent(target, nextContent = "mixed-port: 7892\n")
        assertFalse(store.backupFileFor(target).exists())

        target.writeText("mixed-port: 7892\n")
        val presentSnap = store.snapshotYamlFile(target)
        assertTrue(presentSnap.exists)
        assertTrue(presentSnap.isFile)
        assertTrue(presentSnap.length > 0L)

        // Identical content -> does not create backup
        store.createBackupIfPresent(target, nextContent = "mixed-port: 7892\n")
        assertFalse(store.backupFileFor(target).exists())

        // Modified content -> creates backup with previous text
        store.createBackupIfPresent(target, nextContent = "mixed-port: 7893\n")
        assertEquals("mixed-port: 7892\n", store.backupFileFor(target).readText())
    }

    @Test
    fun `readProfilesUnlocked recovers from valid backup when profiles json is corrupted`() {
        val p1 = Profile(id = "p1", name = "First", url = "https://example.com/1", filePath = "/tmp/p1.yaml", updatedAt = 1_700_000_000_000L, isSelected = true)
        val p2 = Profile(id = "p2", name = "Second", url = "https://example.com/2", filePath = "/tmp/p2.yaml", updatedAt = 1_700_000_001_000L, isSelected = false)

        store.writeProfilesUnlocked(listOf(p1))
        store.writeProfilesUnlocked(listOf(p1, p2)) // writes [p1] into profiles.json.bak

        val indexFile = File(tempDir, "profiles.json")
        indexFile.writeText("{corrupted-json")

        val recovered = store.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
        assertEquals(listOf(p1), recovered)
        assertTrue(indexFile.exists())
        val quarantined = tempDir.listFiles { f -> f.name.startsWith("profiles.json.corrupt.") }.orEmpty()
        assertEquals(1, quarantined.size)
        assertEquals("{corrupted-json", quarantined.single().readText())
    }

    @Test
    fun `readProfilesUnlocked quarantines and throws when both profiles json and backup are corrupted`() {
        val indexFile = File(tempDir, "profiles.json")
        val backupFile = store.backupFileFor(indexFile)
        indexFile.writeText("{{{invalid-primary")
        backupFile.writeText("{{{invalid-backup")

        // When failOnUnrecoverableCorruption = true, throws and quarantines primary file
        try {
            store.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            fail("Expected IllegalStateException when both profiles.json and .bak are corrupted")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("已隔离至 profiles.json.corrupt.") == true)
            assertTrue(e.message?.contains("拒绝静默覆盖") == true)
        }

        assertFalse(indexFile.exists())
        val quarantined = tempDir.listFiles { f -> f.name.startsWith("profiles.json.corrupt.") }.orEmpty()
        assertEquals(1, quarantined.size)

        // Even with a fresh store instance and profiles.json now missing, failOnUnrecoverableCorruption = true still refuses overwrite
        val freshStore = ProfileIndexStore(tempDir)
        try {
            freshStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            fail("Expected IllegalStateException on fresh store when quarantined corrupt file exists")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("profiles.json.corrupt.") == true)
        }

        // With failOnUnrecoverableCorruption = false, gracefully returns emptyList
        assertEquals(emptyList<Profile>(), freshStore.readProfilesUnlocked(failOnUnrecoverableCorruption = false))
    }

    @Test
    fun `readProfilesUnlocked treats blank profiles json as corruption and writeProfilesUnlocked uses cache`() {
        val p1 = Profile(id = "p1", name = "Alpha", url = "", filePath = "/tmp/a.yaml", isSelected = true)
        val p2 = Profile(id = "p2", name = "Beta", url = "", filePath = "/tmp/b.yaml", isSelected = false)

        store.writeProfilesUnlocked(listOf(p1))
        store.writeProfilesUnlocked(listOf(p1, p2))
        // Second write hits in-memory cache without an extra disk read
        assertEquals(0, store.indexWriteDiskReadCountForTesting.get())

        // Blank profiles.json with corrupted backup triggers quarantine + failure
        File(tempDir, "profiles.json").writeText("   \n\t  ")
        store.backupFileFor(File(tempDir, "profiles.json")).writeText("not-json")

        try {
            store.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            fail("Expected IllegalStateException for blank profiles.json")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("已隔离至") == true)
        }
    }

    @Test
    fun `readProfilesUnlocked does not quarantine profiles json on transient IOException and recovers once readable`() {
        val p1 =
            Profile(
                id = "p1",
                name = "Stable",
                url = "https://example.com/sub",
                filePath = "/tmp/p1.yaml",
                updatedAt = 1_700_000_000_000L,
                isSelected = true,
            )
        store.writeProfilesUnlocked(listOf(p1))
        val indexFile = File(tempDir, "profiles.json")
        val originalJson = indexFile.readText()

        var failWithIo = true
        val flakyStore =
            ProfileIndexStore(
                baseDir = tempDir,
                readIndexText = { file ->
                    if (failWithIo) {
                        throw java.io.IOException("transient storage I/O error")
                    }
                    file.readText()
                },
            )

        // 只读路径遇到瞬时 IOException 时安全降级为空列表，且不得重命名隔离 profiles.json
        assertEquals(emptyList<Profile>(), flakyStore.readProfilesUnlocked(failOnUnrecoverableCorruption = false))
        assertTrue("瞬时 IOException 不得移除或隔离 profiles.json", indexFile.exists())
        assertEquals(originalJson, indexFile.readText())
        assertTrue(tempDir.listFiles { f -> f.name.startsWith("profiles.json.corrupt.") }.orEmpty().isEmpty())

        // 写路径 (failOnUnrecoverableCorruption = true) 向上抛出 IOException 且仍不隔离文件
        try {
            flakyStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            fail("Expected IOException to propagate when failOnUnrecoverableCorruption = true")
        } catch (e: java.io.IOException) {
            assertEquals("transient storage I/O error", e.message)
        }
        assertTrue(indexFile.exists())
        assertTrue(tempDir.listFiles { f -> f.name.startsWith("profiles.json.corrupt.") }.orEmpty().isEmpty())

        // 磁盘恢复可读后，原索引完好无损可正常加载
        failWithIo = false
        assertEquals(listOf(p1), flakyStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true))
    }

    @Test
    fun `readProfilesUnlocked hits parsed cache after write cold read and backup recovery without extra disk reads`() {
        val p1 =
            Profile(
                id = "p1",
                name = "Alpha",
                url = "https://example.com/a",
                filePath = "/tmp/a.yaml",
                updatedAt = 1_700_000_000_000L,
                isSelected = true,
            )
        val p2 =
            Profile(
                id = "p2",
                name = "Beta",
                url = "https://example.com/b",
                filePath = "/tmp/b.yaml",
                updatedAt = 1_700_000_001_000L,
                isSelected = false,
            )

        var diskReadCount = 0
        val countingStore =
            ProfileIndexStore(
                baseDir = tempDir,
                readIndexText = { file ->
                    diskReadCount++
                    file.readText()
                },
            )

        // 写入后连续读取应完全命中内存缓存，磁盘读取次数为 0
        countingStore.writeProfilesUnlocked(listOf(p1))
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked())
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked())
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true))
        assertEquals(0, diskReadCount)

        // 冷启动新实例首次读取触发 1 次读盘，后续连续读取全部命中缓存
        var coldDiskReadCount = 0
        val coldStore =
            ProfileIndexStore(
                baseDir = tempDir,
                readIndexText = { file ->
                    coldDiskReadCount++
                    file.readText()
                },
            )
        assertEquals(listOf(p1), coldStore.readProfilesUnlocked())
        assertEquals(listOf(p1), coldStore.readProfilesUnlocked())
        assertEquals(listOf(p1), coldStore.readProfilesUnlocked())
        assertEquals(1, coldDiskReadCount)

        // 从 .bak 恢复后也会刷新缓存，后续读取不再触发额外读盘
        countingStore.writeProfilesUnlocked(listOf(p1, p2))
        File(tempDir, "profiles.json").writeText("{corrupted")
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true))
        val readsAfterRecovery = diskReadCount
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked())
        assertEquals(readsAfterRecovery, diskReadCount)
    }

    @Test
    fun `readProfilesUnlocked invalidates cache on external change truncation deletion and isolates caller mutable list`() {
        val p1 = Profile(id = "p1", name = "First", url = "", filePath = "/tmp/1.yaml", isSelected = true)
        val p2 = Profile(id = "p2", name = "Second", url = "", filePath = "/tmp/2.yaml", isSelected = false)

        var diskReadCount = 0
        val countingStore =
            ProfileIndexStore(
                baseDir = tempDir,
                readIndexText = { file ->
                    diskReadCount++
                    file.readText()
                },
            )

        // 修改调用方传入的 MutableList 不得污染内部缓存
        val callerList = mutableListOf(p1)
        countingStore.writeProfilesUnlocked(callerList)
        callerList.add(p2)
        assertEquals(listOf(p1), countingStore.readProfilesUnlocked())
        assertEquals(0, diskReadCount)

        // 外部修改文件长度时缓存失效并重新解析
        val indexFile = File(tempDir, "profiles.json")
        val writerStore = ProfileIndexStore(tempDir)
        writerStore.writeProfilesUnlocked(listOf(p1, p2))
        assertEquals(listOf(p1, p2), countingStore.readProfilesUnlocked())
        assertEquals(1, diskReadCount)

        // 外部更新 lastModified 时缓存失效并重新读取
        val nextModified = indexFile.lastModified() + 5_000L
        assertTrue(indexFile.setLastModified(nextModified))
        assertEquals(listOf(p1, p2), countingStore.readProfilesUnlocked())
        assertEquals(2, diskReadCount)

        // 外部截断为 0 字节时不会命中缓存，进入损坏恢复/隔离流程
        indexFile.writeText("")
        countingStore.backupFileFor(indexFile).delete()
        try {
            countingStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            fail("Expected IllegalStateException when profiles.json is truncated to 0 bytes")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("已隔离至") == true)
        }
    }
}
