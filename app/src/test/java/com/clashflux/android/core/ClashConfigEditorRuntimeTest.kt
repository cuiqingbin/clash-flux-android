package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClashConfigEditorRuntimeTest {

    @Test
    fun ensureMobileRuntimeDefaults_stripsDesktopTunAndInjectsConfiguredPortsAndDns() {
        val desktopYaml = """
            tun:
              enable: true
              stack: system
              auto-route: true
              auto-detect-interface: true
            proxies:
              - name: Node-1
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()

        val result = ClashConfigEditor.ensureMobileRuntimeDefaults(
            yamlContent = desktopYaml,
            mixedPort = 8892,
            httpPort = 8890,
            socksPort = 8891
        )

        assertFalse(result.lines().any { it.trimStart().startsWith("tun:") })
        assertFalse(result.contains("auto-detect-interface"))
        assertTrue(result.contains("port: 8890"))
        assertTrue(result.contains("socks-port: 8891"))
        assertTrue(result.contains("mixed-port: 8892"))
        assertTrue(result.contains("dns:"))
        assertTrue(result.contains("enhanced-mode: fake-ip"))
        assertTrue(result.contains("respect-rules: true"))
        assertTrue(result.contains("proxy-server-nameserver:"))
        assertTrue(result.contains("direct-nameserver:"))
        assertTrue(result.contains("nameserver-policy:"))
        assertTrue(result.contains("https://1.1.1.1/dns-query"))
        assertTrue(result.contains("sniffer:"))
        assertTrue(result.contains("override-destination: true"))
        assertTrue(result.contains("skip-domain:"))
        assertTrue(result.contains("+.qq.com"))
        assertTrue(result.contains("Node-1"))
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(result))
    }

    @Test
    fun ensureMobileRuntimeDefaults_upgradesLegacyClashFluxDomesticOnlyDnsAndSniffer() {
        val legacyYaml = """
            port: 7890
            socks-port: 7891
            mixed-port: 7892
            dns:
              enable: true
              ipv6: false
              enhanced-mode: fake-ip
              fake-ip-range: 198.18.0.1/16
              default-nameserver: [223.5.5.5, 119.29.29.29]
              proxy-server-nameserver:
                - https://dns.alidns.com/dns-query
                - https://doh.pub/dns-query
              nameserver:
                - https://dns.alidns.com/dns-query
                - https://doh.pub/dns-query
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
            proxies:
              - name: TW-Taiwan-GCP
                type: vless
                server: 35.206.248.173
                port: 34821
                uuid: 11111111-2222-3333-4444-555555555555
        """.trimIndent()

        val result = ClashConfigEditor.ensureMobileRuntimeDefaults(legacyYaml)

        assertEquals(1, Regex("(?m)^dns:").findAll(result).count())
        assertEquals(1, Regex("(?m)^sniffer:").findAll(result).count())
        assertTrue(result.contains("respect-rules: true"))
        assertTrue(result.contains("direct-nameserver:"))
        assertTrue(result.contains("https://dns.alidns.com/dns-query#DIRECT"))
        assertTrue(result.contains("https://1.1.1.1/dns-query"))
        assertTrue(result.contains("skip-domain:"))
        assertTrue(result.contains("+.qq.com"))
        assertFalse(result.contains("connectivitycheck.gstatic.com"))
        assertTrue(result.contains("TW-Taiwan-GCP"))
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(result))
    }

    @Test
    fun ensureMobileRuntimeDefaults_preservesExistingPortsAndCustomDnsWithoutDuplicates() {
        val existingYaml = """
            port: 7000
            socks-port: 7001
            mixed-port: 7002
            dns:
              enable: false
            proxies:
              - name: Node-A
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()

        val result = ClashConfigEditor.ensureMobileRuntimeDefaults(
            yamlContent = existingYaml,
            mixedPort = 9992,
            httpPort = 9990,
            socksPort = 9991
        )

        assertEquals(1, Regex("(?m)^port:").findAll(result).count())
        assertEquals(1, Regex("(?m)^socks-port:").findAll(result).count())
        assertEquals(1, Regex("(?m)^mixed-port:").findAll(result).count())
        assertEquals(1, Regex("(?m)^dns:").findAll(result).count())
        assertTrue(result.contains("port: 7000"))
        assertTrue(result.contains("socks-port: 7001"))
        assertTrue(result.contains("mixed-port: 7002"))
        assertFalse(result.contains("mixed-port: 9992"))
        assertFalse(result.contains("respect-rules: true"))

        val customAirportYaml = """
            dns:
              enable: true
              enhanced-mode: fake-ip
              nameserver:
                - https://dns.alidns.com/dns-query
              fallback:
                - https://dns.cloudflare.com/dns-query
            proxies:
              - name: Node-B
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()
        val airportResult = ClashConfigEditor.ensureMobileRuntimeDefaults(customAirportYaml)
        assertTrue(airportResult.contains("https://dns.cloudflare.com/dns-query"))
        assertFalse(airportResult.contains("respect-rules: true"))
    }

    @Test
    fun ensureMobileRuntimeDefaults_handlesBlankYamlGracefully() {
        assertTrue(ClashConfigEditor.ensureMobileRuntimeDefaults("   \n\t  ").isBlank())
        assertEquals("", ClashConfigEditor.ensureMobileRuntimeDefaults(""))
    }
}
