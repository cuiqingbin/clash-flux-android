package com.clashflux.android.ui.profiles

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.WarningBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val LARGE_FILE_PREVIEW_THRESHOLD_CHARS = 250_000
private const val PREVIEW_MAX_LINES = 2_000
private const val LINE_COUNT_DEBOUNCE_MS = 150L

internal fun countLines(text: String): Int {
    if (text.isEmpty()) return 0
    var lines = 1
    for (i in 0 until text.length) {
        if (text[i] == '\n') lines++
    }
    return lines
}

@Composable
fun EditProfileFileDialog(
    profileName: String,
    initialContent: String,
    isSaving: Boolean = false,
    saveError: String? = null,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var content by remember(initialContent) { mutableStateOf(initialContent) }
    var dismissedSaveError by remember(initialContent, saveError) { mutableStateOf(false) }
    val activeSaveError = saveError?.takeIf { !dismissedSaveError }
    val isLargeInitialContent = remember(initialContent) {
        initialContent.length > LARGE_FILE_PREVIEW_THRESHOLD_CHARS
    }
    var forceEditLargeFile by remember(initialContent) { mutableStateOf(false) }
    val inReadOnlyPreview = isLargeInitialContent && !forceEditLargeFile
    val lineCountKey = if (inReadOnlyPreview) initialContent else content
    val initialLineCount = remember(initialContent) {
        if (initialContent.length <= LARGE_FILE_PREVIEW_THRESHOLD_CHARS) countLines(initialContent) else null
    }
    val lineCount by produceState<Int?>(
        initialValue = initialLineCount,
        key1 = lineCountKey,
        key2 = inReadOnlyPreview
    ) {
        if (inReadOnlyPreview) {
            value = withContext(Dispatchers.Default) { countLines(initialContent) }
        } else {
            if (value != null && content !== initialContent) {
                delay(LINE_COUNT_DEBOUNCE_MS)
            }
            value = withContext(Dispatchers.Default) { countLines(content) }
        }
    }
    val previewLines by produceState<List<String>>(
        initialValue = emptyList(),
        key1 = initialContent,
        key2 = inReadOnlyPreview
    ) {
        value = if (!inReadOnlyPreview) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                val lines = initialContent.lineSequence().take(PREVIEW_MAX_LINES + 1).toList()
                if (lines.size > PREVIEW_MAX_LINES) {
                    lines.take(PREVIEW_MAX_LINES) + "...（文件过大，预览已截断至前 $PREVIEW_MAX_LINES 行）"
                } else {
                    lines
                }
            }
        }
    }

    val dialogTitle = if (inReadOnlyPreview) "查看文件（只读预览）" else "编辑文件"
    val lineCountText = lineCount?.let { "$it 行" } ?: "计算行数中..."
    FullScreenEditorDialog(
        title = dialogTitle,
        subtitle = "$profileName ($lineCountText · ${content.length / 1024} KB)",
        paneTitle = dialogTitle,
        dismissEnabled = !isSaving,
        onDismiss = onDismiss
    ) {
                Spacer(modifier = Modifier.height(12.dp))

                if (inReadOnlyPreview) {
                    WarningBanner(
                        message = "配置超过 250KB，直接全文编辑容易卡顿，建议优先使用「编辑节点 / 编辑规则」。",
                        actionLabel = "仍要编辑",
                        onActionClick = { forceEditLargeFile = true }
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(10.dp)
                            )
                            .padding(10.dp)
                    ) {
                        itemsIndexed(previewLines) { idx, line ->
                            Text(
                                text = "${idx + 1} | $line",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            )
                        }
                    }

                    if (!activeSaveError.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        LiveStatusText(
                            text = activeSaveError,
                            mode = LiveRegionMode.Assertive,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp
                        )
                    }
                } else {
                    // Text Editor
                    ValidatedTextField(
                        value = content,
                        onValueChange = {
                            content = it
                            dismissedSaveError = true
                        },
                        label = "YAML 配置内容",
                        placeholder = "YAML 配置文件内容...",
                        errorMessage = activeSaveError,
                        singleLine = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        textStyle = LocalTextStyle.current.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Footer Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isSaving,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.padding(end = if (inReadOnlyPreview) 0.dp else 12.dp)
                    ) {
                        Text(if (inReadOnlyPreview) "关闭" else "取消")
                    }

                    if (!inReadOnlyPreview) {
                        Button(
                            onClick = { onSave(content) },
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
                                Text("保存")
                            }
                        }
                    }
                }
    }
}
