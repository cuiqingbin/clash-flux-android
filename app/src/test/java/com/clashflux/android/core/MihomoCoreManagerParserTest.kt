package com.clashflux.android.core

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MihomoCoreManagerParserTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun parseInetSocketAddress_handlesIpv4BracketedIpv6AndRejectsInvalidInputs() {
        val v4 = MihomoCoreManager.parseInetSocketAddress("127.0.0.1:7890")
        assertNotNull(v4)
        assertEquals("127.0.0.1", v4!!.address.hostAddress)
        assertEquals(7890, v4.port)

        val v6 = MihomoCoreManager.parseInetSocketAddress(" [::1]:443 ")
        assertNotNull(v6)
        assertEquals(443, v6!!.port)

        assertNull(MihomoCoreManager.parseInetSocketAddress(""))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("[::1:443"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1:99999"))
        assertNull(MihomoCoreManager.parseInetSocketAddress("127.0.0.1:-1"))
        assertNull(MihomoCoreManager.parseInetSocketAddress(":8080"))
    }

    @Test
    fun parseLogMessage_parsesJsonAndBracketedLevelsAndFiltersHealthNoise() {
        val jsonEntry = MihomoCoreManager.parseLogMessage(
            """{"type":"warning","payload":"  TCP fallback enabled  ","time":"12:34:56"}"""
        )
        assertNotNull(jsonEntry)
        assertEquals("WARN", jsonEntry!!.type)
        assertEquals("TCP fallback enabled", jsonEntry.payload)
        assertEquals("12:34:56", jsonEntry.timeText)

        val errEntry = MihomoCoreManager.parseLogMessage("[err] handshake failed")
        assertNotNull(errEntry)
        assertEquals("ERROR", errEntry!!.type)
        assertEquals("handshake failed", errEntry.payload)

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
        val epochMsEntry = MihomoCoreManager.parseLogMessage(
            """{"level":"warning","message":"[TCP] dial GLOBAL timeout","time":1797203658657}"""
        )
        assertNotNull(epochMsEntry)
        assertEquals("WARN", epochMsEntry!!.type)
        assertEquals("[TCP] dial GLOBAL timeout", epochMsEntry.payload)
        assertTrue(
            "Expected HH:mm:ss clock format, got ${epochMsEntry.timeText}",
            Regex("""^\d{2}:\d{2}:\d{2}$""").matches(epochMsEntry.timeText)
        )

        assertEquals("0.0.0.0", MihomoCoreManager.TUN_DNS_HIJACK_ANY)
        assertEquals("gvisor", MihomoCoreManager.TUN_STACK)
        assertEquals(
            "10:15:30",
            MihomoCoreManager.formatLogTime("2026-12-14T10:15:30.123Z", "00:00:00", java.time.ZoneId.of("UTC"))
        )
        assertEquals(
            "18:15:30",
            MihomoCoreManager.formatLogTime("2026-12-14T10:15:30.123Z", "00:00:00", java.time.ZoneId.of("Asia/Shanghai"))
        )
        assertEquals(
            "00:00:00",
            MihomoCoreManager.formatLogTime("", "00:00:00")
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
        val namesAfterFirstSync = homeDir.listFiles()?.map { it.name }.orEmpty().toSet()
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
        val entries = listOf(
            MihomoCoreManager.InstalledAppEntry(uid = 10248, packageName = "com.android.vending"),
            // Single app with sharedUserId should keep its concrete package name (e.g. Firefox)
            MihomoCoreManager.InstalledAppEntry(
                uid = 10199,
                packageName = "org.mozilla.firefox",
                sharedUserId = "org.mozilla.firefox.sharedID"
            ),
            // Multiple apps sharing a sharedUserId should emit the sharedUserId once
            MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "android", sharedUserId = "android.uid.system"),
            MihomoCoreManager.InstalledAppEntry(uid = 1000, packageName = "com.android.settings", sharedUserId = "android.uid.system"),
            // Invalid / delimiter-bearing entries handled safely
            MihomoCoreManager.InstalledAppEntry(uid = -1, packageName = "com.invalid.neg"),
            MihomoCoreManager.InstalledAppEntry(uid = 10300, packageName = "   "),
            MihomoCoreManager.InstalledAppEntry(uid = 10301, packageName = "com.weird:pkg,name")
        )

        assertEquals(
            "1000:android.uid.system,10199:org.mozilla.firefox,10248:com.android.vending,10301:com.weirdpkgname",
            MihomoCoreManager.formatInstalledAppsUidList(entries)
        )
    }
}
