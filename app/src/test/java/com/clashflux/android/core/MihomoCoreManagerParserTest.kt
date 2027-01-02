package com.clashflux.android.core

import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MihomoCoreManagerParserTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Before
    fun resetAppsSyncStateBefore() {
        MihomoCoreManager.resetLastNotifiedAppsPayloadForTest()
    }

    @After
    fun resetAppsSyncStateAfter() {
        MihomoCoreManager.resetLastNotifiedAppsPayloadForTest()
    }

    @Test
    fun parseInetSocketAddress_handlesIpv4BracketedIpv6AndRejectsInvalidInputs() {
        val v4 = MihomoCoreManager.parseInetSocketAddress("127.0.0.1:7890")
        assertNotNull(v4)
        assertEquals("127.0.0.1", v4!!.address.hostAddress)
        assertEquals(7890, v4.port)

        val v6 = MihomoCoreManager.parseInetSocketAddress(" [::1]:443 ")
        assertNotNull(v6)
        assertEquals(443, v6!!.port)

        val v6Scoped = MihomoCoreManager.parseInetSocketAddress("[fe80::1%1]:443")
        assertNotNull("带区域标识符的链路本地 IPv6 应保持兼容", v6Scoped)
        assertEquals(443, v6Scoped!!.port)

        assertNull(MihomoCoreManager.parseInetSocketAddress(""))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("[::1:443"))
        assertNull("空方括号 IPv6 不得静默回退 127.0.0.1", MihomoCoreManager.parseInetSocketAddress("[]:443"))
        assertNull("纯空白方括号 IPv6 必须拒绝", MihomoCoreManager.parseInetSocketAddress("[   ]:443"))
        assertNull("方括号后非法字符必须拒绝", MihomoCoreManager.parseInetSocketAddress("[::1]junk:443"))
        assertNull("方括号内非 IPv6 字面量必须拒绝", MihomoCoreManager.parseInetSocketAddress("[127.0.0.1]:443"))
        assertNull("非 IP 域名必须拒绝，避免同步 DNS 阻塞", MihomoCoreManager.parseInetSocketAddress("example.com:443"))
        assertNull("未加方括号的 IPv6 必须拒绝", MihomoCoreManager.parseInetSocketAddress("2001:db8::1:443"))
        assertNull("非法方括号字符必须拒绝", MihomoCoreManager.parseInetSocketAddress("127.0.0.1]:443"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1:99999"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1:-1"))
        assertNull(MihomoCoreManager.parseInetSocketAddress(":8080"))
    }

    @Test
    fun parseLogMessage_parsesJsonAndBracketedLevelsAndFiltersHealthNoise() {
        val jsonEntry =
            MihomoCoreManager.parseLogMessage(
                """{"type":"warning","payload":"  TCP fallback enabled  ","time":"12:34:56"}""",
            )
        assertNotNull(jsonEntry)
        assertEquals("WARN", jsonEntry!!.type)
        assertEquals("TCP fallback enabled", jsonEntry.payload)
        assertEquals("12:34:56", jsonEntry.timeText)

        val errEntry = MihomoCoreManager.parseLogMessage("[err] handshake failed")
        assertNotNull(errEntry)
        assertEquals("ERROR", errEntry!!.type)
        assertEquals("handshake failed", errEntry.payload)

        val fatalBracketEntry = MihomoCoreManager.parseLogMessage("[fatal] kernel panic")
        assertNotNull(fatalBracketEntry)
        assertEquals("ERROR", fatalBracketEntry!!.type)
        assertEquals("kernel panic", fatalBracketEntry.payload)

        val fatalPlainEntry = MihomoCoreManager.parseLogMessage("FATAL: unrecoverable state")
        assertNotNull(fatalPlainEntry)
        assertEquals("ERROR", fatalPlainEntry!!.type)
        assertEquals("unrecoverable state", fatalPlainEntry.payload)

        val debugEntry = MihomoCoreManager.parseLogMessage("[debug]: dialer created")
        assertNotNull(debugEntry)
        assertEquals("DEBUG", debugEntry!!.type)
        assertEquals("dialer created", debugEntry.payload)

        val plainEntry = MihomoCoreManager.parseLogMessage("Plain info message")
        assertNotNull(plainEntry)
        assertEquals("INFO", plainEntry!!.type)
        assertEquals("Plain info message", plainEntry.payload)

        assertNull(MihomoCoreManager.parseLogMessage("   "))
        assertNull(MihomoCoreManager.parseLogMessage("""{"level":"info","payload":"Skip once health check"}"""))
        assertNull(MihomoCoreManager.parseLogMessage("[info] Skip once health check on group"))
    }

    @Test
    fun parseLogMessage_formatsNumericEpochAndIsoTimestampsToClockString() {
        val epochMsEntry =
            MihomoCoreManager.parseLogMessage(
                """{"level":"warning","message":"[TCP] dial GLOBAL timeout","time":1797203658657}""",
            )
        assertNotNull(epochMsEntry)
        assertEquals("WARN", epochMsEntry!!.type)
        assertEquals("[TCP] dial GLOBAL timeout", epochMsEntry.payload)
        assertTrue(
            "Expected HH:mm:ss clock format, got ${epochMsEntry.timeText}",
            Regex("""^\d{2}:\d{2}:\d{2}$""").matches(epochMsEntry.timeText),
        )

        assertEquals("0.0.0.0", MihomoCoreManager.TUN_DNS_HIJACK_ANY)
        assertEquals("gvisor", MihomoCoreManager.TUN_STACK)
        assertEquals(
            "10:15:30",
            MihomoCoreManager.formatLogTime("2026-12-14T10:15:30.123Z", "00:00:00", java.time.ZoneId.of("UTC")),
        )
        assertEquals(
            "18:15:30",
            MihomoCoreManager.formatLogTime("2026-12-14T10:15:30.123Z", "00:00:00", java.time.ZoneId.of("Asia/Shanghai")),
        )
        assertEquals(
            "00:00:00",
            MihomoCoreManager.formatLogTime("", "00:00:00"),
        )
    }

    @Test
    fun syncGeoAssets_installsCanonicalGeoSiteDatRemovesLegacyLowercaseAndRecoversMissingFile() {
        val homeDir = tempFolder.newFolder("clash_home")
        File(homeDir, "geosite.dat").writeBytes("stale-lowercase".toByteArray())

        val geoipBytes = "fake-geoip-metadb".toByteArray()
        val geositeBytes = "fake-geosite-protobuf".toByteArray()
        var openCalls = 0
        val assetProvider: (String) -> ByteArrayInputStream = { name ->
            openCalls++
            when (name) {
                MihomoCoreManager.GEOIP_ASSET_NAME -> ByteArrayInputStream(geoipBytes)
                MihomoCoreManager.GEOSITE_ASSET_NAME -> ByteArrayInputStream(geositeBytes)
                else -> error("Unexpected asset: $name")
            }
        }

        assertTrue(MihomoCoreManager.syncGeoAssets(homeDir, "2-canonical-geosite", assetProvider))
        val namesAfterFirstSync =
            homeDir
                .listFiles()
                ?.map { it.name }
                .orEmpty()
                .toSet()
        assertTrue("Expected canonical GeoSite.dat", MihomoCoreManager.GEOSITE_TARGET_NAME in namesAfterFirstSync)
        assertTrue("Expected geoip.metadb", MihomoCoreManager.GEOIP_ASSET_NAME in namesAfterFirstSync)
        assertFalse("Legacy lowercase geosite.dat must be removed", MihomoCoreManager.GEOSITE_ASSET_NAME in namesAfterFirstSync)
        assertArrayEquals(geoipBytes, File(homeDir, MihomoCoreManager.GEOIP_ASSET_NAME).readBytes())
        assertArrayEquals(geositeBytes, File(homeDir, MihomoCoreManager.GEOSITE_TARGET_NAME).readBytes())
        assertEquals("2-canonical-geosite", File(homeDir, MihomoCoreManager.GEO_ASSETS_VERSION_FILE).readText().trim())
        assertEquals(2, openCalls)

        // Second sync with matching version does not rewrite intact files
        openCalls = 0
        assertTrue(MihomoCoreManager.syncGeoAssets(homeDir, "2-canonical-geosite", assetProvider))
        assertEquals(0, openCalls)

        // Deleting GeoSite.dat forces recovery even when version marker matches
        assertTrue(File(homeDir, MihomoCoreManager.GEOSITE_TARGET_NAME).delete())
        assertTrue(MihomoCoreManager.syncGeoAssets(homeDir, "2-canonical-geosite", assetProvider))
        assertEquals(1, openCalls)
        assertArrayEquals(geositeBytes, File(homeDir, MihomoCoreManager.GEOSITE_TARGET_NAME).readBytes())
    }

    @Test
    fun formatInstalledAppsUidList_groupsSharedUidsSanitizesDelimitersAndSortsByUid() {
        val entries =
            listOf(
                MihomoCoreManager.InstalledAppEntry(uid = 10248, packageName = "com.android.vending"),
                // Single app with sharedUserId should keep its concrete package name (e.g. Firefox)
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10199,
                    packageName = "org.mozilla.firefox",
                    sharedUserId = "org.mozilla.firefox.sharedID",
                ),
                // Multiple apps sharing a sharedUserId should emit the sharedUserId once
                MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "android", sharedUserId = "android.uid.system"),
                MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "com.android.settings", sharedUserId = "android.uid.system"),
                // Invalid / delimiter-bearing entries handled safely
                MihomoCoreManager.InstalledAppEntry(uid = -1, packageName = "com.invalid.neg"),
                MihomoCoreManager.InstalledAppEntry(uid = 10300, packageName = "   "),
                MihomoCoreManager.InstalledAppEntry(uid = 10301, packageName = "com.weird:pkg,name"),
            )

        assertEquals("1000:android.uid.system,10199:org.mozilla.firefox,10248:com.android.vending,10301:com.weirdpkgname", MihomoCoreManager.formatInstalledAppsUidList(entries))
    }

    @Test
    fun formatInstalledAppsUidList_preservesMultiUserWorkProfileAndSharedUserIdUids() {
        val entries =
            listOf(
                // 同一包名在主用户与工作资料（不同 UID）均应保留
                MihomoCoreManager.InstalledAppEntry(uid = 10100, packageName = "com.example.chat"),
                MihomoCoreManager.InstalledAppEntry(uid = 1010100, packageName = "com.example.chat"),
                // 同一 sharedUserId 在不同用户下对应不同 UID 时均应保留
                MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "android", sharedUserId = "android.uid.system"),
                MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "com.android.settings", sharedUserId = "android.uid.system"),
                MihomoCoreManager.InstalledAppEntry(uid = 1001000, packageName = "android", sharedUserId = "android.uid.system"),
                MihomoCoreManager.InstalledAppEntry(uid = 1001000, packageName = "com.android.settings", sharedUserId = "android.uid.system"),
                // 同一 UID 下重复的相同包名去重后仍保留包名而非 sharedUserId
                MihomoCoreManager.InstalledAppEntry(uid = 10200, packageName = "org.mozilla.firefox", sharedUserId = "org.mozilla.firefox.sharedID"),
                MihomoCoreManager.InstalledAppEntry(uid = 10200, packageName = "org.mozilla.firefox", sharedUserId = "org.mozilla.firefox.sharedID"),
                // 同一 UID 下多包名且 sharedUserId 均为空时回退首个包名
                MihomoCoreManager.InstalledAppEntry(uid = 10300, packageName = "com.dual.first", sharedUserId = null),
                MihomoCoreManager.InstalledAppEntry(uid = 10300, packageName = "com.dual.second", sharedUserId = null),
            )

        assertEquals(
            "1000:android.uid.system,10100:com.example.chat,10200:org.mozilla.firefox,10300:com.dual.first,1001000:android.uid.system,1010100:com.example.chat",
            MihomoCoreManager.formatInstalledAppsUidList(entries),
        )
    }

    @Test
    fun notifyInstalledAppsIfChanged_deduplicatesPayloadsAndSerializesConcurrentCallers() {
        val notifiedPayloads = mutableListOf<String>()
        assertTrue(MihomoCoreManager.notifyInstalledAppsIfChanged("1000:android") { notifiedPayloads.add(it) })
        assertFalse(MihomoCoreManager.notifyInstalledAppsIfChanged("1000:android") { notifiedPayloads.add(it) })
        assertTrue(MihomoCoreManager.notifyInstalledAppsIfChanged("1000:android,1001:com.app") { notifiedPayloads.add(it) })
        assertEquals(listOf("1000:android", "1000:android,1001:com.app"), notifiedPayloads)

        MihomoCoreManager.resetLastNotifiedAppsPayloadForTest()
        val concurrentCount = AtomicInteger(0)
        val threads = 8
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    startGate.await(5, TimeUnit.SECONDS)
                    try {
                        MihomoCoreManager.notifyInstalledAppsIfChanged("1000:android,10100:com.example") {
                            Thread.sleep(10)
                            concurrentCount.incrementAndGet()
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, concurrentCount.get())
    }

    @Test
    fun parseLogMessage_handlesMissingOrInvalidTimestampsMalformedJsonAndHoistedPlainRegex() {
        val clockPattern = Regex("""^\d{2}:\d{2}:\d{2}$""")

        val missingTimeJson = MihomoCoreManager.parseLogMessage("""{"level":"info","payload":"DNS ready"}""")
        assertNotNull(missingTimeJson)
        assertEquals("INFO", missingTimeJson!!.type)
        assertEquals("DNS ready", missingTimeJson.payload)
        assertTrue(clockPattern.matches(missingTimeJson.timeText))

        val invalidNumericTimeJson =
            MihomoCoreManager.parseLogMessage(
                """{"level":"error","message":"dial failed","time":"42"}""",
            )
        assertNotNull(invalidNumericTimeJson)
        assertEquals("ERROR", invalidNumericTimeJson!!.type)
        assertEquals("dial failed", invalidNumericTimeJson.payload)
        assertTrue(clockPattern.matches(invalidNumericTimeJson.timeText))

        val malformedJson = MihomoCoreManager.parseLogMessage("{not-valid-json")
        assertNotNull(malformedJson)
        assertEquals("INFO", malformedJson!!.type)
        assertEquals("{not-valid-json", malformedJson.payload)
        assertTrue(clockPattern.matches(malformedJson.timeText))

        val bracketedPlain = MihomoCoreManager.parseLogMessage("[WARN]-route table refreshed")
        assertNotNull(bracketedPlain)
        assertEquals("WARN", bracketedPlain!!.type)
        assertEquals("route table refreshed", bracketedPlain.payload)
        assertTrue(clockPattern.matches(bracketedPlain.timeText))

        // Shared formatClockTime edge cases
        val utc = java.time.ZoneId.of("UTC")
        assertEquals("00:00:00", formatClockTime("1704067200", utc, acceptNumericEpoch = true))
        assertEquals("00:00:00", formatClockTime("1704067200000", utc, acceptNumericEpoch = true))
        assertEquals("23:59:59", formatClockTime("253402300799999", utc, acceptNumericEpoch = true))
        assertNull("超过 9999-12-31T23:59:59.999Z 上界应返回 null", formatClockTime("253402300800000", utc, acceptNumericEpoch = true))
        assertNull("纳秒级时间戳应返回 null 而非抛异常", formatClockTime("1797203658657000000", utc, acceptNumericEpoch = true))
        assertNull("Long.MAX_VALUE 应返回 null 而非抛异常", formatClockTime(Long.MAX_VALUE.toString(), utc, acceptNumericEpoch = true))
        assertNull(formatClockTime("1704067200", utc, acceptNumericEpoch = false))
        assertEquals("08:09:10", formatClockTime("08:09:10", utc, acceptNumericEpoch = false))
        assertEquals("abcdef", formatClockTime("abcdefghij", utc, acceptNumericEpoch = false, fallbackTruncateLength = 6))
        assertNull(formatClockTime("   ", utc))

        val hugeEpochLog =
            MihomoCoreManager.parseLogMessage(
                """{"level":"error","payload":"overflow ts","time":"1797203658657000000"}""",
            )
        assertNotNull(hugeEpochLog)
        assertEquals("ERROR", hugeEpochLog!!.type)
        assertEquals("overflow ts", hugeEpochLog.payload)
        assertTrue(clockPattern.matches(hugeEpochLog.timeText))
    }

    @Test
    fun parseLogMessage_preservesEnglishPrefixUnpairedBracketsAndMultilinePayloads() {
        val infoWordEntry = MihomoCoreManager.parseLogMessage("Information: connected")
        assertNotNull(infoWordEntry)
        assertEquals("INFO", infoWordEntry!!.type)
        assertEquals("Information: connected", infoWordEntry.payload)

        val errorsWordEntry = MihomoCoreManager.parseLogMessage("Errors detected in config")
        assertNotNull(errorsWordEntry)
        assertEquals("INFO", errorsWordEntry!!.type)
        assertEquals("Errors detected in config", errorsWordEntry.payload)

        val unpairedLeft = MihomoCoreManager.parseLogMessage("[error incomplete bracket")
        assertNotNull(unpairedLeft)
        assertEquals("INFO", unpairedLeft!!.type)
        assertEquals("[error incomplete bracket", unpairedLeft.payload)

        val unpairedRight = MihomoCoreManager.parseLogMessage("error] unmatched bracket")
        assertNotNull(unpairedRight)
        assertEquals("INFO", unpairedRight!!.type)
        assertEquals("error] unmatched bracket", unpairedRight.payload)

        val multilineBracket =
            MihomoCoreManager.parseLogMessage("[error] panic: runtime error\ngoroutine 1 [running]:\nmain.go:42")
        assertNotNull(multilineBracket)
        assertEquals("ERROR", multilineBracket!!.type)
        assertEquals("panic: runtime error\ngoroutine 1 [running]:\nmain.go:42", multilineBracket.payload)

        val multilinePlain = MihomoCoreManager.parseLogMessage("WARN: first line\nsecond line")
        assertNotNull(multilinePlain)
        assertEquals("WARN", multilinePlain!!.type)
        assertEquals("first line\nsecond line", multilinePlain.payload)
    }

    @Test
    fun formatClockTimeAndFormatLogTime_rejectInvalidTTextAndOutOfRangeClockValues() {
        val utc = java.time.ZoneId.of("UTC")
        val clockPattern = Regex("""^\d{2}:\d{2}:\d{2}$""")

        // 不带时区偏移的合法 ISO 日期时间与空格分隔格式仍正常提取 HH:mm:ss
        assertEquals("10:15:30", formatClockTime("2026-12-14T10:15:30", utc))
        assertEquals("10:15:30", formatClockTime("2026-12-14 10:15:30.456", utc))

        // 含 'T' 的非法文本与越界时钟在未指定截断长度时返回 null，触发 formatLogTime 回退
        assertNull(formatClockTime("Timeout occurred", utc))
        assertNull(formatClockTime("UTC 12:34:56", utc))
        assertNull(formatClockTime("99:99:99", utc))
        assertNull(formatClockTime("2026-12-14T25:61:00", utc))

        // 指定 fallbackTruncateLength 时按长度截断回退
        assertEquals("Timeout", formatClockTime("Timeout occurred", utc, fallbackTruncateLength = 7))
        assertEquals("99:99", formatClockTime("99:99:99", utc, fallbackTruncateLength = 5))

        assertEquals("00:00:00", MihomoCoreManager.formatLogTime("Timeout occurred", "00:00:00", utc))
        assertEquals("00:00:00", MihomoCoreManager.formatLogTime("UTC 12:34:56", "00:00:00", utc))
        assertEquals("00:00:00", MihomoCoreManager.formatLogTime("99:99:99", "00:00:00", utc))

        val invalidTimeJson =
            MihomoCoreManager.parseLogMessage(
                """{"level":"warn","payload":"bad time","time":"Timeout occurred"}""",
            )
        assertNotNull(invalidTimeJson)
        assertEquals("WARN", invalidTimeJson!!.type)
        assertEquals("bad time", invalidTimeJson.payload)
        assertTrue(clockPattern.matches(invalidTimeJson.timeText))
    }

    @Test
    fun onNativeLogReceived_shortCircuitsWithoutSubscribersAndEmitsWhenCollected() =
        kotlinx.coroutines.runBlocking {
            // Without subscribers, 5,000 log callbacks short-circuit immediately
            repeat(5_000) { idx ->
                MihomoCoreManager.onNativeLogReceived("""{"level":"info","payload":"ignored-$idx","time":"12:00:00"}""")
            }

            // With an active subscriber, valid log entries are parsed and delivered
            val received = mutableListOf<com.clashflux.android.model.LogEntry>()
            val subscribed = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job =
                kotlinx.coroutines.CoroutineScope(coroutineContext).launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                    MihomoCoreManager.logEvents.collect { entry ->
                        received.add(entry)
                        if (received.size >= 1) subscribed.complete(Unit)
                    }
                }
            try {
                MihomoCoreManager.onNativeLogReceived("""{"level":"warning","payload":"delivered-log","time":"12:01:02"}""")
                kotlinx.coroutines.withTimeout(2_000L) { subscribed.await() }
                assertEquals(1, received.size)
                assertEquals("WARN", received.single().type)
                assertEquals("delivered-log", received.single().payload)
                assertEquals("12:01:02", received.single().timeText)
            } finally {
                job.cancel()
            }
        }
}
