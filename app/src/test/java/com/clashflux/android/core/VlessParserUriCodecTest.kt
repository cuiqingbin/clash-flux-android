package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml
import java.nio.charset.StandardCharsets
import java.util.Base64

class VlessParserUriCodecTest {
    @Test
    fun `deduplicateName handles unique names collisions and cached counters`() {
        val used = mutableSetOf("HK (2)")
        val nextCounts = mutableMapOf<String, Int>()

        assertEquals("HK", VlessParserUriCodec.deduplicateName("HK", used, nextCounts))
        assertEquals("HK (3)", VlessParserUriCodec.deduplicateName("HK", used, nextCounts))
        assertEquals("HK (4)", VlessParserUriCodec.deduplicateName("HK", used, nextCounts))
    }

    @Test
    fun `buildClashYaml emits expected sections and proxy groups`() {
        val proxy =
            linkedMapOf<String, Any>(
                "name" to "Node-A",
                "type" to "vless",
                "server" to "example.com",
                "port" to 443,
            )
        val yamlText = VlessParserUriCodec.buildClashYaml(listOf(proxy), listOf("Node-A"))
        assertTrue(yamlText.endsWith("\n"))

        val root = Yaml().load<Map<String, Any>>(yamlText)
        assertEquals(7890, root["port"])
        assertEquals(true, root["unified-delay"])
        val groups = root["proxy-groups"] as List<*>
        assertEquals(2, groups.size)
        val selectGroup = groups[0] as Map<*, *>
        assertEquals(listOf("Node-A", "⚡ 自动选择", "DIRECT"), selectGroup["proxies"])
        val rules = root["rules"] as List<*>
        assertTrue(rules.contains("MATCH,🚀 节点选择"))
    }

    @Test
    fun `isTruthyParam accepts 1 and case-insensitive true only`() {
        assertTrue(VlessParserUriCodec.isTruthyParam("1"))
        assertTrue(VlessParserUriCodec.isTruthyParam("true"))
        assertTrue(VlessParserUriCodec.isTruthyParam("TRUE"))
        assertFalse(VlessParserUriCodec.isTruthyParam("0"))
        assertFalse(VlessParserUriCodec.isTruthyParam("false"))
        assertFalse(VlessParserUriCodec.isTruthyParam("yes"))
        assertFalse(VlessParserUriCodec.isTruthyParam(""))
        assertFalse(VlessParserUriCodec.isTruthyParam(null))
    }

    @Test
    fun `splitUriParts handles empty body empty remarks and percent-encoded hash`() {
        assertNull(VlessParserUriCodec.splitUriParts("vless://", "vless://", "默认节点"))

        // 空 '#' 备注回退至 defaultRemark
        val emptyRawHash =
            VlessParserUriCodec.splitUriParts(
                "vless://uuid@example.com:443?security=tls#   ",
                "vless://",
                "默认节点",
            )
        assertNotNull(emptyRawHash)
        assertEquals("uuid@example.com:443", emptyRawHash?.authorityPart)
        assertEquals(mapOf("security" to "tls"), emptyRawHash?.queryParams)
        assertEquals("默认节点", emptyRawHash?.remark)

        // 无原始 '#' 时支持 '%23' 备注，且空 '%23' 回退至 defaultRemark
        val encodedHash =
            VlessParserUriCodec.splitUriParts(
                "vless://user%23pass@example.com:443?tag=a@b%23Hong%20Kong",
                "vless://",
                "默认节点",
            )
        assertNotNull(encodedHash)
        assertEquals("user%23pass@example.com:443", encodedHash?.authorityPart)
        assertEquals(mapOf("tag" to "a@b"), encodedHash?.queryParams)
        assertEquals("Hong Kong", encodedHash?.remark)

        val emptyEncodedHash =
            VlessParserUriCodec.splitUriParts(
                "vless://user@example.com:443%23  ",
                "vless://",
                "默认节点",
            )
        assertEquals("默认节点", emptyEncodedHash?.remark)

        val noRemark =
            VlessParserUriCodec.splitUriParts(
                "vless://user@example.com:443",
                "vless://",
                "默认节点",
            )
        assertEquals("默认节点", noRemark?.remark)
        assertTrue(noRemark?.queryParams?.isEmpty() == true)
    }

    @Test
    fun `parseStandardUri validates userInfo and hostPort`() {
        assertNull(VlessParserUriCodec.parseStandardUri("vless://", "vless://", "默认"))
        assertNull(VlessParserUriCodec.parseStandardUri("vless://no-at-sign:443", "vless://", "默认"))
        assertNull(VlessParserUriCodec.parseStandardUri("vless://   @example.com:443", "vless://", "默认"))
        assertNull(VlessParserUriCodec.parseStandardUri("vless://uid@example.com:99999", "vless://", "默认"))

        val parsed =
            VlessParserUriCodec.parseStandardUri(
                uriString = "wg://priv%2Bkey@[2001:db8::1]?mtu=1280#WG",
                schemePrefix = "wg://",
                defaultRemark = "默认WG",
                defaultPort = 51820,
            )
        assertNotNull(parsed)
        assertEquals("priv+key", parsed?.userInfo)
        assertEquals("2001:db8::1", parsed?.server)
        assertEquals(51820, parsed?.port)
        assertEquals("WG", parsed?.remark)
    }

    @Test
    fun `parseQueryParams supports double-encoded ampersand fallback and preserves non-matching values`() {
        assertEquals(emptyMap<String, String>(), VlessParserUriCodec.parseQueryParams("   "))

        // 标准查询串：忽略无效片段并小写键名
        val normal = VlessParserUriCodec.parseQueryParams("Security=tls&=ignored&bare&Path=%2Fws%2Fpath")
        assertEquals(mapOf("security" to "tls", "path" to "/ws/path"), normal)

        // 双重编码 %26 回退：无 '&' 且所有分段均符合 key=value 格式
        val doubleEncoded = VlessParserUriCodec.parseQueryParams("type=ws%26security=tls%26sni=cdn.example.com")
        assertEquals(
            mapOf("type" to "ws", "security" to "tls", "sni" to "cdn.example.com"),
            doubleEncoded,
        )

        // 包含不匹配键名正则的分段时不拆分 %26，而是保留为参数值并解码为 '&'
        val nonMatching = VlessParserUriCodec.parseQueryParams("path=/a%26b")
        assertEquals(mapOf("path" to "/a&b"), nonMatching)
    }

    @Test
    fun `applyAlpnParam trims values and ignores blank entries`() {
        val map = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyAlpnParam(map, null)
        VlessParserUriCodec.applyAlpnParam(map, "")
        assertFalse(map.containsKey("alpn"))

        VlessParserUriCodec.applyAlpnParam(map, " h3 , , http/1.1 ")
        assertEquals(listOf("h3", "http/1.1"), map["alpn"])
    }

    @Test
    fun `applyTransportOptions handles ws fallbackHost grpc aliases and other transports`() {
        // ws 使用 fallbackHost 且不传 path
        val wsFallback = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(
            map = wsFallback,
            type = "WS",
            queryParams = mapOf("host" to ""),
            fallbackHost = "sni.example.com",
        )
        val wsFallbackOpts = wsFallback["ws-opts"] as Map<*, *>
        assertFalse(wsFallbackOpts.containsKey("path"))
        assertEquals(mapOf("Host" to "sni.example.com"), wsFallbackOpts["headers"])

        // ws 显式 host 覆盖 fallbackHost
        val wsExplicit = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(
            map = wsExplicit,
            type = "ws",
            queryParams = mapOf("path" to "/v2", "host" to "ws.example.com"),
            fallbackHost = "sni.example.com",
        )
        val wsExplicitOpts = wsExplicit["ws-opts"] as Map<*, *>
        assertEquals("/v2", wsExplicitOpts["path"])
        assertEquals(mapOf("Host" to "ws.example.com"), wsExplicitOpts["headers"])

        // grpc 支持 servicename 与 service-name，空值不写入 grpc-opts
        val grpcPrimary = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(
            map = grpcPrimary,
            type = "GRPC",
            queryParams = mapOf("servicename" to "gunService"),
            fallbackHost = null,
        )
        assertEquals(mapOf("grpc-service-name" to "gunService"), grpcPrimary["grpc-opts"])

        val grpcAlias = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(
            map = grpcAlias,
            type = "grpc",
            queryParams = mapOf("service-name" to "aliasService"),
            fallbackHost = null,
        )
        assertEquals(mapOf("grpc-service-name" to "aliasService"), grpcAlias["grpc-opts"])

        val grpcEmpty = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(
            map = grpcEmpty,
            type = "grpc",
            queryParams = emptyMap(),
            fallbackHost = null,
        )
        assertFalse(grpcEmpty.containsKey("grpc-opts"))

        val tcpMap = linkedMapOf<String, Any>()
        VlessParserUriCodec.applyTransportOptions(tcpMap, "tcp", mapOf("path" to "/ignored"), "host")
        assertTrue(tcpMap.isEmpty())
    }

    @Test
    fun `parseHostPort handles ipv6 brackets trailing path rejection of bare ipv6 and port bounds`() {
        assertNull(VlessParserUriCodec.parseHostPort("   "))
        assertNull(VlessParserUriCodec.parseHostPort("/only-path"))
        assertNull(VlessParserUriCodec.parseHostPort("?only-query"))

        // 末尾路径与查询参数截断
        assertEquals("example.com" to 8443, VlessParserUriCodec.parseHostPort("example.com:8443/path?a=1"))
        assertEquals("example.com" to 1080, VlessParserUriCodec.parseHostPort("example.com/path", defaultPort = 1080))

        // 方括号 IPv6（含默认端口与显式端口）
        assertEquals("2001:db8::1" to 443, VlessParserUriCodec.parseHostPort("[2001:db8::1]"))
        assertEquals("2001:db8::1" to 8443, VlessParserUriCodec.parseHostPort("[2001:db8::1]:8443/ws"))

        // 非法方括号 IPv6 与裸 IPv6 拒绝
        assertNull(VlessParserUriCodec.parseHostPort("[]"))
        assertNull(VlessParserUriCodec.parseHostPort("[   ]:443"))
        assertNull(VlessParserUriCodec.parseHostPort("[2001:db8::1]:"))
        assertNull(VlessParserUriCodec.parseHostPort("[2001:db8::1]:0"))
        assertNull(VlessParserUriCodec.parseHostPort("[2001:db8::1]:65536"))
        assertNull(VlessParserUriCodec.parseHostPort("[2001:db8::1]extra"))
        assertNull(VlessParserUriCodec.parseHostPort("2001:db8::1"))

        // IPv4 / 域名非法端口与空主机
        assertNull(VlessParserUriCodec.parseHostPort(":443"))
        assertNull(VlessParserUriCodec.parseHostPort("example.com:"))
        assertNull(VlessParserUriCodec.parseHostPort("example.com:0"))
        assertNull(VlessParserUriCodec.parseHostPort("example.com:65536"))
        assertNull(VlessParserUriCodec.parseHostPort("example.com:abc"))
    }

    @Test
    fun `decodeBase64Utf8 supports url-safe unpadded whitespace-stripped and rejects invalid input`() {
        assertNull(VlessParserUriCodec.decodeBase64Utf8("  \n\t  "))
        assertNull(VlessParserUriCodec.decodeBase64Utf8("!!!not-base64!!!"))

        // 长度 mod 4 == 2（缺 ==）与 mod 4 == 3（缺 =）以及 URL-safe 字符
        val sample1 = "a?b>c~中文"
        val urlSafeNoPad1 =
            Base64.getUrlEncoder().withoutPadding().encodeToString(sample1.toByteArray(StandardCharsets.UTF_8))
        assertEquals(sample1, VlessParserUriCodec.decodeBase64Utf8(" $urlSafeNoPad1\n "))

        val sample2 = "12"
        val noPadMod3 =
            Base64.getUrlEncoder().withoutPadding().encodeToString(sample2.toByteArray(StandardCharsets.UTF_8))
        assertEquals(3, noPadMod3.length % 4)
        assertEquals(sample2, VlessParserUriCodec.decodeBase64Utf8(noPadMod3))

        val sample3 = "1"
        val noPadMod2 =
            Base64.getUrlEncoder().withoutPadding().encodeToString(sample3.toByteArray(StandardCharsets.UTF_8))
        assertEquals(2, noPadMod2.length % 4)
        assertEquals(sample3, VlessParserUriCodec.decodeBase64Utf8(noPadMod2))
    }

    @Test
    fun `percentDecodeUtf8 decodes utf8 sequences and preserves malformed escapes`() {
        assertEquals("plain-text", VlessParserUriCodec.percentDecodeUtf8("plain-text"))
        assertEquals("香港 节点", VlessParserUriCodec.percentDecodeUtf8("%E9%A6%99%E6%B8%AF%20%E8%8A%82%E7%82%B9"))
        assertEquals("100%ZZ%2", VlessParserUriCodec.percentDecodeUtf8("100%ZZ%2"))
    }
}
