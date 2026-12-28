package com.clashflux.android.ui.profiles

import com.clashflux.android.model.ClashRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditRulesHelperTest {

    @Test
    fun formatAndParseAdvancedEditorRules_roundTripsStandardAndSpecialRules() {
        val initialRules = listOf(
            ClashRule(type = "DOMAIN-SUFFIX", payload = "google.com", policy = "Proxy"),
            ClashRule(type = "IP-CIDR", payload = "192.168.0.0/16", policy = "DIRECT", noResolve = true),
            ClashRule(type = "MATCH", payload = "", policy = "Proxy")
        )

        val formatted = formatRulesForAdvancedEditor(initialRules)
        assertEquals(
            "'DOMAIN-SUFFIX,google.com,Proxy'\n'IP-CIDR,192.168.0.0/16,DIRECT,no-resolve'\n'MATCH,Proxy'",
            formatted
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
        val rawText = """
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
}
