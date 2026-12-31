package com.clashflux.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared OkHttp base instance and underlying-network-aware TCP probe utilities.
 */
object NetworkClients {
    private val ipv4LiteralRegex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * Application-wide base client sharing one connection pool and dispatcher across repositories,
     * controller calls, and network probes. Derive call-specific clients with `newBuilder()`.
     */
    val baseClient: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()

    /**
     * 仅当 [address] 为可全局路由的公网 IP 地址时返回 true。
     * 拦截回环、链路本地、私网、未指定、组播、CGNAT (100.64.0.0/10)、Fake-IP/基准测试 (198.18.0.0/15)、
     * 文档与测试保留 IPv4 (192.0.0.0/24、192.0.2.0/24、198.51.100.0/24、203.0.113.0/24)、
     * 保留 IPv4 (0.0.0.0/8、240.0.0.0/4)、IPv6 唯一本地 (fc00::/7)、丢弃前缀 (100::/64)、
     * 基准测试 (2001:2::/48)、文档地址 (2001:db8::/32)、IPv4 兼容 (::/96)、NAT64 (64:ff9b::/96、
     * 64:ff9b:1::/48)、SIIT IPv4 转换 (::ffff:0:0:0/96)、6to4 (2002::/16)、Teredo (2001:0000::/32)，
     * 以及封装了非公网 IPv4 的 IPv4 映射 IPv6 地址 (::ffff:0:0/96)。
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

    private fun isPublicIpv4(
        b0Raw: Byte,
        b1Raw: Byte,
        b2Raw: Byte,
        b3Raw: Byte,
    ): Boolean {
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
        if (b0 == 192 && b1 == 0 && b2 == 0) return false // 192.0.0.0/24 (IETF Protocol Assignments)
        if (b0 == 192 && b1 == 0 && b2 == 2) return false // 192.0.2.0/24 (TEST-NET-1)
        if (b0 == 192 && b1 == 168) return false // 192.168.0.0/16
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // 198.18.0.0/15 (Fake-IP / benchmark)
        if (b0 == 198 && b1 == 51 && b2 == 100) return false // 198.51.100.0/24 (TEST-NET-2)
        if (b0 == 203 && b1 == 0 && b2 == 113) return false // 203.0.113.0/24 (TEST-NET-3)
        if ((b0 and 0xF0) == 224) return false // 224.0.0.0/4 (multicast)
        if ((b0 and 0xF0) == 240) return false // 240.0.0.0/4 (reserved / broadcast)
        // 保留显式四字节签名并避免未使用参数告警
        return b2 in 0..255 && b3 in 0..255
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF

        // 唯一本地地址 fc00::/7
        if ((b0 and 0xFE) == 0xFC) return false
        // 链路本地地址 fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // 组播地址 ff00::/8
        if (b0 == 0xFF) return false
        // 丢弃前缀 100::/64 (RFC 6666)
        if (b0 == 0x01 && b1 == 0x00 && (2..7).all { bytes[it].toInt() == 0 }) return false
        // NAT64 Well-Known 前缀 64:ff9b::/96 (RFC 6052)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4..11).all { bytes[it].toInt() == 0 }) return false
        // NAT64 Local-Use 前缀 64:ff9b:1::/48 (RFC 8215)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) return false
        // 6to4 过渡前缀 2002::/16 (RFC 3056)
        if (b0 == 0x20 && b1 == 0x02) return false
        // Teredo 隧道前缀 2001:0000::/32 (RFC 4380)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        // 基准测试前缀 2001:2::/48 (RFC 5180)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return false
        // 文档地址前缀 2001:db8::/32 (RFC 3849)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false

        // IPv4 映射 IPv6 ::ffff:0:0/96
        val isIpv4Mapped =
            (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }

        // SIIT IPv4 转换地址 ::ffff:0:0:0/96 (RFC 2765)
        val isIpv4Translated =
            (0..7).all { bytes[it].toInt() == 0 } &&
                (bytes[8].toInt() and 0xFF) == 0xFF &&
                (bytes[9].toInt() and 0xFF) == 0xFF &&
                bytes[10].toInt() == 0 &&
                bytes[11].toInt() == 0
        if (isIpv4Translated) {
            return false
        }

        // 已废弃的 IPv4 兼容 IPv6 ::/96（包含 :: 与 ::1）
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
    fun publicOnlyDns(delegate: Dns = Dns.SYSTEM): Dns =
        object : Dns {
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
    fun publicOnlyHostInterceptor(): Interceptor =
        Interceptor { chain ->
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
        executor: ExecutorService = baseClient.dispatcher.executorService,
    ): Int {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535 || timeoutMs <= 0) return -1

        val activeSocket = AtomicReference<Socket?>(null)
        return try {
            withTimeoutOrNull(timeoutMs.toLong()) {
                suspendCancellableCoroutine { cont ->
                    val future =
                        executor.submit {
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
