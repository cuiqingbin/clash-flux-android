package com.clashflux.android.ui.profiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditProxiesHelperTest {

    @Test
    fun buildEditedProxyMap_supportsShadowsocksCipherAndVmessAlterIdAndTransport() {
        val ssRes = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "SS Node",
                type = "ss",
                server = "1.2.3.4",
                port = "8388",
                credential = "secret",
                cipher = "2022-blake3-aes-128-gcm"
            ),
            initialProxy = null
        ).getOrThrow()

        assertEquals("ss", ssRes["type"])
        assertEquals("2022-blake3-aes-128-gcm", ssRes["cipher"])
        assertEquals("secret", ssRes["password"])

        val vmessRes = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "VMess WS",
                type = "vmess",
                server = "vm.example.com",
                port = "443",
                credential = "11111111-2222-3333-4444-555555555555",
                cipher = "chacha20-poly1305",
                alterId = "4",
                network = "ws",
                wsPath = "/ws",
                wsHost = "cdn.example.com",
                sni = "sni.example.com",
                tlsEnabled = true
            ),
            initialProxy = null
        ).getOrThrow()

        assertEquals(4, vmessRes["alterId"])
        assertEquals("ws", vmessRes["network"])
        @Suppress("UNCHECKED_CAST")
        val wsOpts = vmessRes["ws-opts"] as Map<String, Any>
        assertEquals("/ws", wsOpts["path"])
        @Suppress("UNCHECKED_CAST")
        val headers = wsOpts["headers"] as Map<String, Any>
        assertEquals("cdn.example.com", headers["Host"])
        assertEquals("sni.example.com", vmessRes["servername"])
    }

    @Test
    fun buildEditedProxyMap_preservesNestedUnknownFieldsAndAllowsOptionalSocksAuth() {
        val initialVless = mapOf(
            "name" to "Reality",
            "type" to "vless",
            "server" to "old.example.com",
            "port" to 443,
            "uuid" to "uuid-old",
            "reality-opts" to mapOf("public-key" to "PK123", "short-id" to "ab"),
            "ws-opts" to mapOf("path" to "/old", "headers" to mapOf("X-Custom" to "keep"))
        )

        val updatedVless = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "Reality Updated",
                type = "vless",
                server = "new.example.com",
                port = "8443",
                credential = "uuid-new",
                network = "ws",
                wsPath = "/new",
                wsHost = "edge.example.com"
            ),
            initialProxy = initialVless
        ).getOrThrow()

        assertTrue(updatedVless.containsKey("reality-opts"))
        @Suppress("UNCHECKED_CAST")
        val wsOpts = updatedVless["ws-opts"] as Map<String, Any>
        assertEquals("/new", wsOpts["path"])
        @Suppress("UNCHECKED_CAST")
        val headers = wsOpts["headers"] as Map<String, Any>
        assertEquals("keep", headers["X-Custom"])
        assertEquals("edge.example.com", headers["Host"])

        val openSocks = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "Local Socks",
                type = "socks5",
                server = "127.0.0.1",
                port = "1080",
                credential = ""
            ),
            initialProxy = null
        ).getOrThrow()
        assertEquals("socks5", openSocks["type"])
        assertFalse(openSocks.containsKey("password"))
        assertFalse(openSocks.containsKey("username"))
    }

    @Test
    fun validateProxyFormInput_returnsFieldSpecificErrorsForInvalidFields() {
        val ssErrors = validateProxyFormInput(
            ProxyFormInput(
                name = "Broken SS",
                type = "ss",
                server = " ",
                port = "70000",
                credential = "",
                cipher = ""
            )
        )
        assertTrue(ssErrors.containsKey(ProxyFormField.SERVER))
        assertTrue(ssErrors.containsKey(ProxyFormField.PORT))
        assertTrue(ssErrors.containsKey(ProxyFormField.CREDENTIAL))
        assertTrue(ssErrors.containsKey(ProxyFormField.CIPHER))

        val vmessErrors = validateProxyFormInput(
            ProxyFormInput(
                name = "Broken VMess",
                type = "vmess",
                server = "example.com",
                port = "443",
                credential = "uuid-ok",
                alterId = "-1"
            )
        )
        assertEquals(setOf(ProxyFormField.ALTER_ID), vmessErrors.keys)
    }

    @Test
    fun defaultPortForType_returnsExpectedDefaultsForAllSupportedTypes() {
        assertEquals(8388, defaultPortForType("ss"))
        assertEquals(1080, defaultPortForType("socks5"))
        assertEquals(8080, defaultPortForType("http"))
        assertEquals(443, defaultPortForType("vless"))
        assertEquals(443, defaultPortForType("vmess"))
        assertEquals(443, defaultPortForType("trojan"))
        assertEquals(443, defaultPortForType("hysteria2"))
        assertEquals(443, defaultPortForType("tuic"))
        assertEquals(443, defaultPortForType("unknown"))
    }

    @Test
    fun validateProxyFormInput_coversBlankServerAllProtocolCredentialsAndHttpSocksOptionalAuth() {
        val vlessBlank = validateProxyFormInput(
            ProxyFormInput(name = " ", type = "vless", server = " ", port = "0", credential = "")
        )
        assertTrue(vlessBlank.containsKey(ProxyFormField.SERVER))
        assertTrue(vlessBlank.containsKey(ProxyFormField.PORT))
        assertTrue(vlessBlank.containsKey(ProxyFormField.CREDENTIAL))

        listOf("trojan", "hysteria2", "tuic").forEach { type ->
            val errors = validateProxyFormInput(
                ProxyFormInput(name = "N", type = type, server = "a.com", port = "443", credential = "")
            )
            assertEquals("Expected credential error for $type", setOf(ProxyFormField.CREDENTIAL), errors.keys)
        }

        // HTTP and SOCKS5 allow empty credential
        assertTrue(
            validateProxyFormInput(
                ProxyFormInput(name = "H", type = "http", server = "1.2.3.4", port = "8080", credential = "")
            ).isEmpty()
        )
        assertTrue(
            validateProxyFormInput(
                ProxyFormInput(name = "S", type = "socks5", server = "1.2.3.4", port = "1080", credential = "")
            ).isEmpty()
        )
    }

    @Test
    fun buildEditedProxyMap_handlesTrojanHysteria2TuicHttpAndTransportSwitching() {
        // Trojan with grpc -> switches to tcp and removes grpc-opts
        val trojanGrpc = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "Trojan gRPC",
                type = "trojan",
                server = "tr.example.com",
                port = "443",
                credential = "tr-pass",
                network = "grpc",
                grpcServiceName = "svc",
                sni = "tr.sni.example.com",
                tlsEnabled = true,
                skipCertVerify = true
            ),
            initialProxy = mapOf("ws-opts" to mapOf("path" to "/old"))
        ).getOrThrow()
        assertEquals("tr-pass", trojanGrpc["password"])
        assertEquals("grpc", trojanGrpc["network"])
        assertFalse(trojanGrpc.containsKey("ws-opts"))
        @Suppress("UNCHECKED_CAST")
        assertEquals("svc", (trojanGrpc["grpc-opts"] as Map<String, Any>)["grpc-service-name"])
        assertEquals("tr.sni.example.com", trojanGrpc["sni"])
        assertEquals(true, trojanGrpc["skip-cert-verify"])

        val trojanTcp = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "Trojan TCP",
                type = "trojan",
                server = "tr.example.com",
                port = "443",
                credential = "tr-pass",
                network = "tcp"
            ),
            initialProxy = trojanGrpc
        ).getOrThrow()
        assertEquals("tcp", trojanTcp["network"])
        assertFalse(trojanTcp.containsKey("grpc-opts"))

        // Hysteria2 & TUIC
        val hy2 = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "Hy2",
                type = "hysteria2",
                server = "hy2.example.com",
                port = "443",
                credential = "hy2-pwd",
                sni = "hy2.sni"
            ),
            initialProxy = null
        ).getOrThrow()
        assertEquals("hy2-pwd", hy2["password"])
        assertEquals("hy2.sni", hy2["sni"])

        val tuic = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "TUIC",
                type = "tuic",
                server = "tuic.example.com",
                port = "443",
                credential = "tuic-uuid",
                secondarySecret = "tuic-pwd"
            ),
            initialProxy = null
        ).getOrThrow()
        assertEquals("tuic-pwd", tuic["password"])
        assertEquals("tuic-uuid", tuic["uuid"])

        // HTTP with optional auth
        val http = buildEditedProxyMap(
            input = ProxyFormInput(
                name = "HTTP",
                type = "http",
                server = "http.example.com",
                port = "8080",
                username = "alice",
                credential = "secret"
            ),
            initialProxy = null
        ).getOrThrow()
        assertEquals("alice", http["username"])
        assertEquals("secret", http["password"])
    }

    @Test
    fun deepCopyProxyMap_isolatesNestedMapsAndLists() {
        val original = mutableMapOf<String, Any>(
            "name" to "Node",
            "ws-opts" to mutableMapOf<String, Any>(
                "path" to "/ws",
                "headers" to mutableMapOf<String, Any>("Host" to "a.com")
            ),
            "alpn" to mutableListOf("h2", "http/1.1")
        )
        val copied = deepCopyProxyMap(original)

        @Suppress("UNCHECKED_CAST")
        val copiedHeaders = (copied["ws-opts"] as MutableMap<String, Any>)["headers"] as MutableMap<String, Any>
        copiedHeaders["Host"] = "mutated.com"
        @Suppress("UNCHECKED_CAST")
        (copied["alpn"] as MutableList<Any>).add("h3")

        @Suppress("UNCHECKED_CAST")
        val origHeaders = (original["ws-opts"] as Map<String, Any>)["headers"] as Map<String, Any>
        assertEquals("a.com", origHeaders["Host"])
        assertEquals(listOf("h2", "http/1.1"), original["alpn"])
    }

    @Test
    fun profileDialogHelpers_validateInsecureHttpUrlAndFormatTimestamps() {
        assertTrue(isInsecureHttpSubscriptionUrl("http://sub.example.com/a.yaml"))
        assertTrue(isInsecureHttpSubscriptionUrl("  HTTP://sub.example.com/a.yaml "))
        assertFalse(isInsecureHttpSubscriptionUrl("https://sub.example.com/a.yaml"))
        assertFalse(isInsecureHttpSubscriptionUrl("vless://uuid@example.com:443"))

        val utc = java.time.ZoneId.of("UTC")
        // 2026-01-02T03:04:00Z
        val epochMs = java.time.Instant.parse("2026-01-02T03:04:00Z").toEpochMilli()
        assertEquals("2026-01-02 03:04", formatProfileUpdatedAt(epochMs, utc))
        assertEquals("2026-01-02", formatProfileExpireDate(epochMs, utc))
    }
}
