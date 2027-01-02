package com.clashflux.android.ui.profiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ProxyFormMapper` 独立纯 JVM 单元测试。
 */
class ProxyFormMapperTest {
    @Test
    fun defaultPortForType_mapsKnownProtocolsAndFallsBackTo443() {
        assertEquals(8388, defaultPortForType("ss"))
        assertEquals(8388, defaultPortForType("SS"))
        assertEquals(1080, defaultPortForType("socks5"))
        assertEquals(8080, defaultPortForType("HTTP"))
        assertEquals(443, defaultPortForType("vless"))
        assertEquals(443, defaultPortForType("wireguard"))
    }

    @Test
    fun validateProxyFormInput_validatesRequiredFieldsAndVmessAlterId() {
        val emptySs =
            validateProxyFormInput(
                ProxyFormInput(name = "", type = "ss", server = " ", port = "70000", credential = "", cipher = ""),
            )
        assertTrue(ProxyFormField.SERVER in emptySs)
        assertTrue(ProxyFormField.PORT in emptySs)
        assertTrue(ProxyFormField.CREDENTIAL in emptySs)
        assertTrue(ProxyFormField.CIPHER in emptySs)

        val invalidVmess =
            validateProxyFormInput(
                ProxyFormInput(
                    name = "Vmess",
                    type = "vmess",
                    server = "1.1.1.1",
                    port = "443",
                    credential = "uuid-1",
                    alterId = "abc",
                ),
            )
        assertEquals(setOf(ProxyFormField.ALTER_ID), invalidVmess.keys)

        val negativeAlterId =
            validateProxyFormInput(
                ProxyFormInput(
                    name = "Vmess",
                    type = "vmess",
                    server = "1.1.1.1",
                    port = "443",
                    credential = "uuid-1",
                    alterId = "-1",
                ),
            )
        assertEquals(setOf(ProxyFormField.ALTER_ID), negativeAlterId.keys)

        val blankAlterIdValid =
            validateProxyFormInput(
                ProxyFormInput(
                    name = "Vmess",
                    type = "vmess",
                    server = "1.1.1.1",
                    port = "443",
                    credential = "uuid-1",
                    alterId = "   ",
                ),
            )
        assertTrue(blankAlterIdValid.isEmpty())

        // 非预设协议（wireguard/hysteria/snell）与 socks5/http 不强制要求 credential
        for (proto in listOf("wireguard", "hysteria", "snell", "socks5", "http")) {
            val errors =
                validateProxyFormInput(
                    ProxyFormInput(name = proto, type = proto, server = "example.com", port = "51820", credential = ""),
                )
            assertTrue("Expected no errors for $proto, got $errors", errors.isEmpty())
        }
    }

    @Test
    fun buildEditedProxyMap_handlesNonPresetProtocolsAndPreservesExtraFields() {
        val initialWireguard =
            mapOf<String, Any>(
                "name" to "WG-Old",
                "type" to "wireguard",
                "server" to "198.51.100.1",
                "port" to 51820,
                "private-key" to "secret-wg-key",
                "ip" to "10.0.0.2/32",
                "network" to "ws",
                "ws-opts" to mapOf("path" to "/old"),
                "grpc-opts" to mapOf("grpc-service-name" to "old"),
            )

        val result =
            buildEditedProxyMap(
                input =
                    ProxyFormInput(
                        name = "",
                        type = "wireguard",
                        server = " 198.51.100.9 ",
                        port = "51820",
                        credential = "",
                        sni = "wg.example.com",
                    ),
                initialProxy = initialWireguard,
            )

        assertTrue(result.isSuccess)
        val mapped = result.getOrThrow()
        assertEquals("自定义节点", mapped["name"])
        assertEquals("wireguard", mapped["type"])
        assertEquals("198.51.100.9", mapped["server"])
        assertEquals("secret-wg-key", mapped["private-key"])
        assertEquals("10.0.0.2/32", mapped["ip"])
        assertEquals("wg.example.com", mapped["sni"])
        assertFalse(mapped.containsKey("servername"))
        assertFalse(mapped.containsKey("network"))
        assertFalse(mapped.containsKey("ws-opts"))
        assertFalse(mapped.containsKey("grpc-opts"))

        // hysteria 与 snell 同样走非预设协议分支并保留原有扩展字段
        for (proto in listOf("hysteria", "snell")) {
            val mappedProto =
                buildEditedProxyMap(
                    input = ProxyFormInput(name = proto, type = proto, server = "198.51.100.2", port = "443", credential = ""),
                    initialProxy = mapOf("version" to 4, "obfs" to "http"),
                ).getOrThrow()
            assertEquals(proto, mappedProto["type"])
            assertEquals(4, mappedProto["version"])
            assertEquals("http", mappedProto["obfs"])
        }
    }

    @Test
    fun buildEditedProxyMap_clearsTuicPasswordWhenSecondarySecretIsBlank() {
        val initialTuic =
            mapOf<String, Any>(
                "name" to "TUIC",
                "type" to "tuic",
                "server" to "tuic.example.com",
                "port" to 443,
                "uuid" to "u1",
                "password" to "old-secret",
                "servername" to "old-sni",
            )

        val cleared =
            buildEditedProxyMap(
                input =
                    ProxyFormInput(
                        name = "TUIC",
                        type = "tuic",
                        server = "tuic.example.com",
                        port = "443",
                        credential = "u2",
                        secondarySecret = "   ",
                        sni = "tuic.example.com",
                    ),
                initialProxy = initialTuic,
            ).getOrThrow()
        assertEquals("u2", cleared["uuid"])
        assertFalse(cleared.containsKey("password"))
        assertEquals("tuic.example.com", cleared["sni"])
        assertFalse(cleared.containsKey("servername"))

        val withSecret =
            buildEditedProxyMap(
                input =
                    ProxyFormInput(
                        name = "TUIC",
                        type = "tuic",
                        server = "tuic.example.com",
                        port = "443",
                        credential = "u2",
                        secondarySecret = "new-secret",
                    ),
                initialProxy = initialTuic,
            ).getOrThrow()
        assertEquals("new-secret", withSecret["password"])
        assertFalse(withSecret.containsKey("sni"))
        assertFalse(withSecret.containsKey("servername"))
    }

    @Test
    fun buildEditedProxyMap_mapsVlessVmessServernameWsHeadersAndGrpcCleanup() {
        val initialVless =
            mapOf<String, Any>(
                "name" to "VLESS",
                "type" to "vless",
                "server" to "vless.example.com",
                "port" to 443,
                "uuid" to "u1",
                "sni" to "legacy-sni.example.com",
                "ws-opts" to
                    mapOf(
                        "path" to "/old",
                        "headers" to mapOf("host" to "old.host", "X-Custom" to "keep"),
                    ),
            )

        // VLESS + WS: sni -> servername，headers 中小写 host 被规范化为 Host 且保留自定义头
        val vlessWs =
            buildEditedProxyMap(
                input =
                    ProxyFormInput(
                        name = "VLESS-WS",
                        type = "vless",
                        server = "vless.example.com",
                        port = "443",
                        credential = "uuid-vless",
                        network = "ws",
                        wsPath = "/ws",
                        wsHost = "cdn.example.com",
                        sni = "sni.example.com",
                        tlsEnabled = true,
                        skipCertVerify = true,
                    ),
                initialProxy = initialVless,
            ).getOrThrow()

        assertEquals("sni.example.com", vlessWs["servername"])
        assertFalse(vlessWs.containsKey("sni"))
        assertEquals(true, vlessWs["tls"])
        assertEquals(true, vlessWs["skip-cert-verify"])

        val wsOpts = vlessWs["ws-opts"] as Map<*, *>
        assertEquals("/ws", wsOpts["path"])
        val headers = wsOpts["headers"] as Map<*, *>
        assertFalse(headers.containsKey("host"))
        assertEquals("cdn.example.com", headers["Host"])
        assertEquals("keep", headers["X-Custom"])

        // VMess + gRPC 空 grpcServiceName 应清理 grpc-service-name 及空 grpc-opts，且空 alterId/cipher 回退默认值
        val initialVmess =
            mapOf<String, Any>(
                "name" to "VMess",
                "type" to "vmess",
                "server" to "vmess.example.com",
                "port" to 443,
                "uuid" to "u1",
                "grpc-opts" to mapOf("grpc-service-name" to "old-svc"),
            )
        val vmessGrpcCleared =
            buildEditedProxyMap(
                input =
                    ProxyFormInput(
                        name = "VMess",
                        type = "vmess",
                        server = "vmess.example.com",
                        port = "443",
                        credential = "uuid-vmess",
                        alterId = "",
                        cipher = "",
                        network = "grpc",
                        grpcServiceName = "   ",
                        sni = "vmess-sni.example.com",
                    ),
                initialProxy = initialVmess,
            ).getOrThrow()

        assertEquals(0, vmessGrpcCleared["alterId"])
        assertEquals("auto", vmessGrpcCleared["cipher"])
        assertEquals("vmess-sni.example.com", vmessGrpcCleared["servername"])
        assertFalse(vmessGrpcCleared.containsKey("sni"))
        assertFalse(vmessGrpcCleared.containsKey("grpc-opts"))
        assertFalse(vmessGrpcCleared.containsKey("ws-opts"))

        // 校验失败应返回 Result.failure
        val invalid =
            buildEditedProxyMap(
                input = ProxyFormInput(name = "Bad", type = "vmess", server = "1.1.1.1", port = "443", credential = "u", alterId = "nan"),
                initialProxy = null,
            )
        assertTrue(invalid.isFailure)
    }

    @Test
    fun deepCopyProxyMap_clonesNestedMapsAndListsIndependently() {
        val nestedList = mutableListOf<Any>("h2", "http/1.1")
        val nestedMap = linkedMapOf<String, Any>("Host" to "a.example.com")
        val source =
            linkedMapOf<String, Any>(
                "name" to "Node",
                "alpn" to nestedList,
                "ws-opts" to linkedMapOf("headers" to nestedMap),
            )

        val copied = deepCopyProxyMap(source)
        assertNotSame(source["alpn"], copied["alpn"])
        assertNotSame(source["ws-opts"], copied["ws-opts"])

        nestedList.add("http/3")
        nestedMap["Host"] = "mutated.example.com"

        assertEquals(listOf("h2", "http/1.1"), copied["alpn"])
        val copiedWsOpts = copied["ws-opts"] as Map<*, *>
        val copiedHeaders = copiedWsOpts["headers"] as Map<*, *>
        assertEquals("a.example.com", copiedHeaders["Host"])
    }
}
