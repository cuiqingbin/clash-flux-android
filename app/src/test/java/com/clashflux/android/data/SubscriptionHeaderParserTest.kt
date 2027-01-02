package com.clashflux.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SubscriptionHeaderParser] 的独立纯 JVM 单元测试，覆盖订阅流量头解析、
 * 输入源名称推导、`Content-Disposition` 文件名提取及单行控制字符过滤。
 */
class SubscriptionHeaderParserTest {
    @Test
    fun parseSubscriptionUserInfo_handlesBlankNegativesAndSecondsVsMillisExpire() {
        assertEquals(SubscriptionUserInfo(), SubscriptionHeaderParser.parseSubscriptionUserInfo(null))
        assertEquals(SubscriptionUserInfo(), SubscriptionHeaderParser.parseSubscriptionUserInfo("   "))

        // 秒级时间戳（< 100_000_000_000L）应乘 1000 转为毫秒
        val secondsInfo =
            SubscriptionHeaderParser.parseSubscriptionUserInfo(
                "upload=1024; DOWNLOAD=2048; total=10737418240; expire=1790000000",
            )
        assertEquals(1024L, secondsInfo.uploadBytes)
        assertEquals(2048L, secondsInfo.downloadBytes)
        assertEquals(10_737_418_240L, secondsInfo.totalBytes)
        assertEquals(1_790_000_000_000L, secondsInfo.expireTimestamp)

        // 毫秒级时间戳（>= 100_000_000_000L）应原样透传
        val millisInfo =
            SubscriptionHeaderParser.parseSubscriptionUserInfo(
                "upload=100; download=200; total=300; expire=1790000000123",
            )
        assertEquals(1_790_000_000_123L, millisInfo.expireTimestamp)

        // 负数与非法数值均归零，缺少等号的片段应安全忽略
        val negativeAndMalformed =
            SubscriptionHeaderParser.parseSubscriptionUserInfo(
                "invalid-segment; upload=-50; download=abc; total=-100; expire=-999",
            )
        assertEquals(0L, negativeAndMalformed.uploadBytes)
        assertEquals(0L, negativeAndMalformed.downloadBytes)
        assertEquals(0L, negativeAndMalformed.totalBytes)
        assertEquals(0L, negativeAndMalformed.expireTimestamp)
    }

    @Test
    fun deriveNameFromInput_extractsHostDecodesNodeFragmentAndFallsBackCleanly() {
        // HTTP / HTTPS 主机名提取
        assertEquals(
            "sub.example.com",
            SubscriptionHeaderParser.deriveNameFromInput("  https://sub.example.com/api/v1/client/subscribe?token=abc  "),
        )
        assertEquals(
            "mirror.example.org",
            SubscriptionHeaderParser.deriveNameFromInput("HTTP://mirror.example.org:8080/config.yaml"),
        )

        // 畸形 URL 或无主机名 URL 回退为 "远程订阅"
        assertEquals("远程订阅", SubscriptionHeaderParser.deriveNameFromInput("https://bad host/path"))
        assertEquals("远程订阅", SubscriptionHeaderParser.deriveNameFromInput("https:///missing-host"))

        // 节点 URI 片段百分号解码
        val vlessWithName =
            "vless://11111111-1111-1111-1111-111111111111@example.com:443?type=ws#%E9%A6%99%E6%B8%AF%E8%8A%82%E7%82%B9-01"
        assertEquals("香港节点-01", SubscriptionHeaderParser.deriveNameFromInput(vlessWithName))

        // 超长节点片段名称应截断至 32 个字符
        val longFragment = "NodeName_1234567890_ABCDEFGHIJKLMN_EXTRA"
        val vlessLongName =
            "vless://11111111-1111-1111-1111-111111111111@example.com:443#$longFragment"
        val derivedLong = SubscriptionHeaderParser.deriveNameFromInput(vlessLongName)
        assertEquals(32, derivedLong.length)
        assertEquals(longFragment.take(32), derivedLong)

        // 节点 URI 缺少片段或片段仅为空白时回退为 "导入节点"
        val vlessNoFragment = "vless://11111111-1111-1111-1111-111111111111@example.com:443"
        assertEquals("导入节点", SubscriptionHeaderParser.deriveNameFromInput(vlessNoFragment))
        val vlessBlankFragment = "vless://11111111-1111-1111-1111-111111111111@example.com:443#%20%20"
        assertEquals("导入节点", SubscriptionHeaderParser.deriveNameFromInput(vlessBlankFragment))

        // 普通 YAML 或本地文本回退为 "本地配置"
        assertEquals("本地配置", SubscriptionHeaderParser.deriveNameFromInput("mode: rule\nproxies: []"))
    }

    @Test
    fun parseContentDispositionName_prefersFilenameStarAndStripsYamlSuffixes() {
        assertNull(SubscriptionHeaderParser.parseContentDispositionName(null))
        assertNull(SubscriptionHeaderParser.parseContentDispositionName("   "))
        assertNull(SubscriptionHeaderParser.parseContentDispositionName("attachment"))

        // filename* (UTF-8) 优先于普通 filename，并剥离 .yaml 后缀
        val headerWithBoth =
            "attachment; filename=\"fallback.yaml\"; filename*=UTF-8''%E9%AB%98%E9%80%9F%E8%AE%A2%E9%98%85.yaml"
        assertEquals("高速订阅", SubscriptionHeaderParser.parseContentDispositionName(headerWithBoth))

        // 小写 utf-8'' 前缀与 .yml 后缀剥离
        val headerLowerUtf8 = "attachment; filename*=utf-8''My%20Profile.yml"
        assertEquals("My Profile", SubscriptionHeaderParser.parseContentDispositionName(headerLowerUtf8))

        // 仅存在 filename 时提取并剥离后缀
        assertEquals(
            "airport-sub",
            SubscriptionHeaderParser.parseContentDispositionName("attachment; filename=\"airport-sub.yaml\""),
        )
        assertEquals(
            "plain-name",
            SubscriptionHeaderParser.parseContentDispositionName("attachment; filename=plain-name.yml; size=100"),
        )

        // 仅含后缀剥离后为空时返回 null
        assertNull(SubscriptionHeaderParser.parseContentDispositionName("attachment; filename=\".yaml\""))
        assertNull(SubscriptionHeaderParser.parseContentDispositionName("attachment; filename=\".yml\""))
    }

    @Test
    fun stripSingleLineControl_filtersControlCharsAndTrimsWhitespace() {
        assertEquals(
            "ClashFlux订阅",
            SubscriptionHeaderParser.stripSingleLineControl("  \u0000Clash\r\nFlux\t订阅\u001F  "),
        )
        assertEquals("", SubscriptionHeaderParser.stripSingleLineControl("\r\n\t\u0000  "))
    }

    @Test
    fun deriveNameFromInput_largeMultiLineNodeListReturnsFirstLineLazily() {
        val nodeCount = 50_000
        val largeNodeList =
            buildString(nodeCount * 80) {
                append("vless://11111111-1111-1111-1111-111111111111@example.com:443?type=ws#%E9%A6%96%E6%9D%A1%E8%8A%82%E7%82%B9\n")
                for (i in 1 until nodeCount) {
                    append("vless://22222222-2222-2222-2222-222222222222@node")
                    append(i)
                    append(".example.com:443#Node-")
                    append(i)
                    append('\n')
                }
            }

        val startNanos = System.nanoTime()
        val derived = SubscriptionHeaderParser.deriveNameFromInput(largeNodeList)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        assertEquals("首条节点", derived)
        assertTrue("50,000 行节点输入提取首行名称耗时过长: ${elapsedMs}ms", elapsedMs < 2_000L)
        println("deriveNameFromInput 50k-line benchmark: ${elapsedMs}ms")
    }
}
