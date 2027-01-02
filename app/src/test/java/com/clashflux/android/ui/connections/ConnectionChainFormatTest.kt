package com.clashflux.android.ui.connections

import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
            formatConnectionChain(listOf("TW-Taiwan-GCP", "⚡ 自动选择", "🚀 节点选择")),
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
                uidAppLabel = "Chrome",
            ),
        )
        // App label equals process (case-insensitive) -> app label only
        assertEquals(
            "Chrome",
            formatProcessLabel(
                ConnectionMetadata(process = "chrome"),
                uidAppLabel = "Chrome",
            ),
        )
        // Blank process falls back to processPath tail
        assertEquals(
            "Telegram (tg-daemon)",
            formatProcessLabel(
                ConnectionMetadata(process = "", processPath = "/data/local/bin/tg-daemon"),
                uidAppLabel = "Telegram",
            ),
        )
        // Blank app label returns process or processPath tail
        assertEquals(
            "curl",
            formatProcessLabel(
                ConnectionMetadata(process = "", processPath = "/usr/bin/curl"),
                uidAppLabel = "",
            ),
        )
        // Both blank returns empty string
        assertEquals(
            "",
            formatProcessLabel(ConnectionMetadata(), uidAppLabel = ""),
        )
    }

    @Test
    fun extractMissingUids_filtersPositiveUniqueUncachedUids() {
        val connections =
            listOf(
                ConnectionItem(id = "1", metadata = ConnectionMetadata(uid = 0)),
                ConnectionItem(id = "2", metadata = ConnectionMetadata(uid = -1)),
                ConnectionItem(id = "3", metadata = ConnectionMetadata(uid = 10042)),
                ConnectionItem(id = "4", metadata = ConnectionMetadata(uid = 10042)),
                ConnectionItem(id = "5", metadata = ConnectionMetadata(uid = 10099)),
            )
        assertEquals(listOf(10099), extractMissingUids(connections, cachedUids = setOf(10042)))
        assertEquals(listOf(10042, 10099), extractMissingUids(connections, cachedUids = emptySet()))
        assertEquals(emptyList<Int>(), extractMissingUids(connections, cachedUids = setOf(10042, 10099)))
        assertEquals(emptyList<Int>(), extractMissingUids(emptyList(), cachedUids = emptySet()))
    }

    @Test
    fun computeConnectionsDisplayState_matchesSingleSegmentAndCrossSegmentWhitespaceChainQueries() {
        val connections =
            listOf(
                ConnectionItem(
                    id = "c1",
                    metadata = ConnectionMetadata(host = "example.com"),
                    chains = listOf("HK-01", "🚀 节点选择", "GLOBAL"),
                    rule = "MATCH",
                ),
                ConnectionItem(
                    id = "c2",
                    metadata = ConnectionMetadata(host = "direct.example.com"),
                    chains = listOf("DIRECT"),
                    rule = "DIRECT",
                ),
            )

        // 单段链路大小写不敏感匹配
        assertEquals(
            listOf("c1"),
            computeConnectionsDisplayState(connections, emptyMap(), "hk-01").items.map { it.first.id },
        )
        // 单段内含空格匹配
        assertEquals(
            listOf("c1"),
            computeConnectionsDisplayState(connections, emptyMap(), "🚀 节点").items.map { it.first.id },
        )
        // 跨段含空格关键字匹配（等价于 joinToString(" ")）
        assertEquals(
            listOf("c1"),
            computeConnectionsDisplayState(connections, emptyMap(), "hk-01 🚀 节点选择").items.map { it.first.id },
        )
        assertEquals(
            listOf("c1"),
            computeConnectionsDisplayState(connections, emptyMap(), "节点选择 global").items.map { it.first.id },
        )
        // 不存在的跨段含空格关键字不误匹配
        assertTrue(
            computeConnectionsDisplayState(connections, emptyMap(), "hk-01 direct").items.isEmpty(),
        )
    }

    @Test
    fun computeConnectionsDisplayState_filtersAcrossFieldsMapsUidLabelsAndSumsTraffic() {
        val connections =
            listOf(
                ConnectionItem(
                    id = "c1",
                    metadata =
                        ConnectionMetadata(
                            network = "tcp",
                            host = "api.github.com",
                            destinationIP = "140.82.114.6",
                            process = "com.android.chrome",
                            uid = 10042,
                        ),
                    download = 4_096L,
                    upload = 1_024L,
                    chains = listOf("HK-01", "Proxy"),
                    rule = "DOMAIN-SUFFIX",
                ),
                ConnectionItem(
                    id = "c2",
                    metadata =
                        ConnectionMetadata(
                            network = "udp",
                            host = "",
                            destinationIP = "8.8.8.8",
                            process = "dnsd",
                            uid = 10099,
                        ),
                    download = 512L,
                    upload = 256L,
                    chains = listOf("DIRECT"),
                    rule = "IP-CIDR",
                ),
            )
        val uidLabels = mapOf(10042 to "Chrome")

        val allState = computeConnectionsDisplayState(connections, uidLabels, searchQuery = "  ")
        assertEquals(2, allState.items.size)
        assertEquals("Chrome (com.android.chrome)", allState.items[0].second)
        assertEquals("dnsd", allState.items[1].second)
        assertEquals(4_608L, allState.totalDownload)
        assertEquals(1_280L, allState.totalUpload)
        assertEquals("", allState.appliedQuery)

        // Match by uid-resolved app label
        val byApp = computeConnectionsDisplayState(connections, uidLabels, searchQuery = " chrome ")
        assertEquals(listOf("c1"), byApp.items.map { it.first.id })
        assertEquals(4_096L, byApp.totalDownload)
        assertEquals(1_024L, byApp.totalUpload)
        assertEquals("chrome", byApp.appliedQuery)

        // Match by destinationIP fallback when host is empty
        val byIp = computeConnectionsDisplayState(connections, uidLabels, searchQuery = "8.8.8.8")
        assertEquals(listOf("c2"), byIp.items.map { it.first.id })
        assertEquals(512L, byIp.totalDownload)
        assertEquals(256L, byIp.totalUpload)

        // Match by chain / rule / network
        assertEquals(listOf("c1"), computeConnectionsDisplayState(connections, uidLabels, "hk-01").items.map { it.first.id })
        assertEquals(listOf("c2"), computeConnectionsDisplayState(connections, uidLabels, "ip-cidr").items.map { it.first.id })
        assertEquals(listOf("c2"), computeConnectionsDisplayState(connections, uidLabels, "UDP").items.map { it.first.id })
    }

    @Test
    fun filterLogs_filtersByLevelAndKeywordCaseInsensitively() {
        val logs =
            listOf(
                LogEntry(type = "info", payload = "Connected to HK-01"),
                LogEntry(type = "warning", payload = "DNS lookup slow for example.com"),
                LogEntry(type = "error", payload = "TLS handshake failed"),
                LogEntry(type = "debug", payload = "Route matched DIRECT"),
            )

        val allLogs = filterLogs(logs, selectedLogLevel = "ALL", searchQuery = "  ")
        assertEquals(4, allLogs.items.size)
        assertEquals("", allLogs.appliedQuery)

        val warnOnly = filterLogs(logs, selectedLogLevel = "warning", searchQuery = "")
        assertEquals(1, warnOnly.items.size)
        assertEquals("warning", warnOnly.items[0].type)

        val byPayload = filterLogs(logs, selectedLogLevel = "ALL", searchQuery = "  tls ")
        assertEquals(1, byPayload.items.size)
        assertEquals("error", byPayload.items[0].type)
        assertEquals("tls", byPayload.appliedQuery)

        val byTypeInAll = filterLogs(logs, selectedLogLevel = "ALL", searchQuery = "DEBUG")
        assertEquals(1, byTypeInAll.items.size)
        assertEquals("debug", byTypeInAll.items[0].type)

        val mismatch = filterLogs(logs, selectedLogLevel = "error", searchQuery = "HK-01")
        assertTrue(mismatch.items.isEmpty())
    }
}
