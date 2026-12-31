package com.clashflux.android.ui.profiles

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.AccessibleReadOnlyDropdownField
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.ValidatedTextField

private val RULE_TYPES =
    listOf(
        "DOMAIN-SUFFIX" to "匹配域名后缀 (DOMAIN-SUFFIX)",
        "DOMAIN" to "匹配完整域名 (DOMAIN)",
        "DOMAIN-KEYWORD" to "匹配关键字 (DOMAIN-KEYWORD)",
        "IP-CIDR" to "匹配 IP 网段 (IP-CIDR)",
        "IP-CIDR6" to "匹配 IPv6 网段 (IP-CIDR6)",
        "GEOIP" to "国家代码 (GEOIP)",
        "GEOSITE" to "地理位置集合 (GEOSITE)",
        "RULE-SET" to "外部规则集 (RULE-SET)",
        "PROCESS-NAME" to "进程名称 (PROCESS-NAME)",
        "MATCH" to "匹配所有 (MATCH)",
    )

@Composable
internal fun VisualRulesResponsiveLayout(
    isWideScreen: Boolean,
    isCompactHeightOrLargeFont: Boolean,
    filterText: String,
    onFilterChanged: (String) -> Unit,
    filteredRules: List<ClashRule>,
    onDeleteRule: (ClashRule) -> Unit,
    formSection: @Composable () -> Unit,
) {
    val listSection: @Composable () -> Unit = {
        RuleListSection(
            filterText = filterText,
            onFilterChanged = onFilterChanged,
            filteredRules = filteredRules,
            onDeleteRule = onDeleteRule,
        )
    }

    if (isWideScreen) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .weight(0.42f)
                        .verticalScroll(rememberScrollState()),
            ) {
                formSection()
            }
            Box(modifier = Modifier.weight(0.58f)) { listSection() }
        }
    } else if (isCompactHeightOrLargeFont) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "rule-form") {
                formSection()
            }
            item(key = "rule-divider") {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
            item(key = "rule-search") {
                RuleFilterSearchField(
                    filterText = filterText,
                    onFilterChanged = onFilterChanged,
                )
            }
            ruleListItems(
                filterText = filterText,
                filteredRules = filteredRules,
                onDeleteRule = onDeleteRule,
                emptyModifier = {
                    Modifier
                        .fillMaxWidth()
                        .padding(32.dp)
                },
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .weight(0.45f)
                        .verticalScroll(rememberScrollState()),
            ) {
                formSection()
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(modifier = Modifier.weight(0.55f)) { listSection() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RuleFormSection(
    selectedType: String,
    onTypeSelected: (String) -> Unit,
    rulePayload: String,
    onPayloadChanged: (String) -> Unit,
    payloadError: String? = null,
    selectedPolicy: String,
    onPolicySelected: (String) -> Unit,
    availablePolicies: List<String>,
    noResolve: Boolean,
    onNoResolveChanged: (Boolean) -> Unit,
    onPrependRule: () -> Unit,
    onAppendRule: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selectedType != "MATCH") {
            RequiredFieldLegend()
        }

        // 规则类型
        AccessibleReadOnlyDropdownField(
            label = "规则类型",
            selectedText = RULE_TYPES.find { it.first == selectedType }?.second ?: selectedType,
            options = RULE_TYPES,
            optionLabel = { it.second },
            isSelected = { it.first == selectedType },
            onOptionSelected = { onTypeSelected(it.first) },
            shape = RoundedCornerShape(8.dp),
            textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
            itemFontSize = 13.sp,
        )

        // 规则内容
        if (selectedType != "MATCH") {
            val hint =
                when (selectedType) {
                    "IP-CIDR", "IP-CIDR6" -> "192.168.0.0/16"
                    "GEOIP" -> "CN"
                    "GEOSITE" -> "geolocation-cn"
                    "PROCESS-NAME" -> "chrome.exe"
                    else -> "example.com"
                }
            ValidatedTextField(
                value = rulePayload,
                onValueChange = onPayloadChanged,
                label = "规则内容",
                required = true,
                placeholder = hint,
                errorMessage = payloadError,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                singleLine = true,
            )
        }

        // 代理策略
        AccessibleReadOnlyDropdownField(
            label = "代理策略",
            selectedText = selectedPolicy,
            options = availablePolicies,
            optionLabel = { it },
            isSelected = { it == selectedPolicy },
            onOptionSelected = onPolicySelected,
            shape = RoundedCornerShape(8.dp),
            textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
            itemFontSize = 13.sp,
        )

        if (selectedType.startsWith("IP-CIDR") || selectedType == "GEOIP") {
            AccessibleCheckboxRow(
                checked = noResolve,
                onCheckedChange = onNoResolveChanged,
                checkboxLeading = true,
            ) {
                Text("no-resolve（不触发 DNS 解析）", fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Buttons: 添加前置规则 / 添加后置规则
        Button(
            onClick = onPrependRule,
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_upward),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("添加前置规则", fontSize = 13.sp)
        }

        Button(
            onClick = onAppendRule,
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_downward),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("添加后置规则", fontSize = 13.sp)
        }
    }
}

@Composable
internal fun RuleFilterSearchField(
    filterText: String,
    onFilterChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    SearchField(
        value = filterText,
        onValueChange = onFilterChanged,
        label = "过滤规则",
        placeholder = "过滤条件",
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
    )
}

internal fun LazyListScope.ruleListItems(
    filterText: String,
    filteredRules: List<ClashRule>,
    onDeleteRule: (ClashRule) -> Unit,
    emptyModifier: LazyItemScope.() -> Modifier,
) {
    if (filteredRules.isEmpty()) {
        item(key = "rule-empty") {
            Box(
                modifier = emptyModifier(),
                contentAlignment = Alignment.Center,
            ) {
                LiveStatusText(
                    text = if (filterText.isEmpty()) "暂无规则" else "无匹配规则",
                    mode = LiveRegionMode.Polite,
                    fontSize = 13.sp,
                    color = ClashFluxTheme.colors.mutedText,
                )
            }
        }
    } else {
        itemsIndexed(filteredRules, key = { _, r -> r.id }) { _, rule ->
            RuleItemCard(rule = rule, onDelete = { onDeleteRule(rule) })
        }
    }
}

@Composable
internal fun RuleListSection(
    filterText: String,
    onFilterChanged: (String) -> Unit,
    filteredRules: List<ClashRule>,
    onDeleteRule: (ClashRule) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        RuleFilterSearchField(
            filterText = filterText,
            onFilterChanged = onFilterChanged,
            modifier = Modifier.padding(bottom = 10.dp),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ruleListItems(
                filterText = filterText,
                filteredRules = filteredRules,
                onDeleteRule = onDeleteRule,
                emptyModifier = {
                    Modifier
                        .fillParentMaxSize()
                        .padding(32.dp)
                },
            )
        }
    }
}

@Composable
internal fun RuleItemCard(
    rule: ClashRule,
    onDelete: () -> Unit,
) {
    // Custom/added rules use the distinct pleasant green background
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f

    val customBg = if (isDark) Color(0xFF1E3A2F) else Color(0xFFD5F3DF)
    val customBorder = if (isDark) Color(0xFF2E6B50) else Color(0xFFA5D6A7)
    val defaultBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    val defaultBorder = MaterialTheme.colorScheme.outlineVariant

    val cardBg = if (rule.isCustom) customBg else defaultBg
    val cardBorder = if (rule.isCustom) customBorder else defaultBorder

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .border(1.dp, cardBorder, RoundedCornerShape(8.dp)),
        color = cardBg,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) {},
            ) {
                // Rule Payload (e.g. challenges.cloudflare.com)
                Text(
                    text = if (rule.type == "MATCH") "所有未匹配流量 (MATCH)" else rule.payload,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Spacer(modifier = Modifier.height(4.dp))

                ResponsiveChipGroup(
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 4.dp,
                ) {
                    // Type Badge
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                        border =
                            BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                            ),
                    ) {
                        Text(
                            text = rule.type,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    if (rule.isCustom) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = customBorder.copy(alpha = 0.35f),
                        ) {
                            Text(
                                text = stringResource(R.string.label_custom_rule),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    // Policy text
                    Text(
                        text = rule.policy,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    )

                    if (rule.noResolve) {
                        Text(
                            text = "[no-resolve]",
                            fontSize = 10.sp,
                            color = ClashFluxTheme.colors.mutedText,
                        )
                    }
                }
            }

            // Trash / Delete button (default 48dp touch target)
            val ruleTarget = if (rule.type == "MATCH") "MATCH" else rule.payload.ifBlank { rule.type }
            IconButton(onClick = onDelete) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete_outline),
                    contentDescription = stringResource(R.string.cd_rule_delete, ruleTarget),
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
