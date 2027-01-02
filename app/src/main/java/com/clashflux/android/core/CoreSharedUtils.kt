package com.clashflux.android.core

import com.clashflux.android.model.Profile
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Built-in Mihomo / Clash routing policies that are not user-defined proxy nodes or groups.
 */
internal val BUILT_IN_POLICIES: Set<String> =
    setOf(
        "DIRECT",
        "REJECT",
        "REJECT-DROP",
        "PASS",
        "COMPATIBLE",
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
private val ISO_LOCAL_DATE_TIME_CLOCK_REGEX =
    Regex("""^\d{4}-\d{2}-\d{2}[T ](\d{2}:\d{2}:\d{2})(?:$|[.\sZ+-])""")
private val PLAIN_CLOCK_TIME_REGEX = Regex("""^\d{2}:\d{2}:\d{2}$""")
private const val MAX_EPOCH_MILLIS: Long = 253_402_300_799_999L // 9999-12-31T23:59:59.999Z

/**
 * 将 ISO-8601 带时区偏移时间戳（在 [acceptNumericEpoch] 为 `true` 时同时支持 Unix 秒/毫秒时间戳）
 * 格式化为 [zoneId] 下的 `HH:mm:ss` 字符串。
 *
 * 空白输入或超出范围的数值时间戳返回 `null`。当 `OffsetDateTime.parse` 失败后，仅接受匹配
 * `yyyy-MM-dd[T ]HH:mm:ss` 前缀或纯 `HH:mm:ss` 且通过 `LocalTime.parse` 校验的时间字符串；
 * 其他无法解析的非空字符串在 [fallbackTruncateLength] 非空时返回截断后的文本，否则返回 `null`。
 */
internal fun formatClockTime(
    raw: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
    acceptNumericEpoch: Boolean = false,
    fallbackTruncateLength: Int? = null,
): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty()) return null
    if (acceptNumericEpoch) {
        val numeric = clean.toLongOrNull()
        if (numeric != null) {
            val epochMs =
                when {
                    numeric in 100_000_000_000L..MAX_EPOCH_MILLIS -> numeric
                    numeric in 1_000_000_000L..99_999_999_999L -> numeric * 1000L
                    else -> return null
                }
            return runCatching {
                Instant.ofEpochMilli(epochMs).atZone(zoneId).format(SHARED_CLOCK_FORMATTER)
            }.getOrNull()
        }
    }
    if (PLAIN_CLOCK_TIME_REGEX.matches(clean)) {
        return if (isValidClockTime(clean)) {
            clean
        } else {
            fallbackTruncateLength?.let { clean.take(it) }
        }
    }
    if (hasIsoOffsetDateTimeShape(clean)) {
        runCatching {
            return OffsetDateTime.parse(clean).atZoneSameInstant(zoneId).format(SHARED_CLOCK_FORMATTER)
        }
    }
    val candidateClock = ISO_LOCAL_DATE_TIME_CLOCK_REGEX.find(clean)?.groupValues?.get(1)
    if (candidateClock != null && isValidClockTime(candidateClock)) {
        return candidateClock
    }
    return fallbackTruncateLength?.let { clean.take(it) }
}

private fun isValidClockTime(clock: String): Boolean {
    if (clock.length != 8 || clock[2] != ':' || clock[5] != ':') return false
    val hour = parseTwoDigits(clock, 0)
    val minute = parseTwoDigits(clock, 3)
    val second = parseTwoDigits(clock, 6)
    return hour in 0..23 && minute in 0..59 && second in 0..59
}

private fun parseTwoDigits(
    text: String,
    startIndex: Int,
): Int {
    val tens = text[startIndex] - '0'
    val ones = text[startIndex + 1] - '0'
    if (tens !in 0..9 || ones !in 0..9) return -1
    return tens * 10 + ones
}

private fun hasIsoOffsetDateTimeShape(value: String): Boolean {
    if (value.length < 17) return false
    if (value[4] != '-' || value[7] != '-') return false
    val separator = value[10]
    if (separator != 'T' && separator != 't') return false
    for (index in 11 until value.length) {
        val ch = value[index]
        if (ch == 'Z' || ch == 'z' || ch == '+' || ch == '-') {
            return true
        }
    }
    return false
}

/**
 * Resolves the active usable Clash YAML config with unified 3-level fallback:
 * 1. Selected (or first) profile in [loadProfiles] whose file exists and is non-empty.
 * 2. `<filesDir>/clash/config.yaml` if it exists and is non-empty.
 * 3. First non-empty `*.yaml` file under `<filesDir>/profiles/`.
 */
internal suspend fun resolveActiveProfileConfig(
    filesDir: File,
    loadProfiles: suspend () -> List<Profile>,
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
