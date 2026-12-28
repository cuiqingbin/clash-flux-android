package com.clashflux.android.ui.proxies

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.ContextMenuItem
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.accessibleCardClickAndLongPress
import com.clashflux.android.ui.components.copyToClipboard
import com.clashflux.android.ui.components.minTouchTarget
import com.clashflux.android.ui.components.semanticHeading
import com.clashflux.android.ui.profiles.EditRulesDialog
import com.clashflux.android.ui.profiles.ProfileAsyncEditorHost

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

    // Local expansion state scoped to the active profile, pruned as groups change
    val profileKey = activeProfileId ?: currentProfileName
    val expandedMap = remember(profileKey) { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(groups, profileKey) {
        val validNames = groups.map { it.name }.toSet()
        expandedMap.keys.toList().filterNot { it in validNames }.forEach { expandedMap.remove(it) }
        validNames.forEach { name ->
            if (!expandedMap.containsKey(name)) {
                expandedMap[name] = true
            }
        }
    }

    var selectedNodeMenu by remember { mutableStateOf<Pair<String, ProxyNode>?>(null) }
    var ruleCreationTargetNode by rememberSaveable { mutableStateOf<String?>(null) }

    val displayGroups = remember(groups, searchQuery, sortByDelay) {
        val query = searchQuery.trim()
        groups.mapNotNull { group ->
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
    val allExpanded = groups.isNotEmpty() && groups.all { expandedMap[it.name] ?: true }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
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
                            FilterChip(
                                selected = sortByDelay,
                                onClick = { sortByDelay = !sortByDelay },
                                label = {
                                    Text(
                                        text = stringResource(R.string.cd_sort_by_delay),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (sortByDelay) Icons.Default.Check else Icons.AutoMirrored.Filled.Sort,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                shape = RoundedCornerShape(8.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                    selectedLabelColor = MaterialTheme.colorScheme.primary,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                                )
                            )

                            OutlinedButton(
                                onClick = {
                                    val next = !allExpanded
                                    groups.forEach { expandedMap[it.name] = next }
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = if (allExpanded) Icons.Default.UnfoldLess else Icons.Default.UnfoldMore,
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
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "暂无节点，请在「订阅」页面添加并选中配置",
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else if (displayGroups.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LiveStatusText(
                            text = "未匹配到符合「$searchQuery」的策略组或节点",
                            mode = LiveRegionMode.Polite,
                            color = ClashFluxTheme.colors.mutedText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }

            items(displayGroups, key = { it.name }) { group ->
                val isExpanded = if (searchQuery.isNotBlank()) true else (expandedMap[group.name] ?: true)
                val rotationState by animateFloatAsState(
                    targetValue = if (isExpanded) 180f else 0f,
                    label = "chevronRotation"
                )
                val testingCount = group.all.count { it.isTesting }
                val isGroupTesting = testingCount > 0
                val isBulkGroupTesting = testingCount > 1

                VergeCard(modifier = Modifier.fillMaxWidth()) {
                    // Group Header (non-overlapping expand toggle & delay test button)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val expandClickLabel = stringResource(
                            if (isExpanded) R.string.cd_proxy_group_collapse else R.string.cd_proxy_group_expand,
                            group.name
                        )
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                                .semantics {
                                    stateDescription = if (isExpanded) "已展开" else "已折叠"
                                }
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = expandClickLabel
                                ) { expandedMap[group.name] = !isExpanded },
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
                                    spacing = 6.dp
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
                                imageVector = Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = ClashFluxTheme.colors.mutedIcon,
                                modifier = Modifier
                                    .size(24.dp)
                                    .rotate(rotationState)
                            )
                        }

                        // Test all nodes in group button (default 48dp touch target)
                        IconButton(
                            onClick = { onTestGroupDelay(group.name) },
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
                                    imageVector = Icons.Default.Speed,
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

                    // Collapsible Node List
                    AnimatedVisibility(visible = isExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            group.all.forEach { node ->
                                val isSelected = node.name == group.now

                                ProxyNodeItem(
                                    node = node,
                                    isSelected = isSelected,
                                    announceLatencyChanges = !isBulkGroupTesting,
                                    onClick = { onSelectNode(group.name, node.name) },
                                    onLongClick = { selectedNodeMenu = Pair(group.name, node) },
                                    onTestDelay = { onTestNodeDelay(group.name, node.name) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Context Menu for Proxy Node
        if (selectedNodeMenu != null) {
            val (groupName, node) = selectedNodeMenu!!
            ModalBottomSheet(
                onDismissRequest = { selectedNodeMenu = null },
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 8.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = node.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "策略组: $groupName  |  类型: ${node.type.uppercase()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ClashFluxTheme.colors.mutedText
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    // 1. 为此节点创建分流规则
                    ContextMenuItem(
                        icon = Icons.AutoMirrored.Filled.AltRoute,
                        title = "为此节点创建分流规则",
                        subtitle = "快速在「编辑规则」中为此节点添加域名或 IP 规则",
                        onClick = {
                            selectedNodeMenu = null
                            ruleCreationTargetNode = node.name
                        }
                    )

                    // 2. 选择此节点
                    ContextMenuItem(
                        icon = Icons.Default.CheckCircle,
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
                        icon = Icons.Default.Speed,
                        title = "测试此节点延迟",
                        subtitle = "单独对该节点执行 HTTP 握手测速",
                        onClick = {
                            onTestNodeDelay(groupName, node.name)
                            selectedNodeMenu = null
                        }
                    )

                    // 4. 复制节点名称
                    ContextMenuItem(
                        icon = Icons.Default.ContentCopy,
                        title = "复制节点名称",
                        subtitle = "将名称「${node.name}」复制到剪贴板",
                        onClick = {
                            copyToClipboard(context, "proxy_node_name", node.name, "已复制节点名称")
                            selectedNodeMenu = null
                        }
                    )

                    Spacer(modifier = Modifier.height(20.dp))
                }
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
                .semantics {
                    selected = isSelected
                    stateDescription = if (isSelected) "已选中" else "未选中"
                }
                .accessibleCardClickAndLongPress(
                    onClickLabel = selectLabel,
                    onLongClickLabel = moreOptionsLabel,
                    onClick = onClick,
                    onLongClick = onLongClick
                )
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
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
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = moreOptionsLabel,
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
