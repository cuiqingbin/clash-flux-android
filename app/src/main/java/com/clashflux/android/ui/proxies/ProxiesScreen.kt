package com.clashflux.android.ui.proxies

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.ContextMenuItem
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.ScrollableActionSheet
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.accessibleCardClickAndLongPress
import com.clashflux.android.ui.components.copyToClipboard
import com.clashflux.android.ui.components.minTouchTarget
import com.clashflux.android.ui.components.semanticHeading
import com.clashflux.android.ui.components.shouldStackResponsiveHeader
import com.clashflux.android.ui.profiles.EditRulesDialog
import com.clashflux.android.ui.profiles.ProfileAsyncEditorHost
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val PROXY_FILTER_DEBOUNCE_MS = 150L
private val PROXY_GROUP_HEADER_HORIZONTAL_CHROME = 128.dp
private val PROXY_GROUP_HEADER_STACK_THRESHOLD = 240.dp
private const val PROXY_GROUP_HEADER_FONT_SCALE_THRESHOLD = 1.5f

@Immutable
internal data class ProxyListDisplayState(
    val displayGroups: List<ProxyGroup>,
    val flatRows: List<ProxyListRow>,
    val appliedQuery: String,
    val bulkTestingGroups: Set<String> = emptySet()
)

internal sealed interface ProxyListRow {
    val key: String
    val contentType: String

    data class GroupHeader(
        override val key: String,
        val group: ProxyGroup,
        val isExpanded: Boolean,
        val hasVisibleNodes: Boolean,
        val isTesting: Boolean = false
    ) : ProxyListRow {
        override val contentType: String = "proxy_group_header"
    }

    data class NodeRow(
        override val key: String,
        val groupName: String,
        val node: ProxyNode,
        val isSelected: Boolean,
        val isFirstInGroup: Boolean,
        val isLastInGroup: Boolean
    ) : ProxyListRow {
        override val contentType: String = "proxy_node_row"
    }
}

internal fun filterAndSortProxyGroups(
    groups: List<ProxyGroup>,
    searchQuery: String,
    sortByDelay: Boolean
): List<ProxyGroup> {
    val query = searchQuery.trim()
    return groups.mapNotNull { group ->
        val matchingNodes = if (query.isEmpty() || group.name.contains(query, ignoreCase = true)) {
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
            val sortedNodes = if (sortByDelay) {
                matchingNodes.sortedWith(
                    compareBy<ProxyNode> { node ->
                        val d = node.delay
                        if (d != null && d > 0) d else Int.MAX_VALUE
                    }.thenBy { it.name }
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
    searchQuery: String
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
                isTesting = isTesting
            )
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
                        isLastInGroup = nodeIndex == lastIdx
                    )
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
    sortByDelay: Boolean
): ProxyListDisplayState {
    val displayGroups = filterAndSortProxyGroups(groups, searchQuery, sortByDelay)
    val flatRows = buildProxyListRows(displayGroups, expandedSnapshot, searchQuery)
    val bulkTestingGroups = buildSet {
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
        bulkTestingGroups = bulkTestingGroups
    )
}

internal fun pruneExpandedOverrides(
    overrides: Map<String, Boolean>,
    groups: List<ProxyGroup>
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
    currentlyExpanded: Boolean
): Map<String, Boolean> = if (currentlyExpanded) {
    overrides + (groupName to false)
} else {
    overrides - groupName
}

internal fun setAllGroupsExpandedOverrides(
    groups: List<ProxyGroup>,
    expandAll: Boolean
): Map<String, Boolean> = if (expandAll) {
    emptyMap()
} else {
    groups.associate { it.name to false }
}

internal fun areAllGroupsExpanded(
    groups: List<ProxyGroup>,
    overrides: Map<String, Boolean>
): Boolean = groups.isNotEmpty() && groups.all { overrides[it.name] ?: true }

internal fun shouldStackProxyGroupHeader(
    containerWidth: Dp,
    fontScale: Float
): Boolean = shouldStackResponsiveHeader(
    availableWidth = (containerWidth - PROXY_GROUP_HEADER_HORIZONTAL_CHROME).coerceAtLeast(0.dp),
    stackThreshold = PROXY_GROUP_HEADER_STACK_THRESHOLD,
    fontScale = fontScale,
    fontScaleStackThreshold = PROXY_GROUP_HEADER_FONT_SCALE_THRESHOLD
)

@OptIn(ExperimentalMaterial3Api::class)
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
    onSaveProfileRules: suspend (profileId: String, rules: List<ClashRule>) -> Boolean = { _, _ -> false }
) {
    val context = LocalContext.current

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
        initialValue = ProxyListDisplayState(
            displayGroups = emptyList(),
            flatRows = emptyList(),
            appliedQuery = "",
            bulkTestingGroups = emptySet()
        ),
        groups,
        searchQuery,
        sortByDelay,
        expandedOverrides
    ) {
        val queryChanged = lastQuery != searchQuery
        lastQuery = searchQuery
        if (queryChanged && searchQuery.isNotBlank()) {
            delay(PROXY_FILTER_DEBOUNCE_MS)
        }
        value = withContext(Dispatchers.Default) {
            computeProxyListDisplayState(
                groups = groups,
                expandedSnapshot = expandedOverrides,
                searchQuery = searchQuery,
                sortByDelay = sortByDelay
            )
        }
    }
    val displayGroups = listDisplayState.displayGroups
    val flatRows = listDisplayState.flatRows
    val appliedQuery = listDisplayState.appliedQuery
    val bulkTestingGroups = listDisplayState.bulkTestingGroups
    val allExpanded = remember(groups, expandedOverrides) {
        areAllGroupsExpanded(groups, expandedOverrides)
    }
    val density = LocalDensity.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width
    val shouldStackHeader = remember(containerWidthPx, density.density, density.fontScale) {
        val containerWidthDp = with(density) { containerWidthPx.toDp() }
        shouldStackProxyGroupHeader(containerWidthDp, density.fontScale)
    }
    val cardContainerColor = MaterialTheme.colorScheme.surface
    val cardBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp)
        ) {
            item(key = "proxies_header", contentType = "proxies_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column {
                        Text(
                            text = "代理节点",
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.semanticHeading()
                        )
                        Text(
                            text = if (groups.isEmpty()) "暂无策略组" else "共 ${groups.size} 个策略组（点击「⋮」或长按节点可快速创建规则）",
                            style = MaterialTheme.typography.bodySmall,
                            color = ClashFluxTheme.colors.mutedText
                        )
                    }

                    if (groups.isNotEmpty()) {
                        ResponsiveChipGroup(
                            horizontalSpacing = 8.dp,
                            verticalSpacing = 6.dp
                        ) {
                            AccessibleFilterChip(
                                selected = sortByDelay,
                                onClick = { sortByDelay = !sortByDelay },
                                label = { Text(stringResource(R.string.cd_sort_by_delay), fontSize = 12.sp) },
                                unselectedIcon = R.drawable.ic_sort
                            )

                            OutlinedButton(
                                onClick = {
                                    expandedOverrides = setAllGroupsExpandedOverrides(
                                        groups = groups,
                                        expandAll = !allExpanded
                                    )
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(if (allExpanded) R.drawable.ic_unfold_less else R.drawable.ic_unfold_more),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(
                                        if (allExpanded) R.string.cd_collapse_all_groups else R.string.cd_expand_all_groups
                                    ),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }

                        SearchField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = "搜索节点或策略组",
                            placeholder = "输入节点名称、协议或策略组..."
                        )
                    }
                }
            }

            if (groups.isEmpty()) {
                item(key = "proxies_empty", contentType = "proxies_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp, bottom = 48.dp)
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "暂无节点，请在「订阅」页面添加并选中配置",
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else if (displayGroups.isEmpty() && appliedQuery.isNotBlank()) {
                item(key = "proxies_search_empty", contentType = "proxies_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp, bottom = 48.dp)
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LiveStatusText(
                            text = "未匹配到符合「$appliedQuery」的策略组或节点",
                            mode = LiveRegionMode.Polite,
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }

            items(
                items = flatRows,
                key = { it.key },
                contentType = { it.contentType }
            ) { row ->
                when (row) {
                    is ProxyListRow.GroupHeader -> {
                        ProxyGroupHeaderRow(
                            row = row,
                            containerColor = cardContainerColor,
                            borderColor = cardBorderColor,
                            shouldStackHeader = shouldStackHeader,
                            onToggleExpand = {
                                expandedOverrides = toggleGroupExpandedOverride(
                                    overrides = expandedOverrides,
                                    groupName = row.group.name,
                                    currentlyExpanded = row.isExpanded
                                )
                            },
                            onTestGroupDelay = { onTestGroupDelay(row.group.name) }
                        )
                    }

                    is ProxyListRow.NodeRow -> {
                        val nodeShape = if (row.isLastInGroup) {
                            RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)
                        } else {
                            RectangleShape
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(nodeShape)
                                .background(cardContainerColor)
                                .proxyCardSectionBorder(
                                    color = cardBorderColor,
                                    cornerRadius = 20.dp,
                                    roundTop = false,
                                    roundBottom = row.isLastInGroup,
                                    drawTop = false,
                                    drawBottom = row.isLastInGroup
                                )
                                .padding(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = if (row.isFirstInGroup) 0.dp else 8.dp,
                                    bottom = if (row.isLastInGroup) 16.dp else 0.dp
                                )
                        ) {
                            ProxyNodeItem(
                                node = row.node,
                                isSelected = row.isSelected,
                                announceLatencyChanges = row.groupName !in bulkTestingGroups,
                                onClick = { onSelectNode(row.groupName, row.node.name) },
                                onLongClick = { selectedNodeMenu = Pair(row.groupName, row.node) },
                                onTestDelay = { onTestNodeDelay(row.groupName, row.node.name) }
                            )
                        }
                    }
                }
            }
        }

        // Context Menu for Proxy Node
        if (selectedNodeMenu != null) {
            val (groupName, node) = selectedNodeMenu!!
            ScrollableActionSheet(
                onDismissRequest = { selectedNodeMenu = null },
                title = node.name,
                subtitle = "策略组: $groupName  |  类型: ${node.type.uppercase()}",
                paneTitle = node.name,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                contentSpacing = 0.dp
            ) {
                // 1. 为此节点创建分流规则
                ContextMenuItem(
                    icon = R.drawable.ic_alt_route,
                    title = "为此节点创建分流规则",
                    subtitle = "快速在「编辑规则」中为此节点添加域名或 IP 规则",
                    onClick = {
                        selectedNodeMenu = null
                        ruleCreationTargetNode = node.name
                    }
                )

                // 2. 选择此节点
                ContextMenuItem(
                    icon = R.drawable.ic_check_circle,
                    title = "切换至此节点",
                    subtitle = "设置「$groupName」当前使用此节点",
                    tint = ClashFluxTheme.colors.statusConnected,
                    onClick = {
                        onSelectNode(groupName, node.name)
                        selectedNodeMenu = null
                    }
                )

                // 3. 测试此节点延迟
                ContextMenuItem(
                    icon = R.drawable.ic_speed,
                    title = "测试此节点延迟",
                    subtitle = "单独对该节点执行 HTTP 握手测速",
                    onClick = {
                        onTestNodeDelay(groupName, node.name)
                        selectedNodeMenu = null
                    }
                )

                // 4. 复制节点名称
                ContextMenuItem(
                    icon = R.drawable.ic_content_copy,
                    title = "复制节点名称",
                    subtitle = "将名称「${node.name}」复制到剪贴板",
                    onClick = {
                        copyToClipboard(context, "proxy_node_name", node.name, "已复制节点名称")
                        selectedNodeMenu = null
                    }
                )

                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        // Quick Rules Dialog from Proxies Tab
        val targetNode = ruleCreationTargetNode
        val profileId = activeProfileId
        if (targetNode != null && profileId != null) {
            ProfileAsyncEditorHost(
                loadKey = "quick-rule:$profileId:$targetNode",
                loadData = { loadProfileRulesData(profileId) },
                onDismiss = { ruleCreationTargetNode = null },
                onSave = { updatedRules -> onSaveProfileRules(profileId, updatedRules) },
                successMessage = "分流规则已创建并生效",
                failureMessage = "分流规则保存失败",
                loadingMessage = "正在解析分流规则..."
            ) { (initialRules, policies), isSaving, saveError, handleDismiss, handleSave ->
                EditRulesDialog(
                    profileName = currentProfileName.ifBlank { "当前配置" },
                    initialRules = initialRules,
                    availablePolicies = policies,
                    initialSelectedPolicy = targetNode,
                    isSaving = isSaving,
                    saveError = saveError,
                    onDismiss = handleDismiss,
                    onSave = handleSave
                )
            }
        }
    }
}

@Composable
private fun ProxyGroupHeaderRow(
    row: ProxyListRow.GroupHeader,
    containerColor: Color,
    borderColor: Color,
    shouldStackHeader: Boolean,
    onToggleExpand: () -> Unit,
    onTestGroupDelay: () -> Unit
) {
    val group = row.group
    val rotationState by animateFloatAsState(
        targetValue = if (row.isExpanded) 180f else 0f,
        label = "chevronRotation"
    )
    val isGroupTesting = row.isTesting
    val headerShape = if (row.hasVisibleNodes) {
        RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    } else {
        RoundedCornerShape(20.dp)
    }
    val borderModifier = if (row.hasVisibleNodes) {
        Modifier.proxyCardSectionBorder(
            color = borderColor,
            cornerRadius = 20.dp,
            roundTop = true,
            roundBottom = false,
            drawTop = true,
            drawBottom = false
        )
    } else {
        Modifier.border(1.dp, borderColor, headerShape)
    }
    val expandClickLabel = stringResource(
        if (row.isExpanded) R.string.cd_proxy_group_collapse else R.string.cd_proxy_group_expand,
        group.name
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .clip(headerShape)
            .background(containerColor)
            .then(borderModifier)
            .padding(
                start = 16.dp,
                top = 12.dp,
                end = 8.dp,
                bottom = 12.dp
            )
    ) {
        // Non-overlapping expand toggle & delay test button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                    .semantics {
                        stateDescription = if (row.isExpanded) "已展开" else "已折叠"
                    }
                    .clickable(
                        role = Role.Button,
                        onClickLabel = expandClickLabel,
                        onClick = onToggleExpand
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    ResponsiveHeaderRow(
                        leading = {
                            Text(
                                text = group.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        trailing = {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = group.type,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ClashFluxTheme.colors.mutedText
                                )
                            }
                        },
                        spacing = 6.dp,
                        stackThreshold = PROXY_GROUP_HEADER_STACK_THRESHOLD,
                        shouldStackOverride = shouldStackHeader
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "当前: ${group.now}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Icon(
                    painter = painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier
                        .size(24.dp)
                        .rotate(rotationState)
                )
            }

            // Test all nodes in group button (default 48dp touch target)
            IconButton(
                onClick = onTestGroupDelay,
                enabled = !isGroupTesting
            ) {
                if (isGroupTesting) {
                    LiveProgressIndicator(
                        stateDescriptionText = stringResource(
                            R.string.cd_loading_group_delay,
                            group.name
                        ),
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_speed),
                        contentDescription = stringResource(
                            R.string.cd_proxy_group_test_delay,
                            group.name
                        ),
                        tint = ClashFluxTheme.colors.mutedIcon,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun Modifier.proxyCardSectionBorder(
    color: Color,
    cornerRadius: Dp,
    roundTop: Boolean,
    roundBottom: Boolean,
    drawTop: Boolean,
    drawBottom: Boolean,
    strokeWidth: Dp = 1.dp
): Modifier = drawWithCache {
    val strokePx = strokeWidth.toPx()
    val halfStroke = strokePx / 2f
    val left = halfStroke
    val top = halfStroke
    val right = size.width - halfStroke
    val bottom = size.height - halfStroke
    val r = cornerRadius.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
    val stroke = Stroke(width = strokePx)

    val cachedPath = when {
        drawTop && roundTop -> Path().apply {
            moveTo(left, size.height)
            lineTo(left, top + r)
            arcTo(
                rect = Rect(left, top, left + 2 * r, top + 2 * r),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
            lineTo(right - r, top)
            arcTo(
                rect = Rect(right - 2 * r, top, right, top + 2 * r),
                startAngleDegrees = 270f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
            lineTo(right, size.height)
        }

        drawBottom && roundBottom -> Path().apply {
            moveTo(left, 0f)
            lineTo(left, bottom - r)
            arcTo(
                rect = Rect(left, bottom - 2 * r, left + 2 * r, bottom),
                startAngleDegrees = 180f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false
            )
            lineTo(right - r, bottom)
            arcTo(
                rect = Rect(right - 2 * r, bottom - 2 * r, right, bottom),
                startAngleDegrees = 90f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false
            )
            lineTo(right, 0f)
        }

        else -> null
    }

    val leftStart = Offset(left, 0f)
    val leftEnd = Offset(left, size.height)
    val rightStart = Offset(right, 0f)
    val rightEnd = Offset(right, size.height)

    onDrawWithContent {
        drawContent()
        if (cachedPath != null) {
            drawPath(path = cachedPath, color = color, style = stroke)
        } else {
            drawLine(color = color, start = leftStart, end = leftEnd, strokeWidth = strokePx)
            drawLine(color = color, start = rightStart, end = rightEnd, strokeWidth = strokePx)
        }
    }
}
@Composable
internal fun ProxyNodeItem(
    node: ProxyNode,
    isSelected: Boolean,
    announceLatencyChanges: Boolean = true,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTestDelay: () -> Unit
) {
    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    }
    val selectLabel = stringResource(R.string.cd_proxy_node_select, node.name)
    val moreOptionsLabel = stringResource(R.string.cd_proxy_node_more_options, node.name)
    val testDelayLabel = stringResource(R.string.cd_proxy_node_test_delay, node.name)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(backgroundColor),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                .accessibleCardClickAndLongPress(
                    onClickLabel = selectLabel,
                    onLongClickLabel = moreOptionsLabel,
                    role = Role.RadioButton,
                    selected = isSelected,
                    stateDescription = if (isSelected) "已选中" else "未选中",
                    onClick = onClick,
                    onLongClick = onLongClick
                )
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelected) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
            }

            Column {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = node.type.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = ClashFluxTheme.colors.mutedText
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            LatencyBadge(
                delay = node.delay,
                isTesting = node.isTesting,
                announceChanges = announceLatencyChanges,
                onClick = onTestDelay,
                onClickLabel = testDelayLabel
            )

            IconButton(onClick = onLongClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert),
                    contentDescription = moreOptionsLabel,
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
