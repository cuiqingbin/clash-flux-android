package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AtomicFileOpsTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun writeTextAtomic_handlesConcurrentWritersWithoutCollisionOrTempLeak() {
        val dir = tempFolder.newFolder("atomic_concurrent")
        val target = File(dir, "config.yaml")
        val threads = 12
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { idx ->
                pool.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        repeat(10) { iter ->
                            AtomicFileOps.writeTextAtomic(target, "writer: $idx\niter: $iter\n")
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue("Concurrent writers timed out", doneLatch.await(15, TimeUnit.SECONDS))
            assertNull("Unexpected concurrent write failure: ${failure.get()}", failure.get())
            assertTrue(target.exists())
            assertTrue(target.readText().startsWith("writer: "))
            val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertEquals("No leftover .tmp files expected", emptyList<File>(), leftoverTmp)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun moveAtomicOrReplace_createsParentDirectoriesAndReplacesExistingTarget() {
        val dir = tempFolder.newFolder("atomic_move")
        val source = File(dir, "staged.txt").apply { writeText("new-content") }
        val target = File(File(dir, "nested/sub"), "target.txt")

        AtomicFileOps.moveAtomicOrReplace(source, target)

        assertFalse("Source file should be moved away", source.exists())
        assertTrue(target.exists())
        assertEquals("new-content", target.readText())

        val source2 = File(dir, "staged2.txt").apply { writeText("replaced-content") }
        AtomicFileOps.moveAtomicOrReplace(source2, target)
        assertEquals("replaced-content", target.readText())
    }

    @Test
    fun copyStreamAtomic_rejectsEmptyWhenRequireNonEmptyAndPreservesOriginalTarget() {
        val dir = tempFolder.newFolder("atomic_empty_guard")
        val target = File(dir, "GeoSite.dat").apply { writeText("valid-existing-data") }

        val copied =
            AtomicFileOps.copyStreamAtomic(
                input = ByteArrayInputStream(ByteArray(0)),
                target = target,
                requireNonEmpty = true,
            )

        assertFalse("Empty stream must be rejected when requireNonEmpty=true", copied)
        assertEquals("Original target must remain untouched", "valid-existing-data", target.readText())
        val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertEquals("Temp file must be cleaned up", emptyList<File>(), leftoverTmp)
    }

    @Test
    fun copyStreamAtomic_cleansUpTempFileWhenInputStreamThrows() {
        val dir = tempFolder.newFolder("atomic_io_error")
        val target = File(dir, "config.yaml").apply { writeText("previous-good-config") }
        val failingStream =
            object : InputStream() {
                private var emitted = false

                override fun read(): Int {
                    if (!emitted) {
                        emitted = true
                        return 'a'.code
                    }
                    throw IOException("simulated read failure")
                }
            }

        try {
            AtomicFileOps.copyStreamAtomic(failingStream, target, requireNonEmpty = true)
            fail("Expected IOException from failing stream")
        } catch (expected: IOException) {
            assertEquals("simulated read failure", expected.message)
        }

        assertEquals("previous-good-config", target.readText())
        val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertEquals("Temp file must be deleted in finally", emptyList<File>(), leftoverTmp)
    }

    @Test
    fun restorePreviousConfig_atomicallyRestoresBackupAndDeletesBackupFile() {
        val dir = tempFolder.newFolder("runtime_backup_restore")
        val target = File(dir, "config.yaml").apply { writeText("port: 7890\nmode: rule\n") }
        val backup = File(dir, "config.yaml.bak")

        val hasBackup = RuntimeConfigBackupManager.createRuntimeBackupFile(target, backup)
        assertTrue(hasBackup)
        assertTrue(backup.exists())

        // Simulate a broken runtime config written before nativeLoad failed
        AtomicFileOps.writeTextAtomic(target, "broken: [yaml")

        RuntimeConfigBackupManager.restorePreviousConfig(target, backup, hasBackup = true)

        assertEquals("port: 7890\nmode: rule\n", target.readText())
        assertFalse("Backup file should be cleaned up after restore", backup.exists())
        val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertEquals("No leftover .tmp files after atomic restore", emptyList<File>(), leftoverTmp)
    }

    @Test
    fun restorePreviousConfig_preservesBackupFileWhenAtomicCopyFailsAndCleansEmptyBackup() {
        val dir = tempFolder.newFolder("runtime_backup_restore_fail")
        // 将 target 置为非空目录，使 AtomicFileOps.copyFileAtomic 替换目标时必然失败
        val targetAsNonEmptyDir =
            File(dir, "config.yaml").apply {
                assertTrue(mkdirs())
                File(this, "blocker").writeText("block")
            }
        val backup =
            File(dir, "config.yaml.bak").apply {
                writeText("port: 7890\nmode: rule\n")
            }

        RuntimeConfigBackupManager.restorePreviousConfig(targetAsNonEmptyDir, backup, hasBackup = true)

        assertTrue("原子拷贝失败时必须保留 .bak 备份文件以便重试或诊断", backup.exists())
        assertEquals("port: 7890\nmode: rule\n", backup.readText())

        // 当 hasBackup == false 或空备份文件时仍应按原逻辑清理无效 .bak
        val emptyBackup = File(dir, "empty.yaml.bak").apply { writeText("") }
        RuntimeConfigBackupManager.restorePreviousConfig(File(dir, "other.yaml"), emptyBackup, hasBackup = true)
        assertFalse("空备份文件应被清理", emptyBackup.exists())

        val ignoredBackup = File(dir, "ignored.yaml.bak").apply { writeText("stale") }
        RuntimeConfigBackupManager.restorePreviousConfig(File(dir, "other2.yaml"), ignoredBackup, hasBackup = false)
        assertFalse("hasBackup=false 时应清理无效 .bak", ignoredBackup.exists())
    }

    @Test
    fun copyStreamAtomic_uses64KiBDefaultBufferAndRejectsNonPositiveBufferSize() {
        assertEquals(64 * 1024, AtomicFileOps.DEFAULT_COPY_BUFFER_SIZE)

        val dir = tempFolder.newFolder("atomic_buffer_64k")
        val target = File(dir, "large.bin")
        val payload = ByteArray(256 * 1024) { idx -> (idx % 251).toByte() }

        var maxChunkRequested = 0
        var readCalls = 0
        val countingInput =
            object : InputStream() {
                private val delegate = ByteArrayInputStream(payload)

                override fun read(): Int = delegate.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    readCalls++
                    if (len > maxChunkRequested) maxChunkRequested = len
                    return delegate.read(b, off, len)
                }
            }

        assertTrue(AtomicFileOps.copyStreamAtomic(countingInput, target, requireNonEmpty = true))
        assertEquals(AtomicFileOps.DEFAULT_COPY_BUFFER_SIZE, maxChunkRequested)
        assertTrue("使用 64 KiB 缓冲拷贝 256 KiB 数据不应超过 6 次读取调用，实际=$readCalls", readCalls <= 6)
        assertTrue(payload.contentEquals(target.readBytes()))

        // 非正缓冲区大小必须抛出 IllegalArgumentException
        for (invalidSize in listOf(0, -1, -4096)) {
            try {
                AtomicFileOps.copyStreamAtomic(
                    input = ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                    target = File(dir, "invalid_$invalidSize.bin"),
                    bufferSize = invalidSize,
                )
                fail("bufferSize=$invalidSize 预期应抛出 IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }
}
