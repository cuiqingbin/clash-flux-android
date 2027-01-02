package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class VlessStreamProtocolParsersTest {
    @Test
    fun `parseVless covers encryption flow packet-encoding and reality missing pbk or sid`() {
        assertNull(VlessStreamProtocolParsers.parseVless("vless://invalid", 1))

        // 非 none 的 encryption、flow、packet-encoding 别名与 reality 缺少 sid
        val withCustomEnc =
            VlessStreamProtocolParsers.parseVless(
                "vless://uuid-1@example.com:443?encryption=mlkem768&packet-encoding=packetaddr&flow=xtls-rprx-vision" +
                    "&security=reality&host=fallback.example.com&pbk=PUBKEY&type=grpc&service-name=vlessGrpc&insecure=true",
                index = 3,
            )
        assertNotNull(withCustomEnc)
        assertEquals("VLESS 节点 3", withCustomEnc?.get("name"))
        assertEquals("mlkem768", withCustomEnc?.get("encryption"))
        assertEquals("packetaddr", withCustomEnc?.get("packet-encoding"))
        assertEquals("xtls-rprx-vision", withCustomEnc?.get("flow"))
        assertEquals(true, withCustomEnc?.get("tls"))
        assertEquals("fallback.example.com", withCustomEnc?.get("servername"))
        assertEquals("chrome", withCustomEnc?.get("client-fingerprint"))
        assertEquals(true, withCustomEnc?.get("skip-cert-verify"))
        assertEquals(mapOf("public-key" to "PUBKEY"), withCustomEnc?.get("reality-opts"))
        assertEquals(mapOf("grpc-service-name" to "vlessGrpc"), withCustomEnc?.get("grpc-opts"))

        // reality 缺少 pbk 时不生成 reality-opts；encryption=NONE 忽略；默认 packet-encoding 为 xudp
        val missingPbk =
            VlessStreamProtocolParsers.parseVless(
                "vless://uuid-2@example.com:443?encryption=NONE&security=reality&allowinsecure=1#NoPbk",
                index = 4,
            )
        assertNotNull(missingPbk)
        assertEquals("NoPbk", missingPbk?.get("name"))
        assertFalse(missingPbk?.containsKey("encryption") == true)
        assertEquals("xudp", missingPbk?.get("packet-encoding"))
        assertEquals(true, missingPbk?.get("tls"))
        assertEquals(true, missingPbk?.get("skip-cert-verify"))
        assertFalse(missingPbk?.containsKey("reality-opts") == true)

        // security=none 不输出 tls/servername/client-fingerprint
        val plainTcp =
            VlessStreamProtocolParsers.parseVless(
                "vless://uuid-3@example.com:80?security=none&packetencoding=none",
                index = 5,
            )
        assertNotNull(plainTcp)
        assertFalse(plainTcp?.containsKey("tls") == true)
        assertFalse(plainTcp?.containsKey("servername") == true)
        assertFalse(plainTcp?.containsKey("client-fingerprint") == true)
        assertEquals("none", plainTcp?.get("packet-encoding"))
    }

    @Test
    fun `parseTrojan covers peer fallback fp ws and grpc transports`() {
        assertNull(VlessStreamProtocolParsers.parseTrojan("trojan://missing-at", 1))

        // peer 回退为 sni、fp 输出、ws 使用 sni 作为默认 Host
        val wsNode =
            VlessStreamProtocolParsers.parseTrojan(
                "trojan://secret@trojan.example.com:443?peer=peer.example.com&fp=safari&type=ws&path=%2Ftr&insecure=1",
                index = 2,
            )
        assertNotNull(wsNode)
        assertEquals("Trojan 节点 2", wsNode?.get("name"))
        assertEquals("peer.example.com", wsNode?.get("sni"))
        assertEquals("safari", wsNode?.get("client-fingerprint"))
        assertEquals(true, wsNode?.get("skip-cert-verify"))
        assertEquals("ws", wsNode?.get("network"))
        val wsOpts = wsNode?.get("ws-opts") as Map<*, *>
        assertEquals("/tr", wsOpts["path"])
        assertEquals(mapOf("Host" to "peer.example.com"), wsOpts["headers"])

        // 无 sni/peer 时回退至 server，且支持 grpc
        val grpcNode =
            VlessStreamProtocolParsers.parseTrojan(
                "trojan://secret@srv.example.com:8443?type=grpc&servicename=trGrpc#TrGrpc",
                index = 3,
            )
        assertNotNull(grpcNode)
        assertEquals("srv.example.com", grpcNode?.get("sni"))
        assertFalse(grpcNode?.containsKey("client-fingerprint") == true)
        assertFalse(grpcNode?.containsKey("skip-cert-verify") == true)
        assertEquals(mapOf("grpc-service-name" to "trGrpc"), grpcNode?.get("grpc-opts"))
    }

    @Test
    fun `parseShadowsocks covers sip002 plaintext full base64 and malformed uris`() {
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://", 1))
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://nocolon@example.com:8388", 1))
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://aes-256-gcm:pass@example.com:99999", 1))
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://!!!invalid!!!", 1))

        val noAtB64 = Base64.getEncoder().encodeToString("aes-256-gcm:pass".toByteArray(StandardCharsets.UTF_8))
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://$noAtB64", 1))

        val noColonB64 = Base64.getEncoder().encodeToString("user@example.com:8388".toByteArray(StandardCharsets.UTF_8))
        assertNull(VlessStreamProtocolParsers.parseShadowsocks("ss://$noColonB64", 1))

        // 明文 userInfo（含百分号编码密码）
        val plain =
            VlessStreamProtocolParsers.parseShadowsocks(
                "ss://chacha20-ietf-poly1305:p%3Ass@ss.example.com:8388",
                index = 7,
            )
        assertNotNull(plain)
        assertEquals("SS 节点 7", plain?.get("name"))
        assertEquals("chacha20-ietf-poly1305", plain?.get("cipher"))
        assertEquals("p:ss", plain?.get("password"))

        // 整体 Base64 格式
        val fullPayload =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                "aes-128-gcm:fullpass@full.example.com:443".toByteArray(StandardCharsets.UTF_8),
            )
        val fullNode = VlessStreamProtocolParsers.parseShadowsocks("ss://$fullPayload#FullSS", index = 8)
        assertNotNull(fullNode)
        assertEquals("FullSS", fullNode?.get("name"))
        assertEquals("full.example.com", fullNode?.get("server"))
        assertEquals(443, fullNode?.get("port"))
        assertEquals("aes-128-gcm", fullNode?.get("cipher"))
        assertEquals("fullpass", fullNode?.get("password"))
    }

    @Test
    fun `parseShadowsocks plugin parser handles v2ray-plugin obfs normalization and unknown plugins`() {
        val creds = Base64.getEncoder().encodeToString("aes-256-gcm:pass".toByteArray(StandardCharsets.UTF_8))

        // v2ray-plugin：裸标志 mux、tls=0、allowinsecure=1 与其他键透传，忽略空值项
        val v2rayNode =
            VlessStreamProtocolParsers.parseShadowsocks(
                "ss://$creds@ss.example.com:443?plugin=v2ray-plugin%3Bmux%3Btls%3D0%3Ballowinsecure%3D1%3Bhost%3Dcdn.test%3Bempty%3D",
                index = 1,
            )
        assertNotNull(v2rayNode)
        assertEquals("v2ray-plugin", v2rayNode?.get("plugin"))
        val v2rayOpts = v2rayNode?.get("plugin-opts") as Map<*, *>
        assertEquals(true, v2rayOpts["mux"])
        assertEquals(false, v2rayOpts["tls"])
        assertEquals(true, v2rayOpts["skip-cert-verify"])
        assertEquals("cdn.test", v2rayOpts["host"])
        assertFalse(v2rayOpts.containsKey("empty"))

        // obfs-local 归一化为 obfs，支持 obfs/obfs-host 别名及额外参数透传
        val obfsNode =
            VlessStreamProtocolParsers.parseShadowsocks(
                "ss://$creds@ss.example.com:443?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dbing.com%3Bextra%3D1",
                index = 2,
            )
        assertEquals("obfs", obfsNode?.get("plugin"))
        assertEquals(
            mapOf("mode" to "http", "host" to "bing.com", "extra" to "1"),
            obfsNode?.get("plugin-opts"),
        )

        // 未知插件透传（带参数与无参数）
        val customWithOpts =
            VlessStreamProtocolParsers.parseShadowsocks(
                "ss://$creds@ss.example.com:443?plugin=shadow-tls%3Btls%3Bversion%3D3",
                index = 3,
            )
        assertEquals("shadow-tls", customWithOpts?.get("plugin"))
        assertEquals(mapOf("tls" to true, "version" to "3"), customWithOpts?.get("plugin-opts"))

        val customNoOpts =
            VlessStreamProtocolParsers.parseShadowsocks(
                "ss://$creds@ss.example.com:443?plugin=custom-plugin",
                index = 4,
            )
        assertEquals("custom-plugin", customNoOpts?.get("plugin"))
        assertFalse(customNoOpts?.containsKey("plugin-opts") == true)
    }

    @Test
    fun `parseVmess covers grpc transport defaults port bounds missing fields and malformed json`() {
        fun encodeVmess(json: String): String = "vmess://" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

        // 非法 Base64、非法 JSON、非对象 JSON
        assertNull(VlessStreamProtocolParsers.parseVmess("vmess://!!!", 1))
        assertNull(VlessStreamProtocolParsers.parseVmess(encodeVmess("{not-json"), 1))
        assertNull(VlessStreamProtocolParsers.parseVmess(encodeVmess("""["array"]"""), 1))

        // 缺失 add 或 id
        assertNull(VlessStreamProtocolParsers.parseVmess(encodeVmess("""{"add":"","id":"uuid"}"""), 1))
        assertNull(VlessStreamProtocolParsers.parseVmess(encodeVmess("""{"add":"1.2.3.4","id":""}"""), 1))

        // 越界端口
        assertNull(
            VlessStreamProtocolParsers.parseVmess(
                encodeVmess("""{"add":"1.2.3.4","id":"uuid","port":0}"""),
                1,
            ),
        )
        assertNull(
            VlessStreamProtocolParsers.parseVmess(
                encodeVmess("""{"add":"1.2.3.4","id":"uuid","port":"70000"}"""),
                1,
            ),
        )

        // net=grpc、字符串端口、空 ps/scy 回退默认值、sni 回退 host
        val grpcNode =
            VlessStreamProtocolParsers.parseVmess(
                encodeVmess(
                    """
                    {
                      "add": "grpc.example.com",
                      "port": "8443",
                      "id": "uuid-grpc",
                      "aid": "2",
                      "net": "grpc",
                      "path": "vmessGrpcService",
                      "host": "cdn.example.com",
                      "tls": "tls",
                      "ps": "",
                      "scy": ""
                    }
                    """.trimIndent(),
                ),
                index = 9,
            )
        assertNotNull(grpcNode)
        assertEquals("VMess 节点 9", grpcNode?.get("name"))
        assertEquals(8443, grpcNode?.get("port"))
        assertEquals(2, grpcNode?.get("alterId"))
        assertEquals("auto", grpcNode?.get("cipher"))
        assertEquals("grpc", grpcNode?.get("network"))
        assertEquals(true, grpcNode?.get("tls"))
        assertEquals("cdn.example.com", grpcNode?.get("servername"))
        assertEquals(mapOf("grpc-service-name" to "vmessGrpcService"), grpcNode?.get("grpc-opts"))

        // 非 TLS 场景不写入 tls 与 servername
        val plainNode =
            VlessStreamProtocolParsers.parseVmess(
                encodeVmess("""{"add":"plain.example.com","id":"uuid-plain","tls":""}"""),
                index = 10,
            )
        assertNotNull(plainNode)
        assertEquals(443, plainNode?.get("port"))
        assertFalse(plainNode?.containsKey("tls") == true)
        assertFalse(plainNode?.containsKey("servername") == true)
        assertTrue(plainNode?.get("udp") == true)
    }
}
