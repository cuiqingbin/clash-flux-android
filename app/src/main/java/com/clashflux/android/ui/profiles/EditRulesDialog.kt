package com.clashflux.android.ui.profiles

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.ValidatedTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.painterResource

private const val RULE_FILTER_DEBOUNCE_MS = 150L

internal fun filterRules(rules: List<ClashRule>, filterText: String): List<ClashRule> {
    if (filterText.isBlank()) return rules
    val query = filterText.trim()
    return rules.filter {
        it.payload.contains(query, ignoreCase = true) ||
            it.type.contains(query, ignoreCase = true) ||
            it.policy.contains(query, ignoreCase = true)
    }
}

internal fun sanitizeAdvancedEditorText(rawText: String): String {
    var hasDisallowedControl = false
    for (i in 0 until rawText.length) {
        val ch = rawText[i]
        if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') {
            hasDisallowedControl = true
            break
        }
    }
    if (!hasDisallowedControl) return rawText
    val sb = StringBuilder(rawText.length)
    for (i in 0 until rawText.length) {
        val ch = rawText[i]
        if (ch >= ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
            sb.append(ch)
        }
    }
    return sb.toString()
}

internal fun formatRulesForAdvancedEditor(rules: List<ClashRule>): String =
    rules.joinToString("\n") { it.toRuleLine().trim().removePrefix("-").trim() }

internal fun parseAdvancedEditorRules(rawText: String): List<ClashRule> =
    sanitizeAdvancedEditorText(rawText).lineSequence().mapNotNull { ClashRule.fromLine(it) }.toList()

private val RULE_TYPES = listOf(
    "DOMAIN-SUFFIX" to "匹配域名后缀 (DOMAIN-SUFFIX)",
    "DOMAIN" to "匹配完整域名 (DOMAIN)",
    "DOMAIN-KEYWORD" to "匹配关键字 (DOMAIN-KEYWORD)",
    "IP-CIDR" to "匹配 IP 网段 (IP-CIDR)",
    "IP-CIDR6" to "匹配 IPv6 网段 (IP-CIDR6)",
    "GEOIP" to "国家代码 (GEOIP)",
    "GEOSITE" to "地理位置集合 (GEOSITE)",
    "RULE-SET" to "外部规则集 (RULE-SET)",
    "PROCESS-NAME" to "进程名称 (PROCESS-NAME)",
    "MATCH" to "匹配所有 (MATCH)"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditRulesDialog(
    profileName: String,
    initialRules: List<ClashRule>,
    availablePolicies: List<String>,
    initialSelectedPolicy: String? = null,
    isSaving: Boolean = false,
    saveError: String? = null,
    onDismiss: () -> Unit,
    onSave: (List<ClashRule>) -> Unit
) {
    var rules by remember { mutableStateOf(initialRules) }
    var selectedType by remember { mutableStateOf("DOMAIN-SUFFIX") }
    var rulePayload by remember { mutableStateOf("") }
    var payloadError by remember { mutableStateOf<String?>(null) }
    var selectedPolicy by remember {
        mutableStateOf(
            initialSelectedPolicy?.takeIf { availablePolicies.contains(it) }
                ?: availablePolicies.firstOrNull()
                ?: "DIRECT"
        )
    }
    var noResolve by remember { mutableStateOf(false) }
    var filterText by remember { mutableStateOf("") }
    var isAdvancedMode by remember { mutableStateOf(false) }
    var rawTextRules by remember { mutableStateOf("") }
    var isProcessingRules by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val isBusy = isSaving || isProcessingRules

    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val isWideScreen = with(density) { containerSize.width.toDp() >= 640.dp }
    val isCompactHeightOrLargeFont = with(density) { containerSize.height.toDp() < 640.dp } ||
        density.fontScale >= 1.5f

    var lastFilteredRulesRef by remember { mutableStateOf(rules) }
    val filteredRules by produceState(
        initialValue = rules,
        key1 = rules,
        key2 = filterText
    ) {
        val rulesChanged = lastFilteredRulesRef !== rules
        lastFilteredRulesRef = rules
        if (filterText.isBlank()) {
            value = rules
        } else {
            if (!rulesChanged) {
                delay(RULE_FILTER_DEBOUNCE_MS)
            }
            value = withContext(Dispatchers.Default) {
                filterRules(rules, filterText)
            }
        }
    }

    FullScreenEditorDialog(
        title = "编辑规则",
        subtitle = "配置: $profileName (共 ${rules.size} 条规则)",
        widthFraction = if (isWideScreen) 0.88f else 0.96f,
        dismissEnabled = !isBusy,
        onDismiss = onDismiss,
        headerAction = {
            // Top-right "高级" Button
            Button(
                onClick = {
                    if (isBusy) return@Button
                    isProcessingRules = true
                    if (!isAdvancedMode) {
                        val rulesSnapshot = rules
                        scope.launch {
                            try {
                                rawTextRules = withContext(Dispatchers.Default) {
                                    formatRulesForAdvancedEditor(rulesSnapshot)
                                }
                                isAdvancedMode = true
                            } finally {
                                isProcessingRules = false
                            }
                        }
                    } else {
                        val rawTextSnapshot = rawTextRules
                        scope.launch {
                            try {
                                // Parse raw text back into rules list (including intentionally cleared list)
                                rules = withContext(Dispatchers.Default) {
                                    parseAdvancedEditorRules(rawTextSnapshot)
                                }
                                isAdvancedMode = false
                            } finally {
                                isProcessingRules = false
                            }
                        }
                    }
                },
                enabled = !isBusy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isAdvancedMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (isAdvancedMode) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = if (isAdvancedMode) "普通模式" else "高级",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    ) {
                Spacer(modifier = Modifier.height(16.dp))

                // Content Area
                Box(modifier = Modifier.weight(1f)) {
                    if (isAdvancedMode) {
                        // Advanced Raw Rules Text Editor
                        Column(modifier = Modifier.fillMaxSize()) {
                            Text(
                                text = "高级规则编辑（每行一条规则，格式: 类型,内容,策略[,no-resolve]）",
                                fontSize = 12.sp,
                                color = ClashFluxTheme.colors.mutedText,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            OutlinedTextField(
                                value = rawTextRules,
                                onValueChange = { input ->
                                    rawTextRules = input
                                },
                                label = { Text("高级规则文本") },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                textStyle = LocalTextStyle.current.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp
                                ),
                                placeholder = { Text("DOMAIN-SUFFIX,google.com,DIRECT\nMATCH,🚀 节点选择") }
                            )
                        }
                    } else {
                        // Visual Mode: responsive layout
                        val addRule: (prepend: Boolean) -> Unit = { prepend ->
                            if (selectedType != "MATCH" && rulePayload.isBlank()) {
                                payloadError = "请输入规则内容"
                            } else {
                                payloadError = null
                                val newRule = ClashRule(
                                    type = selectedType,
                                    payload = if (selectedType == "MATCH") "" else rulePayload.trim(),
                                    policy = selectedPolicy,
                                    noResolve = noResolve,
                                    isCustom = true
                                )
                                rules = if (prepend) {
                                    listOf(newRule) + rules
                                } else {
                                    val matchIdx = rules.indexOfLast { it.type.equals("MATCH", ignoreCase = true) }
                                    if (matchIdx != -1) {
                                        rules.subList(0, matchIdx) + newRule + rules.subList(matchIdx, rules.size)
                                    } else {
                                        rules + newRule
                                    }
                                }
                                rulePayload = ""
                            }
                        }

                        val formSection: @Composable () -> Unit = {
                            RuleFormSection(
                                selectedType = selectedType,
                                onTypeSelected = {
                                    selectedType = it
                                    if (it == "MATCH") payloadError = null
                                },
                                rulePayload = rulePayload,
                                onPayloadChanged = {
                                    rulePayload = it
                                    if (payloadError != null) payloadError = null
                                },
                                payloadError = payloadError,
                                selectedPolicy = selectedPolicy,
                                onPolicySelected = { selectedPolicy = it },
                                availablePolicies = availablePolicies,
                                noResolve = noResolve,
                                onNoResolveChanged = { noResolve = it },
                                onPrependRule = { addRule(true) },
                                onAppendRule = { addRule(false) }
                            )
                        }

                        val listSection: @Composable () -> Unit = {
                            RuleListSection(
                                filterText = filterText,
                                onFilterChanged = { filterText = it },
                                filteredRules = filteredRules,
                                onDeleteRule = { ruleToDelete ->
                                    rules = rules.filterNot { it.id == ruleToDelete.id }
                                }
                            )
                        }

                        if (isWideScreen) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(20.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(0.42f)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    formSection()
                                }
                                Box(modifier = Modifier.weight(0.58f)) { listSection() }
                            }
                        } else if (isCompactHeightOrLargeFont) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item(key = "rule-form") {
                                    formSection()
                                }
                                item(key = "rule-divider") {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(vertical = 4.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                                item(key = "rule-search") {
                                    SearchField(
                                        value = filterText,
                                        onValueChange = { filterText = it },
                                        label = "过滤规则",
                                        placeholder = "过滤条件",
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                }
                                if (filteredRules.isEmpty()) {
                                    item(key = "rule-empty") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(32.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            LiveStatusText(
                                                text = if (filterText.isEmpty()) "暂无规则" else "无匹配规则",
                                                mode = LiveRegionMode.Polite,
                                                fontSize = 13.sp,
                                                color = ClashFluxTheme.colors.mutedText
                                            )
                                        }
                                    }
                                } else {
                                    itemsIndexed(filteredRules, key = { _, r -> r.id }) { _, rule ->
                                        RuleItemCard(
                                            rule = rule,
                                            onDelete = { rules = rules.filterNot { it.id == rule.id } }
                                        )
                                    }
                                }
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(0.45f)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    formSection()
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Box(modifier = Modifier.weight(0.55f)) { listSection() }
                            }
                        }
                    }
                }

                if (!saveError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LiveStatusText(
                        text = saveError,
                        mode = LiveRegionMode.Assertive,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Bottom Footer Buttons: 取消 / 保存
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isBusy,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Text("取消")
                    }

                    Button(
                        onClick = {
                            if (isBusy) return@Button
                            if (isAdvancedMode) {
                                val rawTextSnapshot = rawTextRules
                                isProcessingRules = true
                                scope.launch {
                                    try {
                                        val finalRules = withContext(Dispatchers.Default) {
                                            parseAdvancedEditorRules(rawTextSnapshot)
                                        }
                                        onSave(finalRules)
                                    } finally {
                                        isProcessingRules = false
                                    }
                                }
                            } else {
                                onSave(rules)
                            }
                        },
                        enabled = !isBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        if (isSaving) {
                            LiveProgressIndicator(
                                stateDescriptionText = stringResource(R.string.cd_loading_save_profile),
                                modifier = Modifier.size(16.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("保存中...")
                        } else {
                            Text("保存")
                        }
                    }
                }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RuleFormSection(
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
    onAppendRule: () -> Unit
) {
    var typeDropdownOpen by remember { mutableStateOf(false) }
    var policyDropdownOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (selectedType != "MATCH") {
            RequiredFieldLegend()
        }

        // 规则类型
        ExposedDropdownMenuBox(
            expanded = typeDropdownOpen,
            onExpandedChange = { typeDropdownOpen = !typeDropdownOpen }
        ) {
            OutlinedTextField(
                value = RULE_TYPES.find { it.first == selectedType }?.second ?: selectedType,
                onValueChange = {},
                readOnly = true,
                label = { Text("规则类型") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeDropdownOpen) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = true)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp)
            )
            ExposedDropdownMenu(
                expanded = typeDropdownOpen,
                onDismissRequest = { typeDropdownOpen = false }
            ) {
                RULE_TYPES.forEach { (typeKey, typeLabel) ->
                    DropdownMenuItem(
                        text = { Text(typeLabel, fontSize = 13.sp) },
                        onClick = {
                            onTypeSelected(typeKey)
                            typeDropdownOpen = false
                        }
                    )
                }
            }
        }

        // 规则内容
        if (selectedType != "MATCH") {
            val hint = when (selectedType) {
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
                singleLine = true
            )
        }

        // 代理策略
        ExposedDropdownMenuBox(
            expanded = policyDropdownOpen,
            onExpandedChange = { policyDropdownOpen = !policyDropdownOpen }
        ) {
            OutlinedTextField(
                value = selectedPolicy,
                onValueChange = {},
                readOnly = true,
                label = { Text("代理策略") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = policyDropdownOpen) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = true)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp)
            )
            ExposedDropdownMenu(
                expanded = policyDropdownOpen,
                onDismissRequest = { policyDropdownOpen = false }
            ) {
                availablePolicies.forEach { policyName ->
                    DropdownMenuItem(
                        text = { Text(policyName, fontSize = 13.sp) },
                        onClick = {
                            onPolicySelected(policyName)
                            policyDropdownOpen = false
                        }
                    )
                }
            }
        }

        if (selectedType.startsWith("IP-CIDR") || selectedType == "GEOIP") {
            AccessibleCheckboxRow(
                checked = noResolve,
                onCheckedChange = onNoResolveChanged,
                checkboxLeading = true
            ) {
                Text("no-resolve（不触发 DNS 解析）", fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Buttons: 添加前置规则 / 添加后置规则
        Button(
            onClick = onPrependRule,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(painter = painterResource(R.drawable.ic_arrow_upward), contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("添加前置规则", fontSize = 13.sp)
        }

        Button(
            onClick = onAppendRule,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(painter = painterResource(R.drawable.ic_arrow_downward), contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("添加后置规则", fontSize = 13.sp)
        }
    }
}

@Composable
private fun RuleListSection(
    filterText: String,
    onFilterChanged: (String) -> Unit,
    filteredRules: List<ClashRule>,
    onDeleteRule: (ClashRule) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Filter search input
        SearchField(
            value = filterText,
            onValueChange = onFilterChanged,
            label = "过滤规则",
            placeholder = "过滤条件",
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            shape = RoundedCornerShape(8.dp)
        )

        // Rules List
        if (filteredRules.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                LiveStatusText(
                    text = if (filterText.isEmpty()) "暂无规则" else "无匹配规则",
                    mode = LiveRegionMode.Polite,
                    fontSize = 13.sp,
                    color = ClashFluxTheme.colors.mutedText
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(filteredRules, key = { _, r -> r.id }) { _, rule ->
                    RuleItemCard(rule = rule, onDelete = { onDeleteRule(rule) })
                }
            }
        }
    }
}

@Composable
private fun RuleItemCard(
    rule: ClashRule,
    onDelete: () -> Unit
) {
    // Custom/added rules use the distinct pleasant green background exactly like Image 2!
    val isDark = MaterialTheme.colorScheme.surface.let {
        // Simple luminance check
        (0.299 * it.red + 0.587 * it.green + 0.114 * it.blue) < 0.5
    }

    val customBg = if (isDark) Color(0xFF1E3A2F) else Color(0xFFD5F3DF)
    val customBorder = if (isDark) Color(0xFF2E6B50) else Color(0xFFA5D6A7)
    val defaultBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    val defaultBorder = MaterialTheme.colorScheme.outlineVariant

    val cardBg = if (rule.isCustom) customBg else defaultBg
    val cardBorder = if (rule.isCustom) customBorder else defaultBorder

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, cardBorder, RoundedCornerShape(8.dp)),
        color = cardBg
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                // Rule Payload (e.g. challenges.cloudflare.com)
                Text(
                    text = if (rule.type == "MATCH") "所有未匹配流量 (MATCH)" else rule.payload,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(4.dp))

                ResponsiveChipGroup(
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 4.dp
                ) {
                    // Type Badge
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
                        )
                    ) {
                        Text(
                            text = rule.type,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    if (rule.isCustom) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = customBorder.copy(alpha = 0.35f)
                        ) {
                            Text(
                                text = stringResource(R.string.label_custom_rule),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    // Policy text
                    Text(
                        text = rule.policy,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                    )

                    if (rule.noResolve) {
                        Text(
                            text = "[no-resolve]",
                            fontSize = 10.sp,
                            color = ClashFluxTheme.colors.mutedText
                        )
                    }
                }
            }

            // Trash / Delete button (default 48dp touch target)
            val ruleTarget = if (rule.type == "MATCH") "MATCH" else rule.payload.ifBlank { rule.type }
            IconButton(
                onClick = onDelete
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete_outline),
                    contentDescription = stringResource(R.string.cd_rule_delete, ruleTarget),
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
