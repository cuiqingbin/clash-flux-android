package com.clashflux.android.core

import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkClientsTest {

    @Test
    fun `baseClient disables SSL downgrade redirects`() {
        assertFalse(NetworkClients.baseClient.followSslRedirects)
    }

    @Test
    fun `isPublicAddress accepts public IPs and rejects private loopback link-local CGNAT and ULA`() {
        val publicAddresses = listOf(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("8.8.8.8"),
            InetAddress.getByName("93.184.216.34"),
            InetAddress.getByName("100.63.255.255"),
            InetAddress.getByName("100.128.0.1"),
            InetAddress.getByName("198.17.255.254"),
            InetAddress.getByName("198.20.0.1"),
            InetAddress.getByName("2606:4700:4700::1111"),
            Inet6Address.getByAddress(
                "mapped-public",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 1, 1, 1, 1),
                null
            )
        )
        publicAddresses.forEach { addr ->
            assertTrue("Expected public address: $addr", NetworkClients.isPublicAddress(addr))
        }

        val blockedAddresses = listOf(
            InetAddress.getByName("0.0.0.0"),
            InetAddress.getByName("0.1.2.3"),
            InetAddress.getByName("10.0.0.1"),
            InetAddress.getByName("100.64.0.1"),
            InetAddress.getByName("100.127.255.254"),
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("127.255.255.254"),
            InetAddress.getByName("169.254.169.254"),
            InetAddress.getByName("172.16.0.1"),
            InetAddress.getByName("172.31.255.254"),
            InetAddress.getByName("192.168.1.1"),
            InetAddress.getByName("198.18.0.1"),
            InetAddress.getByName("198.19.255.254"),
            InetAddress.getByName("224.0.0.1"),
            InetAddress.getByName("240.0.0.1"),
            InetAddress.getByName("255.255.255.255"),
            InetAddress.getByName("::"),
            InetAddress.getByName("::1"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("fc00::1"),
            InetAddress.getByName("fd12:3456:789a::1"),
            InetAddress.getByName("ff02::1"),
            Inet6Address.getByAddress(
                "mapped-loopback",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1),
                null
            ),
            Inet6Address.getByAddress(
                "mapped-private",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 10, 0, 0, 1),
                null
            ),
            Inet6Address.getByAddress(
                "mapped-cgnat",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 100, 64, 0, 1),
                null
            ),
            Inet6Address.getByAddress(
                "mapped-benchmark",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 198.toByte(), 18, 0, 1),
                null
            ),
            Inet6Address.getByAddress(
                "compat-loopback",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1),
                null
            ),
            Inet6Address.getByAddress(
                "compat-benchmark",
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 198.toByte(), 18, 0, 1),
                null
            )
        )
        blockedAddresses.forEach { addr ->
            assertFalse("Expected blocked non-public address: $addr", NetworkClients.isPublicAddress(addr))
        }
    }

    @Test
    fun `publicOnlyDns allows pure public results and blocks private or dual-stack mixed results`() {
        val publicDns = NetworkClients.publicOnlyDns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(
                    InetAddress.getByName("1.1.1.1"),
                    InetAddress.getByName("2606:4700:4700::1111")
                )
            }
        )
        assertEquals(2, publicDns.lookup("public.example.com").size)

        val mixedDns = NetworkClients.publicOnlyDns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(
                    InetAddress.getByName("1.1.1.1"),
                    InetAddress.getByName("127.0.0.1")
                )
            }
        )
        val mixedFailure = runCatching { mixedDns.lookup("rebind.example.com") }
        assertTrue(mixedFailure.isFailure)
        assertTrue(mixedFailure.exceptionOrNull() is UnknownHostException)

        val emptyDns = NetworkClients.publicOnlyDns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = emptyList()
            }
        )
        val emptyFailure = runCatching { emptyDns.lookup("empty.example.com") }
        assertTrue(emptyFailure.isFailure)
        assertTrue(emptyFailure.exceptionOrNull() is UnknownHostException)
    }

    @Test
    fun `measureTcpConnect uses custom resolver and socketFactory within remaining budget`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val resolverCalls = AtomicInteger(0)
            val customSocketCreated = AtomicInteger(0)
            val delay = NetworkClients.measureTcpConnect(
                host = "custom.probe.test",
                port = server.localPort,
                timeoutMs = 2000,
                resolver = { host ->
                    assertEquals("custom.probe.test", host)
                    resolverCalls.incrementAndGet()
                    InetAddress.getByName("127.0.0.1")
                },
                socketFactory = {
                    customSocketCreated.incrementAndGet()
                    Socket()
                }
            )
            assertTrue("Expected positive delay, got $delay", delay > 0)
            assertEquals(1, resolverCalls.get())
            assertEquals(1, customSocketCreated.get())
        }
    }

    @Test
    fun `measureTcpConnect aborts when DNS resolution consumes timeout budget or fails`() = runBlocking {
        val fakeClock = AtomicLong(1000L)
        val socketAttempts = AtomicInteger(0)
        val exhaustedDelay = NetworkClients.measureTcpConnect(
            host = "slow.dns.test",
            port = 443,
            timeoutMs = 3000,
            nowMs = { fakeClock.get() },
            resolver = {
                fakeClock.addAndGet(3100L)
                InetAddress.getByName("127.0.0.1")
            },
            socketFactory = {
                socketAttempts.incrementAndGet()
                Socket()
            }
        )
        assertEquals(-1, exhaustedDelay)
        assertEquals(0, socketAttempts.get())

        val failedDns = NetworkClients.measureTcpConnect(
            host = "missing.example.invalid",
            port = 443,
            timeoutMs = 1500,
            resolver = { throw UnknownHostException("NXDOMAIN") }
        )
        assertEquals(-1, failedDns)
        assertEquals(-1, NetworkClients.measureTcpConnect(host = "", port = 443))
        assertEquals(-1, NetworkClients.measureTcpConnect(host = "127.0.0.1", port = 70000))
    }

    @Test
    fun `measureTcpConnect enforces timeout even if blocking resolver hangs`() = runBlocking {
        val timedOut = NetworkClients.measureTcpConnect(
            host = "hanging.dns.test",
            port = 443,
            timeoutMs = 120,
            resolver = {
                Thread.sleep(2000)
                InetAddress.getByName("127.0.0.1")
            }
        )
        assertEquals(-1, timedOut)
    }

    @Test
    fun `measureTcpConnect propagates CancellationException instead of returning -1`() = runBlocking {
        var caughtCancellation = false
        try {
            NetworkClients.measureTcpConnect(
                host = "cancelled.dns.test",
                port = 443,
                timeoutMs = 1000,
                resolver = { throw kotlinx.coroutines.CancellationException("cancelled") }
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancellation = true
        }
        assertTrue("Expected CancellationException to propagate", caughtCancellation)
    }
}
