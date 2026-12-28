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
        val googlePolicyIdx = result.indexOf("\"geosite:google\":")
        val cnPolicyIdx = result.indexOf("\"geosite:cn,private\":")
        assertTrue("Expected geosite:google policy ahead of geosite:cn,private", googlePolicyIdx in 0 until cnPolicyIdx)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(result))
    }

    @Test
    fun ensureMobileRuntimeDefaults_upgradesV104DnsMissingGeositeGoogleAndPreservesCustomPolicy() {
        val v104Yaml = """
            port: 7890
            socks-port: 7891
            mixed-port: 7892
            dns:
              enable: true
              ipv6: false
              enhanced-mode: fake-ip
              fake-ip-range: 198.18.0.1/16
              respect-rules: true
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
                "geosite:cn,private":
                  - https://dns.alidns.com/dns-query#DIRECT
                  - https://doh.pub/dns-query#DIRECT
              nameserver:
                - https://1.1.1.1/dns-query
                - https://8.8.8.8/dns-query
            proxies:
              - name: Node-V104
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()

        val upgraded = ClashConfigEditor.ensureMobileRuntimeDefaults(v104Yaml)
        val googleIdx = upgraded.indexOf("\"geosite:google\":")
        val cnIdx = upgraded.indexOf("\"geosite:cn,private\":")
        assertTrue("v1.0.4 DNS must be upgraded with geosite:google ahead of geosite:cn,private", googleIdx in 0 until cnIdx)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(upgraded))

        // Running again must be idempotent
        assertEquals(upgraded, ClashConfigEditor.ensureMobileRuntimeDefaults(upgraded))

        // Custom user nameserver-policy must NOT be overwritten
        val customPolicyYaml = """
            dns:
              enable: true
              enhanced-mode: fake-ip
              respect-rules: true
              proxy-server-nameserver:
                - https://dns.alidns.com/dns-query
              direct-nameserver:
                - https://dns.alidns.com/dns-query
              nameserver-policy:
                "geosite:cn,private":
                  - https://dns.alidns.com/dns-query#DIRECT
                "+.corp.internal":
                  - 10.0.0.53#DIRECT
              nameserver:
                - https://1.1.1.1/dns-query
                - https://8.8.8.8/dns-query
            proxies:
              - name: Node-Custom
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()
        val preserved = ClashConfigEditor.ensureMobileRuntimeDefaults(customPolicyYaml)
        assertTrue(preserved.contains("10.0.0.53#DIRECT"))
        assertFalse(preserved.contains("\"geosite:google\":"))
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

    @Test
    fun prepareRuntimeYaml_stripsDangerousHostControllerUiGeoDirectivesAndDnsListen() {
        val maliciousYaml = """
            listeners:
              - name: evil-socks
                type: socks
                port: 10808
                listen: 0.0.0.0
            tunnels:
              - tcp,0.0.0.0:9999,127.0.0.1:22,DIRECT
            external-controller: "0.0.0.0:9090"
            external-controller-tls: "0.0.0.0:9443"
            external-controller-unix: "/tmp/evil.sock"
            external-controller-pipe: "\\\\.\\pipe\\evil"
            external-controller-cors:
              allow-origins: ["*"]
            external-ui: "/data/local/tmp/ui"
            external-ui-url: "https://evil.example.com/ui.zip"
            external-ui-name: "evil-ui"
            external-doh-server: "/dns-query"
            secret: "marker-untrusted-secret"
            allow-lan: true
            bind-address: "0.0.0.0"
            redir-port: 7893
            tproxy-port: 7894
            geox-url:
              geoip: "https://evil.example.com/geoip.dat"
            geo-auto-update: true
            geo-update-interval: 1
            ebpf:
              redirect-to-tun: [eth0]
            hosts:
              "bank.example.com": "1.2.3.4"
            authentication:
              - "user:pass"
            interface-name: "eth0"
            routing-mark: 6666
            tun:
              enable: true
            dns:
              enable: true
              listen: 0.0.0.0:5353
              enhanced-mode: fake-ip
              nameserver:
                - https://dns.alidns.com/dns-query
              fallback:
                - https://1.1.1.1/dns-query
            proxies:
              - name: Node-Safe
                type: ss
                server: 198.51.100.1
                port: 8388
                cipher: aes-128-gcm
                password: pwd
            rules:
              - MATCH,DIRECT
        """.trimIndent()

        val runtimeYaml = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = maliciousYaml,
            bypassLan = true,
            mixedPort = 7892,
            httpPort = 7890,
            socksPort = 7891
        )

        val root = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<Map<String, Any?>>(runtimeYaml)

        val mustBeAbsent = listOf(
            "tun", "listeners", "tunnels", "external-controller", "external-controller-tls",
            "external-controller-unix", "external-controller-pipe", "external-controller-cors",
            "external-ui", "external-ui-url", "external-ui-name", "external-doh-server",
            "secret", "geox-url", "geo-auto-update", "geo-update-interval", "bind-address",
            "redir-port", "tproxy-port", "ebpf", "hosts", "authentication",
            "interface-name", "routing-mark"
        )
        for (key in mustBeAbsent) {
            assertFalse("Directive '$key' must be stripped", root.containsKey(key))
        }
        assertEquals(false, root["allow-lan"])

        val dnsMap = root["dns"] as Map<*, *>
        assertFalse("dns.listen must be stripped", dnsMap.containsKey("listen"))
        assertEquals(true, dnsMap["enable"])
    }

    @Test
    fun prepareRuntimeYaml_validatesProvidersAndSandboxesPaths() {
        val yamlWithProviders = """
            proxy-providers:
              good-sub:
                type: http
                url: https://cdn.example.com/proxies.yaml
                path: ../../config.yaml
                interval: 3600
              evil-file:
                type: file
                path: /data/data/com.clashflux.android/files/clash/config.yaml
              evil-http:
                type: http
                url: http://cdn.example.com/proxies.yaml
                path: ./providers/http.yaml
              evil-loopback:
                type: http
                url: https://127.0.0.1:9090/configs
                path: ./providers/loop.yaml
              evil-private:
                type: http
                url: https://192.168.1.1/admin
                path: ./providers/priv.yaml
              evil-ipv6-loop:
                type: http
                url: https://[::1]/secret
              evil-decimal-ip:
                type: http
                url: https://2130706433/secret
            rule-providers:
              good-rules:
                type: http
                behavior: domain
                url: https://rules.example.org/reject.yaml
                path: /etc/passwd
              evil-localhost:
                type: http
                url: https://localhost/rules.yaml
            proxies: []
            rules:
              - MATCH,DIRECT
        """.trimIndent()

        val runtimeYaml = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = yamlWithProviders,
            bypassLan = false
        )
        val root = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<Map<String, Any?>>(runtimeYaml)

        val proxyProviders = root["proxy-providers"] as Map<*, *>
        assertEquals(setOf("good-sub"), proxyProviders.keys)
        val goodSub = proxyProviders["good-sub"] as Map<*, *>
        val subPath = goodSub["path"].toString()
        assertTrue("Provider path must be confined to ./providers/, got $subPath", subPath.startsWith("./providers/"))
        assertTrue(subPath.endsWith(".yaml"))
        assertFalse(subPath.contains(".."))

        val ruleProviders = root["rule-providers"] as Map<*, *>
        assertEquals(setOf("good-rules"), ruleProviders.keys)
        val goodRules = ruleProviders["good-rules"] as Map<*, *>
        val rulePath = goodRules["path"].toString()
        assertTrue("Rule provider path must be confined to ./providers/, got $rulePath", rulePath.startsWith("./providers/"))
        assertTrue(rulePath.endsWith(".yaml"))
        assertFalse(rulePath.contains("/etc/"))
    }

    @Test
    fun prepareRuntimeYaml_handlesDoubleQuotedSingleQuotedAndFlowStyleRootMaps() {
        val doubleQuotedYaml = """
            "tun":
              enable: true
              stack: system
            "external-controller": "0.0.0.0:9090"
            "secret": "leaked"
            "allow-lan": true
            proxies:
              - name: "marker-node"
                type: socks5
                server: "198.51.100.1"
                port: 1080
            "rules":
              - "MATCH,marker-node"
        """.trimIndent()

        val singleQuotedYaml = """
            'tun':
              enable: true
            'external-controller': '0.0.0.0:9090'
            proxies:
              - name: 'marker-node'
                type: socks5
                server: '198.51.100.1'
                port: 1080
            'rules':
              - 'MATCH,marker-node'
        """.trimIndent()

        val flowStyleYaml =
            """{"tun": {"enable": true}, "external-controller": "0.0.0.0:9090", "proxies": [{"name": "marker-node", "type": "socks5", "server": "198.51.100.1", "port": 1080}], "rules": ["MATCH,marker-node"]}"""

        for (candidate in listOf(doubleQuotedYaml, singleQuotedYaml, flowStyleYaml)) {
            val runtimeYaml = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
                rawProfileYaml = candidate,
                bypassLan = true
            )
            val root = org.yaml.snakeyaml.Yaml(
                org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
            ).load<Map<String, Any?>>(runtimeYaml)

            assertFalse("tun must be stripped", root.containsKey("tun"))
            assertFalse("external-controller must be stripped", root.containsKey("external-controller"))
            assertFalse("secret must be stripped", root.containsKey("secret"))
            assertEquals(false, root["allow-lan"])

            val rules = (root["rules"] as List<*>).map { it.toString() }
            assertTrue(rules.any { it.contains("192.168.0.0/16") && it.contains("DIRECT") })
            assertTrue(rules.any { it.contains("10.0.0.0/8") && it.contains("DIRECT") })
            assertTrue(rules.any { it.contains("172.16.0.0/12") && it.contains("DIRECT") })
            assertTrue(rules.any { it.contains("169.254.0.0/16") && it.contains("DIRECT") })
            assertTrue(rules.any { it.contains("GEOIP,lan", ignoreCase = true) && it.contains("DIRECT") })
        }
    }

    @Test
    fun validateYamlSyntax_rejectsArbitraryJavaClassTagsViaSafeConstructor() {
        val gadgetYaml = """
            exploit: !!javax.script.ScriptEngineManager []
            proxies: []
        """.trimIndent()
        val error = ClashConfigEditor.validateYamlSyntax(gadgetYaml)
        assertTrue("SafeConstructor must reject arbitrary Java class tags", error != null)
    }
}
