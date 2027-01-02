package com.clashflux.android.ui.profiles

import com.clashflux.android.model.ClashRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EditRulesHelperTest {
    @Test
    fun formatAndParseAdvancedEditorRules_roundTripsStandardAndSpecialRules() {
        val initialRules =
            listOf(
                ClashRule(type = "DOMAIN-SUFFIX", payload = "google.com", policy = "Proxy"),
                ClashRule(type = "IP-CIDR", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
                ClashRule(type = "MATCH", payload = "", policy = "Proxy"),
            )

        val formatted = formatRulesForAdvancedEditor(initialRules)
        assertEquals(
            "'DOMAIN-SUFFIX,google.com,Proxy'\n'IP-CIDR,192.168.0.0/16,DIRECT,no-resolve'\n'MATCH,Proxy'",
            formatted,
        )

        val parsed = parseAdvancedEditorRules(formatted)
        assertEquals(3, parsed.size)
        assertEquals("DOMAIN-SUFFIX", parsed[0].type)
        assertEquals("google.com", parsed[0].payload)
        assertEquals("Proxy", parsed[0].policy)
        assertEquals(false, parsed[0].noResolve)

        assertEquals("IP-CIDR", parsed[1].type)
        assertEquals("192.168.0.0/16", parsed[1].payload)
        assertEquals("DIRECT", parsed[1].policy)
        assertEquals(true, parsed[1].noResolve)

        assertEquals("MATCH", parsed[2].type)
        assertEquals("", parsed[2].payload)
        assertEquals("Proxy", parsed[2].policy)
    }

    @Test
    fun parseAdvancedEditorRules_stripsCommentsBlankLinesAndLeadingDash() {
        val rawText =
            """
            # comment line

            - DOMAIN,example.com,DIRECT
              DOMAIN-KEYWORD,openai,Proxy
            # another comment
            invalid-line-without-comma
            MATCH,DIRECT
            """.trimIndent()

        val parsed = parseAdvancedEditorRules(rawText)
        assertEquals(3, parsed.size)
        assertEquals("DOMAIN", parsed[0].type)
        assertEquals("example.com", parsed[0].payload)
        assertEquals("DOMAIN-KEYWORD", parsed[1].type)
        assertEquals("openai", parsed[1].payload)
        assertEquals("MATCH", parsed[2].type)
        assertEquals("DIRECT", parsed[2].policy)
    }

    @Test
    fun formatAndParseAdvancedEditorRules_handlesEmptyLists() {
        assertEquals("", formatRulesForAdvancedEditor(emptyList()))
        assertTrue(parseAdvancedEditorRules("").isEmpty())
        assertTrue(parseAdvancedEditorRules("   \n# only comment\n").isEmpty())
    }

    @Test
    fun filterRules_matchesCaseInsensitively() {
        val rules =
            listOf(
                ClashRule(type = "DOMAIN-SUFFIX", payload = "Google.com", policy = "Proxy"),
                ClashRule(type = "IP-CIDR", payload = "192.168.0.0/16", policy = "DIRECT"),
                ClashRule(type = "MATCH", payload = "", policy = "Fallback"),
            )
        assertEquals(rules, filterRules(rules, "   "))
        assertEquals(listOf("Google.com"), filterRules(rules, "google").map { it.payload })
        assertEquals(listOf("IP-CIDR"), filterRules(rules, "direct").map { it.type })
        assertEquals(listOf("MATCH"), filterRules(rules, "MATCH").map { it.type })
    }

    @Test
    fun sanitizeAdvancedEditorText_isZeroCopyOnCleanInputAndStripsControlChars() {
        val clean = "'DOMAIN-SUFFIX,google.com,Proxy'\r\n'MATCH,DIRECT'\t"
        assertSame(clean, sanitizeAdvancedEditorText(clean))

        val dirty = "DOMAIN\u0000,example.com\u0007,DIRECT\nMATCH,PROXY"
        assertEquals("DOMAIN,example.com,DIRECT\nMATCH,PROXY", sanitizeAdvancedEditorText(dirty))
    }

    @Test
    fun countLines_countsNewlinesCorrectlyAndHandlesLargeInputs() {
        assertEquals(0, countLines(""))
        assertEquals(1, countLines("single line"))
        assertEquals(3, countLines("a\nb\nc"))
        assertEquals(4, countLines("a\nb\nc\n"))

        val fiftyThousandRules =
            List(50_000) { idx ->
                ClashRule(type = "DOMAIN-SUFFIX", payload = "site$idx.example.com", policy = "Proxy")
            }
        val filtered = filterRules(fiftyThousandRules, "site49999")
        assertEquals(1, filtered.size)
        assertEquals("site49999.example.com", filtered.single().payload)

        val largeText =
            buildString(300_000) {
                repeat(10_000) { idx ->
                    append("  - DOMAIN-SUFFIX,site").append(idx).append(".example.com,Proxy\n")
                }
            }
        assertEquals(10_001, countLines(largeText))
        assertSame(largeText, sanitizeAdvancedEditorText(largeText))
    }

    @Test
    fun isLargeTextForEditor_handlesExactThresholdBoundary() {
        assertFalse(isLargeTextForEditor(""))
        assertFalse(isLargeTextForEditor("a".repeat(LARGE_FILE_PREVIEW_THRESHOLD_CHARS)))
        assertTrue(isLargeTextForEditor("a".repeat(LARGE_FILE_PREVIEW_THRESHOLD_CHARS + 1)))
    }

    @Test
    fun buildLargeTextPreviewLines_handlesEmptyShortExactAndTruncatedLargeRules() {
        val notice = "...（规则文本过大，预览已截断）"

        assertTrue(buildLargeTextPreviewLines("", truncationNotice = notice).isEmpty())

        val shortText = "DOMAIN,a.com,DIRECT\nDOMAIN,b.com,PROXY"
        assertEquals(
            listOf("DOMAIN,a.com,DIRECT", "DOMAIN,b.com,PROXY"),
            buildLargeTextPreviewLines(shortText, maxLines = PREVIEW_MAX_LINES, truncationNotice = notice),
        )

        val exactMaxLines = (1..PREVIEW_MAX_LINES).joinToString("\n") { "DOMAIN,site$it.com,PROXY" }
        val exactPreview = buildLargeTextPreviewLines(exactMaxLines, maxLines = PREVIEW_MAX_LINES, truncationNotice = notice)
        assertEquals(PREVIEW_MAX_LINES, exactPreview.size)
        assertEquals("DOMAIN,site$PREVIEW_MAX_LINES.com,PROXY", exactPreview.last())

        val fiftyThousandRulesText =
            buildString(1_800_000) {
                repeat(50_000) { idx ->
                    if (idx > 0) append('\n')
                    append("DOMAIN-SUFFIX,rule").append(idx).append(".example.com,PROXY")
                }
            }
        assertTrue(isLargeTextForEditor(fiftyThousandRulesText))
        val truncatedPreview =
            buildLargeTextPreviewLines(
                text = fiftyThousandRulesText,
                maxLines = PREVIEW_MAX_LINES,
                truncationNotice = notice,
            )
        assertEquals(PREVIEW_MAX_LINES + 1, truncatedPreview.size)
        assertEquals("DOMAIN-SUFFIX,rule0.example.com,PROXY", truncatedPreview.first())
        assertEquals("DOMAIN-SUFFIX,rule${PREVIEW_MAX_LINES - 1}.example.com,PROXY", truncatedPreview[PREVIEW_MAX_LINES - 1])
        assertEquals(notice, truncatedPreview.last())
    }

    @Test
    fun parseAdvancedEditorRules_supportsGenerateIdsTrueAndFalseModes() {
        val rawText =
            """
            DOMAIN-SUFFIX,google.com,Proxy
            IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
            MATCH,Proxy
            """.trimIndent()

        val withIds = parseAdvancedEditorRules(rawText, generateIds = true)
        assertEquals(3, withIds.size)
        assertTrue(withIds.all { it.id.isNotBlank() })
        assertEquals(3, withIds.map { it.id }.toSet().size)

        val withoutIds = parseAdvancedEditorRules(rawText, generateIds = false)
        assertEquals(3, withoutIds.size)
        assertTrue(withoutIds.all { it.id.isEmpty() })
        assertEquals(withIds.map { it.toRuleLine() }, withoutIds.map { it.toRuleLine() })
    }

    @Test
    fun isInsecureHttpSubscriptionUrl_handlesLeadingSpacesCaseAndLargeInput() {
        assertTrue(isInsecureHttpSubscriptionUrl("http://example.com/sub"))
        assertTrue(isInsecureHttpSubscriptionUrl("   HTTP://example.com/sub"))
        assertFalse(isInsecureHttpSubscriptionUrl("https://example.com/sub"))
        assertFalse(isInsecureHttpSubscriptionUrl("  vless://uuid@example.com:443#HK"))

        val largeValidHttps = "https://example.com/" + "a".repeat(200_000)
        assertFalse(isInsecureHttpSubscriptionUrl(largeValidHttps))
        val largeInsecureHttp = "  http://example.com/" + "a".repeat(200_000)
        assertTrue(isInsecureHttpSubscriptionUrl(largeInsecureHttp))
    }

    @Test
    fun largePasteHelpers_enforceThresholdBundleSafetyAndPreviewTruncation() {
        val atThreshold = "a".repeat(LARGE_PASTE_PREVIEW_THRESHOLD_CHARS)
        val overThreshold = "a".repeat(LARGE_PASTE_PREVIEW_THRESHOLD_CHARS + 1)

        assertFalse(isLargePasteInput(""))
        assertFalse(isLargePasteInput(atThreshold))
        assertTrue(isLargePasteInput(overThreshold))

        // Bundle 安全状态过滤：未超限保留原文本，超限返回空串或 null 防止写入 Bundle
        assertEquals(atThreshold, sanitizeBundleSavedText(atThreshold))
        assertEquals("", sanitizeBundleSavedText(overThreshold))
        assertEquals(atThreshold, sanitizeBundleSavedTextOrNull(atThreshold))
        assertNull(sanitizeBundleSavedTextOrNull(overThreshold))

        // draftKey 在 profileId 为空且 initialUrl 超长时不应直接拼接整段 URL
        assertEquals("profile-123", buildProfileDraftKey("profile-123", "名称", overThreshold))
        val boundedKey = buildProfileDraftKey("", "订阅名称", overThreshold)
        assertTrue("超长 initialUrl 生成的 draftKey 长度应有界", boundedKey.length < 128)
        assertTrue(boundedKey.contains("len=${overThreshold.length}"))

        // 截断摘要预览
        val shortSummary = buildLargePastePreviewSummary("line1\nline2")
        assertEquals("line1\nline2", shortSummary.previewText)
        assertEquals(11, shortSummary.totalChars)
        assertEquals(2, shortSummary.lineCount)
        assertFalse(shortSummary.isTruncated)

        val largeMultiLine = (1..1_000).joinToString("\n") { "vless://node-$it@example.com:443#Node-$it" }
        val truncatedSummary = buildLargePastePreviewSummary(largeMultiLine)
        assertEquals(largeMultiLine.length, truncatedSummary.totalChars)
        assertEquals(1_000, truncatedSummary.lineCount)
        assertTrue(truncatedSummary.isTruncated)
        assertTrue(truncatedSummary.previewText.length <= LARGE_PASTE_PREVIEW_MAX_CHARS)
        assertTrue(truncatedSummary.previewText.startsWith("vless://node-1@example.com:443#Node-1"))
    }

    @Test
    fun asyncProfileClipboardAndSubmitSanitizers_cleanDeriveNameAndRespectCancellation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)

            val rawNodeClip = "  vless://11111111-1111-1111-1111-111111111111@example.com:443#HK%20Node\u0000\n"
            val (cleanClip, derivedName) =
                sanitizeAddProfileClipboardInput(
                    rawClipboard = rawNodeClip,
                    currentName = "",
                    dispatcher = dispatcher,
                )
            assertEquals("vless://11111111-1111-1111-1111-111111111111@example.com:443#HK%20Node", cleanClip)
            assertEquals("HK Node", derivedName)

            // 已有名称时不覆盖推导名称
            val (_, skippedName) =
                sanitizeAddProfileClipboardInput(
                    rawClipboard = rawNodeClip,
                    currentName = "自定义名称",
                    dispatcher = dispatcher,
                )
            assertNull(skippedName)

            // 提交前清洗：剥离控制字符并在名称为空时自动推导
            val prepared =
                sanitizeAddProfileSubmitInput(
                    rawName = "  \u0000  ",
                    rawUrl = rawNodeClip,
                    dispatcher = dispatcher,
                )
            assertEquals("HK Node" to cleanClip, prepared)
            assertNull(sanitizeAddProfileSubmitInput("名称", "   \u0000  ", dispatcher = dispatcher))

            // EditProfileInfoDialog 剪贴板清洗与保存前裁剪
            val editedClip =
                sanitizeEditProfileClipboardInput(
                    rawClipboard = "  https://sub.example.com/path\u0000\u0007  ",
                    dispatcher = dispatcher,
                )
            assertEquals("https://sub.example.com/path", editedClip)
            assertEquals(
                "配置订阅" to "https://sub.example.com/path",
                sanitizeEditProfileSaveInput("   ", "  https://sub.example.com/path  ", dispatcher = dispatcher),
            )

            // 协程在调度执行前被取消时应正常传播 CancellationException 且不泄露状态
            var updatedAfterCancel = false
            val job =
                launch {
                    try {
                        sanitizeEditProfileClipboardInput("https://sub.example.com/cancel", dispatcher = dispatcher)
                        updatedAfterCancel = true
                    } catch (e: CancellationException) {
                        throw e
                    }
                }
            job.cancel()
            testScheduler.advanceUntilIdle()
            assertFalse(updatedAfterCancel)
        }
}
