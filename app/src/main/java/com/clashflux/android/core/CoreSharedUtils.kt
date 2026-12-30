package com.clashflux.android.core

import android.content.Context
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.model.Profile
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Built-in Mihomo / Clash routing policies that are not user-defined proxy nodes or groups.
 */
internal val BUILT_IN_POLICIES: Set<String> = setOf(
    "DIRECT",
    "REJECT",
    "REJECT-DROP",
    "PASS",
    "COMPATIBLE"
)

/**
 * Single source of truth for TUN interface gateway, DNS portal, and subnet constants shared across
 * [MihomoCoreManager], [ClashVpnService], and [VpnRouteCalculator].
 */
internal object TunNetworkConfig {
    const val IPV4_ADDRESS = "172.19.0.1"
    const val IPV4_PREFIX_LENGTH = 30
    const val IPV4_GATEWAY = "$IPV4_ADDRESS/$IPV4_PREFIX_LENGTH"
    const val IPV4_PORTAL = "172.19.0.2"
    const val IPV4_SUBNET = "172.19.0.0/30"

    const val IPV6_ADDRESS = "fdfe:dcba:9876::1"
    const val IPV6_PREFIX_LENGTH = 126
    const val IPV6_GATEWAY = "$IPV6_ADDRESS/$IPV6_PREFIX_LENGTH"
    const val IPV6_PORTAL = "fdfe:dcba:9876::2"
    const val IPV6_SUBNET = "fdfe:dcba:9876::/126"
}

private val SHARED_CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * Formats an ISO-8601 offset timestamp (and optionally Unix epoch seconds/millis when
 * [acceptNumericEpoch] is true) into `HH:mm:ss` in [zoneId].
 *
 * Returns `null` for blank input (or out-of-range numeric values when [acceptNumericEpoch] is true).
 * When ISO parsing fails, falls back to extracting `HH:mm:ss` after `'T'`, or returns the trimmed
 * string (optionally truncated to [fallbackTruncateLength]).
 */
internal fun formatClockTime(
    raw: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
    acceptNumericEpoch: Boolean = false,
    fallbackTruncateLength: Int? = null
): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty()) return null
    if (acceptNumericEpoch) {
        val numeric = clean.toLongOrNull()
        if (numeric != null) {
            val epochMs = when {
                numeric >= 100_000_000_000L -> numeric
                numeric >= 1_000_000_000L -> numeric * 1000L
                else -> return null
            }
            return Instant.ofEpochMilli(epochMs).atZone(zoneId).format(SHARED_CLOCK_FORMATTER)
        }
    }
    runCatching {
        return OffsetDateTime.parse(clean).atZoneSameInstant(zoneId).format(SHARED_CLOCK_FORMATTER)
    }
    val tIdx = clean.indexOf('T')
    if (tIdx != -1 && clean.length >= tIdx + 9) {
        return clean.substring(tIdx + 1, tIdx + 9)
    }
    return if (fallbackTruncateLength != null) clean.take(fallbackTruncateLength) else clean
}

/**
 * Resolves the active usable Clash YAML config with unified 3-level fallback:
 * 1. Selected (or first) profile in [loadProfiles] whose file exists and is non-empty.
 * 2. `<filesDir>/clash/config.yaml` if it exists and is non-empty.
 * 3. First non-empty `*.yaml` file under `<filesDir>/profiles/`.
 */
internal suspend fun resolveActiveProfileConfig(
    filesDir: File,
    loadProfiles: suspend () -> List<Profile>
): Pair<String?, File>? {
    val profiles = loadProfiles()
    val selected = profiles.find { it.isSelected } ?: profiles.firstOrNull()
    if (selected != null) {
        val f = File(selected.filePath)
        if (f.exists() && f.length() > 0L) return selected.id to f
    }

    val activeConfig = File(File(filesDir, "clash"), "config.yaml")
    if (activeConfig.exists() && activeConfig.length() > 0L) {
        return null to activeConfig
    }

    val profilesDir = File(filesDir, "profiles")
    val fallbackFile = profilesDir.listFiles()?.firstOrNull { it.extension == "yaml" && it.length() > 0L }
    return fallbackFile?.let { null to it }
}

internal suspend fun resolveActiveProfileConfig(context: Context): Pair<String?, File>? {
    val appContext = context.applicationContext
    return resolveActiveProfileConfig(
        filesDir = appContext.filesDir,
        loadProfiles = { ProfileRepository.getInstance(appContext).loadProfiles() }
    )
}
