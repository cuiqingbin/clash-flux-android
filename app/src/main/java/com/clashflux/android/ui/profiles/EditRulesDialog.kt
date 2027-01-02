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
import com.clashflux.android.ui.components.WarningBanner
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

internal fun parseAdvancedEditorRules(
    rawText: String,
    generateIds: Boolean = true,
): List<ClashRule> =
    sanitizeAdvancedEditorText(rawText)
        .lineSequence()
        .mapNotNull { ClashRule.fromLine(it, generateId = generateIds) }
        .toList()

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
    var isLargeAdvancedText by remember(draft.loadKey) {
        mutableStateOf(isLargeTextForEditor(rawTextRules))
    }
    var forceEditLargeRules by remember(draft.loadKey) { mutableStateOf(false) }
    val inAdvancedReadOnlyPreview = isAdvancedMode && isLargeAdvancedText && !forceEditLargeRules
    val scope = rememberCoroutineScope()
    val isBusy = isSaving || isProcessingRules

    val advancedPreviewLines by produceState<List<String>>(
        initialValue = emptyList(),
        key1 = rawTextRules,
        key2 = inAdvancedReadOnlyPreview,
    ) {
        value =
            if (!inAdvancedReadOnlyPreview) {
                emptyList()
            } else {
                withContext(Dispatchers.Default) {
                    buildLargeTextPreviewLines(
                        text = rawTextRules,
                        maxLines = PREVIEW_MAX_LINES,
                        truncationNotice = "...（规则文本过大，预览已截断至前 $PREVIEW_MAX_LINES 行）",
                    )
                }
            }
    }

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
            if (isAdvancedMode && !inAdvancedReadOnlyPreview) {
                val rawTextSnapshot = rawTextRules
                isProcessingRules = true
                scope.launch {
                    try {
                        val finalRules =
                            withContext(Dispatchers.Default) {
                                // 直接保存路径仅序列化规则文本，无需为每条规则分配内存 ID
                                parseAdvancedEditorRules(rawTextSnapshot, generateIds = false)
                            }
                        onSave(finalRules)
                    } finally {
                        isProcessingRules = false
                    }
                }
            } else {
                // 普通模式或大文本只读预览模式下，直接保存当前规则列表，保留普通模式中的修改
                onSave(rules)
            }
        }
    }

    val handleToggleAdvancedMode: () -> Unit = {
        if (!isBusy) {
            if (!isAdvancedMode) {
                isProcessingRules = true
                val rulesSnapshot = rules
                scope.launch {
                    try {
                        val formatted =
                            withContext(Dispatchers.Default) {
                                formatRulesForAdvancedEditor(rulesSnapshot)
                            }
                        isLargeAdvancedText = isLargeTextForEditor(formatted)
                        forceEditLargeRules = false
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
            } else if (inAdvancedReadOnlyPreview) {
                // 只读预览未修改文本，直接退出高级模式并跳过冗余反解析
                isLargeAdvancedText = false
                forceEditLargeRules = false
                onUpdateDraft {
                    it.copy(isAdvancedMode = false)
                }
            } else {
                isProcessingRules = true
                val rawTextSnapshot = rawTextRules
                scope.launch {
                    try {
                        // 将高级文本反向解析为规则列表（允许用户主动清空全部规则）
                        val parsed =
                            withContext(Dispatchers.Default) {
                                parseAdvancedEditorRules(rawTextSnapshot)
                            }
                        isLargeAdvancedText = false
                        forceEditLargeRules = false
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
                    inReadOnlyPreview = inAdvancedReadOnlyPreview,
                    previewLines = advancedPreviewLines,
                    onForceEdit = { forceEditLargeRules = true },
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
    inReadOnlyPreview: Boolean,
    previewLines: List<String>,
    onForceEdit: () -> Unit,
    onRawTextChange: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = "高级规则编辑（每行一条规则，格式: 类型,内容,策略[,no-resolve]）",
            fontSize = 12.sp,
            color = ClashFluxTheme.colors.mutedText,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        if (inReadOnlyPreview) {
            WarningBanner(
                message = "规则文本超过 250KB，直接全文编辑容易卡顿，建议返回「普通模式」编辑。",
                actionLabel = "仍要编辑",
                onActionClick = onForceEdit,
            )
            Spacer(modifier = Modifier.height(10.dp))
            LargeTextReadOnlyPreviewList(
                previewLines = previewLines,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
            )
        } else {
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
