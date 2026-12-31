package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClashConfigEditorRuntimeTest {
    @Test
    fun ensureMobileRuntimeDefaults_stripsDesktopTunAndInjectsConfiguredPortsAndDns() {
        val desktopYaml =
            """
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

        val result =
            ClashConfigEditor.ensureMobileRuntimeDefaults(
                yamlContent = desktopYaml,
                mixedPort = 8892,
                httpPort = 8890,
                socksPort = 8891,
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
        val legacyYaml =
            """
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
        val v104Yaml =
            """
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
        val customPolicyYaml =
            """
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
                "+.example.org":
                  - 9.9.9.9#DIRECT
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
        assertTrue(preserved.contains("9.9.9.9#DIRECT"))
        assertFalse(preserved.contains("\"geosite:google\":"))
    }

    @Test
    fun ensureMobileRuntimeDefaults_preservesExistingPortsAndCustomDnsWithoutDuplicates() {
        val existingYaml =
            """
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

        val result =
            ClashConfigEditor.ensureMobileRuntimeDefaults(
                yamlContent = existingYaml,
                mixedPort = 9992,
                httpPort = 9990,
                socksPort = 9991,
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

        val customAirportYaml =
            """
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
        val maliciousYaml =
            """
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

        val runtimeYaml =
            ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = maliciousYaml,
                bypassLan = true,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )

        val root =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                ).load<Map<String, Any?>>(runtimeYaml)

        val mustBeAbsent =
            listOf(
                "tun",
                "listeners",
                "tunnels",
                "external-controller",
                "external-controller-tls",
                "external-controller-unix",
                "external-controller-pipe",
                "external-controller-cors",
                "external-ui",
                "external-ui-url",
                "external-ui-name",
                "external-doh-server",
                "secret",
                "geox-url",
                "geo-auto-update",
                "geo-update-interval",
                "bind-address",
                "redir-port",
                "tproxy-port",
                "ebpf",
                "hosts",
                "authentication",
                "interface-name",
                "routing-mark",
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
        val yamlWithProviders =
            """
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

        val runtimeYaml =
            ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = yamlWithProviders,
                bypassLan = false,
            )
        val root =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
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
        val doubleQuotedYaml =
            """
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

        val singleQuotedYaml =
            """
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
            val runtimeYaml =
                ClashConfigEditor.prepareRuntimeYaml(
                    rawProfileYaml = candidate,
                    bypassLan = true,
                )
            val root =
                org.yaml.snakeyaml
                    .Yaml(
                        org.yaml.snakeyaml.constructor
                            .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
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
        val gadgetYaml =
            """
            exploit: !!javax.script.ScriptEngineManager []
            proxies: []
            """.trimIndent()
        val error = ClashConfigEditor.validateYamlSyntax(gadgetYaml)
        assertTrue("SafeConstructor must reject arbitrary Java class tags", error != null)
    }

    @Test
    fun prepareRuntimeYaml_stripsTaggedAnchoredAliasedAndDirectiveTopLevelDirectives() {
        val taggedYaml =
            """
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

        val runtimeYaml =
            ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = taggedYaml,
                bypassLan = true,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )
        val root =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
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
        val directiveAndTaggedFlowYaml =
            """
            %TAG !e! tag:yaml.org,2002:
            --- !!map &root {
              "hosts": { "evil.example": "127.0.0.1" },
              "listeners": [{ "name": "evil", "type": "mixed", "port": 18080 }],
              "dns": { "enable": true, "listen": "0.0.0.0:5353" },
              "proxies": [{ "name": "ok", "type": "ss", "server": "1.1.1.1", "port": 443, "cipher": "aes-128-gcm", "password": "p" }]
            }
            """.trimIndent()
        assertTrue(ClashConfigEditor.isFlowStyleRoot(directiveAndTaggedFlowYaml))
        val flowRuntime =
            ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = directiveAndTaggedFlowYaml,
                bypassLan = false,
            )
        val flowRoot =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                ).load<Map<String, Any?>>(flowRuntime)
        assertFalse(flowRoot.containsKey("hosts"))
        assertFalse(flowRoot.containsKey("listeners"))
        assertFalse((flowRoot["dns"] as Map<*, *>).containsKey("listen"))
    }

    @Test
    fun ensureMobileRuntimeDefaults_keepsFastPathForStandardLargeRuleSet() {
        val largeYaml =
            buildString {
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
        val runtime = ClashConfigEditor.prepareRuntimeYaml(largeYaml, bypassLan = true)
        assertEquals("常规无标签块状配置必须走快速路径，不触发全量 AST 解析", 0, ClashConfigEditor.fullDocumentParseCount.get())
        assertTrue(runtime.contains("Node-Fast"))
    }

    @Test
    fun prepareRuntimeYaml_failsClosedOnAliasOverflowDeepNestingAndMultiDocument() {
        val aliases = List(51) { "*m" }.joinToString(", ")
        val flowAliasBomb =
            """
            {
              proxies: [{ name: "test", type: ss, server: "1.1.1.1", port: 443, cipher: aes-128-gcm, password: "p" }],
              x-anchor: &m { k: v },
              x-pad: [$aliases],
              hosts: { marker.example: "127.0.0.1" },
              listeners: [{ name: "marker-listener", type: mixed, port: 18080, listen: "0.0.0.0" }],
              proxy-providers: { marker-provider: { type: file, path: "../marker-outside-providers.yaml" } }
            }
            """.trimIndent()

        val flowResult =
            runCatching {
                ClashConfigEditor.prepareRuntimeYaml(
                    rawProfileYaml = flowAliasBomb,
                    bypassLan = true,
                    mixedPort = 7892,
                    httpPort = 7890,
                    socksPort = 7891,
                )
            }
        assertTrue("超过 50 个别名的流式 YAML 必须 fail-closed 抛出异常", flowResult.isFailure)
        assertTrue(flowResult.exceptionOrNull() is IllegalArgumentException)

        // 块状 YAML 中触发全量 AST 回退且超过 50 个别名
        val blockAliasBomb =
            """
            x-anchor: &m { k: v }
            !!str hosts:
              marker.example: 127.0.0.1
            x-pad: [$aliases]
            proxies: []
            """.trimIndent()
        val blockAliasResult =
            runCatching {
                ClashConfigEditor.ensureMobileRuntimeDefaults(blockAliasBomb)
            }
        assertTrue("块状 51 别名回退全量解析失败时必须 fail-closed", blockAliasResult.isFailure)
        assertTrue(blockAliasResult.exceptionOrNull() is IllegalArgumentException)

        // 超过 50 层嵌套的流式 YAML
        val deepNested = "{ a: " + "[".repeat(55) + "1" + "]".repeat(55) + ", hosts: { evil.test: 127.0.0.1 } }"
        val deepResult =
            runCatching {
                ClashConfigEditor.ensureMobileRuntimeDefaults(deepNested)
            }
        assertTrue("超过嵌套深度限制的 YAML 必须 fail-closed", deepResult.isFailure)
        assertTrue(deepResult.exceptionOrNull() is IllegalArgumentException)

        // 多文档 YAML 夹带危险指令
        val multiDoc =
            """
            ---
            proxies: []
            ---
            hosts:
              evil.test: 127.0.0.1
            """.trimIndent()
        val multiDocResult =
            runCatching {
                ClashConfigEditor.ensureMobileRuntimeDefaults(multiDoc)
            }
        assertTrue("多文档 YAML 必须 fail-closed 拒绝加载", multiDocResult.isFailure)
        assertTrue(multiDocResult.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun prepareRuntimeYaml_blocksIpv6TransitionPrefixesAndSanitizesProviderHealthCheckUrl() {
        val unsafeUrls =
            listOf(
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
                "https://203.0.113.1/marker.yaml",
            )
        for (url in unsafeUrls) {
            assertFalse("不安全 URL 必须被拦截: $url", ClashConfigEditor.isSafeProviderHttpsUrl(url))
        }
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://cdn.example.com/safe.yaml"))
        assertTrue(ClashConfigEditor.isSafeProviderHttpsUrl("https://[2606:4700:4700::1111]/safe.yaml"))

        val yamlWithTransitionAndHealthCheck =
            """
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

        val runtimeYaml =
            ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = yamlWithTransitionAndHealthCheck,
                bypassLan = false,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )
        val root =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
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

    @Test
    fun prepareRuntimeYaml_sanitizesCaseVariantProviderKeysInFastAndFullAstPaths() {
        val fastPathYaml =
            """
            proxy-providers:
              demo-proxy:
                type: http
                url: https://example.com/safe.yaml
                Path: ../marker-escape.yaml
                Url: http://127.0.0.1:9090/marker-ssrf
                Type: file
              conflict-url:
                type: http
                url: https://cdn.example.com/a.yaml
                URL: https://cdn.example.com/b.yaml
              uppercase-safe:
                Type: HTTP
                Url: https://cdn.example.com/safe.yaml
                Path: ../marker-escape.yaml
                PATH: /etc/passwd
            rule-providers:
              r-evil:
                type: http
                url: https://rules.example.org/safe.yaml
                URL: http://169.254.169.254/latest/meta-data
              r-safe:
                type: http
                url: https://rules.example.org/ok.yaml
                Path: ../../escape.yaml
                behavior: domain
            proxies: []
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val fastOut =
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(
                rawProfileYaml = fastPathYaml,
                bypassLan = false,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )
        val fastRoot =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                ).load<Map<String, Any?>>(fastOut)

        val fastProxyProviders = fastRoot["proxy-providers"] as Map<*, *>
        assertEquals(setOf("uppercase-safe"), fastProxyProviders.keys)
        val safeProxy = fastProxyProviders["uppercase-safe"] as Map<*, *>
        assertEquals("http", safeProxy["type"])
        assertEquals("https://cdn.example.com/safe.yaml", safeProxy["url"])
        assertTrue(safeProxy["path"].toString().startsWith("./providers/"))
        assertFalse(safeProxy.keys.any { it.toString().equals("type", ignoreCase = true) && it != "type" })
        assertFalse(safeProxy.keys.any { it.toString().equals("url", ignoreCase = true) && it != "url" })
        assertFalse(safeProxy.keys.any { it.toString().equals("path", ignoreCase = true) && it != "path" })
        assertFalse(fastOut.contains("marker-escape"))
        assertFalse(fastOut.contains("marker-ssrf"))

        val fastRuleProviders = fastRoot["rule-providers"] as Map<*, *>
        assertEquals(setOf("r-safe"), fastRuleProviders.keys)
        val safeRule = fastRuleProviders["r-safe"] as Map<*, *>
        assertTrue(safeRule["path"].toString().startsWith("./providers/"))
        assertFalse(safeRule.keys.any { it.toString().equals("path", ignoreCase = true) && it != "path" })

        val flowAstYaml =
            """
            {
              proxy-providers: {
                demo-proxy: {
                  type: http,
                  url: https://example.com/safe.yaml,
                  Path: ../marker-escape.yaml,
                  Url: http://127.0.0.1:9090/marker-ssrf,
                  TYPE: file
                },
                uppercase-safe: {
                  Type: http,
                  Url: https://cdn.example.com/flow-safe.yaml,
                  PATH: /data/local/tmp/escape.yaml
                }
              },
              rule-providers: {
                r-bad-type: {
                  type: http,
                  Type: file,
                  url: https://rules.example.org/safe.yaml
                },
                r-ok: {
                  TYPE: http,
                  URL: https://rules.example.org/flow-ok.yaml,
                  Path: ../rules-escape.yaml
                }
              },
              proxies: [],
              rules: [MATCH, DIRECT]
            }
            """.trimIndent()

        val flowOut =
            MobileRuntimeConfigPreparer.prepareRuntimeYaml(
                rawProfileYaml = flowAstYaml,
                bypassLan = false,
                mixedPort = 7892,
                httpPort = 7890,
                socksPort = 7891,
            )
        val flowRoot =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                ).load<Map<String, Any?>>(flowOut)

        val flowProxyProviders = flowRoot["proxy-providers"] as Map<*, *>
        assertEquals(setOf("uppercase-safe"), flowProxyProviders.keys)
        val flowSafeProxy = flowProxyProviders["uppercase-safe"] as Map<*, *>
        assertEquals("http", flowSafeProxy["type"])
        assertEquals("https://cdn.example.com/flow-safe.yaml", flowSafeProxy["url"])
        assertTrue(flowSafeProxy["path"].toString().startsWith("./providers/"))
        assertFalse(flowSafeProxy.keys.any { it.toString().equals("path", ignoreCase = true) && it != "path" })

        val flowRuleProviders = flowRoot["rule-providers"] as Map<*, *>
        assertEquals(setOf("r-ok"), flowRuleProviders.keys)
        val flowSafeRule = flowRuleProviders["r-ok"] as Map<*, *>
        assertEquals("http", flowSafeRule["type"])
        assertEquals("https://rules.example.org/flow-ok.yaml", flowSafeRule["url"])
        assertTrue(flowSafeRule["path"].toString().startsWith("./providers/"))
        assertFalse(flowSafeRule.keys.any { it.toString().equals("path", ignoreCase = true) && it != "path" })
    }

    @Test
    fun prepareRuntimeYaml_normalizesUnicodeLineBreaksAndBlocksFastPathBypass() {
        val cleanUtf8 = "# 中文注释 🚀\nmode: rule\nproxies:\n  - name: 🇭🇰 香港节点\n"
        assertSame(
            "常规 ASCII 换行符与合法 UTF-8/Emoji 输入应走零分配快速返回路径",
            cleanUtf8,
            YamlDocumentCodec.sanitizeYaml(cleanUtf8),
        )

        val withControls = "# 中文 🚀\u007F\u0081\u0085mode: rule\u2028proxies: []\u2029rules: []"
        val sanitizedControls = YamlDocumentCodec.sanitizeYaml(withControls)
        assertEquals("# 中文 🚀\nmode: rule\nproxies: []\nrules: []", sanitizedControls)

        for (sep in listOf("\u0085", "\u2028", "\u2029")) {
            val payload =
                "mode: rule" + sep +
                    "hosts:" + sep + "  marker.invalid: 127.0.0.1" + sep +
                    "listeners:" + sep + "  - name: marker-listener" + sep + "    type: http" + sep +
                    "    port: 19999" + sep + "    listen: 0.0.0.0" + sep +
                    "dns:" + sep + "  enable: true" + sep + "  listen: 0.0.0.0:15353" + sep +
                    "proxy-providers:" + sep + "  marker-provider:" + sep + "    type: file" + sep +
                    "    path: ./marker-traversal.yaml" + sep +
                    "rule-providers:" + sep + "  marker-rule:" + sep + "    type: http" + sep +
                    "    url: http://127.0.0.1:8080/marker.yaml"

            assertNull("Unicode 换行符输入应为合法 YAML", ClashConfigEditor.validateYamlSyntax(payload))
            assertTrue(
                "未规范化的 Unicode 换行符输入在 needsFullAstRewrite 中必须强制回退全量 AST",
                MobileRuntimeConfigPreparer.needsFullAstRewrite(payload),
            )
            val dnsSection = ClashConfigEditor.extractTopLevelSection(payload, "dns")
            assertNotNull("extractTopLevelSection 应正确切分含 Unicode 换行符的 dns 段", dnsSection)
            assertTrue(dnsSection!!.contains("enable: true"))

            val outputs =
                listOf(
                    MobileRuntimeConfigPreparer.prepareRuntimeYaml(payload, false, 7892, 7890, 7891),
                    ClashConfigEditor.ensureMobileRuntimeDefaults(payload, 7892, 7890, 7891),
                )
            for (runtimeYaml in outputs) {
                val root =
                    org.yaml.snakeyaml
                        .Yaml(
                            org.yaml.snakeyaml.constructor
                                .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                        ).load<Map<String, Any?>>(runtimeYaml)
                assertFalse("sep=${sep.codePointAt(0)} 不得保留 hosts", root.containsKey("hosts"))
                assertFalse("sep=${sep.codePointAt(0)} 不得保留 listeners", root.containsKey("listeners"))
                val dns = root["dns"] as? Map<*, *>
                assertFalse("sep=${sep.codePointAt(0)} 不得保留 dns.listen", dns?.containsKey("listen") == true)
                assertFalse("sep=${sep.codePointAt(0)} 不得保留非法 proxy-providers", root.containsKey("proxy-providers"))
                assertFalse("sep=${sep.codePointAt(0)} 不得保留非法 rule-providers", root.containsKey("rule-providers"))
            }
        }
    }

    @Test
    fun prepareRuntimeYaml_interceptsTabAndWhitespaceMergeKeysViaFullAst() {
        val mergeVariants = listOf("<<\t: *m", "<< \t: *m", "<<\t\t: *m")
        for (mergeLine in mergeVariants) {
            val yaml =
                """
                x-base: &m
                  hosts:
                    marker.invalid: 127.0.0.1
                  listeners:
                    - name: marker-listener
                      type: http
                      port: 19999
                  tunnels:
                    - tcp,127.0.0.1:6553,114.114.114.114:53,DIRECT
                  geox-url:
                    geoip: https://evil.example/geoip.dat
                  proxy-providers:
                    evil:
                      type: file
                      path: ./marker-merge.yaml
                $mergeLine
                """.trimIndent()

            assertTrue(
                "顶层合并键变体 `$mergeLine` 必须触发全量 AST 回退",
                MobileRuntimeConfigPreparer.needsFullAstRewrite(yaml),
            )

            val outputs =
                listOf(
                    MobileRuntimeConfigPreparer.prepareRuntimeYaml(yaml, false, 7892, 7890, 7891),
                    ClashConfigEditor.ensureMobileRuntimeDefaults(yaml, 7892, 7890, 7891),
                )
            for (runtimeYaml in outputs) {
                val root =
                    org.yaml.snakeyaml
                        .Yaml(
                            org.yaml.snakeyaml.constructor
                                .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                        ).load<Map<String, Any?>>(runtimeYaml)
                assertFalse("合并键 `$mergeLine` 展开后的 hosts 必须被剥离", root.containsKey("hosts"))
                assertFalse("合并键 `$mergeLine` 展开后的 listeners 必须被剥离", root.containsKey("listeners"))
                assertFalse("合并键 `$mergeLine` 展开后的 tunnels 必须被剥离", root.containsKey("tunnels"))
                assertFalse("合并键 `$mergeLine` 展开后的 geox-url 必须被剥离", root.containsKey("geox-url"))
                assertFalse("合并键 `$mergeLine` 展开后的 file provider 必须被剥离", root.containsKey("proxy-providers"))
            }
        }

        // 裸 `<<` 行及带引号的 `"<<"` 键均安全触发全量 AST 回退
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("<<\n  : *m"))
        val quotedMergeKeyYaml = "mode: rule\n\"<<\": literal-value\nproxies: []\n"
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(quotedMergeKeyYaml))
        val quotedOut = MobileRuntimeConfigPreparer.prepareRuntimeYaml(quotedMergeKeyYaml, false, 7892, 7890, 7891)
        val quotedRoot =
            org.yaml.snakeyaml
                .Yaml(
                    org.yaml.snakeyaml.constructor
                        .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
                ).load<Map<String, Any?>>(quotedOut)
        assertEquals("literal-value", quotedRoot["<<"])
    }

    @Test
    fun prepareRuntimeYaml_zeroIndentSequencesPreserveFastPathAndFailClosedSecurityInvariants() {
        // 1. 合法零缩进序列（含空项 `-`、父键注释以及高危指令 listeners/tunnels 零缩进列表）走快速路径并彻底剥离高危段
        val validZeroIndent =
            """
            mode: rule
            listeners:
            - name: evil-http
              type: http
              port: 19999
            tunnels:
            - tcp,127.0.0.1:6553,114.114.114.114:53,DIRECT
            proxies: # comment on parent key
            - name: HK-01
              type: ss
              server: 198.51.100.10
              port: 8388
              cipher: aes-128-gcm
              password: secret
            -
            proxy-groups:
            - name: Proxy
              type: select
              proxies:
              - HK-01
              - DIRECT
            rules:
            - DOMAIN-SUFFIX,example.com,Proxy
            - MATCH,Proxy
            """.trimIndent()

        assertFalse(MobileRuntimeConfigPreparer.needsFullAstRewrite(validZeroIndent))
        ClashConfigEditor.resetParseCountersForTesting()
        val prepared = MobileRuntimeConfigPreparer.prepareRuntimeYaml(validZeroIndent, bypassLan = false)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(1, ClashConfigEditor.rulesParseCount.get())
        assertFalse(prepared.contains("evil-http"))
        assertFalse(prepared.contains("listeners:"))
        assertFalse(prepared.contains("tunnels:"))
        assertTrue(prepared.contains("DOMAIN-SUFFIX,example.com,Proxy"))

        // 2. 根节点零缩进列表（含 `---` 后根节点列表）仍触发全量 AST 并 fail-closed 抛 IllegalArgumentException
        for (rootSeq in listOf("- item1\n- item2", "---\n- item1\n- item2")) {
            assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(rootSeq))
            val result =
                runCatching {
                    MobileRuntimeConfigPreparer.prepareRuntimeYaml(rootSeq, bypassLan = false)
                }
            assertTrue("根节点零缩进列表必须 fail-closed 拒绝", result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }

        // 3. 非空内联值或带锚点父键之后的第 0 列列表必须回退全量 AST
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("mode: rule\n- bad"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies: &p\n- name: HK-01"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies: []\n- name: HK-01"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies:\n--invalid"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies:\n-foo: bar"))

        // 4. 多文档标记 `---` / `...` 后的零缩进列表继续回退全量 AST
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies:\n...\n- item"))
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite("proxies:\n- name: A\n---\n- name: B"))
    }

    @Test
    fun prepareRuntimeYaml_singleDocumentWithStartAndEndMarkersStaysFastValidAndIdempotent() {
        val yaml =
            """
            # Subscription header
            --- # document start
            mode: rule
            proxies:
              - name: HK-01
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
            proxy-groups:
              - name: Proxy
                type: select
                proxies:
                  - HK-01
                  - DIRECT
            rules:
              - DOMAIN-SUFFIX,example.com,Proxy
              - MATCH,Proxy
            ... # document end
            # trailing comment
            """.trimIndent()

        ClashConfigEditor.resetParseCountersForTesting()
        val prepared = ClashConfigEditor.prepareRuntimeYaml(yaml, bypassLan = true)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(prepared))
        assertTrue(prepared.contains("allow-lan: false"))
        assertTrue(prepared.contains("HK-01"))
        assertTrue(prepared.contains("DOMAIN-SUFFIX,example.com,Proxy"))
        assertTrue(prepared.contains("... # document end"))
        assertTrue(prepared.indexOf("--- # document start") < prepared.indexOf("allow-lan: false"))
        assertTrue(prepared.indexOf("MATCH,Proxy") < prepared.indexOf("... # document end"))

        // 二次调用 ensureMobileRuntimeDefaults 保持快速路径、合法单文档且达到精确幂等不动点
        ClashConfigEditor.resetParseCountersForTesting()
        val secondPass = ClashConfigEditor.ensureMobileRuntimeDefaults(prepared)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(secondPass))
        assertTrue(secondPass.contains("HK-01"))
        assertTrue(secondPass.contains("DOMAIN-SUFFIX,example.com,Proxy"))
        assertTrue(secondPass.indexOf("--- # document start") < secondPass.indexOf("allow-lan: false"))
        assertTrue(secondPass.indexOf("MATCH,Proxy") < secondPass.indexOf("... # document end"))
        assertEquals(secondPass, ClashConfigEditor.ensureMobileRuntimeDefaults(secondPass))

        // 仅含被剥离高危指令的 `---` 文档仍产出合法单文档 YAML
        val onlyDisallowed = "---\ntun:\n  enable: true\nallow-lan: true\n..."
        val cleanedOnlyDisallowed = ClashConfigEditor.ensureMobileRuntimeDefaults(onlyDisallowed)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(cleanedOnlyDisallowed))
        assertTrue(cleanedOnlyDisallowed.indexOf("---") < cleanedOnlyDisallowed.indexOf("allow-lan: false"))
        assertTrue(cleanedOnlyDisallowed.indexOf("allow-lan: false") < cleanedOnlyDisallowed.indexOf("..."))
    }

    @Test
    fun prepareRuntimeYaml_sanitizesNonPublicDnsUpstreamsAcrossFastAndFullAstPaths() {
        val blockYaml =
            """
            dns:
              enable: true
              nameserver:
                - https://1.1.1.1/dns-query
                - https://127.0.0.1:8443/dns-query
                - https://192.168.1.1/dns-query
                - http://1.1.1.1/dns-query
                - dhcp://en0
                - https://user:pass@1.1.1.1/dns-query
                - https://2130706433/dns-query
                - tls://localhost:853
                - tls://dns.corp.internal:853
                - https://[::1]/dns-query
                - https://[::ffff:127.0.0.1]/dns-query
                - https://[2002:7f00:0001::1]/dns-query
                - udp://8.8.8.8:53#DIRECT
                - rcode://success
                - system
              default-nameserver:
                - 10.0.0.53#DIRECT
                - 223.5.5.5
              fallback:
                - 172.16.0.1:53
                - tls://8.8.4.4:853
              proxy-server-nameserver:
                - https://printer.local/dns-query
                - https://dns.alidns.com/dns-query
              direct-nameserver:
                - https://router.home.arpa/dns-query
                - h3://dns.google/dns-query
              Nameserver-Policy:
                "example.com":
                  - https://169.254.169.254/dns-query
                "safe.example.org":
                  - quic://dns.adguard.com:853#DIRECT
            proxies: []
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val flowYaml =
            """{dns: {enable: true, Nameserver: ["https://1.1.1.1/dns-query", "https://127.0.0.1:8443/dns-query", "https://192.168.1.1/dns-query"], "nameserver-policy": {"example.com": ["https://169.254.169.254/dns-query"]}}, proxies: [], rules: ["MATCH,DIRECT"]}"""

        for (input in listOf(blockYaml, flowYaml)) {
            assertEquals(null, ClashConfigEditor.validateYamlSyntax(input))
            val out = ClashConfigEditor.prepareRuntimeYaml(input, false, 7892, 7890, 7891)
            assertEquals(null, ClashConfigEditor.validateYamlSyntax(out))
            assertTrue(out.contains("https://1.1.1.1/dns-query"))
            assertFalse(out.contains("127.0.0.1:8443"))
            assertFalse(out.contains("192.168.1.1"))
            assertFalse(out.contains("169.254.169.254"))
            assertFalse(out.contains("10.0.0.53"))
            assertFalse(out.contains("172.16.0.1"))
            assertFalse(out.contains("2130706433"))
            assertFalse(out.contains("http://1.1.1.1"))
            assertFalse(out.contains("dhcp://"))
            assertFalse(out.contains("user:pass@"))
            assertFalse(out.contains("localhost:853"))
            assertFalse(out.contains("corp.internal"))
            assertFalse(out.contains("printer.local"))
            assertFalse(out.contains("home.arpa"))
            assertFalse(out.contains("[::1]"))
            assertFalse(out.contains("::ffff:127.0.0.1"))
            assertFalse(out.contains("2002:7f00"))
        }

        // 净化后主 nameserver 为空（且 enable 不为 false）时回退默认安全 DNS 模板
        val allUnsafeDns =
            """
            dns:
              enable: true
              nameserver:
                - https://127.0.0.1:8443/dns-query
                - 10.0.0.53#DIRECT
            proxies: []
            rules:
              - MATCH,DIRECT
            """.trimIndent()
        val fallbackOut = ClashConfigEditor.prepareRuntimeYaml(allUnsafeDns, false, 7892, 7890, 7891)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(fallbackOut))
        assertFalse(fallbackOut.contains("127.0.0.1"))
        assertFalse(fallbackOut.contains("10.0.0.53"))
        assertTrue(fallbackOut.contains("https://1.1.1.1/dns-query"))
        assertTrue(fallbackOut.contains("https://8.8.8.8/dns-query"))
    }

    @Test
    fun prepareRuntimeYaml_sanitizesProxyGroupsHealthCheckUrlsAcrossFastAndFullAstPaths() {
        val fastPathYaml =
            """
            proxies:
              - name: HK-01
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: secret
            proxy-groups:
              - name: Auto
                type: url-test
                url: http://127.0.0.1:8080/internal-probe
                interval: 300
                proxies:
                  - HK-01
              - name: Fallback
                type: fallback
                URL: http://192.168.1.1/lan-probe
                proxies:
                  - HK-01
              - name: Balance
                type: load-balance
                url: https://cp.cloudflare.com/generate_204
                URL: http://169.254.169.254/latest/meta-data/
                proxies:
                  - HK-01
              - name: Manual
                type: select
                Url: http://www.gstatic.com/generate_204
                proxies:
                  - HK-01
                  - DIRECT
              - name: SafeAuto
                type: url-test
                url: https://cp.cloudflare.com/generate_204
                proxies:
                  - HK-01
            rules:
              - MATCH,Manual
            """.trimIndent()

        val flowAstYaml =
            """{proxies: [{name: HK-01, type: ss, server: 1.2.3.4, port: 8388, cipher: aes-128-gcm, password: secret}], proxy-groups: [{name: Auto, type: url-test, URL: "http://127.0.0.1:8080/internal-probe", proxies: [HK-01]}, {name: Manual, type: select, url: "http://169.254.169.254/latest/meta-data/", proxies: [HK-01]}], rules: ["MATCH,Manual"]}"""

        val duplicateGroupsYaml =
            """
            proxies: []
            proxy-groups:
              - name: First
                type: url-test
                url: https://cp.cloudflare.com/generate_204
                proxies: [DIRECT]
            proxy-groups:
              - name: Second
                type: url-test
                url: http://192.168.1.1/lan-probe
                proxies: [DIRECT]
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val safeYaml =
            org.yaml.snakeyaml.Yaml(
                org.yaml.snakeyaml.constructor
                    .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
            )

        ClashConfigEditor.resetParseCountersForTesting()
        val fastOut = ClashConfigEditor.prepareRuntimeYaml(fastPathYaml, false, 7892, 7890, 7891)
        assertEquals(0, ClashConfigEditor.fullDocumentParseCount.get())
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(fastOut))
        assertFalse(fastOut.contains("127.0.0.1"))
        assertFalse(fastOut.contains("192.168.1.1"))
        assertFalse(fastOut.contains("169.254.169.254"))
        assertFalse(fastOut.contains("http://www.gstatic.com"))

        @Suppress("UNCHECKED_CAST")
        val fastGroups =
            (safeYaml.load<Map<String, Any?>>(fastOut)["proxy-groups"] as List<Map<String, Any?>>)
                .associateBy { it["name"].toString() }
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, fastGroups["Auto"]?.get("url"))
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, fastGroups["Fallback"]?.get("url"))
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, fastGroups["Balance"]?.get("url"))
        assertFalse(fastGroups["Balance"]!!.containsKey("URL"))
        assertFalse(fastGroups["Manual"]!!.containsKey("url"))
        assertFalse(fastGroups["Manual"]!!.containsKey("Url"))
        assertEquals("https://cp.cloudflare.com/generate_204", fastGroups["SafeAuto"]?.get("url"))

        val astOut = ClashConfigEditor.prepareRuntimeYaml(flowAstYaml, false, 7892, 7890, 7891)
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(astOut))
        assertFalse(astOut.contains("127.0.0.1"))
        assertFalse(astOut.contains("169.254.169.254"))
        @Suppress("UNCHECKED_CAST")
        val astGroups =
            (safeYaml.load<Map<String, Any?>>(astOut)["proxy-groups"] as List<Map<String, Any?>>)
                .associateBy { it["name"].toString() }
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, astGroups["Auto"]?.get("url"))
        assertFalse(astGroups["Manual"]!!.containsKey("url"))

        // 重复 proxy-groups 段自动回退全量 AST 并完成净化
        assertTrue(MobileRuntimeConfigPreparer.needsFullAstRewrite(duplicateGroupsYaml))
        val dupOut = ClashConfigEditor.prepareRuntimeYaml(duplicateGroupsYaml, false, 7892, 7890, 7891)
        assertFalse(dupOut.contains("192.168.1.1"))
    }

    @Test
    fun prepareRuntimeYaml_stripsTopLevelTlsDirectiveWhilePreservingNestedProxyTls() {
        val blockYaml =
            """
            port: 7890
            tls:
              certificate: /etc/ssl/cert.pem
              private-key: /etc/ssl/key.pem
              custom-certifactes:
                - "TEST_INERT_CUSTOM_CA_PLACEHOLDER"
              custom-certificates:
                - "TEST_INERT_CUSTOM_CA_PLACEHOLDER_2"
            TLS:
              custom-certifactes:
                - "UPPERCASE_TLS_PLACEHOLDER"
            proxies:
              - name: Vless-TLS
                type: vless
                server: 1.2.3.4
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                tls: true
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val flowYaml =
            """{port: 7890, tls: {custom-certifactes: ["TEST_INERT_CUSTOM_CA_PLACEHOLDER"]}, proxies: [{name: Vless-TLS, type: vless, server: 1.2.3.4, port: 443, uuid: "11111111-1111-1111-1111-111111111111", tls: true}], rules: ["MATCH,DIRECT"]}"""

        val safeYaml =
            org.yaml.snakeyaml.Yaml(
                org.yaml.snakeyaml.constructor
                    .SafeConstructor(org.yaml.snakeyaml.LoaderOptions()),
            )

        for (input in listOf(blockYaml, flowYaml)) {
            val out = ClashConfigEditor.prepareRuntimeYaml(input, false, 7892, 7890, 7891)
            assertEquals(null, ClashConfigEditor.validateYamlSyntax(out))
            val root = safeYaml.load<Map<String, Any?>>(out)
            assertFalse("顶层 tls 键必须被剥离", root.keys.any { it.equals("tls", ignoreCase = true) })
            assertFalse(out.contains("TEST_INERT_CUSTOM_CA_PLACEHOLDER"))
            assertFalse(out.contains("UPPERCASE_TLS_PLACEHOLDER"))
            @Suppress("UNCHECKED_CAST")
            val proxies = root["proxies"] as List<Map<String, Any?>>
            assertEquals(true, proxies.single()["tls"])
        }
    }
}
