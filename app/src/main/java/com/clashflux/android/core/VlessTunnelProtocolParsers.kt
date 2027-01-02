package com.clashflux.android.core

/**
 * 隧道与传统代理协议族解析器：负责 Hysteria2、TUIC、WireGuard 与 SOCKS5 节点 URI 解析。
 */
internal object VlessTunnelProtocolParsers {
    fun parseHysteria2(
        uriString: String,
        schemePrefix: String,
        index: Int,
    ): Map<String, Any>? {
        val parsed = VlessParserUriCodec.parseStandardUri(uriString, schemePrefix, "Hysteria2 节点 $index") ?: return null
        val q = parsed.queryParams
        val sni = q["sni"] ?: q["peer"] ?: parsed.server
        val insecure = VlessParserUriCodec.isTruthyParam(q["insecure"]) || VlessParserUriCodec.isTruthyParam(q["allowinsecure"])

        val map =
            linkedMapOf<String, Any>(
                "name" to parsed.remark,
                "type" to "hysteria2",
                "server" to parsed.server,
                "port" to parsed.port,
                "password" to parsed.userInfo,
                "sni" to sni,
            )
        if (insecure) map["skip-cert-verify"] = true
        q["obfs"]?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }?.let { map["obfs"] = it }
        q["obfs-password"]?.takeIf { it.isNotEmpty() }?.let { map["obfs-password"] = it }
        q["up"]?.takeIf { it.isNotEmpty() }?.let { map["up"] = it }
            ?: q["upmbps"]?.takeIf { it.isNotEmpty() }?.let { map["up"] = "$it Mbps" }
        q["down"]?.takeIf { it.isNotEmpty() }?.let { map["down"] = it }
            ?: q["downmbps"]?.takeIf { it.isNotEmpty() }?.let { map["down"] = "$it Mbps" }
        q["pinsha256"]?.takeIf { it.isNotEmpty() }?.let { map["fingerprint"] = it }
        q["mport"]?.takeIf { it.isNotEmpty() }?.let { map["ports"] = it }
        q["hop-interval"]?.takeIf { it.isNotEmpty() }?.let { rawHop ->
            map["hop-interval"] = rawHop.toIntOrNull() ?: rawHop
        }
        VlessParserUriCodec.applyAlpnParam(map, q["alpn"])
        return map
    }

    fun parseTuic(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        val parsed = VlessParserUriCodec.parseStandardUri(uriString, "tuic://", "TUIC 节点 $index") ?: return null
        val q = parsed.queryParams
        val colonIdx = parsed.userInfo.indexOf(':')
        val uuid: String
        val password: String?
        if (colonIdx != -1) {
            uuid = parsed.userInfo.substring(0, colonIdx).trim()
            password = parsed.userInfo.substring(colonIdx + 1)
        } else {
            uuid = parsed.userInfo.trim()
            password = q["password"]
        }
        if (uuid.isEmpty()) return null

        val map =
            linkedMapOf<String, Any>(
                "name" to parsed.remark,
                "type" to "tuic",
                "server" to parsed.server,
                "port" to parsed.port,
                "uuid" to uuid,
                "udp" to true,
            )
        password?.takeIf { it.isNotEmpty() }?.let { map["password"] = it }
        (q["sni"] ?: q["peer"])?.takeIf { it.isNotEmpty() }?.let { map["sni"] = it }
        VlessParserUriCodec.applyAlpnParam(map, q["alpn"])
        (q["congestion_control"] ?: q["congestion-controller"])?.takeIf { it.isNotEmpty() }?.let {
            map["congestion-controller"] = it
        }
        (q["udp_relay_mode"] ?: q["udp-relay-mode"])?.takeIf { it.isNotEmpty() }?.let {
            map["udp-relay-mode"] = it
        }
        if (VlessParserUriCodec.isTruthyParam(q["allow_insecure"]) ||
            VlessParserUriCodec.isTruthyParam(q["allowinsecure"]) ||
            VlessParserUriCodec.isTruthyParam(q["insecure"])
        ) {
            map["skip-cert-verify"] = true
        }
        if (VlessParserUriCodec.isTruthyParam(q["disable_sni"]) || VlessParserUriCodec.isTruthyParam(q["disable-sni"])) {
            map["disable-sni"] = true
        }
        if (VlessParserUriCodec.isTruthyParam(q["reduce_rtt"]) || VlessParserUriCodec.isTruthyParam(q["reduce-rtt"])) {
            map["reduce-rtt"] = true
        }
        return map
    }

    fun parseWireguard(
        uriString: String,
        schemePrefix: String,
        index: Int,
    ): Map<String, Any>? {
        val parsed =
            VlessParserUriCodec.parseStandardUri(uriString, schemePrefix, "WireGuard 节点 $index", defaultPort = 51820)
                ?: return null
        val q = parsed.queryParams
        val publicKey =
            (q["publickey"] ?: q["public-key"] ?: q["peer_public_key"])
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null

        val map =
            linkedMapOf<String, Any>(
                "name" to parsed.remark,
                "type" to "wireguard",
                "server" to parsed.server,
                "port" to parsed.port,
                "private-key" to parsed.userInfo,
                "public-key" to publicKey,
                "udp" to true,
            )

        val addressEntries =
            (q["address"] ?: "")
                .split(",")
                .map { it.trim().substringBefore("/") }
                .filter { it.isNotEmpty() }
        val ipv4 =
            q["ip"]?.trim()?.substringBefore("/")?.takeIf { it.isNotEmpty() }
                ?: addressEntries.firstOrNull { !it.contains(':') }
        val ipv6 =
            q["ipv6"]?.trim()?.substringBefore("/")?.takeIf { it.isNotEmpty() }
                ?: addressEntries.firstOrNull { it.contains(':') }
        ipv4?.let { map["ip"] = it }
        ipv6?.let { map["ipv6"] = it }

        (q["presharedkey"] ?: q["preshared-key"] ?: q["psk"])?.takeIf { it.isNotEmpty() }?.let {
            map["preshared-key"] = it
        }
        q["mtu"]?.toIntOrNull()?.takeIf { it > 0 }?.let { map["mtu"] = it }
        q["reserved"]?.takeIf { it.isNotEmpty() }?.let { raw ->
            val bytes = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
            if (bytes.isNotEmpty()) map["reserved"] = bytes
        }
        return map
    }

    fun parseSocks5(
        uriString: String,
        schemePrefix: String,
        index: Int,
    ): Map<String, Any>? {
        val parts = VlessParserUriCodec.splitUriParts(uriString, schemePrefix, "SOCKS5 节点 $index") ?: return null
        val q = parts.queryParams
        val authority = parts.authorityPart.trim()
        if (authority.isEmpty()) return null

        var username: String? = null
        var password: String? = null
        val hostPortRaw: String

        val atIdx = authority.lastIndexOf('@')
        if (atIdx != -1) {
            val userPart = authority.substring(0, atIdx).trim()
            hostPortRaw = authority.substring(atIdx + 1).trim()
            val decodedUser =
                if (!userPart.contains(':')) {
                    VlessParserUriCodec.decodeBase64Utf8(userPart)?.takeIf { it.contains(':') }
                        ?: VlessParserUriCodec.percentDecodeUtf8(userPart)
                } else {
                    VlessParserUriCodec.percentDecodeUtf8(userPart)
                }
            val colonIdx = decodedUser.indexOf(':')
            if (colonIdx != -1) {
                username = decodedUser.substring(0, colonIdx)
                password = decodedUser.substring(colonIdx + 1)
            } else if (decodedUser.isNotEmpty()) {
                username = decodedUser
            }
        } else {
            val decodedFull = VlessParserUriCodec.decodeBase64Utf8(authority)?.takeIf { it.contains('@') }
            if (decodedFull != null) {
                val innerAt = decodedFull.lastIndexOf('@')
                val userPart = decodedFull.substring(0, innerAt)
                hostPortRaw = decodedFull.substring(innerAt + 1)
                val colonIdx = userPart.indexOf(':')
                if (colonIdx != -1) {
                    username = userPart.substring(0, colonIdx)
                    password = userPart.substring(colonIdx + 1)
                } else if (userPart.isNotEmpty()) {
                    username = userPart
                }
            } else {
                hostPortRaw = authority
            }
        }

        val (server, port) = VlessParserUriCodec.parseHostPort(hostPortRaw, defaultPort = 1080) ?: return null
        val map =
            linkedMapOf<String, Any>(
                "name" to parts.remark,
                "type" to "socks5",
                "server" to server,
                "port" to port,
                "udp" to true,
            )
        username?.takeIf { it.isNotEmpty() }?.let { map["username"] = it }
        password?.takeIf { it.isNotEmpty() }?.let { map["password"] = it }
        val useTls = VlessParserUriCodec.isTruthyParam(q["tls"]) || q["security"].equals("tls", ignoreCase = true)
        if (useTls) {
            map["tls"] = true
            (q["sni"] ?: q["peer"])?.takeIf { it.isNotEmpty() }?.let { map["sni"] = it }
            if (VlessParserUriCodec.isTruthyParam(q["allowinsecure"]) || VlessParserUriCodec.isTruthyParam(q["insecure"])) {
                map["skip-cert-verify"] = true
            }
        }
        return map
    }
}
