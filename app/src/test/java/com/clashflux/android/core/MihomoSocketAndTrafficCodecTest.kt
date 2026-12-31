package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class MihomoSocketAndTrafficCodecTest {
    @Test
    fun `decodeScaledTraffic decodes raw bytes KiB MiB and GiB scale tags`() {
        assertEquals(0L, MihomoSocketAndTrafficCodec.decodeScaledTraffic(0L))
        assertEquals(512L, MihomoSocketAndTrafficCodec.decodeScaledTraffic(512L))

        val kibRaw = (1L shl 30) or 100L
        assertEquals(1024L, MihomoSocketAndTrafficCodec.decodeScaledTraffic(kibRaw))

        val mibRaw = (2L shl 30) or 150L
        assertEquals((150L shl 20) / 100L, MihomoSocketAndTrafficCodec.decodeScaledTraffic(mibRaw))

        val gibRaw = (3L shl 30) or 200L
        assertEquals((200L shl 30) / 100L, MihomoSocketAndTrafficCodec.decodeScaledTraffic(gibRaw))
    }

    @Test
    fun `decodePackedTrafficPair unpacks unsigned upper 32 bits as upload and lower 32 bits as download`() {
        assertEquals(0L to 0L, MihomoSocketAndTrafficCodec.decodePackedTrafficPair(0L))

        val upRaw = (3L shl 30) or 100L // bit 31 set, tests unsigned shift
        val downRaw = (2L shl 30) or 250L
        val packed = (upRaw shl 32) or (downRaw and 0xFFFFFFFFL)

        val (upBytes, downBytes) = MihomoSocketAndTrafficCodec.decodePackedTrafficPair(packed)
        assertEquals((100L shl 30) / 100L, upBytes)
        assertEquals((250L shl 20) / 100L, downBytes)
    }

    @Test
    fun `parseInetSocketAddress parses valid IPv4 and bracketed IPv6 literals`() {
        val ipv4 = MihomoSocketAndTrafficCodec.parseInetSocketAddress("192.168.1.10:8080")
        assertNotNull(ipv4)
        assertEquals(InetAddress.getByName("192.168.1.10"), ipv4?.address)
        assertEquals(8080, ipv4?.port)

        val ipv4EdgePorts = MihomoSocketAndTrafficCodec.parseInetSocketAddress("  127.0.0.1:0  ")
        assertNotNull(ipv4EdgePorts)
        assertEquals(0, ipv4EdgePorts?.port)

        val ipv4MaxPort = MihomoSocketAndTrafficCodec.parseInetSocketAddress("8.8.8.8:65535")
        assertNotNull(ipv4MaxPort)
        assertEquals(65535, ipv4MaxPort?.port)

        val ipv6 = MihomoSocketAndTrafficCodec.parseInetSocketAddress("[::1]:443")
        assertNotNull(ipv6)
        assertEquals(InetAddress.getByName("::1"), ipv6?.address)
        assertEquals(443, ipv6?.port)

        val ipv6Full = MihomoSocketAndTrafficCodec.parseInetSocketAddress("[2001:db8::1]:8443")
        assertNotNull(ipv6Full)
        assertEquals(InetAddress.getByName("2001:db8::1"), ipv6Full?.address)
        assertEquals(8443, ipv6Full?.port)
    }

    @Test
    fun `parseInetSocketAddress rejects invalid ports malformed endpoints and domain names`() {
        val invalidEndpoints =
            listOf(
                "",
                "   ",
                "127.0.0.1",
                ":8080",
                "127.0.0.1:",
                "127.0.0.1:-1",
                "127.0.0.1:65536",
                "127.0.0.1:abc",
                "[::1]:-1",
                "[::1]:65536",
                "[::1]:notaport",
                "[]:80",
                "[:]:80",
                "[::1]443",
                "[127.0.0.1]:80",
                "2001:db8::1:443",
                "127.0.0.1]:80",
                "example.com:443",
                "[example.com]:443",
            )
        invalidEndpoints.forEach { endpoint ->
            assertNull("Expected null for invalid endpoint '$endpoint'", MihomoSocketAndTrafficCodec.parseInetSocketAddress(endpoint))
        }
    }

    @Test
    fun `resolveSocketUid returns -1 when ConnectivityManager is null or unavailable on JVM`() {
        assertEquals(
            -1,
            MihomoSocketAndTrafficCodec.resolveSocketUid(
                cm = null,
                protocol = 6,
                source = "127.0.0.1:12345",
                target = "1.1.1.1:443",
            ),
        )
        assertEquals(
            -1,
            MihomoSocketAndTrafficCodec.resolveSocketUid(
                cm = null,
                protocol = 17,
                source = "malformed",
                target = "also-malformed",
            ),
        )
    }
}
