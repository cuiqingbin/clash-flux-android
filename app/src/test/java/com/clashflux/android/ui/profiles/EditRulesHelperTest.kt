package com.clashflux.android.ui.profiles

import com.clashflux.android.model.ClashRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
