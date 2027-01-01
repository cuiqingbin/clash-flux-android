package com.clashflux.android.ui.proxies

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.shouldStackResponsiveHeader
import com.clashflux.android.ui.profiles.ProfileEditorDraftStore
import com.clashflux.android.ui.profiles.rememberProfileEditorDraftStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val PROXY_FILTER_DEBOUNCE_MS = 150L
private val PROXY_GROUP_HEADER_HORIZONTAL_CHROME = 128.dp
internal val PROXY_GROUP_HEADER_STACK_THRESHOLD = 240.dp
private const val PROXY_GROUP_HEADER_FONT_SCALE_THRESHOLD = 1.5f

@Immutable
internal data class ProxyListDisplayState(
    val displayGroups: List<ProxyGroup>,
    val flatRows: List<ProxyListRow>,
    val appliedQuery: String,
    val bulkTestingGroups: Set<String> = emptySet(),
)

internal sealed interface ProxyListRow {
    val key: String
    val contentType: String

    data class GroupHeader(
        override val key: String,
        val group: ProxyGroup,
        val isExpanded: Boolean,
        val hasVisibleNodes: Boolean,
        val isTesting: Boolean = false,
    ) : ProxyListRow {
        override val contentType: String = "proxy_group_header"
    }

    data class NodeRow(
        override val key: String,
        val groupName: String,
        val node: ProxyNode,
        val isSelected: Boolean,
        val isFirstInGroup: Boolean,
        val isLastInGroup: Boolean,
    ) : ProxyListRow {
        override val contentType: String = "proxy_node_row"
    }
}

internal fun filterAndSortProxyGroups(
    groups: List<ProxyGroup>,
    searchQuery: String,
    sortByDelay: Boolean,
): List<ProxyGroup> {
    val query = searchQuery.trim()
    return groups.mapNotNull { group ->
        val matchingNodes =
            if (query.isEmpty() || group.name.contains(query, ignoreCase = true)) {
                group.all
            } else {
                group.all.filter { node ->
                    node.name.contains(query, ignoreCase = true) ||
                        node.type.contains(query, ignoreCase = true)
                }
            }
        if (query.isNotEmpty() && !group.name.contains(query, ignoreCase = true) && matchingNodes.isEmpty()) {
            null
        } else {
            val sortedNodes =
                if (sortByDelay) {
                    matchingNodes.sortedWith(
                        compareBy<ProxyNode> { node ->
                            val d = node.delay
                            if (d != null && d > 0) d else Int.MAX_VALUE
                        }.thenBy { it.name },
                    )
                } else {
                    matchingNodes
                }
            group.copy(all = sortedNodes)
        }
    }
}

internal fun buildProxyListRows(
    displayGroups: List<ProxyGroup>,
    expandedMap: Map<String, Boolean>,
    searchQuery: String,
): List<ProxyListRow> {
    val forceExpand = searchQuery.isNotBlank()
    val rows = ArrayList<ProxyListRow>()
    val groupKeyCounts = HashMap<String, Int>()

    displayGroups.forEach { group ->
        val groupOccurrence = (groupKeyCounts[group.name] ?: 0) + 1
        groupKeyCounts[group.name] = groupOccurrence
        val groupKeyPrefix = if (groupOccurrence == 1) group.name else "${group.name}#$groupOccurrence"
        val isExpanded = if (forceExpand) true else (expandedMap[group.name] ?: true)
        val hasVisibleNodes = isExpanded && group.all.isNotEmpty()
        val isTesting = group.all.any { it.isTesting }

        rows.add(
            ProxyListRow.GroupHeader(
                key = "group:$groupKeyPrefix",
                group = group,
                isExpanded = isExpanded,
                hasVisibleNodes = hasVisibleNodes,
                isTesting = isTesting,
            ),
        )

        if (hasVisibleNodes) {
            val nodeKeyCounts = HashMap<String, Int>()
            val lastIdx = group.all.lastIndex
            group.all.forEachIndexed { nodeIndex, node ->
                val nodeOccurrence = (nodeKeyCounts[node.name] ?: 0) + 1
                nodeKeyCounts[node.name] = nodeOccurrence
                val nodeKey = "node:$groupKeyPrefix:${node.name}#$nodeOccurrence"
                rows.add(
                    ProxyListRow.NodeRow(
                        key = nodeKey,
                        groupName = group.name,
                        node = node,
                        isSelected = node.name == group.now,
                        isFirstInGroup = nodeIndex == 0,
                        isLastInGroup = nodeIndex == lastIdx,
                    ),
                )
            }
        }
    }
    return rows
}

internal fun computeProxyListDisplayState(
    groups: List<ProxyGroup>,
    expandedSnapshot: Map<String, Boolean>,
    searchQuery: String,
    sortByDelay: Boolean,
): ProxyListDisplayState {
    val displayGroups = filterAndSortProxyGroups(groups, searchQuery, sortByDelay)
    val flatRows = buildProxyListRows(displayGroups, expandedSnapshot, searchQuery)
    val bulkTestingGroups =
        buildSet {
            displayGroups.forEach { group ->
                var testingCount = 0
                for (node in group.all) {
                    if (node.isTesting && ++testingCount > 1) {
                        add(group.name)
                        break
                    }
                }
            }
        }
    return ProxyListDisplayState(
        displayGroups = displayGroups,
        flatRows = flatRows,
        appliedQuery = searchQuery,
        bulkTestingGroups = bulkTestingGroups,
    )
}

internal fun pruneExpandedOverrides(
    overrides: Map<String, Boolean>,
    groups: List<ProxyGroup>,
): Map<String, Boolean> {
    if (overrides.isEmpty()) return overrides
    val validNames = HashSet<String>(groups.size)
    groups.forEach { validNames.add(it.name) }
    val pruned = overrides.filterKeys { it in validNames }
    return if (pruned.size == overrides.size) overrides else pruned
}

internal fun toggleGroupExpandedOverride(
    overrides: Map<String, Boolean>,
    groupName: String,
    currentlyExpanded: Boolean,
): Map<String, Boolean> =
    if (currentlyExpanded) {
        overrides + (groupName to false)
    } else {
        overrides - groupName
    }

internal fun setAllGroupsExpandedOverrides(
    groups: List<ProxyGroup>,
    expandAll: Boolean,
): Map<String, Boolean> =
    if (expandAll) {
        emptyMap()
    } else {
        groups.associate { it.name to false }
    }

internal fun areAllGroupsExpanded(
    groups: List<ProxyGroup>,
    overrides: Map<String, Boolean>,
): Boolean = groups.isNotEmpty() && groups.all { overrides[it.name] ?: true }

internal fun shouldStackProxyGroupHeader(
    containerWidth: Dp,
    fontScale: Float,
): Boolean =
    shouldStackResponsiveHeader(
        availableWidth = (containerWidth - PROXY_GROUP_HEADER_HORIZONTAL_CHROME).coerceAtLeast(0.dp),
        stackThreshold = PROXY_GROUP_HEADER_STACK_THRESHOLD,
        fontScale = fontScale,
        fontScaleStackThreshold = PROXY_GROUP_HEADER_FONT_SCALE_THRESHOLD,
    )

@Composable
fun ProxiesScreen(
    groups: List<ProxyGroup>,
    onSelectNode: (groupName: String, nodeName: String) -> Unit,
    onTestGroupDelay: (groupName: String) -> Unit,
    modifier: Modifier = Modifier,
    onTestNodeDelay: (groupName: String, nodeName: String) -> Unit = { _, _ -> },
    currentProfileName: String = "",
    activeProfileId: String? = null,
    loadProfileRulesData: suspend (profileId: String) -> Pair<List<ClashRule>, List<String>> = {
        emptyList<ClashRule>() to emptyList()
    },
    onSaveProfileRules: suspend (profileId: String, rules: List<ClashRule>) -> Boolean = { _, _ -> false },
    draftStore: ProfileEditorDraftStore = rememberProfileEditorDraftStore(),
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortByDelay by rememberSaveable { mutableStateOf(false) }

    // Local expansion overrides scoped to the active profile: only explicit collapsed entries (false) are stored
    val profileKey = activeProfileId ?: currentProfileName
    var expandedOverrides by remember(profileKey) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(groups, profileKey) {
        if (expandedOverrides.isNotEmpty()) {
            val pruned = pruneExpandedOverrides(expandedOverrides, groups)
            if (pruned !== expandedOverrides) {
                expandedOverrides = pruned
            }
        }
    }

    var selectedNodeMenu by remember { mutableStateOf<Pair<String, ProxyNode>?>(null) }
    var ruleCreationTargetNode by rememberSaveable { mutableStateOf<String?>(null) }

    var lastQuery by remember { mutableStateOf(searchQuery) }
    val listDisplayState by produceState(
        initialValue =
            ProxyListDisplayState(
                displayGroups = emptyList(),
                flatRows = emptyList(),
                appliedQuery = "",
                bulkTestingGroups = emptySet(),
            ),
        groups,
        searchQuery,
        sortByDelay,
        expandedOverrides,
    ) {
        val queryChanged = lastQuery != searchQuery
        lastQuery = searchQuery
        if (queryChanged && searchQuery.isNotBlank()) {
            delay(PROXY_FILTER_DEBOUNCE_MS)
        }
        value =
            withContext(Dispatchers.Default) {
                computeProxyListDisplayState(
                    groups = groups,
                    expandedSnapshot = expandedOverrides,
                    searchQuery = searchQuery,
                    sortByDelay = sortByDelay,
                )
            }
    }
    val displayGroups = listDisplayState.displayGroups
    val flatRows = listDisplayState.flatRows
    val appliedQuery = listDisplayState.appliedQuery
    val bulkTestingGroups = listDisplayState.bulkTestingGroups
    val allExpanded =
        remember(groups, expandedOverrides) {
            areAllGroupsExpanded(groups, expandedOverrides)
        }
    val density = LocalDensity.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width
    val shouldStackHeader =
        remember(containerWidthPx, density.density, density.fontScale) {
            val containerWidthDp = with(density) { containerWidthPx.toDp() }
            shouldStackProxyGroupHeader(containerWidthDp, density.fontScale)
        }
    val cardContainerColor = MaterialTheme.colorScheme.surface
    val cardBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
        ) {
            item(key = "proxies_header", contentType = "proxies_header") {
                ProxiesScreenHeader(
                    groupCount = groups.size,
                    sortByDelay = sortByDelay,
                    onToggleSortByDelay = { sortByDelay = !sortByDelay },
                    allExpanded = allExpanded,
                    onToggleExpandAll = {
                        expandedOverrides =
                            setAllGroupsExpandedOverrides(
                                groups = groups,
                                expandAll = !allExpanded,
                            )
                    },
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                )
            }

            if (groups.isEmpty()) {
                item(key = "proxies_empty", contentType = "proxies_empty") {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp, bottom = 48.dp)
                                .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无节点，请在「订阅」页面添加并选中配置",
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            } else if (displayGroups.isEmpty() && appliedQuery.isNotBlank()) {
                item(key = "proxies_search_empty", contentType = "proxies_empty") {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp, bottom = 48.dp)
                                .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        LiveStatusText(
                            text = "未匹配到符合「$appliedQuery」的策略组或节点",
                            mode = LiveRegionMode.Polite,
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            items(
                items = flatRows,
                key = { it.key },
                contentType = { it.contentType },
            ) { row ->
                when (row) {
                    is ProxyListRow.GroupHeader -> {
                        ProxyGroupHeaderRow(
                            row = row,
                            containerColor = cardContainerColor,
                            borderColor = cardBorderColor,
                            shouldStackHeader = shouldStackHeader,
                            onToggleExpand = {
                                expandedOverrides =
                                    toggleGroupExpandedOverride(
                                        overrides = expandedOverrides,
                                        groupName = row.group.name,
                                        currentlyExpanded = row.isExpanded,
                                    )
                            },
                            onTestGroupDelay = { onTestGroupDelay(row.group.name) },
                        )
                    }

                    is ProxyListRow.NodeRow -> {
                        ProxyNodeListRow(
                            row = row,
                            containerColor = cardContainerColor,
                            borderColor = cardBorderColor,
                            announceLatencyChanges = row.groupName !in bulkTestingGroups,
                            onSelectNode = { onSelectNode(row.groupName, row.node.name) },
                            onOpenMenu = { selectedNodeMenu = Pair(row.groupName, row.node) },
                            onTestDelay = { onTestNodeDelay(row.groupName, row.node.name) },
                        )
                    }
                }
            }
        }

        // Context Menu for Proxy Node
        selectedNodeMenu?.let { (groupName, node) ->
            ProxyNodeActionSheet(
                groupName = groupName,
                node = node,
                onDismiss = { selectedNodeMenu = null },
                onCreateRuleForNode = { ruleCreationTargetNode = node.name },
                onSelectNode = { onSelectNode(groupName, node.name) },
                onTestNodeDelay = { onTestNodeDelay(groupName, node.name) },
            )
        }

        // Quick Rules Dialog from Proxies Tab
        val targetNode = ruleCreationTargetNode
        val profileId = activeProfileId
        if (targetNode != null && profileId != null) {
            ProxyQuickRulesHost(
                profileId = profileId,
                currentProfileName = currentProfileName,
                targetNode = targetNode,
                draftStore = draftStore,
                loadProfileRulesData = loadProfileRulesData,
                onSaveProfileRules = onSaveProfileRules,
                onDismiss = { ruleCreationTargetNode = null },
            )
        }
    }
}
