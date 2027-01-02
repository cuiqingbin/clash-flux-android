package com.clashflux.android.ui.profiles

import android.content.ActivityNotFoundException
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.R
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.Profile
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LiveProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val PROFILES_SCREEN_TAG = "ProfilesScreen"
internal const val DOCUMENT_PICKER_UNAVAILABLE_MESSAGE = "当前设备缺少可用的系统文件选择器"
private val PROFILES_LIST_HORIZONTAL_PADDING = 32.dp
private val PROFILE_CARD_INNER_HORIZONTAL_PADDING = 32.dp

internal fun computeProfilesHeaderAvailableWidth(containerWidth: Dp): Dp = (containerWidth - PROFILES_LIST_HORIZONTAL_PADDING).coerceAtLeast(0.dp)

internal fun computeProfileCardHeaderAvailableWidth(containerWidth: Dp): Dp = (containerWidth - PROFILES_LIST_HORIZONTAL_PADDING - PROFILE_CARD_INNER_HORIZONTAL_PADDING).coerceAtLeast(0.dp)

internal fun dispatchExportProfileLaunch(
    profileId: String,
    suggestedFileName: String,
    setPendingExportProfileId: (String?) -> Unit,
    onBeforeLaunch: () -> Unit,
    launchCreateDocument: (String) -> Unit,
    onLaunchFailed: (RuntimeException) -> Unit,
): Boolean {
    setPendingExportProfileId(profileId)
    onBeforeLaunch()
    return try {
        launchCreateDocument(suggestedFileName)
        true
    } catch (e: CancellationException) {
        setPendingExportProfileId(null)
        throw e
    } catch (e: ActivityNotFoundException) {
        setPendingExportProfileId(null)
        onLaunchFailed(e)
        false
    } catch (e: RuntimeException) {
        setPendingExportProfileId(null)
        onLaunchFailed(e)
        false
    }
}

@Composable
fun ProfilesScreen(
    profiles: List<Profile>,
    onSelectProfile: (String) -> Unit,
    onUpdateProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onAddProfile: suspend (name: String, url: String) -> Result<Unit>,
    modifier: Modifier = Modifier,
    onImportLocalProfile: suspend (name: String, yamlText: String) -> Result<Unit> = { _, _ -> Result.success(Unit) },
    onUpdateAllProfiles: () -> Unit = {},
    busyProfileIds: Set<String> = emptySet(),
    isAddingProfile: Boolean = false,
    onEditProfileInfo: (profileId: String, name: String, url: String) -> Unit = { _, _, _ -> },
    loadProfileYaml: suspend (profileId: String) -> String = { "" },
    onSaveProfileYaml: suspend (profileId: String, content: String) -> Boolean = { _, _ -> false },
    hasProfileBackup: suspend (profileId: String) -> Boolean = { false },
    onRestoreProfileBackup: suspend (profileId: String) -> Boolean = { false },
    loadProfileRulesData: suspend (profileId: String) -> Pair<List<ClashRule>, List<String>> = {
        emptyList<ClashRule>() to emptyList()
    },
    onSaveProfileRules: suspend (profileId: String, rules: List<ClashRule>) -> Boolean = { _, _ -> false },
    loadProfileProxies: suspend (profileId: String) -> List<Map<String, Any>> = { emptyList() },
    onSaveProfileProxies: suspend (profileId: String, proxies: List<Map<String, Any>>) -> Boolean = { _, _ -> false },
    draftStore: ProfileEditorDraftStore = rememberProfileEditorDraftStore(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var activeDialog by rememberSaveable(stateSaver = ProfileDialogStateSaver) {
        mutableStateOf<ProfileDialogState?>(null)
    }
    var pendingExportProfileId by rememberSaveable { mutableStateOf<String?>(null) }

    val activeDialogProfile =
        remember(profiles, activeDialog) {
            profiles.findById(activeDialog?.profileId)
        }

    val exportLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("application/x-yaml"),
        ) { targetUri ->
            val exportId = pendingExportProfileId
            pendingExportProfileId = null
            if (targetUri == null || exportId == null) return@rememberLauncherForActivityResult
            val exportingName = profiles.find { it.id == exportId }?.name ?: "配置"
            scope.launch {
                val yamlResult = runSuspendCatching { loadProfileYaml(exportId) }
                val yaml =
                    yamlResult.getOrElse { err ->
                        Toast
                            .makeText(
                                context,
                                err.message ?: "读取配置失败，无法导出",
                                Toast.LENGTH_SHORT,
                            ).show()
                        return@launch
                    }
                if (yaml.isBlank()) {
                    Toast.makeText(context, "配置内容为空，无法导出", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val writeResult = writeExportedYaml(context, targetUri, yaml)
                Toast
                    .makeText(
                        context,
                        writeResult.fold(
                            onSuccess = { "已导出「$exportingName」" },
                            onFailure = { it.message ?: "导出失败" },
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
            }
        }

    val hasRemoteProfiles =
        remember(profiles) {
            profiles.any {
                val u = it.url.trim()
                u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)
            }
        }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val headerAvailableWidth = computeProfilesHeaderAvailableWidth(maxWidth)
        val cardHeaderAvailableWidth = computeProfileCardHeaderAvailableWidth(maxWidth)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                ProfilesScreenHeader(
                    hasRemoteProfiles = hasRemoteProfiles,
                    isUpdateAllEnabled = busyProfileIds.isEmpty(),
                    onUpdateAllProfiles = onUpdateAllProfiles,
                    availableWidth = headerAvailableWidth,
                )
            }

            if (profiles.isEmpty()) {
                item {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无配置，请点击右下角按钮添加订阅",
                            color = ClashFluxTheme.colors.mutedText,
                            fontSize = 14.sp,
                        )
                    }
                }
            } else {
                items(profiles, key = { it.id }) { profile ->
                    ProfileCardItem(
                        profile = profile,
                        isUpdating = profile.id in busyProfileIds,
                        onSelect = { onSelectProfile(profile.id) },
                        onUpdate = { onUpdateProfile(profile.id) },
                        onDelete = { activeDialog = ProfileDialogState.DeleteConfirm(profile.id) },
                        onShowMenu = { activeDialog = ProfileDialogState.ActionMenu(profile.id) },
                        availableWidth = cardHeaderAvailableWidth,
                    )
                }
            }
        }

        FloatingActionButton(
            onClick = { if (!isAddingProfile) showAddDialog = true },
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(24.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) {
            if (isAddingProfile) {
                LiveProgressIndicator(
                    stateDescriptionText = stringResource(R.string.cd_loading_add_profile),
                    modifier = Modifier.size(22.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_add),
                    contentDescription = stringResource(R.string.cd_add_profile),
                )
            }
        }

        if (showAddDialog) {
            AddProfileDialog(
                isAdding = isAddingProfile,
                onDismiss = {
                    if (!isAddingProfile) {
                        showAddDialog = false
                    }
                },
                onConfirm = { name, url ->
                    val res = onAddProfile(name, url)
                    if (res.isSuccess) {
                        showAddDialog = false
                    }
                    res
                },
                onImportLocalFile = { name, yamlText ->
                    val res = onImportLocalProfile(name, yamlText)
                    if (res.isSuccess) {
                        showAddDialog = false
                    }
                    res
                },
            )
        }

        val currentDialog = activeDialog
        val targetProfile = activeDialogProfile
        if (currentDialog != null && targetProfile != null) {
            when (currentDialog) {
                is ProfileDialogState.RestoreConfirm -> {
                    ProfileRestoreBackupDialog(
                        profile = targetProfile,
                        onDismiss = { activeDialog = null },
                        onRestoreProfileBackup = onRestoreProfileBackup,
                    )
                }

                is ProfileDialogState.DeleteConfirm -> {
                    ProfileDeleteConfirmDialog(
                        profile = targetProfile,
                        onDismiss = { activeDialog = null },
                        onConfirmDelete = {
                            draftStore.clearForProfile(targetProfile.id)
                            onDeleteProfile(targetProfile.id)
                        },
                    )
                }

                is ProfileDialogState.ActionMenu -> {
                    ProfileActionMenuSheet(
                        profile = targetProfile,
                        isBusy = targetProfile.id in busyProfileIds,
                        hasProfileBackup = hasProfileBackup,
                        onDismiss = { activeDialog = null },
                        onSelectProfile = { onSelectProfile(targetProfile.id) },
                        onOpenDialog = { nextDialog -> activeDialog = nextDialog },
                        onUpdateProfile = { onUpdateProfile(targetProfile.id) },
                        onExportProfile = { exportingProfile ->
                            val safeName =
                                exportingProfile.name
                                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                                    .ifBlank { "clash-profile" }
                            dispatchExportProfileLaunch(
                                profileId = exportingProfile.id,
                                suggestedFileName = "$safeName.yaml",
                                setPendingExportProfileId = { pendingExportProfileId = it },
                                onBeforeLaunch = { activeDialog = null },
                                launchCreateDocument = { fileName -> exportLauncher.launch(fileName) },
                                onLaunchFailed = { error ->
                                    runCatching { Log.e(PROFILES_SCREEN_TAG, "启动系统文档保存选择器失败", error) }
                                    runCatching {
                                        Toast
                                            .makeText(
                                                context,
                                                DOCUMENT_PICKER_UNAVAILABLE_MESSAGE,
                                                Toast.LENGTH_LONG,
                                            ).show()
                                    }
                                },
                            )
                        },
                    )
                }

                is ProfileDialogState.EditInfo -> {
                    ProfileEditInfoHost(
                        profile = targetProfile,
                        onDismiss = { activeDialog = null },
                        onEditProfileInfo = onEditProfileInfo,
                    )
                }

                is ProfileDialogState.EditFile -> {
                    ProfileEditFileHost(
                        profile = targetProfile,
                        draftStore = draftStore,
                        loadProfileYaml = loadProfileYaml,
                        onSaveProfileYaml = onSaveProfileYaml,
                        onDismiss = { activeDialog = null },
                    )
                }

                is ProfileDialogState.EditRules -> {
                    ProfileEditRulesHost(
                        profile = targetProfile,
                        draftStore = draftStore,
                        loadProfileRulesData = loadProfileRulesData,
                        onSaveProfileRules = onSaveProfileRules,
                        onDismiss = { activeDialog = null },
                    )
                }

                is ProfileDialogState.EditProxies -> {
                    ProfileEditProxiesHost(
                        profile = targetProfile,
                        draftStore = draftStore,
                        loadProfileProxies = loadProfileProxies,
                        onSaveProfileProxies = onSaveProfileProxies,
                        onDismiss = { activeDialog = null },
                    )
                }
            }
        }
    }
}

private fun List<Profile>.findById(id: String?): Profile? = id?.let { targetId -> find { it.id == targetId } }
