package com.clashflux.android.ui.proxies

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.ContextMenuItem
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ScrollableActionSheet
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.copyToClipboard
import com.clashflux.android.ui.components.semanticHeading
import com.clashflux.android.ui.profiles.EditRulesDialogContent
import com.clashflux.android.ui.profiles.ProfileAsyncEditorHost
import com.clashflux.android.ui.profiles.ProfileEditorDraft
import com.clashflux.android.ui.profiles.ProfileEditorDraftStore

@Composable
internal fun ProxiesScreenHeader(
    groupCount: Int,
    sortByDelay: Boolean,
    onToggleSortByDelay: () -> Unit,
    allExpanded: Boolean,
    onToggleExpandAll: () -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            Text(
                text = "代理节点",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.semanticHeading(),
            )
            Text(
                text = if (groupCount == 0) "暂无策略组" else "共 $groupCount 个策略组（点击「⋮」或长按节点可快速创建规则）",
                style = MaterialTheme.typography.bodySmall,
                color = ClashFluxTheme.colors.mutedText,
            )
        }

        if (groupCount > 0) {
            ResponsiveChipGroup(
                horizontalSpacing = 8.dp,
                verticalSpacing = 6.dp,
            ) {
                AccessibleFilterChip(
                    selected = sortByDelay,
                    onClick = onToggleSortByDelay,
                    label = { Text(stringResource(R.string.cd_sort_by_delay), fontSize = 12.sp) },
                    unselectedIcon = R.drawable.ic_sort,
                )

                OutlinedButton(
                    onClick = onToggleExpandAll,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(
                        painter = painterResource(if (allExpanded) R.drawable.ic_unfold_less else R.drawable.ic_unfold_more),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text =
                            stringResource(
                                if (allExpanded) R.string.cd_collapse_all_groups else R.string.cd_expand_all_groups,
                            ),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            SearchField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                label = "搜索节点或策略组",
                placeholder = "输入节点名称、协议或策略组...",
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProxyNodeActionSheet(
    groupName: String,
    node: ProxyNode,
    onDismiss: () -> Unit,
    onCreateRuleForNode: () -> Unit,
    onSelectNode: () -> Unit,
    onTestNodeDelay: () -> Unit,
) {
    val context = LocalContext.current

    ScrollableActionSheet(
        onDismissRequest = onDismiss,
        title = node.name,
        subtitle = "策略组: $groupName  |  类型: ${node.type.uppercase()}",
        paneTitle = node.name,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        contentSpacing = 0.dp,
    ) {
        // 1. 为此节点创建分流规则
        ContextMenuItem(
            icon = R.drawable.ic_alt_route,
            title = "为此节点创建分流规则",
            subtitle = "快速在「编辑规则」中为此节点添加域名或 IP 规则",
            onClick = {
                onDismiss()
                onCreateRuleForNode()
            },
        )

        // 2. 选择此节点
        ContextMenuItem(
            icon = R.drawable.ic_check_circle,
            title = "切换至此节点",
            subtitle = "设置「$groupName」当前使用此节点",
            tint = ClashFluxTheme.colors.statusConnected,
            onClick = {
                onSelectNode()
                onDismiss()
            },
        )

        // 3. 测试此节点延迟
        ContextMenuItem(
            icon = R.drawable.ic_speed,
            title = "测试此节点延迟",
            subtitle = "单独对该节点执行 HTTP 握手测速",
            onClick = {
                onTestNodeDelay()
                onDismiss()
            },
        )

        // 4. 复制节点名称
        ContextMenuItem(
            icon = R.drawable.ic_content_copy,
            title = "复制节点名称",
            subtitle = "将名称「${node.name}」复制到剪贴板",
            onClick = {
                copyToClipboard(context, "proxy_node_name", node.name, "已复制节点名称")
                onDismiss()
            },
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
internal fun ProxyQuickRulesHost(
    profileId: String,
    currentProfileName: String,
    targetNode: String,
    draftStore: ProfileEditorDraftStore,
    loadProfileRulesData: suspend (profileId: String) -> Pair<List<ClashRule>, List<String>>,
    onSaveProfileRules: suspend (profileId: String, rules: List<ClashRule>) -> Boolean,
    onDismiss: () -> Unit,
) {
    val loadKey = "quick-rule:$profileId:$targetNode"
    ProfileAsyncEditorHost(
        loadKey = loadKey,
        draftStore = draftStore,
        draftClass = ProfileEditorDraft.RulesDraft::class.java,
        loadData = { loadProfileRulesData(profileId) },
        createDraft = { (initialRules, policies) ->
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = loadKey,
                profileId = profileId,
                initialRules = initialRules,
                availablePolicies = policies,
                initialSelectedPolicy = targetNode,
            )
        },
        onDismiss = onDismiss,
        onSave = { updatedRules -> onSaveProfileRules(profileId, updatedRules) },
        successMessage = "分流规则已创建并生效",
        failureMessage = "分流规则保存失败",
        loadingMessage = "正在解析分流规则...",
    ) { draft, onUpdateDraft, isSaving, _, handleDismiss, handleSave ->
        EditRulesDialogContent(
            profileName = currentProfileName.ifBlank { "当前配置" },
            draft = draft,
            onUpdateDraft = onUpdateDraft,
            isSaving = isSaving,
            onDismiss = handleDismiss,
            onSave = handleSave,
        )
    }
}
