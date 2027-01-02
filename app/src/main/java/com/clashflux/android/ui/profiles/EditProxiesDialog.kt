package com.clashflux.android.ui.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.SearchField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val PROXY_FILTER_DEBOUNCE_MS = 150L
private val PROXY_CARD_HORIZONTAL_PADDING = 24.dp

internal fun computeProxyHeaderAvailableWidth(containerWidth: Dp): Dp = (containerWidth - PROXY_CARD_HORIZONTAL_PADDING).coerceAtLeast(0.dp)

internal data class EditableProxyItem(
    val rowId: Long,
    val map: Map<String, Any>,
    val name: String = map["name"]?.toString() ?: "",
    val server: String = map["server"]?.toString() ?: "",
    val type: String = map["type"]?.toString() ?: "",
    val port: String = map["port"]?.toString() ?: "",
)

internal fun toEditableProxyItem(
    rowId: Long,
    map: Map<String, Any>,
): EditableProxyItem =
    EditableProxyItem(
        rowId = rowId,
        map = map,
        name = map["name"]?.toString() ?: "",
        server = map["server"]?.toString() ?: "",
        type = map["type"]?.toString() ?: "",
        port = map["port"]?.toString() ?: "",
    )

internal fun filterProxyItems(
    items: List<EditableProxyItem>,
    filterText: String,
): List<EditableProxyItem> {
    if (filterText.isBlank()) return items
    val query = filterText.trim()
    return items.filter { item ->
        item.name.contains(query, ignoreCase = true) ||
            item.server.contains(query, ignoreCase = true) ||
            item.type.contains(query, ignoreCase = true)
    }
}

@Composable
fun EditProxiesDialog(
    profileName: String,
    initialProxies: List<Map<String, Any>>,
    isSaving: Boolean = false,
    saveError: String? = null,
    onDismiss: () -> Unit,
    onSave: (List<Map<String, Any>>) -> Unit,
) {
    var localDraft by remember(initialProxies) {
        mutableStateOf(
            ProfileEditorDraft.ProxiesDraft.fromLoaded(
                loadKey = "standalone-proxies",
                profileId = "",
                initialProxies = initialProxies,
            ),
        )
    }

    EditProxiesDialogContent(
        profileName = profileName,
        draft = localDraft.copy(saveError = saveError),
        onUpdateDraft = { transform -> localDraft = transform(localDraft) },
        isSaving = isSaving,
        onDismiss = onDismiss,
        onSave = onSave,
    )
}

@Composable
internal fun EditProxiesDialogContent(
    profileName: String,
    draft: ProfileEditorDraft.ProxiesDraft,
    onUpdateDraft: ((ProfileEditorDraft.ProxiesDraft) -> ProfileEditorDraft.ProxiesDraft) -> Unit,
    isSaving: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (List<Map<String, Any>>) -> Unit,
) {
    val proxyItems = draft.proxyItems
    val filterText = draft.filterText
    val editingRowId = draft.editingRowId
    val isAddingNewProxy = draft.isAddingNewProxy
    val saveError = draft.saveError

    var lastFilteredItemsRef by remember { mutableStateOf(proxyItems) }
    val filteredProxies by produceState(
        initialValue = proxyItems,
        key1 = proxyItems,
        key2 = filterText,
    ) {
        val itemsChanged = lastFilteredItemsRef !== proxyItems
        lastFilteredItemsRef = proxyItems
        if (filterText.isBlank()) {
            value = proxyItems
        } else {
            if (!itemsChanged) {
                delay(PROXY_FILTER_DEBOUNCE_MS)
            }
            value =
                withContext(Dispatchers.Default) {
                    filterProxyItems(proxyItems, filterText)
                }
        }
    }
    val relaxTextTruncation = LocalDensity.current.fontScale >= 1.5f

    FullScreenEditorDialog(
        title = "编辑节点",
        subtitle = "$profileName (共 ${proxyItems.size} 个节点)",
        dismissEnabled = !isSaving,
        onDismiss = onDismiss,
        saveError = saveError,
        saveLabel = "保存更改",
        isSaving = isSaving,
        saveEnabled = !isSaving,
        onSave = { onSave(proxyItems.map { it.map }) },
    ) {
        Spacer(modifier = Modifier.height(12.dp))

        AdaptiveTwoColumnRow(
            modifier = Modifier.fillMaxWidth(),
            firstWeight = 1f,
            secondWeight = null,
            horizontalSpacing = 8.dp,
            verticalSpacing = 8.dp,
            first = { fieldModifier ->
                SearchField(
                    value = filterText,
                    onValueChange = { updated ->
                        onUpdateDraft { it.copy(filterText = updated) }
                    },
                    label = "搜索节点",
                    placeholder = "搜索节点名称或服务器",
                    modifier = fieldModifier,
                )
            },
            second = { buttonModifier ->
                Button(
                    onClick = {
                        onUpdateDraft { current ->
                            current.copy(
                                editingRowId = null,
                                isAddingNewProxy = true,
                                activeProxyFormDraft = ProxyFormDraft.fromInitialProxy(null),
                            )
                        }
                    },
                    enabled = !isSaving,
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    shape = RoundedCornerShape(8.dp),
                    modifier = buttonModifier,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("添加", fontSize = 13.sp)
                }
            },
        )

        Spacer(modifier = Modifier.height(12.dp))

        if (filteredProxies.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                LiveStatusText(
                    text = if (filterText.isBlank()) "暂无代理节点" else "无匹配节点",
                    mode = LiveRegionMode.Polite,
                    color = ClashFluxTheme.colors.mutedText,
                    fontSize = 14.sp,
                )
            }
        } else {
            BoxWithConstraints(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
            ) {
                val proxyHeaderAvailableWidth = computeProxyHeaderAvailableWidth(maxWidth)
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filteredProxies, key = { it.rowId }) { item ->
                        val displayName = item.name.ifEmpty { "未命名" }
                        val displayType = item.type.ifEmpty { "vless" }.uppercase()
                        val addressText = "${item.server}:${item.port}"
                        val textMaxLines = if (relaxTextTruncation) Int.MAX_VALUE else 2

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors =
                                CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                ),
                        ) {
                            ResponsiveHeaderRow(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                stackThreshold = 300.dp,
                                availableWidth = proxyHeaderAvailableWidth,
                                leading = {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        ResponsiveChipGroup(
                                            horizontalSpacing = 8.dp,
                                            verticalSpacing = 4.dp,
                                        ) {
                                            Box(
                                                modifier =
                                                    Modifier
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .background(MaterialTheme.colorScheme.primaryContainer)
                                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    text = displayType,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                )
                                            }
                                            Text(
                                                text = displayName,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = textMaxLines,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }

                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = addressText,
                                            fontSize = 12.sp,
                                            color = ClashFluxTheme.colors.mutedText,
                                            maxLines = textMaxLines,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                trailing = {
                                    IconButton(
                                        onClick = {
                                            onUpdateDraft { current ->
                                                current.copy(
                                                    editingRowId = item.rowId,
                                                    isAddingNewProxy = false,
                                                    activeProxyFormDraft = ProxyFormDraft.fromInitialProxy(item.map),
                                                )
                                            }
                                        },
                                        enabled = !isSaving,
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_edit),
                                            contentDescription = stringResource(R.string.cd_proxy_edit, displayName),
                                            tint = ClashFluxTheme.colors.mutedIcon,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }

                                    IconButton(
                                        onClick = {
                                            onUpdateDraft { current ->
                                                val clearingEditing = current.editingRowId == item.rowId
                                                current.copy(
                                                    proxyItems = current.proxyItems.filterNot { it.rowId == item.rowId },
                                                    editingRowId = if (clearingEditing) null else current.editingRowId,
                                                    activeProxyFormDraft =
                                                        if (clearingEditing) null else current.activeProxyFormDraft,
                                                )
                                            }
                                        },
                                        enabled = !isSaving,
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_delete_outline),
                                            contentDescription = stringResource(R.string.cd_proxy_delete, displayName),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    val activeEditingRowId = editingRowId
    if (activeEditingRowId != null || isAddingNewProxy) {
        val targetProxy =
            activeEditingRowId?.let { id ->
                proxyItems.firstOrNull { it.rowId == id }?.map
            }
        val activeFormDraft = draft.activeProxyFormDraft ?: ProxyFormDraft.fromInitialProxy(targetProxy)
        ProxyDetailEditDialog(
            initialProxy = targetProxy,
            isNew = isAddingNewProxy,
            formDraft = activeFormDraft,
            onUpdateFormDraft = { transform ->
                onUpdateDraft { current ->
                    val baseDraft =
                        current.activeProxyFormDraft ?: ProxyFormDraft.fromInitialProxy(targetProxy)
                    current.copy(activeProxyFormDraft = transform(baseDraft))
                }
            },
            onDismiss = {
                onUpdateDraft { current ->
                    current.copy(
                        editingRowId = null,
                        isAddingNewProxy = false,
                        activeProxyFormDraft = null,
                    )
                }
            },
            onConfirm = { editedMap ->
                onUpdateDraft { current ->
                    val next = current.proxyItems.toMutableList()
                    var updatedNextRowId = current.nextRowId
                    if (current.isAddingNewProxy) {
                        val assignedId = updatedNextRowId++
                        next.add(0, toEditableProxyItem(rowId = assignedId, map = editedMap))
                    } else if (current.editingRowId != null) {
                        val idx = next.indexOfFirst { it.rowId == current.editingRowId }
                        if (idx >= 0) {
                            next[idx] = toEditableProxyItem(rowId = next[idx].rowId, map = editedMap)
                        }
                    }
                    current.copy(
                        nextRowId = updatedNextRowId,
                        proxyItems = next,
                        editingRowId = null,
                        isAddingNewProxy = false,
                        activeProxyFormDraft = null,
                    )
                }
            },
        )
    }
}
