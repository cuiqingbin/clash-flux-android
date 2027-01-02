package com.clashflux.android.core

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * 代理节点 URI 公共编解码、参数解析、传输选项组装、节点名去重与默认 Clash YAML 模板构建工具。
 */
internal object VlessParserUriCodec {
    internal data class ParsedUriParts(
        val authorityPart: String,
        val queryParams: Map<String, String>,
        val remark: String,
    )

    internal data class StandardUri(
        val userInfo: String,
        val server: String,
        val port: Int,
        val queryParams: Map<String, String>,
        val remark: String,
    )

    private val doubleEncodedParamRegex = Regex("""^[A-Za-z0-9_-]+=.*$""")

    fun deduplicateName(
        baseName: String,
        usedNames: MutableSet<String>,
        nextCounts: MutableMap<String, Int>,
    ): String {
        if (usedNames.add(baseName)) {
            return baseName
        }
        var count = nextCounts.getOrDefault(baseName, 2)
        var candidate = "$baseName ($count)"
        while (!usedNames.add(candidate)) {
            count++
            candidate = "$baseName ($count)"
        }
        nextCounts[baseName] = count + 1
        return candidate
    }

    fun buildClashYaml(
        proxies: List<Map<String, Any>>,
        proxyNames: List<String>,
    ): String {
        val header =
            buildString {
                appendLine("port: 7890")
                appendLine("socks-port: 7891")
                appendLine("mixed-port: 7892")
                appendLine("allow-lan: false")
                appendLine("mode: rule")
                appendLine("log-level: info")
                appendLine("unified-delay: true")
                appendLine("tcp-concurrent: true")
                appendLine(ClashConfigEditor.buildDefaultMobileDnsSection())
                appendLine(ClashConfigEditor.buildDefaultMobileSnifferSection())
            }

        val proxiesYaml = ClashConfigEditor.dumpYamlSection("proxies", proxies)
        val proxyGroupsYaml =
            ClashConfigEditor.dumpYamlSection(
                "proxy-groups",
                listOf(
                    linkedMapOf(
                        "name" to "🚀 节点选择",
                        "type" to "select",
                        "proxies" to (proxyNames + listOf("⚡ 自动选择", "DIRECT")),
                    ),
                    linkedMapOf(
                        "name" to "⚡ 自动选择",
                        "type" to "url-test",
                        "url" to "https://www.gstatic.com/generate_204",
                        "interval" to 300,
                        "proxies" to proxyNames,
                    ),
                ),
            )

        val rulesYaml =
            """
            rules:
              - GEOIP,lan,DIRECT,no-resolve
              - GEOSITE,category-ads-all,REJECT
              - GEOSITE,google,🚀 节点选择
              - GEOSITE,cn,DIRECT
              - GEOIP,CN,DIRECT,no-resolve
              - MATCH,🚀 节点选择
            """.trimIndent()

        return listOf(header.trimEnd(), proxiesYaml, proxyGroupsYaml, rulesYaml).joinToString("\n\n") + "\n"
    }

    fun isTruthyParam(value: String?): Boolean = value == "1" || value.equals("true", ignoreCase = true)

    fun splitUriParts(
        uriString: String,
        schemePrefix: String,
        defaultRemark: String,
    ): ParsedUriParts? {
        if (uriString.length <= schemePrefix.length) return null
        val rawBody = uriString.substring(schemePrefix.length)
        val rawHashIdx = rawBody.indexOf('#')
        val (mainPart, remark) =
            if (rawHashIdx != -1) {
                rawBody.substring(0, rawHashIdx) to
                    percentDecodeUtf8(rawBody.substring(rawHashIdx + 1).trim()).ifEmpty { defaultRemark }
            } else {
                // 仅在查询参数 '?' 之前的权威段内定位最后一个 '@'，避免凭据或查询参数中的 '@' 干扰 '%23' 备注解析
                val queryIdx = rawBody.indexOf('?')
                val authorityEnd = if (queryIdx != -1) queryIdx else rawBody.length
                val lastAuthorityAt = if (authorityEnd > 0) rawBody.lastIndexOf('@', startIndex = authorityEnd - 1) else -1
                val searchStart = if (lastAuthorityAt >= 0) lastAuthorityAt + 1 else 0
                val encHashIdx = rawBody.indexOf("%23", startIndex = searchStart)
                if (encHashIdx != -1) {
                    rawBody.substring(0, encHashIdx) to
                        percentDecodeUtf8(rawBody.substring(encHashIdx + 3).trim()).ifEmpty { defaultRemark }
                } else {
                    rawBody to defaultRemark
                }
            }

        val qIdx = mainPart.indexOf('?')
        val authorityPart = if (qIdx != -1) mainPart.substring(0, qIdx) else mainPart
        val queryParams = if (qIdx != -1) parseQueryParams(mainPart.substring(qIdx + 1)) else emptyMap()
        return ParsedUriParts(authorityPart = authorityPart, queryParams = queryParams, remark = remark)
    }

    /**
     * 解析 `scheme://userInfo@host:port?query#remark` 通用结构（适用于 VLESS、Trojan、Hysteria2、TUIC、WireGuard）。
     */
    fun parseStandardUri(
        uriString: String,
        schemePrefix: String,
        defaultRemark: String,
        defaultPort: Int = 443,
    ): StandardUri? {
        val parts = splitUriParts(uriString, schemePrefix, defaultRemark) ?: return null
        val atIdx = parts.authorityPart.lastIndexOf('@')
        if (atIdx == -1) return null

        val userInfo = percentDecodeUtf8(parts.authorityPart.substring(0, atIdx).trim())
        if (userInfo.isEmpty()) return null
        val (server, port) = parseHostPort(parts.authorityPart.substring(atIdx + 1).trim(), defaultPort) ?: return null
        return StandardUri(
            userInfo = userInfo,
            server = server,
            port = port,
            queryParams = parts.queryParams,
            remark = parts.remark,
        )
    }

    fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val effectiveQuery =
            if (!query.contains('&') && query.contains("%26")) {
                val parts = query.split("%26")
                if (parts.size >= 2 && parts.all { doubleEncodedParamRegex.matches(it) }) {
                    parts.joinToString("&")
                } else {
                    query
                }
            } else {
                query
            }
        val params = linkedMapOf<String, String>()
        effectiveQuery.split("&").forEach { param ->
            val eqIdx = param.indexOf('=')
            if (eqIdx > 0) {
                val k = param.substring(0, eqIdx).trim().lowercase()
                val v = param.substring(eqIdx + 1).trim()
                params[k] = percentDecodeUtf8(v)
            }
        }
        return params
    }

    fun applyAlpnParam(
        map: MutableMap<String, Any>,
        rawAlpn: String?,
    ) {
        val alpnRaw = rawAlpn?.takeIf { it.isNotEmpty() } ?: return
        map["alpn"] = alpnRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun applyTransportOptions(
        map: MutableMap<String, Any>,
        type: String,
        path: String?,
        wsHost: String?,
        grpcServiceName: String?,
    ) {
        if (type.equals("ws", ignoreCase = true)) {
            val wsMap = linkedMapOf<String, Any>()
            if (!path.isNullOrEmpty()) wsMap["path"] = path
            if (!wsHost.isNullOrEmpty()) wsMap["headers"] = linkedMapOf("Host" to wsHost)
            map["ws-opts"] = wsMap
        } else if (type.equals("grpc", ignoreCase = true) && !grpcServiceName.isNullOrEmpty()) {
            map["grpc-opts"] = linkedMapOf("grpc-service-name" to grpcServiceName)
        }
    }

    fun applyTransportOptions(
        map: MutableMap<String, Any>,
        type: String,
        queryParams: Map<String, String>,
        fallbackHost: String?,
    ) {
        applyTransportOptions(
            map = map,
            type = type,
            path = queryParams["path"],
            wsHost = queryParams["host"]?.takeIf { it.isNotEmpty() } ?: fallbackHost,
            grpcServiceName = queryParams["servicename"] ?: queryParams["service-name"],
        )
    }

    fun parseHostPort(
        hostPort: String,
        defaultPort: Int = 443,
    ): Pair<String, Int>? {
        if (hostPort.isBlank()) return null
        val cleaned = hostPort.substringBefore("/").substringBefore("?").trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.startsWith("[")) {
            val closeBracket = cleaned.indexOf(']')
            if (closeBracket <= 1) return null
            val host = cleaned.substring(1, closeBracket).trim()
            if (host.isEmpty()) return null
            val remainder = cleaned.substring(closeBracket + 1)
            val port =
                when {
                    remainder.isEmpty() -> {
                        defaultPort
                    }

                    remainder.startsWith(":") -> {
                        val portStr = remainder.substring(1)
                        if (portStr.isEmpty()) return null
                        portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    }

                    else -> {
                        return null
                    }
                }
            Pair(host, port)
        } else {
            val colonIdx = cleaned.lastIndexOf(':')
            if (colonIdx != -1) {
                if (cleaned.indexOf(':') != colonIdx) return null
                val host = cleaned.substring(0, colonIdx).trim()
                val portStr = cleaned.substring(colonIdx + 1).trim()
                if (host.isEmpty() || portStr.isEmpty()) return null
                val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                Pair(host, port)
            } else {
                Pair(cleaned, defaultPort)
            }
        }
    }

    fun decodeBase64Utf8(input: String): String? {
        val compact = input.trim().filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val standard = compact.replace('-', '+').replace('_', '/')
        val padded =
            when (standard.length % 4) {
                2 -> "$standard=="
                3 -> "$standard="
                else -> standard
            }
        return try {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun percentDecodeUtf8(input: String): String {
        if (!input.contains('%')) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
