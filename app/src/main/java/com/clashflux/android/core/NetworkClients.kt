package com.clashflux.android.core

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * Shared OkHttp base instance and underlying-network-aware TCP probe utilities.
 */
object NetworkClients {

    private val ipv4LiteralRegex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * Application-wide base client sharing one connection pool and dispatcher across repositories,
     * controller calls, and network probes. Derive call-specific clients with `newBuilder()`.
     */
    val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    /**
     * Returns true only when [address] is a globally routable public IP address.
     * Rejects loopback, link-local, site-local/private, any-local, multicast, CGNAT (100.64.0.0/10),
     * Fake-IP/benchmark (198.18.0.0/15), reserved IPv4 (0.0.0.0/8, 240.0.0.0/4), IPv6 unique-local
     * (fc00::/7), deprecated IPv4-compatible IPv6 (::/96), and IPv4-mapped IPv6 addresses wrapping
     * non-public IPv4 ranges.
     */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isAnyLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }

        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes[0], bytes[1], bytes[2], bytes[3])
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(b0Raw: Byte, b1Raw: Byte, b2Raw: Byte, b3Raw: Byte): Boolean {
        val b0 = b0Raw.toInt() and 0xFF
        val b1 = b1Raw.toInt() and 0xFF
        val b2 = b2Raw.toInt() and 0xFF
        val b3 = b3Raw.toInt() and 0xFF

        if (b0 == 0) return false // 0.0.0.0/8
        if (b0 == 10) return false // 10.0.0.0/8
        if (b0 == 100 && (b1 and 0xC0) == 64) return false // 100.64.0.0/10 (CGNAT)
        if (b0 == 127) return false // 127.0.0.0/8 (loopback)
        if (b0 == 169 && b1 == 254) return false // 169.254.0.0/16 (link-local)
        if (b0 == 172 && (b1 and 0xF0) == 16) return false // 172.16.0.0/12
        if (b0 == 192 && b1 == 168) return false // 192.168.0.0/16
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // 198.18.0.0/15 (Fake-IP / benchmark)
        if ((b0 and 0xF0) == 224) return false // 224.0.0.0/4 (multicast)
        if ((b0 and 0xF0) == 240) return false // 240.0.0.0/4 (reserved / broadcast)
        // Guard against unused-parameter warnings while keeping explicit quad signature
        return b2 in 0..255 && b3 in 0..255
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        // Unique local address fc00::/7
        if ((b0 and 0xFE) == 0xFC) return false
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // Multicast ff00::/8
        if (b0 == 0xFF) return false

        // IPv4-mapped IPv6 ::ffff:0:0/96
        val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }

        // Deprecated IPv4-compatible IPv6 ::/96 (includes :: and ::1)
        if ((0..11).all { bytes[it].toInt() == 0 }) {
            return false
        }

        return true
    }

    /**
     * Parses [host] as an IPv4 or IPv6 literal without triggering DNS resolution.
     * Returns null if [host] is a domain name rather than an IP literal.
     */
    fun parseIpLiteralOrNull(host: String): InetAddress? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return null
        val isIpLiteral = clean.contains(':') || ipv4LiteralRegex.matches(clean)
        if (!isIpLiteral) return null
        return runCatching { InetAddress.getByName(clean) }.getOrNull()
    }

    /**
     * OkHttp [Dns] implementation that validates every resolved address with [isPublicAddress],
     * blocking loopback, LAN, link-local, CGNAT, and dual-stack private records before socket connect.
     */
    fun publicOnlyDns(delegate: Dns = Dns.SYSTEM): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = delegate.lookup(hostname)
            if (addresses.isEmpty()) {
                throw UnknownHostException("无法解析订阅主机地址: $hostname")
            }
            val blocked = addresses.firstOrNull { !isPublicAddress(it) }
            if (blocked != null) {
                throw UnknownHostException("已拦截非公网订阅地址: $hostname")
            }
            return addresses
        }
    }

    /**
     * OkHttp [Interceptor] that blocks direct requests targeting non-public IP literals,
     * covering the case where OkHttp's RouteSelector bypasses [Dns.lookup] for IP literals.
     */
    fun publicOnlyHostInterceptor(): Interceptor = Interceptor { chain ->
        val host = chain.request().url.host
        val literal = parseIpLiteralOrNull(host)
        if (literal != null && !isPublicAddress(literal)) {
            throw UnknownHostException("已拦截非公网订阅地址: $host")
        }
        chain.proceed(chain.request())
    }

    /**
     * Resolves [host] via [resolver] and opens/connects a socket from [socketFactory] within a
     * single combined [timeoutMs] budget so slow DNS resolution cannot hang beyond the timeout.
     */
    suspend fun measureTcpConnect(
        host: String,
        port: Int,
        timeoutMs: Int = 3000,
        nowMs: () -> Long = { System.currentTimeMillis() },
        resolver: (String) -> InetAddress = { InetAddress.getByName(it) },
        socketFactory: () -> Socket = { Socket() },
        executor: ExecutorService = baseClient.dispatcher.executorService
    ): Int {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535 || timeoutMs <= 0) return -1

        val activeSocket = AtomicReference<Socket?>(null)
        return try {
            withTimeoutOrNull(timeoutMs.toLong()) {
                suspendCancellableCoroutine { cont ->
                    val future = executor.submit {
                        try {
                            val start = nowMs()
                            val resolved = resolver(cleanHost)
                            if (!cont.isActive) return@submit

                            val elapsedAfterDns = (nowMs() - start).coerceAtLeast(0L)
                            val remainingMs = (timeoutMs - elapsedAfterDns).toInt()
                            if (remainingMs <= 0) {
                                cont.resume(-1)
                                return@submit
                            }

                            val socket = socketFactory()
                            activeSocket.set(socket)
                            if (!cont.isActive) {
                                runCatching { socket.close() }
                                return@submit
                            }

                            socket.use { s ->
                                s.connect(InetSocketAddress(resolved, port), remainingMs)
                                val rtt = (nowMs() - start).toInt().coerceAtLeast(1)
                                if (cont.isActive) cont.resume(rtt)
                            }
                        } catch (e: CancellationException) {
                            if (cont.isActive) cont.resumeWithException(e)
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(-1)
                        }
                    }
                    cont.invokeOnCancellation {
                        runCatching { activeSocket.getAndSet(null)?.close() }
                        future.cancel(true)
                    }
                }
            } ?: -1
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            -1
        } finally {
            runCatching { activeSocket.getAndSet(null)?.close() }
        }
    }
}
