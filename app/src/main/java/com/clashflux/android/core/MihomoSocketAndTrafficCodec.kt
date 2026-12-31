package com.clashflux.android.core

import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Process
import com.github.kr328.clash.core.bridge.TunInterface
import java.lang.ref.WeakReference
import java.net.InetSocketAddress

/**
 * Decodes scaled Mihomo traffic counters and resolves Android socket UIDs from endpoint strings.
 */
internal object MihomoSocketAndTrafficCodec {
    internal fun createTunInterface(vpnService: VpnService): TunInterface {
        val serviceRef = WeakReference(vpnService)
        val connectivityManager = vpnService.applicationContext.getSystemService(ConnectivityManager::class.java)
        return object : TunInterface {
            override fun markSocket(fd: Int) {
                serviceRef.get()?.protect(fd)
            }

            override fun querySocketUid(
                protocol: Int,
                source: String,
                target: String,
            ): Int = resolveSocketUid(connectivityManager, protocol, source, target)
        }
    }

    internal fun resolveSocketUid(
        cm: ConnectivityManager?,
        protocol: Int,
        source: String,
        target: String,
    ): Int {
        if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return try {
            val srcAddr = parseInetSocketAddress(source) ?: return -1
            val dstAddr = parseInetSocketAddress(target) ?: return -1
            val uid = cm.getConnectionOwnerUid(protocol, srcAddr, dstAddr)
            if (uid == Process.INVALID_UID) -1 else uid
        } catch (_: Throwable) {
            -1
        }
    }

    internal fun parseInetSocketAddress(endpoint: String): InetSocketAddress? {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return null
        val (host, portStr) =
            if (trimmed.startsWith("[")) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1) return null
                if (trimmed.getOrNull(closeIdx + 1) != ':') return null
                val h = trimmed.substring(1, closeIdx)
                if (h.isBlank() || !h.contains(':')) return null
                h to trimmed.substring(closeIdx + 2)
            } else {
                val colonIdx = trimmed.lastIndexOf(':')
                if (colonIdx <= 0) return null
                val h = trimmed.substring(0, colonIdx)
                if (h.contains(':') || h.contains('[') || h.contains(']')) return null
                h to trimmed.substring(colonIdx + 1)
            }
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 0..65535) return null
        val address = NetworkClients.parseIpLiteralOrNull(host) ?: return null
        return InetSocketAddress(address, port)
    }

    internal fun decodeScaledTraffic(v: Long): Long {
        val tag = ((v ushr 30) and 0x3L).toInt()
        val value = v and 0x3FFFFFFFL
        return when (tag) {
            3 -> (value shl 30) / 100L
            2 -> (value shl 20) / 100L
            1 -> (value shl 10) / 100L
            else -> value
        }
    }

    internal fun decodePackedTrafficPair(raw: Long): Pair<Long, Long> {
        val upRaw = raw ushr 32
        val downRaw = raw and 0xFFFFFFFFL
        return Pair(decodeScaledTraffic(upRaw), decodeScaledTraffic(downRaw))
    }
}
