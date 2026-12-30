package com.clashflux.android.ui.proxies

import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxiesListFlatteningTest {

    private val sampleGroups = listOf(
        ProxyGroup(
            name = "Proxy",
            type = "select",
            now = "HK-01",
            all = listOf(
                ProxyNode(name = "JP-02", type = "trojan", delay = 90),
                ProxyNode(name = "HK-01", type = "vless", delay = 35),
                ProxyNode(name = "US-03", type = "vmess", delay = -1)
            )
        ),
        ProxyGroup(
            name = "Auto",
            type = "url-test",
            now = "SG-01",
            all = listOf(
                ProxyNode(name = "SG-01", type = "ss", delay = 42)
            )
        ),
        ProxyGroup(
            name = "EmptyGroup",
            type = "select",
            now = "",
            all = emptyList()
        )
    )

    @Test
    fun buildProxyListRows_respectsExpansionAndEmptyGroupFlags() {
        val rows = buildProxyListRows(
            displayGroups = sampleGroups,
            expandedMap = mapOf("Proxy" to true, "Auto" to false, "EmptyGroup" to true),
            searchQuery = ""
        )

        // Proxy header + 3 nodes + Auto collapsed header + EmptyGroup header = 6 rows
        assertEquals(6, rows.size)

        val proxyHeader = rows[0] as ProxyListRow.GroupHeader
        assertTrue(proxyHeader.isExpanded)
        assertTrue(proxyHeader.hasVisibleNodes)

        val firstNode = rows[1] as ProxyListRow.NodeRow
        assertTrue(firstNode.isFirstInGroup)
        assertFalse(firstNode.isLastInGroup)
        assertFalse(firstNode.isSelected)

        val selectedNode = rows[2] as ProxyListRow.NodeRow
        assertEquals("HK-01", selectedNode.node.name)
        assertTrue(selectedNode.isSelected)

        val lastNode = rows[3] as ProxyListRow.NodeRow
        assertFalse(lastNode.isFirstInGroup)
        assertTrue(lastNode.isLastInGroup)

        val autoHeader = rows[4] as ProxyListRow.GroupHeader
        assertFalse(autoHeader.isExpanded)
        assertFalse(autoHeader.hasVisibleNodes)

        val emptyHeader = rows[5] as ProxyListRow.GroupHeader
        assertTrue(emptyHeader.isExpanded)
        assertFalse(emptyHeader.hasVisibleNodes)
    }

    @Test
    fun buildProxyListRows_autoExpandsGroupsWhenSearchQueryIsNonBlank() {
        val filtered = filterAndSortProxyGroups(
            groups = sampleGroups,
            searchQuery = "SG-01",
            sortByDelay = false
        )
        assertEquals(1, filtered.size)
        assertEquals("Auto", filtered.first().name)

        val rows = buildProxyListRows(
            displayGroups = filtered,
            expandedMap = mapOf("Auto" to false),
            searchQuery = "SG-01"
        )
        assertEquals(2, rows.size)
        val header = rows[0] as ProxyListRow.GroupHeader
        assertTrue(header.isExpanded)
        assertTrue(header.hasVisibleNodes)
        val node = rows[1] as ProxyListRow.NodeRow
        assertEquals("SG-01", node.node.name)
        assertTrue(node.isFirstInGroup)
        assertTrue(node.isLastInGroup)
    }

    @Test
    fun filterAndSortProxyGroups_sortsPositiveDelaysAscendingAndUntestedLast() {
        val sorted = filterAndSortProxyGroups(
            groups = listOf(sampleGroups.first()),
            searchQuery = "",
            sortByDelay = true
        )
        val names = sorted.first().all.map { it.name }
        assertEquals(listOf("HK-01", "JP-02", "US-03"), names)
    }

    @Test
    fun buildProxyListRows_disambiguatesDuplicateNodeKeysWithinGroup() {
        val dupGroup = ProxyGroup(
            name = "DupGroup",
            type = "select",
            now = "SameNode",
            all = listOf(
                ProxyNode(name = "SameNode", type = "vless", delay = 20),
                ProxyNode(name = "SameNode", type = "trojan", delay = 50),
                ProxyNode(name = "SameNode", type = "ss", delay = 80)
            )
        )

        val rows = buildProxyListRows(
            displayGroups = listOf(dupGroup),
            expandedMap = mapOf("DupGroup" to true),
            searchQuery = ""
        )

        val keys = rows.map { it.key }
        assertEquals(4, keys.size)
        assertEquals(4, keys.toSet().size)
        assertEquals("node:DupGroup:SameNode#1", keys[1])
        assertEquals("node:DupGroup:SameNode#2", keys[2])
        assertEquals("node:DupGroup:SameNode#3", keys[3])
    }

    @Test
    fun computeProxyListDisplayState_combinesFilterSortExpansionAndAppliedQuery() {
        val state = computeProxyListDisplayState(
            groups = sampleGroups,
            expandedSnapshot = mapOf("Proxy" to false, "Auto" to false, "EmptyGroup" to false),
            searchQuery = "Proxy",
            sortByDelay = true
        )

        assertEquals("Proxy", state.appliedQuery)
        assertEquals(1, state.displayGroups.size)
        assertEquals(listOf("HK-01", "JP-02", "US-03"), state.displayGroups.single().all.map { it.name })
        // Non-blank search auto-expands matching group: 1 header + 3 sorted nodes
        assertEquals(4, state.flatRows.size)
        val header = state.flatRows[0] as ProxyListRow.GroupHeader
        assertTrue(header.isExpanded)
        assertTrue(header.hasVisibleNodes)
        val firstNode = state.flatRows[1] as ProxyListRow.NodeRow
        assertEquals("HK-01", firstNode.node.name)
    }

    @Test
    fun computeProxyListDisplayState_preservesAppliedQueryForEmptyResultsAndRestoresOnClear() {
        val emptyState = computeProxyListDisplayState(
            groups = sampleGroups,
            expandedSnapshot = mapOf("Proxy" to true, "Auto" to false, "EmptyGroup" to true),
            searchQuery = "NoSuchNode",
            sortByDelay = false
        )

        assertTrue(emptyState.displayGroups.isEmpty())
        assertTrue(emptyState.flatRows.isEmpty())
        assertEquals("NoSuchNode", emptyState.appliedQuery)

        val clearedState = computeProxyListDisplayState(
            groups = sampleGroups,
            expandedSnapshot = mapOf("Proxy" to true, "Auto" to false, "EmptyGroup" to true),
            searchQuery = "",
            sortByDelay = false
        )

        assertEquals(3, clearedState.displayGroups.size)
        assertEquals(6, clearedState.flatRows.size)
        assertEquals("", clearedState.appliedQuery)
        val autoHeader = clearedState.flatRows[4] as ProxyListRow.GroupHeader
        assertFalse(autoHeader.isExpanded)
    }
}
