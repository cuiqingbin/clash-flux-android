package com.clashflux.android.core

import com.clashflux.android.model.Profile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

/**
 * `CoreSharedUtils` 独立纯 JVM 单元测试。
 */
class CoreSharedUtilsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun builtInPoliciesAndTunNetworkConfig_matchExpectedConstants() {
        assertEquals(
            setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE"),
            BUILT_IN_POLICIES,
        )
        assertEquals("172.19.0.1/30", TunNetworkConfig.IPV4_GATEWAY)
        assertEquals("172.19.0.2", TunNetworkConfig.IPV4_PORTAL)
        assertEquals("172.19.0.0/30", TunNetworkConfig.IPV4_SUBNET)
        assertEquals("fdfe:dcba:9876::1/126", TunNetworkConfig.IPV6_GATEWAY)
        assertEquals("fdfe:dcba:9876::2", TunNetworkConfig.IPV6_PORTAL)
        assertEquals("fdfe:dcba:9876::/126", TunNetworkConfig.IPV6_SUBNET)
    }

    @Test
    fun formatClockTime_formatsIso8601EpochPlainTimeAndExplicitFallbackTruncation() {
        assertNull(formatClockTime(null))
        assertNull(formatClockTime("   "))

        // 合法 ISO-8601 带偏移量转换到目标时区
        assertEquals(
            "16:05:09",
            formatClockTime(
                raw = "2026-06-15T08:05:09Z",
                zoneId = ZoneOffset.ofHours(8),
            ),
        )
        assertEquals(
            "08:05:09",
            formatClockTime(
                raw = "2026-06-15T16:05:09+08:00",
                zoneId = ZoneOffset.UTC,
            ),
        )

        // Unix epoch 秒与毫秒
        assertEquals(
            "00:00:00",
            formatClockTime(
                raw = "1700006400",
                zoneId = ZoneOffset.UTC,
                acceptNumericEpoch = true,
            ),
        )
        assertEquals(
            "00:00:00",
            formatClockTime(
                raw = "1700006400000",
                zoneId = ZoneOffset.UTC,
                acceptNumericEpoch = true,
            ),
        )

        // 负时间戳、过小时间戳、超大时间戳在 acceptNumericEpoch = true 时返回 null
        assertNull(formatClockTime(raw = "-1", zoneId = ZoneOffset.UTC, acceptNumericEpoch = true))
        assertNull(formatClockTime(raw = "-1700006400", zoneId = ZoneOffset.UTC, acceptNumericEpoch = true))
        assertNull(formatClockTime(raw = "999999999", zoneId = ZoneOffset.UTC, acceptNumericEpoch = true))
        assertNull(formatClockTime(raw = "253402300800000", zoneId = ZoneOffset.UTC, acceptNumericEpoch = true))

        // 纯 HH:mm:ss 与显式 fallbackTruncateLength 截断回退
        assertEquals("09:45:30", formatClockTime(raw = " 09:45:30 ", fallbackTruncateLength = 8))
        assertEquals("12345678", formatClockTime(raw = "1234567890", acceptNumericEpoch = false, fallbackTruncateLength = 8))
        assertEquals("custom", formatClockTime(raw = "custom-time", fallbackTruncateLength = 6))
    }

    @Test
    fun formatClockTime_handlesLocalDateTimeAndInvalidClockValuesGracefully() {
        // 不带时区偏移的本地日期时间字符串（T 与空格分隔、含小数秒）
        assertEquals("08:05:09", formatClockTime(raw = "2026-06-15T08:05:09"))
        assertEquals("14:25:36", formatClockTime(raw = "2026-06-15 14:25:36.123"))
        assertEquals(
            "16:05:09",
            formatClockTime(raw = "2026-06-15t08:05:09z", zoneId = ZoneOffset.ofHours(8)),
        )

        // 超界纯时钟与超界本地日期时间须返回 null 或按 fallbackTruncateLength 截断
        assertNull(formatClockTime(raw = "25:61:00"))
        assertNull(formatClockTime(raw = "24:00:00"))
        assertNull(formatClockTime(raw = "99:99:99"))
        assertEquals("25:61:00", formatClockTime(raw = "25:61:00", fallbackTruncateLength = 19))
        assertNull(formatClockTime(raw = "2026-06-15T25:61:00"))
        assertEquals(
            "2026-06-15T25:61:00",
            formatClockTime(raw = "2026-06-15T25:61:00.999", fallbackTruncateLength = 19),
        )
    }

    @Test
    fun resolveActiveProfileConfig_prefersSelectedThenFirstValidProfile() =
        runTest {
            val filesDir = tempFolder.newFolder("files-level1")
            val firstFile = File(filesDir, "first.yaml").apply { writeText("mode: rule") }
            val selectedFile = File(filesDir, "selected.yaml").apply { writeText("mode: global") }

            val selectedResolved =
                resolveActiveProfileConfig(filesDir) {
                    listOf(
                        Profile(id = "p1", name = "First", filePath = firstFile.absolutePath, isSelected = false),
                        Profile(id = "p2", name = "Selected", filePath = selectedFile.absolutePath, isSelected = true),
                    )
                }
            assertEquals("p2" to selectedFile, selectedResolved)

            val firstResolved =
                resolveActiveProfileConfig(filesDir) {
                    listOf(
                        Profile(id = "p1", name = "First", filePath = firstFile.absolutePath, isSelected = false),
                    )
                }
            assertEquals("p1" to firstFile, firstResolved)
        }

    @Test
    fun resolveActiveProfileConfig_fallsBackToClashConfigAndProfilesDirectory() =
        runTest {
            val filesDir = tempFolder.newFolder("files-fallback")
            val missingPath = File(filesDir, "missing.yaml").absolutePath
            val emptySelected = File(filesDir, "empty.yaml").apply { createNewFile() }

            // Level 2: 选中配置为空或不存在时回退至 <filesDir>/clash/config.yaml
            val clashDir = File(filesDir, "clash").apply { mkdirs() }
            val activeConfig = File(clashDir, "config.yaml").apply { writeText("mode: rule") }
            val level2Resolved =
                resolveActiveProfileConfig(filesDir) {
                    listOf(Profile(id = "p-empty", name = "Empty", filePath = emptySelected.absolutePath, isSelected = true))
                }
            assertEquals(null to activeConfig, level2Resolved)

            // Level 3: clash/config.yaml 为 0 字节时回退至 <filesDir>/profiles/ 下首个非空 *.yaml
            activeConfig.writeText("")
            val profilesDir = File(filesDir, "profiles").apply { mkdirs() }
            File(profilesDir, "00-empty.yaml").createNewFile()
            File(profilesDir, "01-note.txt").writeText("ignored")
            val backupYaml = File(profilesDir, "02-valid.yaml").apply { writeText("mode: direct") }

            val level3Resolved =
                resolveActiveProfileConfig(filesDir) {
                    listOf(Profile(id = "p-missing", name = "Missing", filePath = missingPath, isSelected = true))
                }
            assertEquals(null, level3Resolved?.first)
            assertEquals(backupYaml, level3Resolved?.second)

            // 全部回退源均为空或缺失时返回 null
            assertTrue(backupYaml.delete())
            val noneResolved = resolveActiveProfileConfig(filesDir) { emptyList() }
            assertNull(noneResolved)
        }
}
