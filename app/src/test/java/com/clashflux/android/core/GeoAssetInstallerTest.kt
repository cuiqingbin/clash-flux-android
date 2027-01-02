package com.clashflux.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [GeoAssetInstaller] 独立纯 JVM 单元测试。
 */
class GeoAssetInstallerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun copyAssetIfNeeded_skipsNonEmptyWithoutOverwriteRewritesZeroByteAndHandlesFailures() {
        val dir = tempFolder.newFolder("copy-unit")
        val target = File(dir, "geoip.metadb")
        target.writeText("existing-data")

        var openCount = 0
        val skipped =
            GeoAssetInstaller.copyAssetIfNeeded(
                assetName = GeoAssetInstaller.GEOIP_ASSET_NAME,
                destFile = target,
                overwrite = false,
            ) {
                openCount++
                ByteArrayInputStream("new-data".toByteArray())
            }
        assertTrue(skipped)
        assertEquals(0, openCount)
        assertEquals("existing-data", target.readText())

        // 0 字节文件即使 overwrite = false 也必须重写
        target.writeBytes(ByteArray(0))
        val rewroteEmpty =
            GeoAssetInstaller.copyAssetIfNeeded(
                assetName = GeoAssetInstaller.GEOIP_ASSET_NAME,
                destFile = target,
                overwrite = false,
            ) {
                openCount++
                ByteArrayInputStream("fresh-data".toByteArray())
            }
        assertTrue(rewroteEmpty)
        assertEquals(1, openCount)
        assertEquals("fresh-data", target.readText())

        // overwrite = true 强制覆盖已有非空文件
        val overwritten =
            GeoAssetInstaller.copyAssetIfNeeded(
                assetName = GeoAssetInstaller.GEOIP_ASSET_NAME,
                destFile = target,
                overwrite = true,
            ) {
                openCount++
                ByteArrayInputStream("v2-data".toByteArray())
            }
        assertTrue(overwritten)
        assertEquals(2, openCount)
        assertEquals("v2-data", target.readText())

        // 空流或抛异常时返回 false 且保留既有有效文件
        val emptyStreamFailed =
            GeoAssetInstaller.copyAssetIfNeeded(
                assetName = GeoAssetInstaller.GEOIP_ASSET_NAME,
                destFile = target,
                overwrite = true,
            ) {
                ByteArrayInputStream(ByteArray(0))
            }
        assertFalse(emptyStreamFailed)
        assertEquals("v2-data", target.readText())

        val exceptionFailed =
            GeoAssetInstaller.copyAssetIfNeeded(
                assetName = GeoAssetInstaller.GEOIP_ASSET_NAME,
                destFile = target,
                overwrite = true,
            ) {
                throw IOException("asset missing")
            }
        assertFalse(exceptionFailed)
        assertEquals("v2-data", target.readText())
    }

    @Test
    fun syncGeoAssets_installsUpgradesCleansLegacyLowercaseAndSkipsSameVersion() {
        val homeDir = File(tempFolder.root, "mihomo-home")
        homeDir.mkdirs()
        val legacyLowercase = File(homeDir, GeoAssetInstaller.GEOSITE_ASSET_NAME).apply { writeText("old-lower") }

        var openCalls = 0
        val firstOk =
            GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion = "v1") { name ->
                openCalls++
                ByteArrayInputStream("$name-v1".toByteArray())
            }
        assertTrue(firstOk)
        assertEquals(2, openCalls)
        assertEquals("geoip.metadb-v1", File(homeDir, GeoAssetInstaller.GEOIP_ASSET_NAME).readText())
        assertEquals("geosite.dat-v1", File(homeDir, GeoAssetInstaller.GEOSITE_TARGET_NAME).readText())
        assertEquals("v1", File(homeDir, GeoAssetInstaller.GEO_ASSETS_VERSION_FILE).readText())
        assertFalse(legacyLowercase.exists())

        // 同版本再次同步不重新打开资源
        val sameVersionOk =
            GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion = "v1") { name ->
                openCalls++
                ByteArrayInputStream("$name-should-not-read".toByteArray())
            }
        assertTrue(sameVersionOk)
        assertEquals(2, openCalls)
        assertEquals("geoip.metadb-v1", File(homeDir, GeoAssetInstaller.GEOIP_ASSET_NAME).readText())

        // 版本升级强制覆盖两个文件并更新版本标记
        val upgradedOk =
            GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion = "v2") { name ->
                openCalls++
                ByteArrayInputStream("$name-v2".toByteArray())
            }
        assertTrue(upgradedOk)
        assertEquals(4, openCalls)
        assertEquals("geoip.metadb-v2", File(homeDir, GeoAssetInstaller.GEOIP_ASSET_NAME).readText())
        assertEquals("geosite.dat-v2", File(homeDir, GeoAssetInstaller.GEOSITE_TARGET_NAME).readText())
        assertEquals("v2", File(homeDir, GeoAssetInstaller.GEO_ASSETS_VERSION_FILE).readText())
    }

    @Test
    fun syncGeoAssets_doesNotWriteVersionFileOnPartialCopyFailure() {
        val homeDir = tempFolder.newFolder("partial-failure")
        val versionFile = File(homeDir, GeoAssetInstaller.GEO_ASSETS_VERSION_FILE)

        val result =
            GeoAssetInstaller.syncGeoAssets(homeDir, assetVersion = "v1") { name ->
                if (name == GeoAssetInstaller.GEOIP_ASSET_NAME) {
                    ByteArrayInputStream("geoip-bytes".toByteArray())
                } else {
                    throw IOException("simulated geosite read error")
                }
            }

        assertFalse(result)
        assertTrue(File(homeDir, GeoAssetInstaller.GEOIP_ASSET_NAME).exists())
        assertFalse(File(homeDir, GeoAssetInstaller.GEOSITE_TARGET_NAME).exists())
        assertFalse(versionFile.exists())
    }

    @Test
    fun syncGeoAssets_returnsFalseWhenHomeDirIsRegularFile() {
        val notADir = tempFolder.newFile("regular-file")
        val result =
            GeoAssetInstaller.syncGeoAssets(notADir, assetVersion = "v1") {
                ByteArrayInputStream("data".toByteArray())
            }
        assertFalse(result)
    }

    @Test
    fun syncGeoAssetsParallel_copiesConcurrentlyAndHitsFastPathOnSameVersion() =
        runBlocking {
            val homeDir = tempFolder.newFolder("parallel-geo-home")
            val legacyLowercase = File(homeDir, GeoAssetInstaller.GEOSITE_ASSET_NAME).apply { writeText("old-lower") }
            val barrier = CountDownLatch(2)
            val openCalls = AtomicInteger(0)

            val ok =
                GeoAssetInstaller.syncGeoAssetsParallel(
                    homeDir = homeDir,
                    assetVersion = "v1",
                    openAsset = { name ->
                        openCalls.incrementAndGet()
                        barrier.countDown()
                        assertTrue("两个 Geo 资源应并发打开拷贝", barrier.await(5, TimeUnit.SECONDS))
                        ByteArrayInputStream("$name-parallel-v1".toByteArray())
                    },
                    ioDispatcher = Dispatchers.IO,
                )

            assertTrue(ok)
            assertEquals(2, openCalls.get())
            assertEquals("geoip.metadb-parallel-v1", File(homeDir, GeoAssetInstaller.GEOIP_ASSET_NAME).readText())
            assertEquals("geosite.dat-parallel-v1", File(homeDir, GeoAssetInstaller.GEOSITE_TARGET_NAME).readText())
            assertEquals("v1", File(homeDir, GeoAssetInstaller.GEO_ASSETS_VERSION_FILE).readText())
            assertFalse(legacyLowercase.exists())

            // 同版本再次调用走零拷贝快速路径
            val fastPathOk =
                GeoAssetInstaller.syncGeoAssetsParallel(
                    homeDir = homeDir,
                    assetVersion = "v1",
                    openAsset = {
                        openCalls.incrementAndGet()
                        ByteArrayInputStream("unexpected".toByteArray())
                    },
                    ioDispatcher = Dispatchers.IO,
                )
            assertTrue(fastPathOk)
            assertEquals(2, openCalls.get())
        }

    @Test
    fun syncGeoAssetsParallel_handlesPartialFailureAndPropagatesCancellation() =
        runBlocking {
            val homeDir = tempFolder.newFolder("parallel-geo-partial-fail")
            val versionFile = File(homeDir, GeoAssetInstaller.GEO_ASSETS_VERSION_FILE)

            val partialResult =
                GeoAssetInstaller.syncGeoAssetsParallel(
                    homeDir = homeDir,
                    assetVersion = "v1",
                    openAsset = { name ->
                        if (name == GeoAssetInstaller.GEOIP_ASSET_NAME) {
                            ByteArrayInputStream("geoip-ok".toByteArray())
                        } else {
                            throw IOException("simulated parallel geosite error")
                        }
                    },
                    ioDispatcher = Dispatchers.IO,
                )
            assertFalse(partialResult)
            assertFalse("单侧拷贝失败不得写入版本文件", versionFile.exists())
            val leftoverTmp = homeDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertEquals(emptyList<File>(), leftoverTmp)

            // CancellationException 必须向上透传，不能被 copyAssetIfNeeded 吞掉
            val cancelDir = tempFolder.newFolder("parallel-geo-cancel")
            try {
                GeoAssetInstaller.syncGeoAssetsParallel(
                    homeDir = cancelDir,
                    assetVersion = "v1",
                    openAsset = { name ->
                        if (name == GeoAssetInstaller.GEOIP_ASSET_NAME) {
                            throw CancellationException("geo copy cancelled")
                        }
                        ByteArrayInputStream("geosite-ok".toByteArray())
                    },
                    ioDispatcher = Dispatchers.IO,
                )
                fail("预期应向上透传 CancellationException")
            } catch (expected: CancellationException) {
                assertEquals("geo copy cancelled", expected.message)
            }
        }
}
