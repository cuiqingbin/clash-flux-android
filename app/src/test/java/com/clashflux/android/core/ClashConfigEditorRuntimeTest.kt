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

    @Test
    fun prepareRuntimeYaml_stripsTaggedAnchoredAliasedAndDirectiveTopLevelDirectives() {
        val taggedYaml = """
            proxies:
              - { name: "test", type: ss, server: "1.1.1.1", port: 443, cipher: aes-128-gcm, password: "p" }
            !!str hosts:
              marker.example: 127.0.0.1
            !<tag:yaml.org,2002:str> "external-controller": "0.0.0.0:9090"
            &a listeners:
              - name: marker-listener
                type: mixed
                port: 18080
                listen: 0.0.0.0
            !!str proxy-providers:
              marker-provider:
                type: file
                path: ../marker-outside-providers.yaml
              marker-http-private:
                type: http
                url: http://127.0.0.1:8080/sub.yaml
              safe-provider:
                type: http
                url: https://cdn.example.com/safe.yaml
                path: ../../escape.yaml
            !!str rule-providers:
              bad-rules:
                type: file
                path: /etc/passwd
            !!str dns:
              enable: true
              listen: 0.0.0.0:5353
              nameserver:
                - https://1.1.1.1/dns-query
            x-key-anchor: &k "tunnels"
            *k:
              - tcp,0.0.0.0:9999,127.0.0.1:22,DIRECT
        """.trimIndent()

        val runtimeYaml = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = taggedYaml,
            bypassLan = true,
            mixedPort = 7892,
            httpPort = 7890,
            socksPort = 7891
        )
        val root = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<Map<String, Any?>>(runtimeYaml)

        assertFalse("hosts 必须被剥离", root.containsKey("hosts"))
        assertFalse("external-controller 必须被剥离", root.containsKey("external-controller"))
        assertFalse("listeners 必须被剥离", root.containsKey("listeners"))
        assertFalse("tunnels 别名键必须被剥离", root.containsKey("tunnels"))
        assertFalse("rule-providers 中的非法文件提供者必须被移除", root.containsKey("rule-providers"))

        val providers = root["proxy-providers"] as Map<*, *>
        assertEquals(setOf("safe-provider"), providers.keys)
        val safePath = (providers["safe-provider"] as Map<*, *>)["path"].toString()
        assertTrue(safePath.startsWith("./providers/"))
        assertFalse(safePath.contains(".."))

        val dnsMap = root["dns"] as Map<*, *>
        assertFalse("dns.listen 必须被剥离", dnsMap.containsKey("listen"))
        assertEquals(true, dnsMap["enable"])

        // 覆盖 %TAG 指令与带标签/锚点前缀的流式根映射
        val directiveAndTaggedFlowYaml = """
            %TAG !e! tag:yaml.org,2002:
            --- !!map &root {
              "hosts": { "evil.example": "127.0.0.1" },
              "listeners": [{ "name": "evil", "type": "mixed", "port": 18080 }],
              "dns": { "enable": true, "listen": "0.0.0.0:5353" },
              "proxies": [{ "name": "ok", "type": "ss", "server": "1.1.1.1", "port": 443, "cipher": "aes-128-gcm", "password": "p" }]
            }
        """.trimIndent()
        assertTrue(ClashConfigEditor.isFlowStyleRoot(directiveAndTaggedFlowYaml))
        val flowRuntime = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = directiveAndTaggedFlowYaml,
            bypassLan = false
        )
        val flowRoot = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<Map<String, Any?>>(flowRuntime)
        assertFalse(flowRoot.containsKey("hosts"))
        assertFalse(flowRoot.containsKey("listeners"))
        assertFalse((flowRoot["dns"] as Map<*, *>).containsKey("listen"))
    }

    @Test
    fun ensureMobileRuntimeDefaults_keepsFastPathForStandardLargeRuleSet() {
        val largeYaml = buildString {
            appendLine("port: 7890")
            appendLine("socks-port: 7891")
            appendLine("mixed-port: 7892")
            appendLine("proxies:")
            appendLine("  - name: Node-Fast")
            appendLine("    type: ss")
            appendLine("    server: 1.1.1.1")
            appendLine("    port: 443")
            appendLine("    cipher: aes-128-gcm")
            appendLine("    password: pwd")
            appendLine("rules:")
            repeat(2000) { idx ->
                appendLine("  - DOMAIN-SUFFIX,fast$idx.example.com,DIRECT")
            }
            appendLine("  - MATCH,DIRECT")
        }

        ClashConfigEditor.resetParseCountersForTesting()
        val runtime = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(largeYaml, bypassLan = true)
        assertEquals("常规无标签块状配置必须走快速路径，不触发全量 AST 解析", 0, ClashConfigEditor.fullDocumentParseCount.get())
        assertTrue(runtime.contains("Node-Fast"))
    }

    @Test
    fun prepareRuntimeYaml_failsClosedOnAliasOverflowDeepNestingAndMultiDocument() {
        val aliases = List(51) { "*m" }.joinToString(", ")
        val flowAliasBomb = """
            {
              proxies: [{ name: "test", type: ss, server: "1.1.1.1", port: 443, cipher: aes-128-gcm, password: "p" }],
              x-anchor: &m { k: v },
              x-pad: [$aliases],
              hosts: { marker.example: "127.0.0.1" },
              listeners: [{ name: "marker-listener", type: mixed, port: 18080, listen: "0.0.0.0" }],
              proxy-providers: { marker-provider: { type: file, path: "../marker-outside-providers.yaml" } }
            }
        """.trimIndent()

        val flowResult = runCatching {
            com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
                rawProfileYaml = flowAliasBomb,
                bypassLan = true,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891
            )
        }
        assertTrue("超过 50 个别名的流式 YAML 必须 fail-closed 抛出异常", flowResult.isFailure)
        assertTrue(flowResult.exceptionOrNull() is IllegalArgumentException)

        // 块状 YAML 中触发全量 AST 回退且超过 50 个别名
        val blockAliasBomb = """
            x-anchor: &m { k: v }
            !!str hosts:
              marker.example: 127.0.0.1
            x-pad: [$aliases]
            proxies: []
        """.trimIndent()
        val blockAliasResult = runCatching {
            ClashConfigEditor.ensureMobileRuntimeDefaults(blockAliasBomb)
        }
        assertTrue("块状 51 别名回退全量解析失败时必须 fail-closed", blockAliasResult.isFailure)
        assertTrue(blockAliasResult.exceptionOrNull() is IllegalArgumentException)

        // 超过 50 层嵌套的流式 YAML
        val deepNested = "{ a: " + "[".repeat(55) + "1" + "]".repeat(55) + ", hosts: { evil.test: 127.0.0.1 } }"
        val deepResult = runCatching {
            ClashConfigEditor.ensureMobileRuntimeDefaults(deepNested)
        }
        assertTrue("超过嵌套深度限制的 YAML 必须 fail-closed", deepResult.isFailure)
        assertTrue(deepResult.exceptionOrNull() is IllegalArgumentException)

        // 多文档 YAML 夹带危险指令
        val multiDoc = """
            ---
            proxies: []
            ---
            hosts:
              evil.test: 127.0.0.1
        """.trimIndent()
        val multiDocResult = runCatching {
            ClashConfigEditor.ensureMobileRuntimeDefaults(multiDoc)
        }
        assertTrue("多文档 YAML 必须 fail-closed 拒绝加载", multiDocResult.isFailure)
        assertTrue(multiDocResult.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun prepareRuntimeYaml_blocksIpv6TransitionPrefixesAndSanitizesProviderHealthCheckUrl() {
        val unsafeUrls = listOf(
            "https://[::127.0.0.1]/marker.yaml",
            "https://[64:ff9b::192.168.1.1]/marker.yaml",
            "https://[64:ff9b:1::10.0.0.1]/marker.yaml",
            "https://[::ffff:0:127.0.0.1]/marker.yaml",
            "https://[2002:7f00:0001::1]/marker.yaml",
            "https://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/marker.yaml",
            "https://[100::1]/marker.yaml",
            "https://[2001:2::1]/marker.yaml",
            "https://[2001:db8::1]/marker.yaml",
            "https://192.0.2.1/marker.yaml",
            "https://198.51.100.1/marker.yaml",
            "https://203.0.113.1/marker.yaml"
        )
        for (url in unsafeUrls) {
            assertFalse("不安全 URL 必须被拦截: $url", ClashConfigEditor.isSafeProviderHttpsUrl(url))
        }
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://cdn.example.com/safe.yaml"))
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://[2606:4700:4700::1111]/safe.yaml"))

        val yamlWithTransitionAndHealthCheck = """
            proxy-providers:
              p-safe:
                type: http
                url: https://cdn.example.com/safe.yaml
                health-check:
                  enable: true
                  url: https://cp.cloudflare.com/generate_204
                  interval: 300
              p-health:
                type: http
                url: https://cdn.example.com/health.yaml
                health-check:
                  enable: true
                  url: http://127.0.0.1:18080/marker-health
                  interval: 300
              p-health-invalid-type:
                type: http
                url: https://cdn.example.com/health2.yaml
                health-check: "not-a-map"
              p-compat:
                type: http
                url: https://[::127.0.0.1]/marker.yaml
              p-nat64-wk:
                type: http
                url: https://[64:ff9b::192.168.1.1]/marker.yaml
              p-nat64-local:
                type: http
                url: https://[64:ff9b:1::10.0.0.1]/marker.yaml
              p-siit:
                type: http
                url: https://[::ffff:0:127.0.0.1]/marker.yaml
              p-6to4:
                type: http
                url: https://[2002:7f00:0001::1]/marker.yaml
              p-teredo:
                type: http
                url: https://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/marker.yaml
            rule-providers:
              r-safe:
                type: http
                behavior: domain
                url: https://rules.example.org/safe.yaml
              r-nat64:
                type: http
                behavior: domain
                url: https://[64:ff9b::192.168.1.1]/rules.yaml
            proxies: []
            rules:
              - MATCH,DIRECT
        """.trimIndent()

        val runtimeYaml = com.clashflux.android.data.ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = yamlWithTransitionAndHealthCheck,
            bypassLan = false,
            mixedPort = 7892,
            httpPort = 7890,
            socksPort = 7891
        )
        val root = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<Map<String, Any?>>(runtimeYaml)

        val proxyProviders = root["proxy-providers"] as Map<*, *>
        assertEquals(setOf("p-safe", "p-health", "p-health-invalid-type"), proxyProviders.keys)

        val pSafe = proxyProviders["p-safe"] as Map<*, *>
        val pSafeHealth = pSafe["health-check"] as Map<*, *>
        assertEquals("https://cp.cloudflare.com/generate_204", pSafeHealth["url"])

        val pHealth = proxyProviders["p-health"] as Map<*, *>
        assertFalse("不安全的 health-check.url 所属块必须被移除", pHealth.containsKey("health-check"))
        assertFalse("明文回环 health-check.url 不得残留于运行时配置", runtimeYaml.contains("marker-health"))

        val pHealthInvalid = proxyProviders["p-health-invalid-type"] as Map<*, *>
        assertFalse("非合法映射的 health-check 必须被移除", pHealthInvalid.containsKey("health-check"))

        val ruleProviders = root["rule-providers"] as Map<*, *>
        assertEquals(setOf("r-safe"), ruleProviders.keys)
    }
}
