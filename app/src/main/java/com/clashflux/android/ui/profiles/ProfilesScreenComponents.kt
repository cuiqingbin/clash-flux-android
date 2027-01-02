package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.Profile
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.ContextMenuItem
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.ScrollableActionSheet
import com.clashflux.android.ui.components.copyToClipboard
import com.clashflux.android.ui.components.semanticHeading
import kotlinx.coroutines.launch

internal sealed interface ProfileDialogState {
    val profileId: String

    data class ActionMenu(
        override val profileId: String,
    ) : ProfileDialogState

    data class EditInfo(
        override val profileId: String,
    ) : ProfileDialogState

    data class EditFile(
        override val profileId: String,
    ) : ProfileDialogState

    data class EditRules(
        override val profileId: String,
    ) : ProfileDialogState

    data class EditProxies(
        override val profileId: String,
    ) : ProfileDialogState

    data class DeleteConfirm(
        override val profileId: String,
    ) : ProfileDialogState

    data class RestoreConfirm(
        override val profileId: String,
    ) : ProfileDialogState
}

internal val ProfileDialogStateSaver: Saver<ProfileDialogState?, Any> =
    listSaver(
        save = { state ->
            when (state) {
                null -> emptyList()
                is ProfileDialogState.ActionMenu -> listOf("menu", state.profileId)
                is ProfileDialogState.EditInfo -> listOf("edit_info", state.profileId)
                is ProfileDialogState.EditFile -> listOf("edit_file", state.profileId)
                is ProfileDialogState.EditRules -> listOf("edit_rules", state.profileId)
                is ProfileDialogState.EditProxies -> listOf("edit_proxies", state.profileId)
                is ProfileDialogState.DeleteConfirm -> listOf("delete", state.profileId)
                is ProfileDialogState.RestoreConfirm -> listOf("restore", state.profileId)
            }
        },
        restore = { saved ->
            if (saved.size != 2) return@listSaver null
            val (kind, profileId) = saved
            when (kind) {
                "menu" -> ProfileDialogState.ActionMenu(profileId)
                "edit_info" -> ProfileDialogState.EditInfo(profileId)
                "edit_file" -> ProfileDialogState.EditFile(profileId)
                "edit_rules" -> ProfileDialogState.EditRules(profileId)
                "edit_proxies" -> ProfileDialogState.EditProxies(profileId)
                "delete" -> ProfileDialogState.DeleteConfirm(profileId)
                "restore" -> ProfileDialogState.RestoreConfirm(profileId)
                else -> null
            }
        },
    )

@Composable
internal fun ProfilesScreenHeader(
    hasRemoteProfiles: Boolean,
    isUpdateAllEnabled: Boolean,
    onUpdateAllProfiles: () -> Unit,
    availableWidth: Dp? = null,
) {
    ResponsiveHeaderRow(
        modifier = Modifier.fillMaxWidth(),
        stackThreshold = 320.dp,
        availableWidth = availableWidth,
        leading = {
            Column {
                Text(
                    text = "配置订阅",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.semanticHeading(),
                )
                Text(
                    text = "长按配置卡片或点击「⋮」唤出编辑菜单",
                    fontSize = 12.sp,
                    color = ClashFluxTheme.colors.mutedText,
                )
            }
        },
        trailing = {
            if (hasRemoteProfiles) {
                OutlinedButton(
                    onClick = onUpdateAllProfiles,
                    enabled = isUpdateAllEnabled,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_sync),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("更新全部", fontSize = 12.sp)
                }
            }
        },
    )
}

@Composable
internal fun ProfileRestoreBackupDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onRestoreProfileBackup: suspend (String) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var isRestoringBackup by remember(profile.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!isRestoringBackup) onDismiss() },
        properties =
            DialogProperties(
                dismissOnBackPress = !isRestoringBackup,
                dismissOnClickOutside = !isRestoringBackup,
            ),
        title = { Text("恢复上次备份", fontWeight = FontWeight.Bold) },
        text = { Text("确定要将「${profile.name}」回滚到上一次修改/更新前的 YAML 备份吗？") },
        confirmButton = {
            Button(
                onClick = {
                    if (isRestoringBackup) return@Button
                    isRestoringBackup = true
                    scope.launch {
                        try {
                            onRestoreProfileBackup(profile.id)
                        } finally {
                            isRestoringBackup = false
                            onDismiss()
                        }
                    }
                },
                enabled = !isRestoringBackup,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
            ) {
                if (isRestoringBackup) {
                    LiveProgressIndicator(
                        stateDescriptionText = stringResource(R.string.cd_loading_save_profile),
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("恢复中...")
                } else {
                    Text("确认恢复")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isRestoringBackup,
            ) {
                Text("取消")
            }
        },
    )
}

@Composable
internal fun ProfileDeleteConfirmDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("删除配置", fontWeight = FontWeight.Bold) },
        text = { Text("确定要删除配置「${profile.name}」吗？此操作无法撤销。") },
        confirmButton = {
            Button(
                onClick = {
                    onConfirmDelete()
                    onDismiss()
                },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
            ) {
                Text("删除")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileActionMenuSheet(
    profile: Profile,
    isBusy: Boolean,
    hasProfileBackup: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
    onSelectProfile: () -> Unit,
    onOpenDialog: (ProfileDialogState) -> Unit,
    onUpdateProfile: () -> Unit,
    onExportProfile: (Profile) -> Unit,
) {
    val context = LocalContext.current

    ScrollableActionSheet(
        onDismissRequest = onDismiss,
        title = profile.name,
        subtitle = if (profile.isSelected) "当前正在使用" else "配置管理",
        titleStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
        subtitleStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        subtitleColor = if (profile.isSelected) ClashFluxTheme.colors.success else ClashFluxTheme.colors.mutedText,
        paneTitle = profile.name,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        contentSpacing = 0.dp,
    ) {
        if (!profile.isSelected) {
            ContextMenuItem(
                icon = R.drawable.ic_check_circle,
                title = "使用",
                subtitle = "切换至此订阅配置并应用",
                tint = ClashFluxTheme.colors.success,
                onClick = {
                    onSelectProfile()
                    onDismiss()
                },
            )
        }

        ContextMenuItem(
            icon = R.drawable.ic_edit,
            title = "编辑信息",
            subtitle = "修改订阅名称和链接地址",
            onClick = { onOpenDialog(ProfileDialogState.EditInfo(profile.id)) },
        )

        ContextMenuItem(
            icon = R.drawable.ic_description,
            title = "编辑文件",
            subtitle = "直接编辑 YAML 原始配置文件",
            onClick = { onOpenDialog(ProfileDialogState.EditFile(profile.id)) },
        )

        ContextMenuItem(
            icon = R.drawable.ic_alt_route,
            title = "编辑规则",
            subtitle = "图形化添加前置/后置规则、过滤分流策略",
            onClick = { onOpenDialog(ProfileDialogState.EditRules(profile.id)) },
        )

        ContextMenuItem(
            icon = R.drawable.ic_dns,
            title = "编辑节点",
            subtitle = "查看、添加或修改配置文件中的代理节点",
            onClick = { onOpenDialog(ProfileDialogState.EditProxies(profile.id)) },
        )

        ContextMenuItem(
            icon = R.drawable.ic_content_copy,
            title = "复制链接",
            subtitle = "复制此配置的订阅或节点 URL",
            onClick = {
                copyToClipboard(
                    context,
                    "profile_url",
                    profile.url,
                    "已复制订阅链接至剪贴板",
                    isSensitive = true,
                )
                onDismiss()
            },
        )

        ContextMenuItem(
            icon = R.drawable.ic_refresh,
            title = "更新订阅",
            subtitle = "从远端重新拉取节点和规则",
            enabled = !isBusy,
            onClick = {
                onUpdateProfile()
                onDismiss()
            },
        )

        ContextMenuItem(
            icon = R.drawable.ic_save_alt,
            title = "导出 YAML",
            subtitle = "保存当前配置文件到本地存储或网盘",
            onClick = { onExportProfile(profile) },
        )

        var hasBackup by remember(profile.id) { mutableStateOf(false) }
        LaunchedEffect(profile.id) {
            hasBackup = hasProfileBackup(profile.id)
        }
        if (hasBackup) {
            ContextMenuItem(
                icon = R.drawable.ic_history,
                title = "恢复上次备份",
                subtitle = "一键回滚至上次编辑或更新前的配置版本",
                tint = ClashFluxTheme.colors.warning,
                onClick = { onOpenDialog(ProfileDialogState.RestoreConfirm(profile.id)) },
            )
        }

        ContextMenuItem(
            icon = R.drawable.ic_delete_outline,
            title = "删除",
            subtitle = if (isBusy) "配置正在更新中，暂不可删除" else "移除此配置及其本地文件",
            tint = MaterialTheme.colorScheme.error,
            enabled = !isBusy,
            onClick = { onOpenDialog(ProfileDialogState.DeleteConfirm(profile.id)) },
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
internal fun ProfileEditInfoHost(
    profile: Profile,
    onDismiss: () -> Unit,
    onEditProfileInfo: (profileId: String, name: String, url: String) -> Unit,
) {
    EditProfileInfoDialog(
        profileId = profile.id,
        initialName = profile.name,
        initialUrl = profile.url,
        onDismiss = onDismiss,
        onSave = { newName, newUrl ->
            onEditProfileInfo(profile.id, newName, newUrl)
            onDismiss()
        },
    )
}

@Composable
internal fun ProfileEditFileHost(
    profile: Profile,
    draftStore: ProfileEditorDraftStore,
    loadProfileYaml: suspend (String) -> String,
    onSaveProfileYaml: suspend (String, String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val loadKey = "file:${profile.id}"
    ProfileAsyncEditorHost(
        loadKey = loadKey,
        draftStore = draftStore,
        draftClass = ProfileEditorDraft.FileDraft::class.java,
        loadData = { loadProfileYaml(profile.id) },
        createDraft = { initialContent ->
            ProfileEditorDraft.FileDraft(
                loadKey = loadKey,
                profileId = profile.id,
                initialContent = initialContent,
            )
        },
        onDismiss = onDismiss,
        onSave = { updatedContent -> onSaveProfileYaml(profile.id, updatedContent) },
        successMessage = "配置文件已保存",
        failureMessage = "配置文件保存失败",
        loadingMessage = "正在读取配置文件...",
    ) { draft, onUpdateDraft, isSaving, _, handleDismiss, handleSave ->
        EditProfileFileDialogContent(
            profileName = profile.name,
            draft = draft,
            onUpdateDraft = onUpdateDraft,
            isSaving = isSaving,
            onDismiss = handleDismiss,
            onSave = handleSave,
        )
    }
}

@Composable
internal fun ProfileEditRulesHost(
    profile: Profile,
    draftStore: ProfileEditorDraftStore,
    loadProfileRulesData: suspend (String) -> Pair<List<ClashRule>, List<String>>,
    onSaveProfileRules: suspend (String, List<ClashRule>) -> Boolean,
    onDismiss: () -> Unit,
) {
    val loadKey = "rules:${profile.id}"
    ProfileAsyncEditorHost(
        loadKey = loadKey,
        draftStore = draftStore,
        draftClass = ProfileEditorDraft.RulesDraft::class.java,
        loadData = { loadProfileRulesData(profile.id) },
        createDraft = { (initialRules, policies) ->
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = loadKey,
                profileId = profile.id,
                initialRules = initialRules,
                availablePolicies = policies,
            )
        },
        onDismiss = onDismiss,
        onSave = { updatedRules -> onSaveProfileRules(profile.id, updatedRules) },
        successMessage = "分流规则已更新并生效",
        failureMessage = "分流规则保存失败",
        loadingMessage = "正在解析分流规则...",
    ) { draft, onUpdateDraft, isSaving, _, handleDismiss, handleSave ->
        EditRulesDialogContent(
            profileName = profile.name,
            draft = draft,
            onUpdateDraft = onUpdateDraft,
            isSaving = isSaving,
            onDismiss = handleDismiss,
            onSave = handleSave,
        )
    }
}

@Composable
internal fun ProfileEditProxiesHost(
    profile: Profile,
    draftStore: ProfileEditorDraftStore,
    loadProfileProxies: suspend (String) -> List<Map<String, Any>>,
    onSaveProfileProxies: suspend (String, List<Map<String, Any>>) -> Boolean,
    onDismiss: () -> Unit,
) {
    val loadKey = "proxies:${profile.id}"
    ProfileAsyncEditorHost(
        loadKey = loadKey,
        draftStore = draftStore,
        draftClass = ProfileEditorDraft.ProxiesDraft::class.java,
        loadData = { loadProfileProxies(profile.id) },
        createDraft = { initialProxies ->
            ProfileEditorDraft.ProxiesDraft.fromLoaded(
                loadKey = loadKey,
                profileId = profile.id,
                initialProxies = initialProxies,
            )
        },
        onDismiss = onDismiss,
        onSave = { updatedProxies -> onSaveProfileProxies(profile.id, updatedProxies) },
        successMessage = "节点列表已保存并生效",
        failureMessage = "节点列表保存失败",
        loadingMessage = "正在解析节点列表...",
    ) { draft, onUpdateDraft, isSaving, _, handleDismiss, handleSave ->
        EditProxiesDialogContent(
            profileName = profile.name,
            draft = draft,
            onUpdateDraft = onUpdateDraft,
            isSaving = isSaving,
            onDismiss = handleDismiss,
            onSave = handleSave,
        )
    }
}
