package com.clashflux.android.core

/**
 * 负责移动端默认 DNS / Sniffer 配置模板生成、历史版本 DNS/Sniffer 迁移判断与 `dns.listen` 剥离。
 */
internal object MobileDnsSnifferMigrator {
    private val legacyDomesticOnlyDnsServers =
        setOf(
            "https://dns.alidns.com/dns-query",
            "https://doh.pub/dns-query",
            "223.5.5.5",
            "119.29.29.29",
        )

    private val legacyDirectTaggedDomesticDnsServers =
        setOf(
            "https://dns.alidns.com/dns-query#direct",
            "https://doh.pub/dns-query#direct",
        )

    private val defaultForeignDohServers =
        setOf(
            "https://1.1.1.1/dns-query",
            "https://8.8.8.8/dns-query",
        )

    /**
     * 面向 Mihomo 移动端的分流 DNS 默认模板：
     * - `proxy-server-nameserver` 与 `direct-nameserver` 固定走国内 DoH 直连；
     * - `nameserver-policy` 将 `geosite:google` 置于 `geosite:cn,private` 之前，避免 Google `.cn` 域名被解析到国内 IP；
     * - `nameserver-policy` 其余 `geosite:cn,private` 走国内 DoH（`#DIRECT`）；
     * - `nameserver` 使用纯 IP 海外 DoH 并配合 `respect-rules: true`。
     */
    fun buildDefaultMobileDnsSection(): String =
        """
        dns:
          enable: true
          ipv6: false
          enhanced-mode: fake-ip
          fake-ip-range: 198.18.0.1/16
          respect-rules: true
          fake-ip-filter:
            - "+.lan"
            - "+.local"
            - "localhost.ptlogin2.qq.com"
            - "+.msftconnecttest.com"
            - "+.msftncsi.com"
            - "time.*.com"
            - "ntp.*.com"
            - "+.stun.*.*"
            - "+.stun.*.*.*"
            - "+.stun.*.*.*.*"
            - "*.mcdn.bilivideo.cn"
            - "WORKGROUP"
          default-nameserver:
            - 223.5.5.5
            - 119.29.29.29
          proxy-server-nameserver:
            - https://dns.alidns.com/dns-query
            - https://doh.pub/dns-query
          direct-nameserver:
            - https://dns.alidns.com/dns-query
            - https://doh.pub/dns-query
          nameserver-policy:
            "geosite:google":
              - https://1.1.1.1/dns-query
              - https://8.8.8.8/dns-query
            "geosite:cn,private":
              - https://dns.alidns.com/dns-query#DIRECT
              - https://doh.pub/dns-query#DIRECT
          nameserver:
            - https://1.1.1.1/dns-query
            - https://8.8.8.8/dns-query
        """.trimIndent()

    fun buildDefaultMobileSnifferSection(): String =
        """
        sniffer:
          enable: true
          force-dns-mapping: true
          parse-pure-ip: true
          override-destination: true
          sniff:
            HTTP:
              ports: [80, 8080-8880]
              override-destination: true
            TLS:
              ports: [443, 8443]
              override-destination: true
            QUIC:
              ports: [443, 8443]
              override-destination: true
          skip-domain:
            - "Mijia Cloud"
            - "+.push.apple.com"
            - "+.qq.com"
            - "+.tencent.com"
            - "+.wechat.com"
            - "+.weixin.qq.com"
        """.trimIndent()

    fun stripDnsListen(dnsMap: Map<*, *>): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        for ((k, v) in dnsMap) {
            val keyStr = k?.toString() ?: continue
            if (keyStr.equals("listen", ignoreCase = true)) continue
            YamlDocumentCodec.normalizeYamlValue(v)?.let { out[keyStr] = it }
        }
        return out
    }

    fun shouldUpgradeLegacyClashFluxDns(dns: Map<*, *>?): Boolean {
        if (dns == null || dns["enable"] != true) return false
        val enhancedMode = (dns["enhanced-mode"] as? String)?.trim()
        if (!enhancedMode.equals("fake-ip", ignoreCase = true)) return false
        if (dns["fallback"] != null) return false

        val nameservers = normalizedStringList(dns["nameserver"]) ?: return false
        if (nameservers.isEmpty()) return false

        // v1.0.0 - v1.0.3: 仅国内 fake-ip DNS，未配置分流策略与 respect-rules
        if (dns["nameserver-policy"] == null &&
            dns["respect-rules"] == null &&
            dns["direct-nameserver"] == null
        ) {
            return nameservers.all { it in legacyDomesticOnlyDnsServers }
        }

        // v1.0.4: nameserver-policy 仅包含 geosite:cn,private（缺少 geosite:google）的分流 DNS
        if (dns["respect-rules"] != true) return false
        if (nameservers.toSet() != defaultForeignDohServers) return false
        val proxyNs = normalizedStringList(dns["proxy-server-nameserver"]) ?: return false
        val directNs = normalizedStringList(dns["direct-nameserver"]) ?: return false
        if (proxyNs.isEmpty() || !proxyNs.all { it in legacyDomesticOnlyDnsServers }) return false
        if (directNs.isEmpty() || !directNs.all { it in legacyDomesticOnlyDnsServers }) return false

        val policy = dns["nameserver-policy"] as? Map<*, *> ?: return false
        if (policy.size != 1) return false
        val onlyEntry = policy.entries.single()
        val onlyKey = (onlyEntry.key as? String)?.trim()?.lowercase() ?: return false
        if (onlyKey != "geosite:cn,private") return false
        val policyServers = normalizedStringList(onlyEntry.value) ?: return false
        return policyServers.isNotEmpty() && policyServers.all { it in legacyDirectTaggedDomesticDnsServers }
    }

    private fun normalizedStringList(value: Any?): List<String>? {
        val list = value as? List<*> ?: return null
        return list.mapNotNull { (it as? String)?.trim()?.lowercase() }.filter { it.isNotEmpty() }
    }

    fun isLegacyClashFluxSnifferWithoutExclusions(sniffer: Map<*, *>?): Boolean {
        if (sniffer == null) return false
        if (sniffer["enable"] != true) return false
        if (sniffer["override-destination"] != true || sniffer["parse-pure-ip"] != true) return false
        if (sniffer["skip-domain"] != null || sniffer["skip-dst-address"] != null) return false
        val sniff = sniffer["sniff"] as? Map<*, *> ?: return false
        val httpPorts = (sniff["HTTP"] as? Map<*, *>)?.get("ports") as? List<*> ?: return false
        val tls = sniff["TLS"] as? Map<*, *> ?: return false
        val quic = sniff["QUIC"] as? Map<*, *> ?: return false
        return httpPorts.any { it.toString() == "8080-8880" } &&
            tls["override-destination"] == true &&
            quic["override-destination"] == true
    }
}
