package com.clashflux.android.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.github.kr328.clash.core.bridge.Bridge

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
            val packages =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0)
                }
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
        val uidToName = linkedMapOf<Int, String>()
        sanitized
            .groupBy { it.sharedUserId ?: it.packageName }
            .forEach { (groupKey, groupEntries) ->
                val resolvedName =
                    if (groupEntries.size == 1) {
                        // Use the concrete package name when only one app claims a sharedUserId (e.g. Firefox).
                        groupEntries.first().packageName
                    } else {
                        groupKey
                    }
                val uid = groupEntries.first().uid
                uidToName.putIfAbsent(uid, resolvedName)
            }
        return uidToName.entries
            .sortedBy { it.key }
            .joinToString(",") { (uid, name) -> "$uid:$name" }
    }

    private fun sanitizeAppToken(raw: String): String? {
        val cleaned = raw.trim().filter { ch -> ch > ' ' && ch != ',' && ch != ':' }
        return cleaned.takeIf { it.isNotEmpty() }
    }
}
