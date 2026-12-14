package com.clashflux.android.ui.connections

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
}
