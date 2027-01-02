package com.clashflux.android.core

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.github.kr328.clash.core.bridge.Bridge

internal fun PackageManager.getInstalledPackagesCompat(): List<PackageInfo> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        getInstalledPackages(0)
    }

/**
 * Synchronizes installed Android UID -> package/sharedUserId mappings into Mihomo for
 * `PROCESS-NAME` rule matching and connection process reporting.
 */
internal object InstalledAppsUidSync {
    private const val TAG = "MihomoCoreManager"
    private val appsSyncLock = Any()

    @Volatile
    private var lastNotifiedAppsPayload: String? = null

    internal fun syncInstalledApps(
        context: Context,
        isCoreInitialized: Boolean,
    ) {
        if (!isCoreInitialized) return
        try {
            val pm = context.applicationContext.packageManager
            val packages = pm.getInstalledPackagesCompat()
            val entries =
                packages.mapNotNull { pkg ->
                    val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                    @Suppress("DEPRECATION")
                    MihomoCoreManager.InstalledAppEntry(
                        uid = appInfo.uid,
                        packageName = pkg.packageName,
                        sharedUserId = pkg.sharedUserId,
                    )
                }
            val payload = formatInstalledAppsUidList(entries)
            if (notifyInstalledAppsIfChanged(payload)) {
                Log.d(TAG, "Synced ${entries.size} installed packages to Mihomo core")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "syncInstalledApps failed: ${e.message}")
        }
    }

    internal fun notifyInstalledAppsIfChanged(
        payload: String,
        notifyNative: (String) -> Unit = { Bridge.nativeNotifyInstalledAppChanged(it) },
    ): Boolean =
        synchronized(appsSyncLock) {
            if (payload == lastNotifiedAppsPayload) return false
            notifyNative(payload)
            lastNotifiedAppsPayload = payload
            true
        }

    internal fun resetLastNotifiedAppsPayloadForTest() {
        synchronized(appsSyncLock) {
            lastNotifiedAppsPayload = null
        }
    }

    internal fun formatInstalledAppsUidList(entries: List<MihomoCoreManager.InstalledAppEntry>): String {
        val sanitized =
            entries.mapNotNull { entry ->
                if (entry.uid < 0) return@mapNotNull null
                val cleanPkg = sanitizeAppToken(entry.packageName) ?: return@mapNotNull null
                val cleanShared = entry.sharedUserId?.let { sanitizeAppToken(it) }
                MihomoCoreManager.InstalledAppEntry(
                    uid = entry.uid,
                    packageName = cleanPkg,
                    sharedUserId = cleanShared,
                )
            }
        return sanitized
            .groupBy { it.uid }
            .entries
            .sortedBy { it.key }
            .joinToString(",") { (uid, groupEntries) ->
                val distinctPackages = groupEntries.map { it.packageName }.distinct()
                val resolvedName =
                    if (distinctPackages.size == 1) {
                        // 仅对应单一包名时保留具体包名（兼容如 Firefox 单应用声明 sharedUserId 的场景）
                        distinctPackages.first()
                    } else {
                        // 多个不同包名共享同一 UID 时取首个非空 sharedUserId，均为空则回退首个包名
                        groupEntries.firstNotNullOfOrNull { it.sharedUserId } ?: distinctPackages.first()
                    }
                "$uid:$resolvedName"
            }
    }

    private fun sanitizeAppToken(raw: String): String? {
        val cleaned = raw.trim().filter { ch -> ch > ' ' && ch != ',' && ch != ':' }
        return cleaned.takeIf { it.isNotEmpty() }
    }
}
