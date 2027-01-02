package com.clashflux.android.core

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/**
 * Installs bundled GeoIP (`geoip.metadb`) and GeoSite (`GeoSite.dat`) assets into the Mihomo home
 * directory using [AtomicFileOps].
 */
internal object GeoAssetInstaller {
    private const val TAG = "MihomoCoreManager"

    internal const val GEOIP_ASSET_NAME = "geoip.metadb"
    internal const val GEOSITE_ASSET_NAME = "geosite.dat"
    internal const val GEOSITE_TARGET_NAME = "GeoSite.dat"
    internal const val GEO_ASSETS_VERSION_FILE = "geo_assets.version"

    /**
     * Installs bundled GeoIP (`geoip.metadb`) and GeoSite (`GeoSite.dat`) assets into [homeDir]
     * using atomic writes. Mihomo's `memconservative` loader opens `GeoSite.dat` by exact case,
     * so writing canonical `GeoSite.dat` (and removing any stale lowercase `geosite.dat`) prevents
     * first-load `Verify` failures and slow GitHub re-downloads on Android's case-sensitive storage.
     */
    internal fun syncGeoAssets(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream,
    ): Boolean {
        if (!ensureHomeDirReady(homeDir)) {
            return false
        }
        val versionFile = File(homeDir, GEO_ASSETS_VERSION_FILE)
        val forceRefreshGeo = runCatching { versionFile.readText().trim() != assetVersion }.getOrDefault(true)

        val geoipTarget = File(homeDir, GEOIP_ASSET_NAME)
        val geositeTarget = File(homeDir, GEOSITE_TARGET_NAME)

        val geoipOk =
            copyAssetIfNeeded(
                assetName = GEOIP_ASSET_NAME,
                destFile = geoipTarget,
                overwrite = forceRefreshGeo,
                openAsset = openAsset,
            )
        val geositeOk =
            copyAssetIfNeeded(
                assetName = GEOSITE_ASSET_NAME,
                destFile = geositeTarget,
                overwrite = forceRefreshGeo,
                openAsset = openAsset,
            )

        return finalizeGeoSync(
            homeDir = homeDir,
            versionFile = versionFile,
            assetVersion = assetVersion,
            forceRefreshGeo = forceRefreshGeo,
            geositeTarget = geositeTarget,
            geoipOk = geoipOk,
            geositeOk = geositeOk,
        )
    }

    /**
     * 在协程作用域内并发拷贝 `geoip.metadb` 与 `GeoSite.dat`，当版本匹配且目标文件均非空时直接快速返回。
     */
    internal suspend fun syncGeoAssetsParallel(
        homeDir: File,
        assetVersion: String,
        openAsset: (String) -> InputStream,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean {
        if (!ensureHomeDirReady(homeDir)) {
            return false
        }
        val versionFile = File(homeDir, GEO_ASSETS_VERSION_FILE)
        val forceRefreshGeo = runCatching { versionFile.readText().trim() != assetVersion }.getOrDefault(true)

        val geoipTarget = File(homeDir, GEOIP_ASSET_NAME)
        val geositeTarget = File(homeDir, GEOSITE_TARGET_NAME)

        if (!forceRefreshGeo &&
            geoipTarget.exists() &&
            geoipTarget.length() > 0L &&
            geositeTarget.exists() &&
            geositeTarget.length() > 0L
        ) {
            cleanupLegacyLowercaseGeoSite(homeDir, geositeTarget)
            return true
        }

        val (geoipOk, geositeOk) =
            coroutineScope {
                val geoipDeferred =
                    async(ioDispatcher) {
                        copyAssetIfNeeded(
                            assetName = GEOIP_ASSET_NAME,
                            destFile = geoipTarget,
                            overwrite = forceRefreshGeo,
                            openAsset = openAsset,
                        )
                    }
                val geositeDeferred =
                    async(ioDispatcher) {
                        copyAssetIfNeeded(
                            assetName = GEOSITE_ASSET_NAME,
                            destFile = geositeTarget,
                            overwrite = forceRefreshGeo,
                            openAsset = openAsset,
                        )
                    }
                geoipDeferred.await() to geositeDeferred.await()
            }

        return finalizeGeoSync(
            homeDir = homeDir,
            versionFile = versionFile,
            assetVersion = assetVersion,
            forceRefreshGeo = forceRefreshGeo,
            geositeTarget = geositeTarget,
            geoipOk = geoipOk,
            geositeOk = geositeOk,
        )
    }

    internal fun copyAssetIfNeeded(
        assetName: String,
        destFile: File,
        overwrite: Boolean = false,
        openAsset: (String) -> InputStream,
    ): Boolean {
        if (!overwrite && destFile.exists() && destFile.length() > 0L) return true
        return try {
            openAsset(assetName).use { input ->
                AtomicFileOps.copyStreamAtomic(input, destFile, requireNonEmpty = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "copyAssetIfNeeded($assetName) failed: ${e.message}") }
            false
        }
    }

    private fun ensureHomeDirReady(homeDir: File): Boolean {
        val dirResult =
            runCatching {
                if (!homeDir.exists()) {
                    homeDir.mkdirs()
                }
                homeDir.isDirectory
            }
        if (!dirResult.getOrDefault(false)) {
            val err = dirResult.exceptionOrNull()
            runCatching {
                if (err != null) {
                    Log.w(TAG, "syncGeoAssets 目录创建异常 ${homeDir.absolutePath}: ${err.message}")
                } else {
                    Log.w(TAG, "syncGeoAssets 目标目录不可用 ${homeDir.absolutePath}")
                }
            }
            return false
        }
        return true
    }

    private fun cleanupLegacyLowercaseGeoSite(
        homeDir: File,
        geositeTarget: File,
    ) {
        if (geositeTarget.exists() && geositeTarget.length() > 0L) {
            val legacyLowercase = File(homeDir, GEOSITE_ASSET_NAME)
            val isDistinctFile =
                runCatching {
                    legacyLowercase.exists() && !Files.isSameFile(legacyLowercase.toPath(), geositeTarget.toPath())
                }.getOrDefault(false)
            if (isDistinctFile) {
                runCatching { legacyLowercase.delete() }
            }
        }
    }

    private fun finalizeGeoSync(
        homeDir: File,
        versionFile: File,
        assetVersion: String,
        forceRefreshGeo: Boolean,
        geositeTarget: File,
        geoipOk: Boolean,
        geositeOk: Boolean,
    ): Boolean {
        if (geositeOk) {
            cleanupLegacyLowercaseGeoSite(homeDir, geositeTarget)
        }
        if (forceRefreshGeo && geoipOk && geositeOk) {
            runCatching { AtomicFileOps.writeTextAtomic(versionFile, assetVersion) }
        }
        return geoipOk && geositeOk
    }
}
