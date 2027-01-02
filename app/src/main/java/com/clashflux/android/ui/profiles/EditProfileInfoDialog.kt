package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.ScrollableDialogShell
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.readClipboardText
import kotlinx.coroutines.launch

@Composable
fun EditProfileInfoDialog(
    initialName: String,
    initialUrl: String,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String) -> Unit,
    profileId: String = "",
) {
    val draftKey = buildProfileDraftKey(profileId, initialName, initialUrl)
    var name by rememberSaveable(draftKey) { mutableStateOf(initialName) }
    // 仅将不超过阈值的常规链接写入 Bundle，大文本保留在内存状态中避免 TransactionTooLargeException
    var savedUrl by rememberSaveable(draftKey) { mutableStateOf(sanitizeBundleSavedTextOrNull(initialUrl)) }
    var url by remember(draftKey) { mutableStateOf(savedUrl ?: initialUrl) }
    val updateUrl: (String) -> Unit = { next ->
        url = next
        savedUrl = sanitizeBundleSavedTextOrNull(next)
    }
    var isProcessingInput by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val isInsecureHttpUrl = isInsecureHttpSubscriptionUrl(url)
    val inLargePastePreview = isLargePasteInput(url)
    val context = LocalContext.current

    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        ScrollableDialogShell(
            paneTitle = "编辑配置信息",
            header = {
                AccessibleDialogHeader(
                    title = "编辑配置信息",
                )
            },
            actions = {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("取消")
                }

                Button(
                    onClick = {
                        if (isProcessingInput) return@Button
                        val rawName = name
                        val rawUrl = url
                        isProcessingInput = true
                        scope.launch {
                            try {
                                val (cleanName, cleanUrl) =
                                    sanitizeEditProfileSaveInput(
                                        rawName = rawName,
                                        rawUrl = rawUrl,
                                    )
                                onSave(cleanName, cleanUrl)
                            } finally {
                                isProcessingInput = false
                            }
                        }
                    },
                    enabled = !isInsecureHttpUrl && !isProcessingInput,
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("保存")
                }
            },
        ) {
            // Name field
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                enabled = !isProcessingInput,
                label = { Text("配置名称") },
                placeholder = { Text("例如：我的节点订阅") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    if (name.isNotEmpty() && !isProcessingInput) {
                        IconButton(onClick = { name = "" }) {
                            Icon(
                                painterResource(R.drawable.ic_clear),
                                contentDescription = stringResource(R.string.cd_clear_input),
                            )
                        }
                    }
                },
            )

            // URL field
            val urlError =
                if (isInsecureHttpUrl) {
                    "不支持明文 HTTP 订阅，请使用 HTTPS 链接以保障配置传输安全"
                } else {
                    null
                }
            if (inLargePastePreview) {
                LargePastePreviewCard(
                    text = url,
                    label = "订阅或节点链接",
                    errorMessage = urlError,
                    enabled = !isProcessingInput,
                    onClear = { updateUrl("") },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                ValidatedTextField(
                    value = url,
                    onValueChange = updateUrl,
                    label = "订阅或节点链接",
                    placeholder = "支持 HTTPS、vless://、vmess:// 等",
                    errorMessage = urlError,
                    enabled = !isProcessingInput,
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = {
                        if (url.isNotEmpty() && !isProcessingInput) {
                            IconButton(onClick = { updateUrl("") }) {
                                Icon(
                                    painterResource(R.drawable.ic_clear),
                                    contentDescription = stringResource(R.string.cd_clear_input),
                                )
                            }
                        }
                    },
                )
            }

            // Paste from clipboard button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
            ) {
                OutlinedButton(
                    onClick = {
                        if (isProcessingInput) return@OutlinedButton
                        val rawClip = readClipboardText(context)
                        if (rawClip.isBlank()) return@OutlinedButton
                        isProcessingInput = true
                        scope.launch {
                            try {
                                val cleanClip = sanitizeEditProfileClipboardInput(rawClip)
                                if (cleanClip.isNotEmpty()) {
                                    updateUrl(cleanClip)
                                }
                            } finally {
                                isProcessingInput = false
                            }
                        }
                    },
                    enabled = !isProcessingInput,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_paste),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("从剪贴板粘贴链接", fontSize = 12.sp)
                }
            }
        }
    }
}
