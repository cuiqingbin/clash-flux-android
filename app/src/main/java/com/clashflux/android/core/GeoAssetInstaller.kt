package com.clashflux.android.core

import android.util.Log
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

        if (geositeOk && geositeTarget.exists() && geositeTarget.length() > 0L) {
            val legacyLowercase = File(homeDir, GEOSITE_ASSET_NAME)
            val isDistinctFile =
                runCatching {
                    legacyLowercase.exists() && !Files.isSameFile(legacyLowercase.toPath(), geositeTarget.toPath())
                }.getOrDefault(false)
            if (isDistinctFile) {
                runCatching { legacyLowercase.delete() }
            }
        }

        if (forceRefreshGeo && geoipOk && geositeOk) {
            runCatching { AtomicFileOps.writeTextAtomic(versionFile, assetVersion) }
        }
        return geoipOk && geositeOk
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
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "copyAssetIfNeeded($assetName) failed: ${e.message}") }
            false
        }
    }
}
