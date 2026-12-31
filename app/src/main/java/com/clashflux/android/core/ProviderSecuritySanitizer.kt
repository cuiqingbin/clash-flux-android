package com.clashflux.android.core

import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * 负责 `proxy-providers` / `rule-providers` 安全净化、沙箱路径生成以及 SSRF 公网 HTTPS 地址校验。
 */
internal object ProviderSecuritySanitizer {
    internal const val DEFAULT_SAFE_PROXY_GROUP_URL = "https://cp.cloudflare.com/generate_204"

    private val healthCheckGroupTypes =
        setOf(
            "url-test",
            "fallback",
            "load-balance",
        )

    internal data class ProxyGroupsSanitizeResult(
        val groups: List<Any>,
        val modified: Boolean,
    )

    private val blockedHostNames =
        setOf(
            "localhost",
            "ip6-localhost",
            "ip6-loopback",
        )

    private val blockedHostSuffixes =
        listOf(
            ".localhost",
            ".local",
            ".internal",
            ".home.arpa",
        )

    fun sanitizeProvidersMap(
        sectionKey: String,
        raw: Any?,
    ): Map<String, Any>? {
        val map = raw as? Map<*, *> ?: return null
        val sanitized = linkedMapOf<String, Any>()
        for ((nameObj, entryObj) in map) {
            val providerName = nameObj?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val entryMap = YamlDocumentCodec.normalizeYamlMap(entryObj)?.toMutableMap() ?: continue

            val typeKeys = entryMap.keys.filter { it.equals("type", ignoreCase = true) }
            if (typeKeys.isEmpty()) continue
            var allTypesHttp = true
            for (typeKey in typeKeys) {
                val rawType =
                    entryMap
                        .remove(typeKey)
                        ?.toString()
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                if (rawType != "http") {
                    allTypesHttp = false
                }
            }
            if (!allTypesHttp) continue

            val urlKeys = entryMap.keys.filter { it.equals("url", ignoreCase = true) }
            if (urlKeys.isEmpty()) continue
            var allUrlsSafe = true
            var canonicalUrl: String? = null
            for (urlKey in urlKeys) {
                val rawUrl = entryMap.remove(urlKey)?.toString()?.trim()
                if (rawUrl.isNullOrEmpty() || !isSafeProviderHttpsUrl(rawUrl)) {
                    allUrlsSafe = false
                } else if (canonicalUrl == null) {
                    canonicalUrl = rawUrl
                } else if (canonicalUrl != rawUrl) {
                    allUrlsSafe = false
                }
            }
            if (!allUrlsSafe || canonicalUrl == null) continue

            val pathKeys = entryMap.keys.filter { it.equals("path", ignoreCase = true) }
            for (pathKey in pathKeys) {
                entryMap.remove(pathKey)
            }

            entryMap["type"] = "http"
            entryMap["url"] = canonicalUrl
            entryMap["path"] = buildSafeProviderPath(sectionKey, providerName)
            sanitizeProviderHealthCheck(entryMap)
            sanitized[providerName] = entryMap
        }
        return sanitized
    }

    /**
     * 校验并净化 provider 配置中的 `health-check` 映射：
     * - 若 `health-check` 非合法映射，直接移除；
     * - 若 `health-check.url` 未通过 [isSafeProviderHttpsUrl] 校验，移除该不安全的 `health-check` 配置块，
     *   避免误伤合法公网 HTTPS provider 本身；
     * - 若 `health-check.url` 合法（或未配置 `url`），规范化保留。
     */
    private fun sanitizeProviderHealthCheck(entryMap: MutableMap<String, Any>) {
        val healthCheckKeys = entryMap.keys.filter { it.equals("health-check", ignoreCase = true) }
        if (healthCheckKeys.isEmpty()) return

        var sanitizedHealthCheck: MutableMap<String, Any>? = null
        for (key in healthCheckKeys) {
            val rawHealthCheck = entryMap.remove(key)
            val hcMap = YamlDocumentCodec.normalizeYamlMap(rawHealthCheck)?.toMutableMap()
            if (hcMap == null) {
                sanitizedHealthCheck = null
                continue
            }
            val urlKeys = hcMap.keys.filter { it.equals("url", ignoreCase = true) }
            if (urlKeys.isEmpty()) {
                sanitizedHealthCheck = hcMap
                continue
            }
            var allUrlsSafe = true
            var lastSafeUrl: String? = null
            for (urlKey in urlKeys) {
                val rawUrl = hcMap.remove(urlKey)?.toString()?.trim()
                if (rawUrl.isNullOrEmpty() || !isSafeProviderHttpsUrl(rawUrl)) {
                    allUrlsSafe = false
                } else {
                    lastSafeUrl = rawUrl
                }
            }
            if (allUrlsSafe && lastSafeUrl != null) {
                hcMap["url"] = lastSafeUrl
                sanitizedHealthCheck = hcMap
            } else {
                sanitizedHealthCheck = null
            }
        }

        if (sanitizedHealthCheck != null) {
            entryMap["health-check"] = sanitizedHealthCheck
        }
    }

    fun sanitizeProxyGroupsList(raw: Any?): List<Any>? = sanitizeProxyGroupsListWithStatus(raw)?.groups

    internal fun sanitizeProxyGroupsListWithStatus(raw: Any?): ProxyGroupsSanitizeResult? {
        val list = raw as? List<*> ?: return null
        val sanitized = mutableListOf<Any>()
        var modified = false

        for (item in list) {
            if (item !is Map<*, *>) {
                YamlDocumentCodec.normalizeYamlValue(item)?.let { sanitized.add(it) }
                continue
            }
            val entryMap = YamlDocumentCodec.normalizeYamlMap(item)?.toMutableMap() ?: continue
            val urlKeys = entryMap.keys.filter { it.equals("url", ignoreCase = true) }
            if (urlKeys.isNotEmpty()) {
                val groupType =
                    entryMap.entries
                        .lastOrNull { it.key.equals("type", ignoreCase = true) }
                        ?.value
                        ?.toString()
                        ?.trim()
                        ?.lowercase(Locale.ROOT)

                var allUrlsSafe = true
                var canonicalUrl: String? = null
                for (urlKey in urlKeys) {
                    val rawUrl = entryMap.remove(urlKey)?.toString()?.trim()
                    if (rawUrl.isNullOrEmpty() || !isSafeProviderHttpsUrl(rawUrl)) {
                        allUrlsSafe = false
                    } else if (canonicalUrl == null) {
                        canonicalUrl = rawUrl
                    } else if (canonicalUrl != rawUrl) {
                        allUrlsSafe = false
                    }
                }

                if (allUrlsSafe && canonicalUrl != null) {
                    entryMap["url"] = canonicalUrl
                    if (urlKeys.size > 1 || urlKeys.single() != "url") {
                        modified = true
                    }
                } else {
                    modified = true
                    if (groupType in healthCheckGroupTypes) {
                        entryMap["url"] = DEFAULT_SAFE_PROXY_GROUP_URL
                    }
                }
            }
            sanitized.add(entryMap)
        }
        return ProxyGroupsSanitizeResult(groups = sanitized, modified = modified)
    }

    fun buildSafeProviderPath(
        sectionKey: String,
        providerName: String,
    ): String {
        val safeBase =
            providerName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(32)
                .ifEmpty { "provider" }
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest("$sectionKey:$providerName".toByteArray(Charsets.UTF_8))
        val shortHash = digest.take(4).joinToString("") { "%02x".format(it) }
        return "./providers/$safeBase-$shortHash.yaml"
    }

    fun isSafeProviderHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return false
        val uri =
            try {
                URI(trimmed)
            } catch (_: Exception) {
                return false
            }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false

        val rawHost = uri.host ?: return false
        return isPublicHost(rawHost)
    }

    internal fun isPublicHost(rawHost: String): Boolean {
        val normalized = rawHost.trim().removeSuffix(".").lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        if (normalized in blockedHostNames || blockedHostSuffixes.any { normalized.endsWith(it) }) {
            return false
        }

        val unbracketed =
            if (normalized.startsWith("[") && normalized.endsWith("]")) {
                normalized.substring(1, normalized.length - 1)
            } else {
                normalized
            }
        if (unbracketed.isEmpty()) return false

        // 拒绝非标准数字/八进制/十六进制 IPv4 混淆地址（如 2130706433、0x7f000001、127.1、0177.0.0.1）
        if (isSuspiciousNumericHost(unbracketed)) {
            return false
        }

        if (isIpv4Literal(unbracketed) || isIpv6Literal(unbracketed)) {
            val addr =
                try {
                    InetAddress.getByName(unbracketed)
                } catch (_: Exception) {
                    return false
                }
            return NetworkClients.isPublicAddress(addr)
        }

        // 标准域名必须包含至少一个点号且符合 LDH 字符规范
        if (!unbracketed.contains('.')) return false
        if (unbracketed.contains("..")) return false
        if (!unbracketed.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) return false
        if (unbracketed.startsWith('.') || unbracketed.startsWith('-') || unbracketed.endsWith('-')) return false
        return true
    }

    private fun isIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith('0')) return false
            val num = part.toIntOrNull() ?: return false
            num in 0..255
        }
    }

    private fun isIpv6Literal(host: String): Boolean = host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }

    private fun isSuspiciousNumericHost(host: String): Boolean {
        if (host.contains(':')) return false
        val parts = host.split('.')
        if (parts.isEmpty()) return true
        val allNumericLike =
            parts.all { part ->
                part.isNotEmpty() && (
                    part.all { it in '0'..'9' } ||
                        (part.startsWith("0x") && part.length > 2 && part.drop(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
            }
        if (!allNumericLike) return false
        // 仅允许无前导零的标准 4 段十进制 IPv4
        return !isIpv4Literal(host)
    }
}
