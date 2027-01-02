package com.clashflux.android.core

import java.net.URI
import java.util.Locale

/**
 * 负责运行时 `dns` 分段的安全净化：剥离 `listen` 键，严格过滤指向回环、链路本地、私网、
 * 保留网段、混淆数字 IP 及明文 `http://` / `dhcp://` 的非公网 DNS 上游服务器（CWE-918）。
 */
internal object DnsSecuritySanitizer {
    private val upstreamListKeys =
        setOf(
            "nameserver",
            "default-nameserver",
            "fallback",
            "proxy-server-nameserver",
            "direct-nameserver",
        )

    private val upstreamPolicyKeys =
        setOf(
            "nameserver-policy",
            "proxy-server-nameserver-policy",
        )

    private val allowedDnsSchemes =
        setOf(
            "udp",
            "tcp",
            "tls",
            "https",
            "h3",
            "quic",
        )

    internal data class DnsSanitizeResult(
        val sanitizedMap: Map<String, Any>,
        val modified: Boolean,
        val requiresDefaultFallback: Boolean,
    )

    fun sanitizeDnsMap(dnsMap: Map<*, *>): DnsSanitizeResult {
        val out = linkedMapOf<String, Any>()
        var modified = false

        for ((rawKey, rawValue) in dnsMap) {
            val keyStr = rawKey?.toString() ?: continue
            val lowerKey = keyStr.lowercase(Locale.ROOT)
            if (lowerKey == "listen") {
                modified = true
                continue
            }

            when {
                lowerKey in upstreamListKeys -> {
                    if (keyStr != lowerKey) {
                        modified = true
                    }
                    when (rawValue) {
                        is List<*> -> {
                            val filtered = mutableListOf<String>()
                            for (item in rawValue) {
                                val entry = item?.toString()?.trim()
                                if (!entry.isNullOrEmpty() && isSafeDnsUpstream(entry)) {
                                    filtered.add(entry)
                                } else {
                                    modified = true
                                }
                            }
                            if (filtered.isNotEmpty()) {
                                val existing = out[lowerKey] as? List<*>
                                if (existing != null) {
                                    val merged = LinkedHashSet<String>()
                                    existing.mapNotNull { it?.toString() }.forEach { merged.add(it) }
                                    merged.addAll(filtered)
                                    out[lowerKey] = merged.toList()
                                    modified = true
                                } else {
                                    out[lowerKey] = filtered
                                }
                            } else {
                                modified = true
                            }
                        }

                        is String -> {
                            val entry = rawValue.trim()
                            if (entry.isNotEmpty() && isSafeDnsUpstream(entry)) {
                                out[lowerKey] = entry
                            } else {
                                modified = true
                            }
                        }

                        else -> {
                            modified = true
                        }
                    }
                }

                lowerKey in upstreamPolicyKeys -> {
                    if (keyStr != lowerKey) {
                        modified = true
                    }
                    val policyMap = rawValue as? Map<*, *>
                    if (policyMap == null) {
                        modified = true
                        continue
                    }
                    @Suppress("UNCHECKED_CAST")
                    val cleanedPolicy = (out[lowerKey] as? MutableMap<String, Any>) ?: linkedMapOf()
                    for ((domainKeyObj, policyValue) in policyMap) {
                        val domainKey = domainKeyObj?.toString() ?: continue
                        when (policyValue) {
                            is String -> {
                                val entry = policyValue.trim()
                                if (entry.isNotEmpty() && isSafeDnsUpstream(entry)) {
                                    cleanedPolicy[domainKey] = entry
                                } else {
                                    modified = true
                                }
                            }

                            is List<*> -> {
                                val filtered = mutableListOf<String>()
                                for (item in policyValue) {
                                    val entry = item?.toString()?.trim()
                                    if (!entry.isNullOrEmpty() && isSafeDnsUpstream(entry)) {
                                        filtered.add(entry)
                                    } else {
                                        modified = true
                                    }
                                }
                                if (filtered.isNotEmpty()) {
                                    cleanedPolicy[domainKey] = filtered
                                } else {
                                    modified = true
                                }
                            }

                            else -> {
                                modified = true
                            }
                        }
                    }
                    if (cleanedPolicy.isNotEmpty()) {
                        out[lowerKey] = cleanedPolicy
                    } else {
                        out.remove(lowerKey)
                        modified = true
                    }
                }

                else -> {
                    YamlDocumentCodec.normalizeYamlValue(rawValue)?.let { out[keyStr] = it }
                }
            }
        }

        val proxyServerNameserverValue = out["proxy-server-nameserver"]
        val hasSafeProxyServerNameserver =
            when (proxyServerNameserverValue) {
                is List<*> -> proxyServerNameserverValue.isNotEmpty()
                is String -> proxyServerNameserverValue.isNotBlank()
                else -> false
            }
        if (!hasSafeProxyServerNameserver && out.remove("proxy-server-nameserver-policy") != null) {
            modified = true
        }

        val enableValue =
            out.entries
                .lastOrNull { it.key.equals("enable", ignoreCase = true) }
                ?.value
        val dnsExplicitlyDisabled = enableValue == false
        val nameserverValue = out["nameserver"]
        val hasSafeNameserver =
            when (nameserverValue) {
                is List<*> -> nameserverValue.isNotEmpty()
                is String -> nameserverValue.isNotBlank()
                else -> false
            }
        val requiresDefaultFallback = !dnsExplicitlyDisabled && !hasSafeNameserver

        return DnsSanitizeResult(
            sanitizedMap = out,
            modified = modified,
            requiresDefaultFallback = requiresDefaultFallback,
        )
    }

    fun isSafeDnsUpstream(rawEntry: String): Boolean {
        val trimmed = rawEntry.trim()
        if (trimmed.isEmpty()) return false

        // 剥离 Mihomo 片段参数（如 #DIRECT、#skip-cert-verify=true、#h3=true）
        val hashIdx = trimmed.indexOf('#')
        val base = (if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed).trim()
        if (base.isEmpty() || base.any { it <= ' ' }) return false

        if (base.equals("system", ignoreCase = true)) {
            return true
        }
        if (base.startsWith("rcode://", ignoreCase = true)) {
            val code = base.substring("rcode://".length).trim()
            return code.isNotEmpty() &&
                code.all {
                    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
                }
        }

        val schemeSepIdx = base.indexOf("://")
        if (schemeSepIdx >= 0) {
            val scheme = base.substring(0, schemeSepIdx).lowercase(Locale.ROOT)
            if (scheme !in allowedDnsSchemes) return false
            val uri =
                try {
                    URI(base)
                } catch (_: Exception) {
                    return false
                }
            if (uri.userInfo != null || uri.rawUserInfo != null) return false
            val host = uri.host ?: return false
            return ProviderSecuritySanitizer.isPublicHost(host)
        }

        // 无协议头的裸地址（如 223.5.5.5、223.5.5.5:53、[2606:4700:4700::1111]:53）
        if (base.contains('@') || base.contains('/')) return false

        if (base.startsWith("[")) {
            val closeBracket = base.indexOf(']')
            if (closeBracket <= 1) return false
            val host = base.substring(1, closeBracket)
            val rest = base.substring(closeBracket + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return false
                val port = rest.substring(1).toIntOrNull() ?: return false
                if (port !in 1..65535) return false
            }
            return ProviderSecuritySanitizer.isPublicHost(host)
        }

        val colonCount = base.count { it == ':' }
        if (colonCount > 1) {
            // 裸 IPv6 字面量
            return ProviderSecuritySanitizer.isPublicHost(base)
        }
        if (colonCount == 1) {
            val colonIdx = base.indexOf(':')
            val host = base.substring(0, colonIdx)
            val port = base.substring(colonIdx + 1).toIntOrNull() ?: return false
            if (port !in 1..65535) return false
            return ProviderSecuritySanitizer.isPublicHost(host)
        }

        return ProviderSecuritySanitizer.isPublicHost(base)
    }
}
