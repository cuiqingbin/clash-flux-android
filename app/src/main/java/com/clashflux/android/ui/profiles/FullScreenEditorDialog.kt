package com.clashflux.android.ui.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.AccessibleDialogSurface
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveDialogActionBar
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val LARGE_PASTE_PREVIEW_THRESHOLD_CHARS = 32_768
internal const val LARGE_PASTE_PREVIEW_MAX_CHARS = 320
internal const val LARGE_PASTE_PREVIEW_MAX_LINES = 6
private const val DRAFT_KEY_INLINE_URL_MAX_CHARS = 256

internal fun isInsecureHttpSubscriptionUrl(url: String): Boolean = url.trimStart().startsWith("http://", ignoreCase = true)

internal fun isLargePasteInput(
    text: String,
    thresholdChars: Int = LARGE_PASTE_PREVIEW_THRESHOLD_CHARS,
): Boolean = text.length > thresholdChars

internal fun sanitizeBundleSavedText(
    text: String,
    maxSavedChars: Int = LARGE_PASTE_PREVIEW_THRESHOLD_CHARS,
): String = if (text.length <= maxSavedChars) text else ""

internal fun sanitizeBundleSavedTextOrNull(
    text: String,
    maxSavedChars: Int = LARGE_PASTE_PREVIEW_THRESHOLD_CHARS,
): String? = if (text.length <= maxSavedChars) text else null

internal fun buildProfileDraftKey(
    profileId: String,
    initialName: String,
    initialUrl: String,
): String {
    if (profileId.isNotBlank()) return profileId
    return if (initialUrl.length <= DRAFT_KEY_INLINE_URL_MAX_CHARS) {
        "$initialName\u0000$initialUrl"
    } else {
        "$initialName\u0000len=${initialUrl.length}\u0000hash=${initialUrl.hashCode()}"
    }
}

internal data class LargePastePreviewSummary(
    val previewText: String,
    val totalChars: Int,
    val lineCount: Int?,
    val isTruncated: Boolean,
)

internal fun buildLargePastePreviewSnippet(
    text: String,
    maxChars: Int = LARGE_PASTE_PREVIEW_MAX_CHARS,
    maxLines: Int = LARGE_PASTE_PREVIEW_MAX_LINES,
): Pair<String, Boolean> {
    if (text.isEmpty() || maxChars <= 0 || maxLines <= 0) return "" to text.isNotEmpty()
    val sb = StringBuilder(minOf(text.length, maxChars))
    var linesSeen = 1
    var index = 0
    while (index < text.length && sb.length < maxChars) {
        val ch = text[index]
        if (ch == '\r') {
            index++
            continue
        }
        if (ch == '\n') {
            if (linesSeen >= maxLines) {
                return sb.toString() to true
            }
            linesSeen++
        }
        sb.append(ch)
        index++
    }
    val truncated = index < text.length
    return sb.toString() to truncated
}

internal fun buildLargePastePreviewSummary(
    text: String,
    maxChars: Int = LARGE_PASTE_PREVIEW_MAX_CHARS,
    maxLines: Int = LARGE_PASTE_PREVIEW_MAX_LINES,
): LargePastePreviewSummary {
    val (snippet, truncated) = buildLargePastePreviewSnippet(text, maxChars = maxChars, maxLines = maxLines)
    return LargePastePreviewSummary(
        previewText = snippet,
        totalChars = text.length,
        lineCount = countLines(text),
        isTruncated = truncated,
    )
}

internal suspend fun sanitizeAddProfileClipboardInput(
    rawClipboard: String,
    currentName: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Pair<String, String?> =
    withContext(dispatcher) {
        val cleanClip = ClashConfigEditor.sanitizeYaml(rawClipboard).trim()
        if (cleanClip.isEmpty()) {
            "" to null
        } else {
            val derivedName =
                if (currentName.isBlank()) {
                    ProfileRepository.deriveNameFromInput(cleanClip)
                } else {
                    null
                }
            cleanClip to derivedName
        }
    }

internal suspend fun sanitizeAddProfileSubmitInput(
    rawName: String,
    rawUrl: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Pair<String, String>? =
    withContext(dispatcher) {
        val cleanUrl = ClashConfigEditor.sanitizeYaml(rawUrl).trim()
        if (cleanUrl.isBlank()) {
            null
        } else {
            val finalName =
                rawName
                    .filter { it >= ' ' }
                    .trim()
                    .ifBlank { ProfileRepository.deriveNameFromInput(cleanUrl) }
            finalName to cleanUrl
        }
    }

internal suspend fun sanitizeEditProfileClipboardInput(
    rawClipboard: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): String =
    withContext(dispatcher) {
        sanitizeAdvancedEditorText(rawClipboard).trim()
    }

internal suspend fun sanitizeEditProfileSaveInput(
    rawName: String,
    rawUrl: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Pair<String, String> =
    withContext(dispatcher) {
        val cleanName = rawName.trim().ifEmpty { "配置订阅" }
        val cleanUrl = rawUrl.trim()
        cleanName to cleanUrl
    }

@Composable
internal fun LargePastePreviewCard(
    text: String,
    label: String,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    required: Boolean = false,
    errorMessage: String? = null,
    enabled: Boolean = true,
) {
    val hasError = !errorMessage.isNullOrBlank()
    val displayLabel = if (required) "$label *" else label
    val initialSummary =
        remember(text) {
            val (snippet, truncated) = buildLargePastePreviewSnippet(text)
            LargePastePreviewSummary(
                previewText = snippet,
                totalChars = text.length,
                lineCount = null,
                isTruncated = truncated,
            )
        }
    val summary by produceState(initialValue = initialSummary, key1 = text) {
        val lines = withContext(Dispatchers.Default) { countLines(text) }
        value = initialSummary.copy(lineCount = lines)
    }
    val borderColor =
        if (hasError) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }
    val lineCountText = summary.lineCount?.let { "$it 行" } ?: "统计中..."

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics {
                    if (hasError) {
                        error(errorMessage.orEmpty())
                    }
                },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .border(1.dp, borderColor, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "已加载大文本只读摘要（${summary.totalChars} 字符 · $lineCountText）",
                        fontSize = 11.sp,
                        color = ClashFluxTheme.colors.mutedText,
                    )
                }
                IconButton(onClick = onClear, enabled = enabled) {
                    Icon(
                        painter = painterResource(R.drawable.ic_clear),
                        contentDescription = stringResource(R.string.cd_clear_input),
                    )
                }
            }

            Text(
                text = if (summary.isTruncated) "${summary.previewText}..." else summary.previewText,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                maxLines = LARGE_PASTE_PREVIEW_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
            )

            Text(
                text = "内容较大，已切换为只读摘要以防卡顿；直接确认仍会提交完整内容，清除后可恢复编辑。",
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = ClashFluxTheme.colors.mutedText,
            )
        }

        if (hasError) {
            LiveStatusText(
                text = errorMessage.orEmpty(),
                mode = LiveRegionMode.Assertive,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun FullScreenEditorDialog(
    title: String,
    subtitle: String,
    paneTitle: String = title,
    widthFraction: Float = 0.96f,
    dismissEnabled: Boolean = true,
    onDismiss: () -> Unit,
    saveError: String? = null,
    dismissLabel: String = "取消",
    saveLabel: String = "保存",
    isSaving: Boolean = false,
    saveEnabled: Boolean = dismissEnabled,
    onSave: (() -> Unit)? = null,
    headerAction: @Composable () -> Unit = {
        IconButton(onClick = onDismiss, enabled = dismissEnabled) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.cd_close_dialog),
            )
        }
    },
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                dismissOnBackPress = dismissEnabled,
                dismissOnClickOutside = dismissEnabled,
            ),
    ) {
        AccessibleDialogSurface(
            paneTitle = paneTitle,
            modifier =
                Modifier
                    .imePadding()
                    .fillMaxWidth(widthFraction)
                    .fillMaxHeight(0.92f),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(20.dp),
            ) {
                AccessibleDialogHeader(
                    title = title,
                    subtitle = subtitle,
                    trailingAction = headerAction,
                )
                content()

                if (!saveError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LiveStatusText(
                        text = saveError,
                        mode = LiveRegionMode.Assertive,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                ResponsiveDialogActionBar {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = dismissEnabled,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(dismissLabel)
                    }

                    if (onSave != null) {
                        Button(
                            onClick = onSave,
                            enabled = saveEnabled,
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            if (isSaving) {
                                LiveProgressIndicator(
                                    stateDescriptionText = stringResource(R.string.cd_loading_save_profile),
                                    modifier = Modifier.size(16.dp),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("保存中...")
                            } else {
                                Text(saveLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}
