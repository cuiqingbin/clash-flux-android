package com.clashflux.android.core

import com.clashflux.android.model.LogEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Parses Mihomo native logcat output (JSON or bracketed plain text) into structured [LogEntry]
 * records with normalized log levels and clock timestamps.
 */
internal object MihomoLogParser {
    private val clockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val PLAIN_LOG_REGEX =
        Regex(
            """^(?:\[(debug|info|warn|warning|error|err|fatal)\](?:\s*[:\-]\s*|\s+)|(debug|info|warn|warning|error|err|fatal)\s*[:\-]\s*)(.+)$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    private val json = Json { ignoreUnknownKeys = true }

    private fun currentClockTime(): String = LocalTime.now().format(clockFormatter)

    internal fun parseLogMessage(raw: String): LogEntry? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            try {
                val obj: JsonObject = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
                val rawLevel =
                    (obj["level"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["type"] as? JsonPrimitive)?.contentOrNull
                        ?: "info"
                val payload =
                    (obj["payload"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["message"] as? JsonPrimitive)?.contentOrNull
                        ?: trimmed
                if (payload.isBlank() || payload.contains("Skip once health check")) return null
                val rawTime = (obj["time"] as? JsonPrimitive)?.contentOrNull
                val time = formatLogTimeOrNull(rawTime) ?: currentClockTime()
                return LogEntry(
                    type = normalizeLogLevel(rawLevel),
                    payload = payload.trim(),
                    timeText = time,
                )
            } catch (_: Exception) {
                // Fall through to plain text parser
            }
        }

        val plainMatch = PLAIN_LOG_REGEX.find(trimmed)
        val rawLevel =
            plainMatch?.let { match ->
                match.groupValues[1].ifEmpty { match.groupValues[2] }
            }
        val level = if (rawLevel != null) normalizeLogLevel(rawLevel) else "INFO"
        val payload = if (plainMatch != null) plainMatch.groupValues[3].trim() else trimmed
        if (payload.isEmpty() || payload.contains("Skip once health check")) return null
        return LogEntry(type = level, payload = payload, timeText = currentClockTime())
    }

    internal fun formatLogTime(
        rawTime: String?,
        fallback: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = formatLogTimeOrNull(rawTime, zoneId) ?: fallback

    private fun formatLogTimeOrNull(
        rawTime: String?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String? =
        formatClockTime(
            raw = rawTime,
            zoneId = zoneId,
            acceptNumericEpoch = true,
            fallbackTruncateLength = null,
        )

    internal fun normalizeLogLevel(raw: String): String =
        when (raw.trim().lowercase()) {
            "err", "error", "fatal" -> "ERROR"
            "warn", "warning" -> "WARN"
            "debug" -> "DEBUG"
            else -> "INFO"
        }
}
