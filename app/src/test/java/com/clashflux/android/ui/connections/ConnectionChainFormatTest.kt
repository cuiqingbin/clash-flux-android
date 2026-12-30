package com.clashflux.android.ui.connections

import com.clashflux.android.model.ConnectionMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionChainFormatTest {

    @Test
    fun resolveFinalOutbound_returnsLeafOutboundInsteadOfEntryGroup() {
        // Mihomo reports chains as [final_outbound, ..., entry_group]
        assertEquals("DIRECT", resolveFinalOutbound(listOf("DIRECT", "GLOBAL")))
        assertEquals("TW-Taiwan-GCP", resolveFinalOutbound(listOf("TW-Taiwan-GCP", "🚀 节点选择")))
        assertEquals("REJECT", resolveFinalOutbound(listOf("REJECT")))
        assertEquals("DIRECT", resolveFinalOutbound(emptyList()))
    }

    @Test
    fun formatConnectionChain_ordersEntryGroupToFinalOutbound() {
        assertEquals("GLOBAL ➔ DIRECT", formatConnectionChain(listOf("DIRECT", "GLOBAL")))
        assertEquals(
            "🚀 节点选择 ➔ ⚡ 自动选择 ➔ TW-Taiwan-GCP",
            formatConnectionChain(listOf("TW-Taiwan-GCP", "⚡ 自动选择", "🚀 节点选择"))
        )
        assertEquals("DIRECT", formatConnectionChain(emptyList()))
    }

    @Test
    fun formatProcessLabel_handlesAppLabelProcessAndProcessPathFallbacks() {
        // Distinct app label and process -> "Label (process)"
        assertEquals(
            "Chrome (com.android.chrome)",
            formatProcessLabel(
                ConnectionMetadata(process = "com.android.chrome"),
                uidAppLabel = "Chrome"
            )
        )
        // App label equals process (case-insensitive) -> app label only
        assertEquals(
            "Chrome",
            formatProcessLabel(
                ConnectionMetadata(process = "chrome"),
                uidAppLabel = "Chrome"
            )
        )
        // Blank process falls back to processPath tail
        assertEquals(
            "Telegram (tg-daemon)",
            formatProcessLabel(
                ConnectionMetadata(process = "", processPath = "/data/local/bin/tg-daemon"),
                uidAppLabel = "Telegram"
            )
        )
        // Blank app label returns process or processPath tail
        assertEquals(
            "curl",
            formatProcessLabel(
                ConnectionMetadata(process = "", processPath = "/usr/bin/curl"),
                uidAppLabel = ""
            )
        )
        // Both blank returns empty string
        assertEquals(
            "",
            formatProcessLabel(ConnectionMetadata(), uidAppLabel = "")
        )
    }
}
