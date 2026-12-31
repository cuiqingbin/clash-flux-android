package com.clashflux.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProviderSecuritySanitizer] 的独立纯 JVM 单元测试，覆盖 provider 净化、health-check 净化、
 * proxy-groups URL 回退、沙箱路径规范化与 SSRF 公网主机/混淆数字 IP 拦截逻辑。
 */
class ProviderSecuritySanitizerTest {
    @Test
    fun sanitizeProvidersMap_returnsNullForNonMapAndRewritesSafeProviderPath() {
        assertNull(ProviderSecuritySanitizer.sanitizeProvidersMap("proxy-providers", "not-a-map"))
        assertNull(ProviderSecuritySanitizer.sanitizeProvidersMap("proxy-providers", null))

        val raw =
            linkedMapOf<String, Any>(
                "main" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/nodes.yaml",
                        "path" to "../../etc/passwd",
                        "PATH" to "/data/local/tmp/escape.yaml",
                        "interval" to 3600,
                    ),
            )

        val result = ProviderSecuritySanitizer.sanitizeProvidersMap("proxy-providers", raw)
        assertNotNull(result)
        assertEquals(setOf("main"), result!!.keys)

        val mainEntry = result["main"] as Map<*, *>
        assertEquals("http", mainEntry["type"])
        assertEquals("https://sub.example.com/nodes.yaml", mainEntry["url"])
        assertEquals(3600, mainEntry["interval"])
        assertFalse(mainEntry.containsKey("PATH"))
        assertEquals(
            ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", "main"),
            mainEntry["path"],
        )
    }

    @Test
    fun sanitizeProvidersMap_blocksCaseDuplicateTypeAndConflictingUrlKeys() {
        val raw =
            linkedMapOf<String, Any>(
                "dupTypeConflict" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "TYPE" to "file",
                        "url" to "https://sub.example.com/a.yaml",
                    ),
                "dupUrlConflict" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/a.yaml",
                        "URL" to "https://sub.example.com/b.yaml",
                    ),
                "dupUrlOneUnsafe" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/a.yaml",
                        "Url" to "http://127.0.0.1/a.yaml",
                    ),
                "dupUrlIdenticalSafe" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "TYPE" to "HTTP",
                        "url" to "https://sub.example.com/ok.yaml",
                        "URL" to "https://sub.example.com/ok.yaml",
                    ),
                "missingType" to
                    linkedMapOf<String, Any>(
                        "url" to "https://sub.example.com/missing-type.yaml",
                    ),
                "missingUrl" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                    ),
            )

        val result = ProviderSecuritySanitizer.sanitizeProvidersMap("rule-providers", raw)
        assertNotNull(result)
        assertEquals(setOf("dupUrlIdenticalSafe"), result!!.keys)
        val okEntry = result["dupUrlIdenticalSafe"] as Map<*, *>
        assertEquals("http", okEntry["type"])
        assertEquals("https://sub.example.com/ok.yaml", okEntry["url"])
        assertFalse(okEntry.containsKey("TYPE"))
        assertFalse(okEntry.containsKey("URL"))
    }

    @Test
    fun sanitizeProvidersMap_sanitizesHealthCheckWithoutDroppingValidProvider() {
        val raw =
            linkedMapOf<String, Any>(
                "withSafeHc" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/1.yaml",
                        "Health-Check" to
                            linkedMapOf<String, Any>(
                                "enable" to true,
                                "URL" to "https://cp.cloudflare.com/generate_204",
                                "interval" to 300,
                            ),
                    ),
                "withNoUrlHc" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/2.yaml",
                        "health-check" to
                            linkedMapOf<String, Any>(
                                "enable" to true,
                                "interval" to 600,
                            ),
                    ),
                "withUnsafeHc" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/3.yaml",
                        "health-check" to
                            linkedMapOf<String, Any>(
                                "enable" to true,
                                "url" to "http://169.254.169.254/latest/meta-data",
                            ),
                    ),
                "withNonMapHc" to
                    linkedMapOf<String, Any>(
                        "type" to "http",
                        "url" to "https://sub.example.com/4.yaml",
                        "health-check" to "invalid-scalar",
                    ),
            )

        val result = ProviderSecuritySanitizer.sanitizeProvidersMap("proxy-providers", raw)
        assertNotNull(result)
        assertEquals(setOf("withSafeHc", "withNoUrlHc", "withUnsafeHc", "withNonMapHc"), result!!.keys)

        val safeHcEntry = result["withSafeHc"] as Map<*, *>
        val safeHc = safeHcEntry["health-check"] as Map<*, *>
        assertEquals("https://cp.cloudflare.com/generate_204", safeHc["url"])
        assertFalse(safeHc.containsKey("URL"))

        val noUrlHcEntry = result["withNoUrlHc"] as Map<*, *>
        val noUrlHc = noUrlHcEntry["health-check"] as Map<*, *>
        assertEquals(true, noUrlHc["enable"])
        assertFalse(noUrlHc.containsKey("url"))

        val unsafeHcEntry = result["withUnsafeHc"] as Map<*, *>
        assertFalse(unsafeHcEntry.containsKey("health-check"))

        val nonMapHcEntry = result["withNonMapHc"] as Map<*, *>
        assertFalse(nonMapHcEntry.containsKey("health-check"))
    }

    @Test
    fun sanitizeProxyGroupsListWithStatus_fallsBackUnsafeUrlsForHealthCheckGroupsOnly() {
        assertNull(ProviderSecuritySanitizer.sanitizeProxyGroupsListWithStatus("not-a-list"))

        val unchanged =
            ProviderSecuritySanitizer.sanitizeProxyGroupsListWithStatus(
                listOf(
                    linkedMapOf(
                        "name" to "Auto",
                        "type" to "url-test",
                        "url" to "https://cp.cloudflare.com/generate_204",
                    ),
                ),
            )
        assertNotNull(unchanged)
        assertFalse(unchanged!!.modified)

        val mixedGroups =
            listOf(
                linkedMapOf(
                    "name" to "UrlTestBad",
                    "type" to "url-test",
                    "url" to "http://127.0.0.1/check",
                ),
                linkedMapOf(
                    "name" to "FallbackConflict",
                    "type" to "fallback",
                    "url" to "https://example.com/a",
                    "URL" to "https://example.com/b",
                ),
                linkedMapOf(
                    "name" to "LoadBalancePrivate",
                    "type" to "load-balance",
                    "url" to "https://192.168.1.1/check",
                ),
                linkedMapOf(
                    "name" to "SelectUnsafe",
                    "type" to "select",
                    "url" to "http://10.0.0.1/check",
                ),
                linkedMapOf(
                    "name" to "UppercaseSafeUrl",
                    "type" to "url-test",
                    "URL" to "https://cp.cloudflare.com/generate_204",
                ),
                "non-map-entry",
            )

        val result = ProviderSecuritySanitizer.sanitizeProxyGroupsListWithStatus(mixedGroups)
        assertNotNull(result)
        assertTrue(result!!.modified)
        assertEquals(6, result.groups.size)

        val urlTest = result.groups[0] as Map<*, *>
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, urlTest["url"])

        val fallback = result.groups[1] as Map<*, *>
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, fallback["url"])
        assertFalse(fallback.containsKey("URL"))

        val loadBalance = result.groups[2] as Map<*, *>
        assertEquals(ProviderSecuritySanitizer.DEFAULT_SAFE_PROXY_GROUP_URL, loadBalance["url"])

        val select = result.groups[3] as Map<*, *>
        assertFalse(select.containsKey("url"))

        val uppercaseSafe = result.groups[4] as Map<*, *>
        assertEquals("https://cp.cloudflare.com/generate_204", uppercaseSafe["url"])
        assertFalse(uppercaseSafe.containsKey("URL"))

        assertEquals("non-map-entry", result.groups[5])
    }

    @Test
    fun buildSafeProviderPath_normalizesSanitizesTruncatesAndProducesStableHashes() {
        val p1 = ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", "my provider/../../evil")
        val p1Again = ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", "my provider/../../evil")
        val pDifferentSection = ProviderSecuritySanitizer.buildSafeProviderPath("rule-providers", "my provider/../../evil")

        assertEquals(p1, p1Again)
        assertNotEquals(p1, pDifferentSection)
        assertTrue(p1.startsWith("./providers/"))
        assertTrue(p1.endsWith(".yaml"))
        assertFalse(p1.contains(".."))

        // 全非法字符名称回退为 provider
        val symbolOnly = ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", "!!!///...")
        assertTrue(symbolOnly.startsWith("./providers/provider-"))
        assertTrue(symbolOnly.endsWith(".yaml"))

        // 超长名称前缀截断至 32 字符
        val longName = "a".repeat(64)
        val longPath = ProviderSecuritySanitizer.buildSafeProviderPath("proxy-providers", longName)
        val fileName = longPath.removePrefix("./providers/").removeSuffix(".yaml")
        val basePart = fileName.substringBeforeLast('-')
        val hashPart = fileName.substringAfterLast('-')
        assertEquals(32, basePart.length)
        assertEquals(8, hashPart.length)
    }

    @Test
    fun isSafeProviderHttpsUrl_validatesSchemeUserInfoWhitespaceAndHost() {
        assertTrue(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://sub.example.com/list.yaml"))
        assertTrue(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("HTTPS://1.1.1.1/list.yaml"))
        assertTrue(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://[2606:4700:4700::1111]/list.yaml"))

        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl(""))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("   "))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://sub.example.com/a b.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("http://sub.example.com/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://user:pass@sub.example.com/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https:///no-host.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("https://[::1]/list.yaml"))
        assertFalse(ProviderSecuritySanitizer.isSafeProviderHttpsUrl("not a uri :::"))
    }

    @Test
    fun isPublicHost_blocksObfuscatedNumericIpv4PrivateIpv6ReservedSuffixesAndInvalidLdh() {
        // 合法公网地址与标准域名
        assertTrue(ProviderSecuritySanitizer.isPublicHost("1.1.1.1"))
        assertTrue(ProviderSecuritySanitizer.isPublicHost("2606:4700:4700::1111"))
        assertTrue(ProviderSecuritySanitizer.isPublicHost("[2606:4700:4700::1111]"))
        assertTrue(ProviderSecuritySanitizer.isPublicHost("sub-1.example.com."))

        // 八进制、十六进制、单整数与简写混淆 IPv4（覆盖 isSuspiciousNumericHost）
        assertFalse(ProviderSecuritySanitizer.isPublicHost("0177.0.0.1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("0x7f000001"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("0x7f.0.0.1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("2130706433"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("127.1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("010.0.0.1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("999.999.999.999"))

        // 回环、私网、链路本地、文档与 IPv4 映射私网 IPv6
        assertFalse(ProviderSecuritySanitizer.isPublicHost("::1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("[::1]"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("fc00::1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("fd12:3456::1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("fe80::1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("2001:db8::1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("::ffff:127.0.0.1"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("::ffff:10.0.0.1"))

        // 保留主机名与保留后缀域名
        assertFalse(ProviderSecuritySanitizer.isPublicHost("localhost"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("ip6-localhost"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("ip6-loopback"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("api.localhost"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("printer.local"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("metadata.google.internal"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("router.home.arpa"))

        // 非法 LDH 域名与空主机名
        assertFalse(ProviderSecuritySanitizer.isPublicHost(""))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("[]"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("intranet"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("a..b.com"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost(".example.com"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("-example.com"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("example.com-"))
        assertFalse(ProviderSecuritySanitizer.isPublicHost("bad_host.example.com"))
    }
}
