package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.model.ClashRule
import com.clashflux.android.theme.ClashFluxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val RULE_FILTER_DEBOUNCE_MS = 150L

internal fun filterRules(
    rules: List<ClashRule>,
    filterText: String,
): List<ClashRule> {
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
    rules.joinToString("\n") {
        it
            .toRuleLine()
            .trim()
            .removePrefix("-")
            .trim()
    }

internal fun parseAdvancedEditorRules(rawText: String): List<ClashRule> = sanitizeAdvancedEditorText(rawText).lineSequence().mapNotNull { ClashRule.fromLine(it) }.toList()

@Composable
fun EditRulesDialog(
    profileName: String,
    initialRules: List<ClashRule>,
    availablePolicies: List<String>,
    initialSelectedPolicy: String? = null,
    isSaving: Boolean = false,
    saveError: String? = null,
    onDismiss: () -> Unit,
    onSave: (List<ClashRule>) -> Unit,
) {
    var localDraft by remember(initialRules, availablePolicies, initialSelectedPolicy) {
        mutableStateOf(
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = "standalone-rules",
                profileId = "",
                initialRules = initialRules,
                availablePolicies = availablePolicies,
                initialSelectedPolicy = initialSelectedPolicy,
            ),
        )
    }

    EditRulesDialogContent(
        profileName = profileName,
        draft = localDraft.copy(saveError = saveError),
        onUpdateDraft = { transform -> localDraft = transform(localDraft) },
        isSaving = isSaving,
        onDismiss = onDismiss,
        onSave = onSave,
    )
}

@Composable
internal fun EditRulesDialogContent(
    profileName: String,
    draft: ProfileEditorDraft.RulesDraft,
    onUpdateDraft: ((ProfileEditorDraft.RulesDraft) -> ProfileEditorDraft.RulesDraft) -> Unit,
    isSaving: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (List<ClashRule>) -> Unit,
) {
    val rules = draft.rules
    val availablePolicies = draft.availablePolicies
    val selectedType = draft.selectedType
    val rulePayload = draft.rulePayload
    val payloadError = draft.payloadError
    val selectedPolicy = draft.selectedPolicy
    val noResolve = draft.noResolve
    val filterText = draft.filterText
    val isAdvancedMode = draft.isAdvancedMode
    val rawTextRules = draft.rawTextRules
    val saveError = draft.saveError
    var isProcessingRules by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val isBusy = isSaving || isProcessingRules

    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val isWideScreen = with(density) { containerSize.width.toDp() >= 640.dp }
    val isCompactHeightOrLargeFont =
        with(density) { containerSize.height.toDp() < 640.dp } ||
            density.fontScale >= 1.5f

    var lastFilteredRulesRef by remember { mutableStateOf(rules) }
    val filteredRules by produceState(
        initialValue = rules,
        key1 = rules,
        key2 = filterText,
    ) {
        val rulesChanged = lastFilteredRulesRef !== rules
        lastFilteredRulesRef = rules
        if (filterText.isBlank()) {
            value = rules
        } else {
            if (!rulesChanged) {
                delay(RULE_FILTER_DEBOUNCE_MS)
            }
            value =
                withContext(Dispatchers.Default) {
                    filterRules(rules, filterText)
                }
        }
    }

    val handleSaveDispatch: () -> Unit = {
        if (!isBusy) {
            if (isAdvancedMode) {
                val rawTextSnapshot = rawTextRules
                isProcessingRules = true
                scope.launch {
                    try {
                        val finalRules =
                            withContext(Dispatchers.Default) {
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
        }
    }

    val handleToggleAdvancedMode: () -> Unit = {
        if (!isBusy) {
            isProcessingRules = true
            if (!isAdvancedMode) {
                val rulesSnapshot = rules
                scope.launch {
                    try {
                        val formatted =
                            withContext(Dispatchers.Default) {
                                formatRulesForAdvancedEditor(rulesSnapshot)
                            }
                        onUpdateDraft {
                            it.copy(
                                rawTextRules = formatted,
                                isAdvancedMode = true,
                            )
                        }
                    } finally {
                        isProcessingRules = false
                    }
                }
            } else {
                val rawTextSnapshot = rawTextRules
                scope.launch {
                    try {
                        // 将高级文本反向解析为规则列表（允许用户主动清空全部规则）
                        val parsed =
                            withContext(Dispatchers.Default) {
                                parseAdvancedEditorRules(rawTextSnapshot)
                            }
                        onUpdateDraft {
                            it.copy(
                                rules = parsed,
                                isAdvancedMode = false,
                            )
                        }
                    } finally {
                        isProcessingRules = false
                    }
                }
            }
        }
    }

    val addRule: (Boolean) -> Unit = { prepend ->
        if (selectedType != "MATCH" && rulePayload.isBlank()) {
            onUpdateDraft { it.copy(payloadError = "请输入规则内容") }
        } else {
            val newRule =
                ClashRule(
                    type = selectedType,
                    payload = if (selectedType == "MATCH") "" else rulePayload.trim(),
                    policy = selectedPolicy,
                    noResolve = noResolve,
                    isCustom = true,
                )
            onUpdateDraft { current ->
                current.copy(
                    rules = insertRule(current.rules, newRule, prepend),
                    rulePayload = "",
                    payloadError = null,
                )
            }
        }
    }

    FullScreenEditorDialog(
        title = "编辑规则",
        subtitle = "配置: $profileName (共 ${rules.size} 条规则)",
        widthFraction = if (isWideScreen) 0.88f else 0.96f,
        dismissEnabled = !isBusy,
        onDismiss = onDismiss,
        saveError = saveError,
        isSaving = isSaving,
        saveEnabled = !isBusy,
        onSave = handleSaveDispatch,
        headerAction = {
            AdvancedModeToggleButton(
                isAdvancedMode = isAdvancedMode,
                enabled = !isBusy,
                onToggle = handleToggleAdvancedMode,
            )
        },
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        Box(modifier = Modifier.weight(1f)) {
            if (isAdvancedMode) {
                AdvancedRulesEditorSection(
                    rawTextRules = rawTextRules,
                    onRawTextChange = { updated ->
                        onUpdateDraft { it.copy(rawTextRules = updated) }
                    },
                )
            } else {
                VisualRulesResponsiveLayout(
                    isWideScreen = isWideScreen,
                    isCompactHeightOrLargeFont = isCompactHeightOrLargeFont,
                    filterText = filterText,
                    onFilterChanged = { updated ->
                        onUpdateDraft { it.copy(filterText = updated) }
                    },
                    filteredRules = filteredRules,
                    onDeleteRule = { ruleToDelete ->
                        onUpdateDraft { current ->
                            current.copy(rules = current.rules.filterNot { it.id == ruleToDelete.id })
                        }
                    },
                    formSection = {
                        RuleFormSection(
                            selectedType = selectedType,
                            onTypeSelected = { nextType ->
                                onUpdateDraft { current ->
                                    current.copy(
                                        selectedType = nextType,
                                        payloadError = if (nextType == "MATCH") null else current.payloadError,
                                    )
                                }
                            },
                            rulePayload = rulePayload,
                            onPayloadChanged = { nextPayload ->
                                onUpdateDraft { current ->
                                    current.copy(
                                        rulePayload = nextPayload,
                                        payloadError = null,
                                    )
                                }
                            },
                            payloadError = payloadError,
                            selectedPolicy = selectedPolicy,
                            onPolicySelected = { nextPolicy ->
                                onUpdateDraft { it.copy(selectedPolicy = nextPolicy) }
                            },
                            availablePolicies = availablePolicies,
                            noResolve = noResolve,
                            onNoResolveChanged = { checked ->
                                onUpdateDraft { it.copy(noResolve = checked) }
                            },
                            onPrependRule = { addRule(true) },
                            onAppendRule = { addRule(false) },
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun AdvancedModeToggleButton(
    isAdvancedMode: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Button(
        onClick = onToggle,
        enabled = enabled,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = if (isAdvancedMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                contentColor = if (isAdvancedMode) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = if (isAdvancedMode) "普通模式" else "高级",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun AdvancedRulesEditorSection(
    rawTextRules: String,
    onRawTextChange: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = "高级规则编辑（每行一条规则，格式: 类型,内容,策略[,no-resolve]）",
            fontSize = 12.sp,
            color = ClashFluxTheme.colors.mutedText,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        OutlinedTextField(
            value = rawTextRules,
            onValueChange = onRawTextChange,
            label = { Text("高级规则文本") },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            textStyle =
                LocalTextStyle.current.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                ),
            placeholder = { Text("DOMAIN-SUFFIX,google.com,DIRECT\nMATCH,🚀 节点选择") },
        )
    }
}

private fun insertRule(
    rules: List<ClashRule>,
    newRule: ClashRule,
    prepend: Boolean,
): List<ClashRule> =
    if (prepend) {
        listOf(newRule) + rules
    } else {
        val matchIdx = rules.indexOfLast { it.type.equals("MATCH", ignoreCase = true) }
        if (matchIdx != -1) {
            rules.subList(0, matchIdx) + newRule + rules.subList(matchIdx, rules.size)
        } else {
            rules + newRule
        }
    }
