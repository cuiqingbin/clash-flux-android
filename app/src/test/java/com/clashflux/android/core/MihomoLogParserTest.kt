package com.clashflux.android.core

import com.clashflux.android.model.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [MihomoLogParser] 独立纯 JVM 单元测试。
 */
class MihomoLogParserTest {
    @Test
    fun normalizeLogLevel_mapsAllKnownAliasesAndDefaultsToInfo() {
        assertEquals("ERROR", MihomoLogParser.normalizeLogLevel("err"))
        assertEquals("ERROR", MihomoLogParser.normalizeLogLevel("ERROR"))
        assertEquals("ERROR", MihomoLogParser.normalizeLogLevel(" fatal "))
        assertEquals("WARN", MihomoLogParser.normalizeLogLevel("warn"))
        assertEquals("WARN", MihomoLogParser.normalizeLogLevel("Warning"))
        assertEquals("DEBUG", MihomoLogParser.normalizeLogLevel("DEBUG"))
        assertEquals("INFO", MihomoLogParser.normalizeLogLevel("info"))
        assertEquals("INFO", MihomoLogParser.normalizeLogLevel("unknown"))
        assertEquals("INFO", MihomoLogParser.normalizeLogLevel(""))
    }

    @Test
    fun parseLogMessage_returnsNullForBlankOrHealthCheckNoise() {
        assertNull(MihomoLogParser.parseLogMessage(""))
        assertNull(MihomoLogParser.parseLogMessage("   \t\n  "))
        assertNull(MihomoLogParser.parseLogMessage("[info] Skip once health check for Proxy"))
        assertNull(
            MihomoLogParser.parseLogMessage(
                """{"level":"info","payload":"Skip once health check on group Auto"}""",
            ),
        )
    }

    @Test
    fun parseLogMessage_parsesBracketedAndPrefixedPlainTextLogs() {
        val bracketed = MihomoLogParser.parseLogMessage("[warn] DNS timeout on upstream")
        assertNotNull(bracketed)
        assertEquals("WARN", bracketed!!.type)
        assertEquals("DNS timeout on upstream", bracketed.payload)

        val prefixed = MihomoLogParser.parseLogMessage("ERROR: dial tcp 1.1.1.1:443 i/o timeout")
        assertNotNull(prefixed)
        assertEquals("ERROR", prefixed!!.type)
        assertEquals("dial tcp 1.1.1.1:443 i/o timeout", prefixed.payload)

        val dashed = MihomoLogParser.parseLogMessage("debug - matched rule DOMAIN,example.com")
        assertNotNull(dashed)
        assertEquals("DEBUG", dashed!!.type)
        assertEquals("matched rule DOMAIN,example.com", dashed.payload)

        val unprefixed = MihomoLogParser.parseLogMessage("Mihomo core started successfully")
        assertNotNull(unprefixed)
        assertEquals("INFO", unprefixed!!.type)
        assertEquals("Mihomo core started successfully", unprefixed.payload)
    }

    @Test
    fun parseLogMessage_parsesJsonWithPayloadFallbackToMessageAndTypeFallback() {
        val withMessageFallback =
            MihomoLogParser.parseLogMessage(
                """{"type":"err","payload":null,"message":"  fallback error message  ","time":"2026-03-01T12:34:56Z"}""",
            )
        assertNotNull(withMessageFallback)
        assertEquals("ERROR", withMessageFallback!!.type)
        assertEquals("fallback error message", withMessageFallback.payload)

        val withMissingPayload =
            MihomoLogParser.parseLogMessage(
                """{"level":"debug","message":"only message field"}""",
            )
        assertNotNull(withMissingPayload)
        assertEquals("DEBUG", withMissingPayload!!.type)
        assertEquals("only message field", withMissingPayload.payload)

        // 空字符串 payload 属于无效日志，应被丢弃
        assertNull(MihomoLogParser.parseLogMessage("""{"level":"info","payload":"   ","message":"ignored"}"""))

        // 无 payload 且无 message 时回退到原始 JSON 文本
        val rawFallback = MihomoLogParser.parseLogMessage("""{"level":"warn"}""")
        assertNotNull(rawFallback)
        assertEquals("WARN", rawFallback!!.type)
        assertEquals("""{"level":"warn"}""", rawFallback.payload)
    }

    @Test
    fun parseLogMessage_fallsBackGracefullyOnMalformedOrNonObjectJson() {
        val malformedJson = MihomoLogParser.parseLogMessage("{not-valid-json")
        assertNotNull(malformedJson)
        assertEquals("INFO", malformedJson!!.type)
        assertEquals("{not-valid-json", malformedJson.payload)

        val jsonArray = MihomoLogParser.parseLogMessage("""["a", "b"]""")
        assertNotNull(jsonArray)
        assertEquals("INFO", jsonArray!!.type)
        assertEquals("""["a", "b"]""", jsonArray.payload)
    }

    @Test
    fun formatLogTime_formatsIsoAndEpochOrReturnsFallback() {
        assertEquals(
            "12:34:56",
            MihomoLogParser.formatLogTime(
                rawTime = "2026-03-01T12:34:56Z",
                fallback = "00:00:00",
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            "00:00:00",
            MihomoLogParser.formatLogTime(
                rawTime = "1700006400",
                fallback = "99:99:99",
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            "00:00:00",
            MihomoLogParser.formatLogTime(
                rawTime = "1700006400000",
                fallback = "99:99:99",
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            "fallback-time",
            MihomoLogParser.formatLogTime(
                rawTime = "   ",
                fallback = "fallback-time",
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            "fallback-time",
            MihomoLogParser.formatLogTime(
                rawTime = "-100",
                fallback = "fallback-time",
                zoneId = ZoneOffset.UTC,
            ),
        )
    }

    @Test
    fun parseLogMessage_supportsNumericJsonTimestampsAndNonRfc3339TimeStrings() {
        val numericEpochLog =
            MihomoLogParser.parseLogMessage(
                """{"level":"info","payload":"numeric epoch","time":1700006400}""",
            )
        assertNotNull(numericEpochLog)
        assertEquals("INFO", numericEpochLog!!.type)
        assertEquals("numeric epoch", numericEpochLog.payload)
        assertTrue(numericEpochLog.timeText.matches(Regex("""^\d{2}:\d{2}:\d{2}$""")))

        val plainClockLog =
            MihomoLogParser.parseLogMessage(
                """{"level":"warn","payload":"plain clock","time":"09:15:30"}""",
            )
        assertNotNull(plainClockLog)
        assertEquals("WARN", plainClockLog!!.type)
        assertEquals("plain clock", plainClockLog.payload)
        assertEquals("09:15:30", plainClockLog.timeText)

        val localDateTimeLog =
            MihomoLogParser.parseLogMessage(
                """{"level":"debug","payload":"local datetime","time":"2026-06-15 14:25:36.789"}""",
            )
        assertNotNull(localDateTimeLog)
        assertEquals("DEBUG", localDateTimeLog!!.type)
        assertEquals("local datetime", localDateTimeLog.payload)
        assertEquals("14:25:36", localDateTimeLog.timeText)
    }

    @Test
    fun logEntry_generatesUniqueIdsConcurrentlyWithoutCollisions() {
        val threadCount = 4
        val perThread = 1_000
        val ids = ConcurrentHashMap.newKeySet<String>()
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures =
                (0 until threadCount).map {
                    pool.submit {
                        repeat(perThread) {
                            val entry = LogEntry(type = "INFO", payload = "concurrent")
                            assertTrue(entry.id.isNotBlank())
                            ids.add(entry.id)
                        }
                    }
                }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(threadCount * perThread, ids.size)
    }
}
