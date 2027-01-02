package com.clashflux.android.ui.profiles

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.WarningBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val LARGE_FILE_PREVIEW_THRESHOLD_CHARS = 250_000
internal const val PREVIEW_MAX_LINES = 2_000
private const val LINE_COUNT_DEBOUNCE_MS = 150L

internal fun isLargeTextForEditor(
    text: String,
    thresholdChars: Int = LARGE_FILE_PREVIEW_THRESHOLD_CHARS,
): Boolean = text.length > thresholdChars

internal fun buildLargeTextPreviewLines(
    text: String,
    maxLines: Int = PREVIEW_MAX_LINES,
    truncationNotice: String = "...（文件过大，预览已截断至前 $maxLines 行）",
): List<String> {
    if (text.isEmpty() || maxLines <= 0) return emptyList()
    val lines = text.lineSequence().take(maxLines + 1).toList()
    return if (lines.size > maxLines) {
        lines.take(maxLines) + truncationNotice
    } else {
        lines
    }
}

@Composable
internal fun LargeTextReadOnlyPreviewList(
    previewLines: List<String>,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier =
            modifier
                .clip(RoundedCornerShape(10.dp))
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant,
                    RoundedCornerShape(10.dp),
                ).padding(10.dp),
    ) {
        itemsIndexed(previewLines) { idx, line ->
            Text(
                text = "${idx + 1} | $line",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
            )
        }
    }
}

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
    onSave: (String) -> Unit,
) {
    var localDraft by remember(initialContent) {
        mutableStateOf(
            ProfileEditorDraft.FileDraft(
                loadKey = "standalone-file",
                profileId = "",
                initialContent = initialContent,
                content = initialContent,
                forceEditLargeFile = false,
                saveError = saveError,
            ),
        )
    }
    var dismissedExternalError by remember(initialContent, saveError) { mutableStateOf(false) }
    val effectiveSaveError = saveError?.takeIf { !dismissedExternalError }

    EditProfileFileDialogContent(
        profileName = profileName,
        draft = localDraft.copy(saveError = effectiveSaveError),
        onUpdateDraft = { transform ->
            val updated = transform(localDraft)
            if (updated.content != localDraft.content) {
                dismissedExternalError = true
            }
            localDraft = updated
        },
        isSaving = isSaving,
        onDismiss = onDismiss,
        onSave = onSave,
    )
}

@Composable
internal fun EditProfileFileDialogContent(
    profileName: String,
    draft: ProfileEditorDraft.FileDraft,
    onUpdateDraft: ((ProfileEditorDraft.FileDraft) -> ProfileEditorDraft.FileDraft) -> Unit,
    isSaving: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val initialContent = draft.initialContent
    val content = draft.content
    val forceEditLargeFile = draft.forceEditLargeFile
    val activeSaveError = draft.saveError
    val isLargeInitialContent =
        remember(initialContent) {
            isLargeTextForEditor(initialContent)
        }
    val inReadOnlyPreview = isLargeInitialContent && !forceEditLargeFile
    val lineCountKey = if (inReadOnlyPreview) initialContent else content
    val initialLineCount =
        remember(initialContent) {
            if (!isLargeTextForEditor(initialContent)) countLines(initialContent) else null
        }
    val lineCount by produceState<Int?>(
        initialValue = initialLineCount,
        key1 = lineCountKey,
        key2 = inReadOnlyPreview,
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
        key2 = inReadOnlyPreview,
    ) {
        value =
            if (!inReadOnlyPreview) {
                emptyList()
            } else {
                withContext(Dispatchers.Default) {
                    buildLargeTextPreviewLines(
                        text = initialContent,
                        maxLines = PREVIEW_MAX_LINES,
                        truncationNotice = "...（文件过大，预览已截断至前 $PREVIEW_MAX_LINES 行）",
                    )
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
        onDismiss = onDismiss,
        saveError = activeSaveError.takeIf { inReadOnlyPreview },
        dismissLabel = if (inReadOnlyPreview) "关闭" else "取消",
        isSaving = isSaving,
        saveEnabled = !isSaving,
        onSave =
            if (inReadOnlyPreview) {
                null
            } else {
                { onSave(content) }
            },
    ) {
        Spacer(modifier = Modifier.height(12.dp))

        if (inReadOnlyPreview) {
            WarningBanner(
                message = "配置超过 250KB，直接全文编辑容易卡顿，建议优先使用「编辑节点 / 编辑规则」。",
                actionLabel = "仍要编辑",
                onActionClick = { onUpdateDraft { it.copy(forceEditLargeFile = true) } },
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
            // 文本编辑区域
            ValidatedTextField(
                value = content,
                onValueChange = { updated ->
                    onUpdateDraft { it.copy(content = updated, saveError = null) }
                },
                label = "YAML 配置内容",
                placeholder = "YAML 配置文件内容...",
                errorMessage = activeSaveError,
                singleLine = false,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                textStyle =
                    LocalTextStyle.current.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    ),
            )
        }
    }
}
