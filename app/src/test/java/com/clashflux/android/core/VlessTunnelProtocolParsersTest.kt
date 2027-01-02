package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class VlessTunnelProtocolParsersTest {
    @Test
    fun `parseHysteria2 covers upmbps downmbps obfs none suppression and hop-interval types`() {
        assertNull(VlessTunnelProtocolParsers.parseHysteria2("hysteria2://invalid", "hysteria2://", 1))

        // upmbps/downmbps 自动拼接 Mbps、obfs=none 被抑制、数字型 hop-interval 与 peer 回退
        val node =
            VlessTunnelProtocolParsers.parseHysteria2(
                "hy2://pw@hy.example.com:443?peer=peer.hy.test&obfs=NONE&upmbps=50&downmbps=200" +
                    "&mport=20000-30000&hop-interval=30&alpn=h3,h2&allowinsecure=1",
                schemePrefix = "hy2://",
                index = 2,
            )
        assertNotNull(node)
        assertEquals("Hysteria2 节点 2", node?.get("name"))
        assertEquals("peer.hy.test", node?.get("sni"))
        assertEquals(true, node?.get("skip-cert-verify"))
        assertFalse(node?.containsKey("obfs") == true)
        assertEquals("50 Mbps", node?.get("up"))
        assertEquals("200 Mbps", node?.get("down"))
        assertEquals("20000-30000", node?.get("ports"))
        assertEquals(30, node?.get("hop-interval"))
        assertEquals(listOf("h3", "h2"), node?.get("alpn"))

        // 显式 up/down 优先于 upmbps/downmbps，非数字 hop-interval 保留字符串
        val explicitBandwidth =
            VlessTunnelProtocolParsers.parseHysteria2(
                "hysteria2://pw@hy.example.com:8443?up=100%20Mbps&upmbps=10&down=500%20Mbps&downmbps=20" +
                    "&hop-interval=30s&pinsha256=pin123&obfs=salamander&obfs-password=opw#HY2",
                schemePrefix = "hysteria2://",
                index = 3,
            )
        assertEquals("100 Mbps", explicitBandwidth?.get("up"))
        assertEquals("500 Mbps", explicitBandwidth?.get("down"))
        assertEquals("30s", explicitBandwidth?.get("hop-interval"))
        assertEquals("pin123", explicitBandwidth?.get("fingerprint"))
        assertEquals("salamander", explicitBandwidth?.get("obfs"))
        assertEquals("opw", explicitBandwidth?.get("obfs-password"))
    }

    @Test
    fun `parseTuic covers query password fallback empty uuid and hyphen or underscore aliases`() {
        assertNull(VlessTunnelProtocolParsers.parseTuic("tuic://invalid", 1))
        assertNull(VlessTunnelProtocolParsers.parseTuic("tuic://:onlypass@tuic.example.com:443", 1))

        // 无冒号时从 query['password'] 回退，并测试下划线参数名
        val underscoreNode =
            VlessTunnelProtocolParsers.parseTuic(
                "tuic://uuid-1@tuic.example.com:443?password=qpass&peer=peer.tuic.test&alpn=h3" +
                    "&congestion_control=bbr&udp_relay_mode=native&allow_insecure=1&disable_sni=true&reduce_rtt=1",
                index = 4,
            )
        assertNotNull(underscoreNode)
        assertEquals("TUIC 节点 4", underscoreNode?.get("name"))
        assertEquals("uuid-1", underscoreNode?.get("uuid"))
        assertEquals("qpass", underscoreNode?.get("password"))
        assertEquals("peer.tuic.test", underscoreNode?.get("sni"))
        assertEquals(listOf("h3"), underscoreNode?.get("alpn"))
        assertEquals("bbr", underscoreNode?.get("congestion-controller"))
        assertEquals("native", underscoreNode?.get("udp-relay-mode"))
        assertEquals(true, underscoreNode?.get("skip-cert-verify"))
        assertEquals(true, underscoreNode?.get("disable-sni"))
        assertEquals(true, underscoreNode?.get("reduce-rtt"))

        // 连字符参数别名与 userInfo 中的 uuid:password
        val hyphenNode =
            VlessTunnelProtocolParsers.parseTuic(
                "tuic://uuid-2:inlinepass@tuic.example.com:8443?sni=sni.tuic.test" +
                    "&congestion-controller=cubic&udp-relay-mode=quic&disable-sni=1&reduce-rtt=true#TuicHyphen",
                index = 5,
            )
        assertEquals("TuicHyphen", hyphenNode?.get("name"))
        assertEquals("inlinepass", hyphenNode?.get("password"))
        assertEquals("sni.tuic.test", hyphenNode?.get("sni"))
        assertEquals("cubic", hyphenNode?.get("congestion-controller"))
        assertEquals("quic", hyphenNode?.get("udp-relay-mode"))
        assertEquals(true, hyphenNode?.get("disable-sni"))
        assertEquals(true, hyphenNode?.get("reduce-rtt"))
    }

    @Test
    fun `parseWireguard covers default port key aliases ip overrides mtu filter and reserved`() {
        assertNull(VlessTunnelProtocolParsers.parseWireguard("wg://priv@wg.example.com", "wg://", 1))

        // 默认端口 51820、peer_public_key 别名、psk 别名、address 拆分与 ip/ipv6 覆盖、mtu<=0 过滤
        val node =
            VlessTunnelProtocolParsers.parseWireguard(
                "wg://privKey@wg.example.com?peer_public_key=pub1&psk=psk1" +
                    "&address=10.0.0.2/32,fd00::2/128&ip=10.1.1.2/32&ipv6=fd01::2/128&mtu=0&reserved=1,2,bad,3",
                schemePrefix = "wg://",
                index = 6,
            )
        assertNotNull(node)
        assertEquals("WireGuard 节点 6", node?.get("name"))
        assertEquals(51820, node?.get("port"))
        assertEquals("privKey", node?.get("private-key"))
        assertEquals("pub1", node?.get("public-key"))
        assertEquals("10.1.1.2", node?.get("ip"))
        assertEquals("fd01::2", node?.get("ipv6"))
        assertEquals("psk1", node?.get("preshared-key"))
        assertFalse(node?.containsKey("mtu") == true)
        assertEquals(listOf(1, 2, 3), node?.get("reserved"))

        // public-key、preshared-key、address 回退与合法正数 mtu
        val fromAddress =
            VlessTunnelProtocolParsers.parseWireguard(
                "wireguard://privKey2@wg.example.com:51821?public-key=pub2&preshared-key=psk2" +
                    "&address=172.16.0.2/32,2001:db8::2/128&mtu=1280#WG-Full",
                schemePrefix = "wireguard://",
                index = 7,
            )
        assertNotNull(fromAddress)
        assertEquals("WG-Full", fromAddress?.get("name"))
        assertEquals(51821, fromAddress?.get("port"))
        assertEquals("pub2", fromAddress?.get("public-key"))
        assertEquals("psk2", fromAddress?.get("preshared-key"))
        assertEquals("172.16.0.2", fromAddress?.get("ip"))
        assertEquals("2001:db8::2", fromAddress?.get("ipv6"))
        assertEquals(1280, fromAddress?.get("mtu"))
    }

    @Test
    fun `parseSocks5 covers default port auth variants base64 payloads and tls mode`() {
        assertNull(VlessTunnelProtocolParsers.parseSocks5("socks5://", "socks5://", 1))
        assertNull(VlessTunnelProtocolParsers.parseSocks5("socks5://   #OnlyRemark", "socks5://", 1))

        // 仅用户名鉴权 + 默认端口 1080 + TLS 模式（security=tls + peer + insecure）
        val userOnlyTls =
            VlessTunnelProtocolParsers.parseSocks5(
                "socks5://alice@socks.example.com?security=tls&peer=tls.socks.test&insecure=true",
                schemePrefix = "socks5://",
                index = 3,
            )
        assertNotNull(userOnlyTls)
        assertEquals("SOCKS5 节点 3", userOnlyTls?.get("name"))
        assertEquals("socks.example.com", userOnlyTls?.get("server"))
        assertEquals(1080, userOnlyTls?.get("port"))
        assertEquals("alice", userOnlyTls?.get("username"))
        assertFalse(userOnlyTls?.containsKey("password") == true)
        assertEquals(true, userOnlyTls?.get("tls"))
        assertEquals("tls.socks.test", userOnlyTls?.get("sni"))
        assertEquals(true, userOnlyTls?.get("skip-cert-verify"))

        // 用户名密码 Base64 位于 '@' 之前 + tls=1 + sni
        val b64Creds = Base64.getEncoder().encodeToString("bob:secret".toByteArray(StandardCharsets.UTF_8))
        val b64UserNode =
            VlessTunnelProtocolParsers.parseSocks5(
                "socks://$b64Creds@socks2.example.com:1081?tls=1&sni=sni.socks.test#SocksTLS",
                schemePrefix = "socks://",
                index = 4,
            )
        assertEquals("SocksTLS", b64UserNode?.get("name"))
        assertEquals("bob", b64UserNode?.get("username"))
        assertEquals("secret", b64UserNode?.get("password"))
        assertEquals(1081, b64UserNode?.get("port"))
        assertEquals(true, b64UserNode?.get("tls"))
        assertEquals("sni.socks.test", b64UserNode?.get("sni"))

        // 整体 Base64（含仅用户名）与无鉴权直连（非 TLS 忽略 sni/allowinsecure）
        val fullUserOnly =
            Base64.getEncoder().encodeToString("onlyuser@b64.example.com".toByteArray(StandardCharsets.UTF_8))
        val fullB64Node =
            VlessTunnelProtocolParsers.parseSocks5(
                "socks5://$fullUserOnly?sni=ignored.test&allowinsecure=1",
                schemePrefix = "socks5://",
                index = 5,
            )
        assertEquals("onlyuser", fullB64Node?.get("username"))
        assertFalse(fullB64Node?.containsKey("password") == true)
        assertEquals("b64.example.com", fullB64Node?.get("server"))
        assertEquals(1080, fullB64Node?.get("port"))
        assertFalse(fullB64Node?.containsKey("tls") == true)
        assertFalse(fullB64Node?.containsKey("sni") == true)
        assertFalse(fullB64Node?.containsKey("skip-cert-verify") == true)

        val anonNode =
            VlessTunnelProtocolParsers.parseSocks5(
                "socks5://anon.example.com:1088#Anon",
                schemePrefix = "socks5://",
                index = 6,
            )
        assertNotNull(anonNode)
        assertEquals("anon.example.com", anonNode?.get("server"))
        assertEquals(1088, anonNode?.get("port"))
        assertFalse(anonNode?.containsKey("username") == true)
        assertTrue(anonNode?.get("udp") == true)
    }
}
