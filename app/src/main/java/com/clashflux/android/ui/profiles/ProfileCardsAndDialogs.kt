package com.clashflux.android.ui.profiles

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.model.Profile
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.ResponsiveKeyValueRow
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.accessibleCardClickAndLongPress
import com.clashflux.android.ui.components.readClipboardText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val PROFILE_CARDS_TAG = "ProfileCardsAndDialogs"

private val PROFILE_UPDATED_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

private val PROFILE_EXPIRE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

internal fun dispatchOpenDocumentLaunch(
    launchOpenDocument: () -> Unit,
    onLaunchFailed: (RuntimeException) -> Unit,
): Boolean =
    try {
        launchOpenDocument()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: ActivityNotFoundException) {
        onLaunchFailed(e)
        false
    } catch (e: RuntimeException) {
        onLaunchFailed(e)
        false
    }

internal fun formatProfileUpdatedAt(
    epochMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String = Instant.ofEpochMilli(epochMillis).atZone(zoneId).format(PROFILE_UPDATED_FORMATTER)

internal fun formatProfileExpireDate(
    epochMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String = Instant.ofEpochMilli(epochMillis).atZone(zoneId).format(PROFILE_EXPIRE_FORMATTER)

@Composable
internal fun ProfileCardItem(
    profile: Profile,
    isUpdating: Boolean = false,
    onSelect: () -> Unit,
    onUpdate: () -> Unit,
    onDelete: () -> Unit,
    onShowMenu: () -> Unit,
    availableWidth: Dp? = null,
) {
    val extendedColors = ClashFluxTheme.colors
    val borderColor =
        if (profile.isSelected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }
    val selectProfileLabel = stringResource(R.string.cd_profile_select, profile.name)
    val moreOptionsDesc = stringResource(R.string.cd_profile_more_options, profile.name)

    VergeCard(
        modifier =
            Modifier
                .fillMaxWidth()
                .accessibleCardClickAndLongPress(
                    onClickLabel = selectProfileLabel,
                    onLongClickLabel = moreOptionsDesc,
                    role = Role.RadioButton,
                    selected = profile.isSelected,
                    stateDescription = if (profile.isSelected) "已选中" else "未选中",
                    onClick = onSelect,
                    onLongClick = onShowMenu,
                ),
        borderColor = borderColor,
    ) {
        ResponsiveHeaderRow(
            modifier = Modifier.fillMaxWidth(),
            stackThreshold = 340.dp,
            availableWidth = availableWidth,
            leading = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (profile.isSelected) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = extendedColors.success,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    Column {
                        Text(
                            text = profile.name,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val dateStr = formatProfileUpdatedAt(profile.updatedAt)
                        val expireText =
                            if (profile.expireTimestamp > 0L) {
                                val expStr = formatProfileExpireDate(profile.expireTimestamp)
                                "  ·  到期: $expStr"
                            } else {
                                ""
                            }
                        Text(
                            text = "更新时间: $dateStr$expireText",
                            fontSize = 11.sp,
                            color = ClashFluxTheme.colors.mutedText,
                        )
                    }
                }
            },
            trailing = {
                IconButton(onClick = onUpdate, enabled = !isUpdating) {
                    if (isUpdating) {
                        LiveProgressIndicator(
                            stateDescriptionText = stringResource(R.string.cd_profile_update, profile.name),
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_refresh),
                            contentDescription = stringResource(R.string.cd_profile_update, profile.name),
                            tint = extendedColors.mutedIcon,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                IconButton(onClick = onShowMenu) {
                    Icon(
                        painter = painterResource(R.drawable.ic_more_vert),
                        contentDescription = moreOptionsDesc,
                        tint = extendedColors.mutedIcon,
                        modifier = Modifier.size(20.dp),
                    )
                }

                IconButton(onClick = onDelete, enabled = !isUpdating) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete_outline),
                        contentDescription = stringResource(R.string.cd_profile_delete, profile.name),
                        tint = extendedColors.mutedIcon,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )

        if (profile.totalBytes > 0) {
            val isHighUsage = profile.progress > 0.85f
            val usagePercent = (profile.progress * 100f).toInt().coerceIn(0, 100)
            val quotaDescription =
                if (isHighUsage) {
                    stringResource(R.string.cd_profile_quota_high, usagePercent)
                } else {
                    stringResource(R.string.cd_profile_quota_normal, usagePercent)
                }
            Spacer(modifier = Modifier.height(12.dp))
            Column {
                ResponsiveKeyValueRow(
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "已用: ${TrafficStats.formatBytes(profile.usedBytes)}",
                                fontSize = 12.sp,
                                color = extendedColors.mutedText,
                            )
                            if (isHighUsage) {
                                Row(
                                    modifier =
                                        Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(extendedColors.danger.copy(alpha = 0.14f))
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_warning_amber),
                                        contentDescription = null,
                                        tint = extendedColors.danger,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.label_high_usage),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = extendedColors.danger,
                                    )
                                }
                            }
                        }
                    },
                    value = {
                        Text(
                            text = "总量: ${TrafficStats.formatBytes(profile.totalBytes)}",
                            fontSize = 12.sp,
                            color = ClashFluxTheme.colors.mutedText,
                        )
                    },
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { profile.progress },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .semantics { contentDescription = quotaDescription },
                    color = if (isHighUsage) extendedColors.danger else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (!profile.isSelected) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "使用此配置",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun AddProfileDialog(
    isAdding: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: suspend (name: String, url: String) -> Result<Unit>,
    onImportLocalFile: suspend (name: String, yamlText: String) -> Result<Unit>,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    // 仅将不超过阈值的常规输入写入 Bundle，大文本只保存在内存状态中以避免 TransactionTooLargeException
    var savedUrl by rememberSaveable { mutableStateOf("") }
    var url by remember { mutableStateOf(savedUrl) }
    val updateUrl: (String) -> Unit = { next ->
        url = next
        savedUrl = sanitizeBundleSavedText(next)
    }
    var dialogError by rememberSaveable { mutableStateOf<String?>(null) }
    var isReadingLocalFile by remember { mutableStateOf(false) }
    var isProcessingInput by remember { mutableStateOf(false) }
    val isBusy = isAdding || isReadingLocalFile || isProcessingInput
    val isInsecureHttpUrl = isInsecureHttpSubscriptionUrl(url)
    val inLargePastePreview = isLargePasteInput(url)

    val filePickerLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri == null || isBusy) return@rememberLauncherForActivityResult
            isReadingLocalFile = true
            scope.launch {
                try {
                    dialogError = null
                    readPickedConfigFile(context, uri)
                        .onSuccess { (fileName, yamlText) ->
                            val resolvedName = name.filter { it >= ' ' }.trim().ifBlank { fileName }
                            val res = onImportLocalFile(resolvedName, yamlText)
                            if (res.isFailure) {
                                dialogError = res.exceptionOrNull()?.message ?: "本地配置导入失败"
                            }
                        }.onFailure { err ->
                            dialogError = err.message ?: "读取本地配置文件失败"
                        }
                } finally {
                    isReadingLocalFile = false
                }
            }
        }

    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        modifier = Modifier.imePadding(),
        properties =
            DialogProperties(
                decorFitsSystemWindows = false,
                dismissOnBackPress = !isBusy,
                dismissOnClickOutside = !isBusy,
            ),
        title = { Text(text = "添加订阅配置", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RequiredFieldLegend()

                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        dialogError = null
                    },
                    enabled = !isBusy,
                    label = { Text("配置名称 (可选)") },
                    placeholder = { Text("留空将自动根据链接或文件名命名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                val urlError =
                    if (isInsecureHttpUrl) {
                        "不支持明文 HTTP 订阅，请使用 HTTPS 链接以保障配置传输安全"
                    } else {
                        dialogError
                    }

                if (inLargePastePreview) {
                    LargePastePreviewCard(
                        text = url,
                        label = "订阅 URL / 节点链接 / Base64",
                        required = true,
                        errorMessage = urlError,
                        enabled = !isBusy,
                        onClear = {
                            updateUrl("")
                            dialogError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    ValidatedTextField(
                        value = url,
                        onValueChange = {
                            updateUrl(it)
                            dialogError = null
                        },
                        label = "订阅 URL / 节点链接 / Base64",
                        required = true,
                        placeholder = "支持 HTTPS、vless://、vmess:// 等",
                        errorMessage = urlError,
                        enabled = !isBusy,
                        singleLine = false,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            if (url.isNotEmpty() && !isBusy) {
                                IconButton(onClick = {
                                    updateUrl("")
                                    dialogError = null
                                }) {
                                    Icon(
                                        painterResource(R.drawable.ic_clear),
                                        contentDescription = stringResource(R.string.cd_clear_input),
                                    )
                                }
                            }
                        },
                    )
                }

                AdaptiveTwoColumnRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 8.dp,
                    first = { buttonModifier ->
                        OutlinedButton(
                            onClick = {
                                if (isBusy) return@OutlinedButton
                                val rawClip = readClipboardText(context)
                                if (rawClip.isBlank()) return@OutlinedButton
                                val currentName = name
                                isProcessingInput = true
                                scope.launch {
                                    try {
                                        val (cleanClip, derivedName) =
                                            sanitizeAddProfileClipboardInput(
                                                rawClipboard = rawClip,
                                                currentName = currentName,
                                            )
                                        if (cleanClip.isNotEmpty()) {
                                            updateUrl(cleanClip)
                                            dialogError = null
                                            if (name.isBlank() && !derivedName.isNullOrBlank()) {
                                                name = derivedName
                                            }
                                        }
                                    } finally {
                                        isProcessingInput = false
                                    }
                                }
                            },
                            enabled = !isBusy,
                            modifier = buttonModifier,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_content_paste),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("剪贴板", fontSize = 12.sp)
                        }
                    },
                    second = { buttonModifier ->
                        OutlinedButton(
                            onClick = {
                                dispatchOpenDocumentLaunch(
                                    launchOpenDocument = { filePickerLauncher.launch(arrayOf("*/*")) },
                                    onLaunchFailed = { error ->
                                        runCatching { Log.e(PROFILE_CARDS_TAG, "启动本地配置文件选择器失败", error) }
                                        dialogError = DOCUMENT_PICKER_UNAVAILABLE_MESSAGE
                                    },
                                )
                            },
                            enabled = !isBusy,
                            modifier = buttonModifier,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_description),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("本地 YAML", fontSize = 12.sp)
                        }
                    },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isBusy) return@Button
                    val rawName = name
                    val rawUrl = url
                    isProcessingInput = true
                    dialogError = null
                    scope.launch {
                        try {
                            val prepared =
                                sanitizeAddProfileSubmitInput(
                                    rawName = rawName,
                                    rawUrl = rawUrl,
                                ) ?: return@launch
                            val (finalName, cleanUrl) = prepared
                            val res = onConfirm(finalName, cleanUrl)
                            if (res.isFailure) {
                                dialogError = res.exceptionOrNull()?.message ?: "导入失败，请检查链接或网络"
                            }
                        } finally {
                            isProcessingInput = false
                        }
                    }
                },
                enabled = url.isNotBlank() && !isInsecureHttpUrl && !isBusy,
            ) {
                if (isBusy) {
                    LiveProgressIndicator(
                        stateDescriptionText = stringResource(R.string.cd_loading_add_profile),
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("导入中...")
                } else {
                    Text("添加并导入")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text("取消")
            }
        },
    )
}

internal suspend fun <T> runProfileFileIo(block: () -> T): Result<T> =
    withContext(Dispatchers.IO) {
        runSuspendCatching(block)
    }

internal suspend fun writeExportedYaml(
    context: Context,
    uri: Uri,
    content: String,
): Result<Unit> =
    runProfileFileIo {
        context.contentResolver.openOutputStream(uri)?.use { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("无法写入目标文件")
    }

private suspend fun readPickedConfigFile(
    context: Context,
    uri: Uri,
): Result<Pair<String, String>> =
    runProfileFileIo {
        var displayName = "本地导入配置"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { raw ->
                        displayName = raw.substringBeforeLast('.').ifBlank { raw }
                    }
                }
            }
        }
        val text =
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ProfileRepository.readBoundedUtf8Stream(
                    stream = stream,
                    maxBytes = ProfileRepository.MAX_SUBSCRIPTION_BYTES,
                    errorLabel = "配置文件",
                )
            } ?: throw IllegalStateException("无法打开所选文件")
        displayName to text
    }

internal suspend fun <T> loadProfileEditorData(loadData: suspend () -> T): Result<T> = runSuspendCatching { loadData() }

internal suspend fun <R> saveProfileEditorData(
    onSave: suspend (R) -> Boolean,
    updatedData: R,
    onFinally: () -> Unit,
): Boolean =
    try {
        runSuspendCatching { onSave(updatedData) }.getOrDefault(false)
    } finally {
        onFinally()
    }

@Composable
internal fun <T, D : ProfileEditorDraft, R> ProfileAsyncEditorHost(
    loadKey: String,
    draftStore: ProfileEditorDraftStore,
    draftClass: Class<D>,
    loadData: suspend () -> T,
    createDraft: (T) -> D,
    onDismiss: () -> Unit,
    onSave: suspend (R) -> Boolean,
    successMessage: String,
    failureMessage: String,
    loadingMessage: String = "正在加载配置...",
    content: @Composable (
        draft: D,
        onUpdateDraft: ((D) -> D) -> Unit,
        isSaving: Boolean,
        saveError: String?,
        onDismiss: () -> Unit,
        onSave: (R) -> Unit,
    ) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loadedDraft by remember(loadKey, draftStore) {
        mutableStateOf(draftStore.get(loadKey, draftClass))
    }
    var loadError by remember(loadKey, draftStore) { mutableStateOf<String?>(null) }
    var isSaving by remember(loadKey, draftStore) { mutableStateOf(false) }

    val handleDismissWithCleanup: () -> Unit = {
        draftStore.clear(loadKey)
        onDismiss()
    }

    LaunchedEffect(loadKey, draftStore) {
        val existingDraft = draftStore.get(loadKey, draftClass)
        if (existingDraft != null) {
            loadedDraft = existingDraft
            loadError = null
            return@LaunchedEffect
        }
        loadedDraft = null
        loadError = null
        resolveOrLoadProfileEditorDraft(
            draftStore = draftStore,
            loadKey = loadKey,
            draftClass = draftClass,
            loadData = loadData,
            createDraft = createDraft,
        ).onSuccess { createdDraft ->
            loadedDraft = createdDraft
        }.onFailure { err ->
            loadError = err.message ?: "配置加载失败"
        }
    }

    val currentDraft = loadedDraft
    if (currentDraft == null) {
        AlertDialog(
            onDismissRequest = handleDismissWithCleanup,
            title = { Text(if (loadError != null) "加载失败" else "请稍候") },
            text = {
                if (loadError != null) {
                    LiveStatusText(
                        text = loadError.orEmpty(),
                        mode = LiveRegionMode.Assertive,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 13.sp,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LiveProgressIndicator(
                            stateDescriptionText = loadingMessage,
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(loadingMessage, fontSize = 14.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = handleDismissWithCleanup) {
                    Text(if (loadError != null) "关闭" else "取消")
                }
            },
        )
        return
    }

    val onUpdateDraft: ((D) -> D) -> Unit = { transform ->
        val updated =
            draftStore.update(loadKey, draftClass, transform)
                ?: loadedDraft?.let { latest ->
                    transform(latest).also(draftStore::put)
                }
        if (updated != null) {
            loadedDraft = updated
        }
    }

    content(
        currentDraft,
        onUpdateDraft,
        isSaving,
        currentDraft.saveError,
        { if (!isSaving) handleDismissWithCleanup() },
    ) { updatedData ->
        if (isSaving) return@content
        isSaving = true
        val clearedErrorDraft = draftStore.updateSaveError(loadKey, null)
        if (clearedErrorDraft != null && draftClass.isInstance(clearedErrorDraft)) {
            loadedDraft = draftClass.cast(clearedErrorDraft)
        }
        scope.launch {
            val ok =
                saveProfileEditorData(
                    onSave = onSave,
                    updatedData = updatedData,
                    onFinally = { isSaving = false },
                )
            Toast
                .makeText(
                    context,
                    if (ok) successMessage else failureMessage,
                    Toast.LENGTH_SHORT,
                ).show()
            if (ok) {
                handleDismissWithCleanup()
            } else {
                val failedMessage = "$failureMessage，请检查配置内容或重试（当前修改已保留）"
                val failedDraft = draftStore.updateSaveError(loadKey, failedMessage)
                if (failedDraft != null && draftClass.isInstance(failedDraft)) {
                    loadedDraft = draftClass.cast(failedDraft)
                }
            }
        }
    }
}
