package com.clashflux.android.ui.profiles

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.SearchField
import androidx.compose.ui.res.painterResource

private data class EditableProxyItem(
    val rowId: Long,
    val map: MutableMap<String, Any>
)

@Composable
fun EditProxiesDialog(
    profileName: String,
    initialProxies: List<Map<String, Any>>,
    isSaving: Boolean = false,
    saveError: String? = null,
    onDismiss: () -> Unit,
    onSave: (List<Map<String, Any>>) -> Unit
) {
    var nextRowId by remember(initialProxies) { mutableLongStateOf(initialProxies.size.toLong()) }
    var proxyItems by remember(initialProxies) {
        mutableStateOf(
            initialProxies.mapIndexed { idx, map ->
                EditableProxyItem(rowId = idx.toLong(), map = deepCopyProxyMap(map))
            }
        )
    }
    var filterText by remember { mutableStateOf("") }
    var editingRowId by remember { mutableStateOf<Long?>(null) }
    var isAddingNewProxy by remember { mutableStateOf(false) }

    val filteredProxies = remember(proxyItems, filterText) {
        if (filterText.isBlank()) {
            proxyItems
        } else {
            val q = filterText.trim().lowercase()
            proxyItems.filter { item ->
                val name = (item.map["name"]?.toString() ?: "").lowercase()
                val server = (item.map["server"]?.toString() ?: "").lowercase()
                val type = (item.map["type"]?.toString() ?: "").lowercase()
                name.contains(q) || server.contains(q) || type.contains(q)
            }
        }
    }

    FullScreenEditorDialog(
        title = "编辑节点",
        subtitle = "$profileName (共 ${proxyItems.size} 个节点)",
        dismissEnabled = !isSaving,
        onDismiss = onDismiss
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
                            onValueChange = { filterText = it },
                            label = "搜索节点",
                            placeholder = "搜索节点名称或服务器",
                            modifier = fieldModifier
                        )
                    },
                    second = { buttonModifier ->
                        Button(
                            onClick = { isAddingNewProxy = true },
                            enabled = !isSaving,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            shape = RoundedCornerShape(8.dp),
                            modifier = buttonModifier
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("添加", fontSize = 13.sp)
                        }
                    }
                )

                Spacer(modifier = Modifier.height(12.dp))

                if (filteredProxies.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        LiveStatusText(
                            text = if (filterText.isBlank()) "暂无代理节点" else "无匹配节点",
                            mode = LiveRegionMode.Polite,
                            color = ClashFluxTheme.colors.mutedText,
                            fontSize = 14.sp
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filteredProxies, key = { it.rowId }) { item ->
                            val proxy = item.map
                            val name = proxy["name"]?.toString() ?: "未命名"
                            val type = (proxy["type"]?.toString() ?: "vless").uppercase()
                            val server = proxy["server"]?.toString() ?: ""
                            val port = proxy["port"]?.toString() ?: ""

                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = type,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = name,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "$server:$port",
                                            fontSize = 12.sp,
                                            color = ClashFluxTheme.colors.mutedText,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = { editingRowId = item.rowId },
                                            enabled = !isSaving
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_edit),
                                                contentDescription = stringResource(R.string.cd_proxy_edit, name),
                                                tint = ClashFluxTheme.colors.mutedIcon,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }

                                        IconButton(
                                            onClick = {
                                                proxyItems = proxyItems.filterNot { it.rowId == item.rowId }
                                            },
                                            enabled = !isSaving
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_delete_outline),
                                                contentDescription = stringResource(R.string.cd_proxy_delete, name),
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isSaving,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Text("取消")
                    }

                    Button(
                        onClick = { onSave(proxyItems.map { it.map }) },
                        enabled = !isSaving,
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
                            Text("保存更改")
                        }
                    }
                }
    }

    val activeEditingRowId = editingRowId
    if (activeEditingRowId != null || isAddingNewProxy) {
        val targetProxy = activeEditingRowId?.let { id ->
            proxyItems.firstOrNull { it.rowId == id }?.map
        }
        ProxyDetailEditDialog(
            initialProxy = targetProxy,
            isNew = isAddingNewProxy,
            onDismiss = {
                editingRowId = null
                isAddingNewProxy = false
            },
            onConfirm = { editedMap ->
                val next = proxyItems.toMutableList()
                if (isAddingNewProxy) {
                    val assignedId = nextRowId++
                    next.add(0, EditableProxyItem(rowId = assignedId, map = editedMap))
                } else if (activeEditingRowId != null) {
                    val idx = next.indexOfFirst { it.rowId == activeEditingRowId }
                    if (idx >= 0) {
                        next[idx] = next[idx].copy(map = editedMap)
                    }
                }
                proxyItems = next
                editingRowId = null
                isAddingNewProxy = false
            }
        )
    }
}
