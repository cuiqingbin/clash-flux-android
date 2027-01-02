package com.clashflux.android.core

object VlessParser {
    private val schemes =
        listOf(
            "vless://",
            "vmess://",
            "ss://",
            "trojan://",
            "hysteria2://",
            "hy2://",
            "tuic://",
            "wireguard://",
            "wg://",
            "socks://",
            "socks5://",
        )

    private fun startsWithNodeScheme(line: String): Boolean {
        val trimmed = line.trimStart()
        return trimmed.isNotEmpty() && schemes.any { trimmed.startsWith(it, ignoreCase = true) }
    }

    fun isNodeUri(text: String): Boolean {
        if (isClashYaml(text)) return false
        return text.lineSequence().any { line -> startsWithNodeScheme(line) }
    }

    /**
     * 将单条或多条节点链接（或 Base64 订阅文本）解析为合法的 Mihomo YAML 配置；
     * 若 [text] 本身已是 Clash YAML 配置则直接返回。
     */
    fun parseToClashYaml(
        text: String,
        defaultName: String = "订阅配置",
    ): String {
        val trimmed = ClashConfigEditor.sanitizeYaml(text).trim()
        if (trimmed.isEmpty()) return ""

        if (isClashYaml(trimmed)) {
            return trimmed
        }

        var rawText = trimmed
        VlessParserUriCodec.decodeBase64Utf8(trimmed)?.let { decoded ->
            val cleanDecoded = ClashConfigEditor.sanitizeYaml(decoded).trim()
            if (isClashYaml(cleanDecoded)) {
                return cleanDecoded
            }
            if (isNodeUri(cleanDecoded)) {
                rawText = cleanDecoded
            }
        }

        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val proxies = mutableListOf<Map<String, Any>>()
        val usedNames = hashSetOf<String>()
        val nextCounts = hashMapOf<String, Int>()
        val proxyNames = mutableListOf<String>()

        var index = 1
        for (line in lines) {
            val parsed = parseNode(line, index) ?: continue
            val mutable = parsed.toMutableMap()
            val baseName = (mutable["name"]?.toString() ?: "").ifBlank { "$defaultName $index" }
            val uniqueName = VlessParserUriCodec.deduplicateName(baseName, usedNames, nextCounts)
            mutable["name"] = uniqueName
            proxies.add(mutable)
            proxyNames.add(uniqueName)
            index++
        }

        if (proxies.isEmpty()) return ""
        return VlessParserUriCodec.buildClashYaml(proxies = proxies, proxyNames = proxyNames)
    }

    fun isClashYaml(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val firstNonBlankLine = trimmed.lineSequence().firstOrNull { it.isNotBlank() } ?: return false
        if (startsWithNodeScheme(firstNonBlankLine)) return false
        val hasProxies = trimmed.contains("proxies:")
        val hasProviders = trimmed.contains("proxy-providers:")
        val hasGroups = trimmed.contains("proxy-groups:")
        val hasRules = trimmed.contains("rules:")
        return (hasProxies && (hasGroups || trimmed.contains("server:"))) ||
            (hasProviders && (hasGroups || hasRules))
    }

    private fun parseNode(
        uriString: String,
        index: Int,
    ): Map<String, Any>? {
        val trimmed = uriString.trim()
        return when {
            trimmed.startsWith("vless://", ignoreCase = true) -> VlessStreamProtocolParsers.parseVless(trimmed, index)
            trimmed.startsWith("trojan://", ignoreCase = true) -> VlessStreamProtocolParsers.parseTrojan(trimmed, index)
            trimmed.startsWith("ss://", ignoreCase = true) -> VlessStreamProtocolParsers.parseShadowsocks(trimmed, index)
            trimmed.startsWith("vmess://", ignoreCase = true) -> VlessStreamProtocolParsers.parseVmess(trimmed, index)
            trimmed.startsWith("hysteria2://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseHysteria2(trimmed, "hysteria2://", index)
            trimmed.startsWith("hy2://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseHysteria2(trimmed, "hy2://", index)
            trimmed.startsWith("tuic://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseTuic(trimmed, index)
            trimmed.startsWith("wireguard://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseWireguard(trimmed, "wireguard://", index)
            trimmed.startsWith("wg://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseWireguard(trimmed, "wg://", index)
            trimmed.startsWith("socks5://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseSocks5(trimmed, "socks5://", index)
            trimmed.startsWith("socks://", ignoreCase = true) -> VlessTunnelProtocolParsers.parseSocks5(trimmed, "socks://", index)
            else -> null
        }
    }

    /**
     * 按 RFC-3986 解码 `%XX` UTF-8 百分号转义，且不将字面量 `+` 替换为空格，
     * 以保护代理 URI 中的密码、备注和 Base64 凭据。
     */
    fun percentDecodeUtf8(input: String): String = VlessParserUriCodec.percentDecodeUtf8(input)
}
