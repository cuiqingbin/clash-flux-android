package com.clashflux.android.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 流式代理协议族解析器：负责 VLESS、Trojan、Shadowsocks（含插件）与 VMess 节点 URI 解析。
 */
internal object VlessStreamProtocolParsers {
    fun parseVless(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        val parsed = VlessParserUriCodec.parseStandardUri(uriString, "vless://", "VLESS 节点 $index") ?: return null
        val q = parsed.queryParams
        val type = q["type"] ?: "tcp"
        val encryption = q["encryption"]
        val packetEncoding = q["packetencoding"] ?: q["packet-encoding"] ?: "xudp"
        val security = q["security"] ?: "none"
        val flow = q["flow"]
        val sni = q["sni"] ?: q["host"]
        val fp = q["fp"] ?: "chrome"
        val pbk = q["pbk"]
        val sid = q["sid"]

        val map =
            linkedMapOf<String, Any>(
                "name" to parsed.remark,
                "type" to "vless",
                "server" to parsed.server,
                "port" to parsed.port,
                "uuid" to parsed.userInfo,
                "udp" to true,
            )

        if (!encryption.isNullOrEmpty() && !encryption.equals("none", ignoreCase = true)) {
            map["encryption"] = encryption
        }
        if (packetEncoding.isNotEmpty()) map["packet-encoding"] = packetEncoding
        if (type.isNotEmpty()) map["network"] = type
        if (!flow.isNullOrEmpty()) map["flow"] = flow

        val isTls = security.equals("tls", ignoreCase = true) || security.equals("reality", ignoreCase = true)
        if (isTls) {
            map["tls"] = true
            if (!sni.isNullOrEmpty()) map["servername"] = sni
            if (fp.isNotEmpty()) map["client-fingerprint"] = fp
        }

        if (VlessParserUriCodec.isTruthyParam(q["allowinsecure"]) || VlessParserUriCodec.isTruthyParam(q["insecure"])) {
            map["skip-cert-verify"] = true
        }

        if (security.equals("reality", ignoreCase = true) && !pbk.isNullOrEmpty()) {
            val realityMap = linkedMapOf("public-key" to pbk)
            if (!sid.isNullOrEmpty()) realityMap["short-id"] = sid
            map["reality-opts"] = realityMap
        }

        VlessParserUriCodec.applyTransportOptions(map, type, q, sni)
        return map
    }

    fun parseTrojan(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        val parsed = VlessParserUriCodec.parseStandardUri(uriString, "trojan://", "Trojan 节点 $index") ?: return null
        val q = parsed.queryParams
        val sni = q["sni"] ?: q["peer"] ?: parsed.server
        val type = q["type"] ?: "tcp"

        val map =
            linkedMapOf<String, Any>(
                "name" to parsed.remark,
                "type" to "trojan",
                "server" to parsed.server,
                "port" to parsed.port,
                "password" to parsed.userInfo,
                "udp" to true,
                "sni" to sni,
            )
        if (type.isNotEmpty()) map["network"] = type
        if (VlessParserUriCodec.isTruthyParam(q["allowinsecure"]) || VlessParserUriCodec.isTruthyParam(q["insecure"])) {
            map["skip-cert-verify"] = true
        }
        q["fp"]?.takeIf { it.isNotEmpty() }?.let { map["client-fingerprint"] = it }
        VlessParserUriCodec.applyTransportOptions(map, type, q, sni)
        return map
    }

    fun parseShadowsocks(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        return try {
            val parts = VlessParserUriCodec.splitUriParts(uriString, "ss://", "SS 节点 $index") ?: return null
            val mainPart = parts.authorityPart
            val queryParams = parts.queryParams
            val atIdx = mainPart.lastIndexOf('@')

            val cipher: String
            val password: String
            val server: String
            val port: Int

            if (atIdx != -1) {
                val userPart = mainPart.substring(0, atIdx)
                val decodedUser =
                    VlessParserUriCodec.decodeBase64Utf8(userPart)?.takeIf { it.contains(':') }
                        ?: VlessParserUriCodec.percentDecodeUtf8(userPart)
                val colon = decodedUser.indexOf(':')
                if (colon == -1) return null
                cipher = decodedUser.substring(0, colon)
                password = decodedUser.substring(colon + 1)
                val (s, p) = VlessParserUriCodec.parseHostPort(mainPart.substring(atIdx + 1)) ?: return null
                server = s
                port = p
            } else {
                val decoded = VlessParserUriCodec.decodeBase64Utf8(mainPart) ?: return null
                val at = decoded.lastIndexOf('@')
                if (at == -1) return null
                val user = decoded.substring(0, at)
                val colon = user.indexOf(':')
                if (colon == -1) return null
                cipher = user.substring(0, colon)
                password = user.substring(colon + 1)
                val (s, p) = VlessParserUriCodec.parseHostPort(decoded.substring(at + 1)) ?: return null
                server = s
                port = p
            }

            val map =
                linkedMapOf<String, Any>(
                    "name" to parts.remark,
                    "type" to "ss",
                    "server" to server,
                    "port" to port,
                    "cipher" to cipher,
                    "password" to password,
                    "udp" to true,
                )
            applyShadowsocksPlugin(map, queryParams["plugin"])
            map
        } catch (_: Exception) {
            null
        }
    }

    private fun applyShadowsocksPlugin(
        map: MutableMap<String, Any>,
        rawPlugin: String?,
    ) {
        val pluginSpec = rawPlugin?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val parts = pluginSpec.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return

        val rawName = parts.first().lowercase()
        val normalizedPlugin =
            when (rawName) {
                "obfs-local", "simple-obfs", "obfs" -> "obfs"
                else -> rawName
            }

        val pluginOpts = linkedMapOf<String, Any>()
        for (opt in parts.drop(1)) {
            val eqIdx = opt.indexOf('=')
            if (eqIdx == -1) {
                when (opt.lowercase()) {
                    "tls" -> pluginOpts["tls"] = true
                    "mux" -> pluginOpts["mux"] = true
                }
                continue
            }
            val key = opt.substring(0, eqIdx).trim().lowercase()
            val value = opt.substring(eqIdx + 1).trim()
            if (value.isEmpty()) continue

            when (normalizedPlugin) {
                "obfs" -> {
                    when (key) {
                        "obfs", "mode" -> pluginOpts["mode"] = value
                        "obfs-host", "host" -> pluginOpts["host"] = value
                        else -> pluginOpts[key] = value
                    }
                }

                "v2ray-plugin" -> {
                    when (key) {
                        "tls" -> {
                            pluginOpts["tls"] = VlessParserUriCodec.isTruthyParam(value)
                        }

                        "skip-cert-verify", "allowinsecure" -> {
                            pluginOpts["skip-cert-verify"] = VlessParserUriCodec.isTruthyParam(value)
                        }

                        else -> {
                            pluginOpts[key] = value
                        }
                    }
                }

                else -> {
                    pluginOpts[key] = value
                }
            }
        }

        map["plugin"] = normalizedPlugin
        if (pluginOpts.isNotEmpty()) {
            map["plugin-opts"] = pluginOpts
        }
    }

    fun parseVmess(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        return try {
            val withoutScheme = uriString.substring(8).trim()
            val jsonStr = VlessParserUriCodec.decodeBase64Utf8(withoutScheme) ?: return null
            val json: JsonObject = Json.parseToJsonElement(jsonStr).jsonObject

            fun str(
                key: String,
                default: String = "",
            ): String {
                val el: JsonElement = json[key] ?: return default
                return (el as? JsonPrimitive)?.content ?: default
            }

            fun intVal(
                key: String,
                default: Int,
            ): Int {
                val el = json[key] as? JsonPrimitive ?: return default
                return el.intOrNull ?: el.content.toIntOrNull() ?: default
            }

            val server = str("add")
            val uuid = str("id")
            if (server.isBlank() || uuid.isBlank()) return null

            val remarks = str("ps").ifBlank { "VMess 节点 $index" }
            val port = intVal("port", 443)
            if (port !in 1..65535) return null
            val alterId = intVal("aid", 0)
            val net = str("net", "tcp")
            val tls = str("tls")
            val host = str("host")
            val sni = str("sni").ifBlank { host }
            val path = str("path")
            val scy = str("scy").ifBlank { "auto" }

            val map =
                linkedMapOf<String, Any>(
                    "name" to remarks,
                    "type" to "vmess",
                    "server" to server,
                    "port" to port,
                    "uuid" to uuid,
                    "alterId" to alterId,
                    "cipher" to scy,
                    "udp" to true,
                )
            if (net.isNotEmpty()) map["network"] = net
            if (tls.equals("tls", ignoreCase = true)) {
                map["tls"] = true
                if (sni.isNotEmpty()) map["servername"] = sni
            }
            VlessParserUriCodec.applyTransportOptions(
                map = map,
                type = net,
                path = path,
                wsHost = host,
                grpcServiceName = path,
            )
            map
        } catch (_: Exception) {
            null
        }
    }
}
