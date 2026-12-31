package com.clashflux.android.ui.profiles

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.core.runSuspendCatching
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
import androidx.compose.ui.res.painterResource

@OptIn(ExperimentalMaterial3Api::class)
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
    onSaveProfileProxies: suspend (profileId: String, proxies: List<Map<String, Any>>) -> Boolean = { _, _ -> false }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showAddDialog by rememberSaveable { mutableStateOf(false) }

    var menuProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var editInfoProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var editFileProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var editRulesProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var editProxiesProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var profileToDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var profileToRestoreId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportProfileId by rememberSaveable { mutableStateOf<String?>(null) }

    val menuProfile = remember(profiles, menuProfileId) { profiles.findById(menuProfileId) }
    val editInfoProfile = remember(profiles, editInfoProfileId) { profiles.findById(editInfoProfileId) }
    val editFileProfile = remember(profiles, editFileProfileId) { profiles.findById(editFileProfileId) }
    val editRulesProfile = remember(profiles, editRulesProfileId) { profiles.findById(editRulesProfileId) }
    val editProxiesProfile = remember(profiles, editProxiesProfileId) { profiles.findById(editProxiesProfileId) }
    val profileToDelete = remember(profiles, profileToDeleteId) { profiles.findById(profileToDeleteId) }
    val profileToRestore = remember(profiles, profileToRestoreId) { profiles.findById(profileToRestoreId) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-yaml")
    ) { targetUri ->
        val exportId = pendingExportProfileId
        pendingExportProfileId = null
        if (targetUri == null || exportId == null) return@rememberLauncherForActivityResult
        val exportingName = profiles.find { it.id == exportId }?.name ?: "配置"
        scope.launch {
            val yamlResult = runSuspendCatching { loadProfileYaml(exportId) }
            val yaml = yamlResult.getOrElse { err ->
                Toast.makeText(
                    context,
                    err.message ?: "读取配置失败，无法导出",
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            if (yaml.isBlank()) {
                Toast.makeText(context, "配置内容为空，无法导出", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val writeResult = writeExportedYaml(context, targetUri, yaml)
            Toast.makeText(
                context,
                writeResult.fold(
                    onSuccess = { "已导出「$exportingName」" },
                    onFailure = { it.message ?: "导出失败" }
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val hasRemoteProfiles = remember(profiles) {
        profiles.any {
            val u = it.url.trim()
            u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                ResponsiveHeaderRow(
                    modifier = Modifier.fillMaxWidth(),
                    stackThreshold = 320.dp,
                    leading = {
                        Column {
                            Text(
                                text = "配置订阅",
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.semanticHeading()
                            )
                            Text(
                                text = "长按配置卡片或点击「⋮」唤出编辑菜单",
                                fontSize = 12.sp,
                                color = ClashFluxTheme.colors.mutedText
                            )
                        }
                    },
                    trailing = {
                        if (hasRemoteProfiles) {
                            OutlinedButton(
                                onClick = onUpdateAllProfiles,
                                enabled = busyProfileIds.isEmpty(),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sync),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("更新全部", fontSize = 12.sp)
                            }
                        }
                    }
                )
            }

            if (profiles.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "暂无配置，请点击右下角按钮添加订阅",
                            color = ClashFluxTheme.colors.mutedText,
                            fontSize = 14.sp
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
                        onDelete = { profileToDeleteId = profile.id },
                        onShowMenu = { menuProfileId = profile.id }
                    )
                }
            }
        }

        FloatingActionButton(
            onClick = { if (!isAddingProfile) showAddDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(24.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ) {
            if (isAddingProfile) {
                LiveProgressIndicator(
                    stateDescriptionText = stringResource(R.string.cd_loading_add_profile),
                    modifier = Modifier.size(22.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_add),
                    contentDescription = stringResource(R.string.cd_add_profile)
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
                }
            )
        }

        profileToRestore?.let { restoreTarget ->
            var isRestoringBackup by remember(restoreTarget.id) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { if (!isRestoringBackup) profileToRestoreId = null },
                properties = DialogProperties(
                    dismissOnBackPress = !isRestoringBackup,
                    dismissOnClickOutside = !isRestoringBackup
                ),
                title = { Text("恢复上次备份", fontWeight = FontWeight.Bold) },
                text = { Text("确定要将「${restoreTarget.name}」回滚到上一次修改/更新前的 YAML 备份吗？") },
                confirmButton = {
                    Button(
                        onClick = {
                            if (isRestoringBackup) return@Button
                            isRestoringBackup = true
                            scope.launch {
                                try {
                                    onRestoreProfileBackup(restoreTarget.id)
                                } finally {
                                    isRestoringBackup = false
                                    profileToRestoreId = null
                                }
                            }
                        },
                        enabled = !isRestoringBackup,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        if (isRestoringBackup) {
                            LiveProgressIndicator(
                                stateDescriptionText = stringResource(R.string.cd_loading_save_profile),
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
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
                        onClick = { profileToRestoreId = null },
                        enabled = !isRestoringBackup
                    ) {
                        Text("取消")
                    }
                }
            )
        }

        if (profileToDelete != null) {
            AlertDialog(
                onDismissRequest = { profileToDeleteId = null },
                title = { Text("删除配置", fontWeight = FontWeight.Bold) },
                text = { Text("确定要删除配置「${profileToDelete.name}」吗？此操作无法撤销。") },
                confirmButton = {
                    Button(
                        onClick = {
                            onDeleteProfile(profileToDelete.id)
                            profileToDeleteId = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) {
                        Text("删除")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { profileToDeleteId = null }) {
                        Text("取消")
                    }
                }
            )
        }

        if (menuProfile != null) {
            val targetProfile = menuProfile
            ScrollableActionSheet(
                onDismissRequest = { menuProfileId = null },
                title = targetProfile.name,
                subtitle = if (targetProfile.isSelected) "当前正在使用" else "配置管理",
                titleStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
                subtitleStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                subtitleColor = if (targetProfile.isSelected) ClashFluxTheme.colors.success else ClashFluxTheme.colors.mutedText,
                paneTitle = targetProfile.name,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                contentSpacing = 0.dp
            ) {
                if (!targetProfile.isSelected) {
                    ContextMenuItem(
                        icon = R.drawable.ic_check_circle,
                        title = "使用",
                        subtitle = "切换至此订阅配置并应用",
                        tint = ClashFluxTheme.colors.success,
                        onClick = {
                            onSelectProfile(targetProfile.id)
                            menuProfileId = null
                        }
                    )
                }

                ContextMenuItem(
                    icon = R.drawable.ic_edit,
                    title = "编辑信息",
                    subtitle = "修改订阅名称和链接地址",
                    onClick = {
                        editInfoProfileId = targetProfile.id
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_description,
                    title = "编辑文件",
                    subtitle = "直接编辑 YAML 原始配置文件",
                    onClick = {
                        editFileProfileId = targetProfile.id
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_alt_route,
                    title = "编辑规则",
                    subtitle = "图形化添加前置/后置规则、过滤分流策略",
                    onClick = {
                        editRulesProfileId = targetProfile.id
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_dns,
                    title = "编辑节点",
                    subtitle = "查看、添加或修改配置文件中的代理节点",
                    onClick = {
                        editProxiesProfileId = targetProfile.id
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_content_copy,
                    title = "复制链接",
                    subtitle = "复制此配置的订阅或节点 URL",
                    onClick = {
                        copyToClipboard(
                            context,
                            "profile_url",
                            targetProfile.url,
                            "已复制订阅链接至剪贴板",
                            isSensitive = true
                        )
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_refresh,
                    title = "更新订阅",
                    subtitle = "从远端重新拉取节点和规则",
                    enabled = targetProfile.id !in busyProfileIds,
                    onClick = {
                        onUpdateProfile(targetProfile.id)
                        menuProfileId = null
                    }
                )

                ContextMenuItem(
                    icon = R.drawable.ic_save_alt,
                    title = "导出 YAML",
                    subtitle = "保存当前配置文件到本地存储或网盘",
                    onClick = {
                        pendingExportProfileId = targetProfile.id
                        val safeName = targetProfile.name
                            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            .ifBlank { "clash-profile" }
                        menuProfileId = null
                        exportLauncher.launch("$safeName.yaml")
                    }
                )

                var hasBackup by remember(targetProfile.id) { mutableStateOf(false) }
                LaunchedEffect(targetProfile.id) {
                    hasBackup = hasProfileBackup(targetProfile.id)
                }
                if (hasBackup) {
                    ContextMenuItem(
                        icon = R.drawable.ic_history,
                        title = "恢复上次备份",
                        subtitle = "一键回滚至上次编辑或更新前的配置版本",
                        tint = ClashFluxTheme.colors.warning,
                        onClick = {
                            profileToRestoreId = targetProfile.id
                            menuProfileId = null
                        }
                    )
                }

                val isBusy = targetProfile.id in busyProfileIds
                ContextMenuItem(
                    icon = R.drawable.ic_delete_outline,
                    title = "删除",
                    subtitle = if (isBusy) "配置正在更新中，暂不可删除" else "移除此配置及其本地文件",
                    tint = MaterialTheme.colorScheme.error,
                    enabled = !isBusy,
                    onClick = {
                        profileToDeleteId = targetProfile.id
                        menuProfileId = null
                    }
                )

                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        if (editInfoProfile != null) {
            val p = editInfoProfile
            EditProfileInfoDialog(
                initialName = p.name,
                initialUrl = p.url,
                onDismiss = { editInfoProfileId = null },
                onSave = { newName, newUrl ->
                    onEditProfileInfo(p.id, newName, newUrl)
                    editInfoProfileId = null
                }
            )
        }

        editFileProfile?.let { p ->
            ProfileAsyncEditorHost(
                loadKey = "file:${p.id}",
                loadData = { loadProfileYaml(p.id) },
                onDismiss = { editFileProfileId = null },
                onSave = { updatedContent -> onSaveProfileYaml(p.id, updatedContent) },
                successMessage = "配置文件已保存",
                failureMessage = "配置文件保存失败",
                loadingMessage = "正在读取配置文件..."
            ) { initialContent, isSaving, saveError, handleDismiss, handleSave ->
                EditProfileFileDialog(
                    profileName = p.name,
                    initialContent = initialContent,
                    isSaving = isSaving,
                    saveError = saveError,
                    onDismiss = handleDismiss,
                    onSave = handleSave
                )
            }
        }

        editRulesProfile?.let { p ->
            ProfileAsyncEditorHost(
                loadKey = "rules:${p.id}",
                loadData = { loadProfileRulesData(p.id) },
                onDismiss = { editRulesProfileId = null },
                onSave = { updatedRules -> onSaveProfileRules(p.id, updatedRules) },
                successMessage = "分流规则已更新并生效",
                failureMessage = "分流规则保存失败",
                loadingMessage = "正在解析分流规则..."
            ) { (initialRules, policies), isSaving, saveError, handleDismiss, handleSave ->
                EditRulesDialog(
                    profileName = p.name,
                    initialRules = initialRules,
                    availablePolicies = policies,
                    isSaving = isSaving,
                    saveError = saveError,
                    onDismiss = handleDismiss,
                    onSave = handleSave
                )
            }
        }

        editProxiesProfile?.let { p ->
            ProfileAsyncEditorHost(
                loadKey = "proxies:${p.id}",
                loadData = { loadProfileProxies(p.id) },
                onDismiss = { editProxiesProfileId = null },
                onSave = { updatedProxies -> onSaveProfileProxies(p.id, updatedProxies) },
                successMessage = "节点列表已保存并生效",
                failureMessage = "节点列表保存失败",
                loadingMessage = "正在解析节点列表..."
            ) { initialProxies, isSaving, saveError, handleDismiss, handleSave ->
                EditProxiesDialog(
                    profileName = p.name,
                    initialProxies = initialProxies,
                    isSaving = isSaving,
                    saveError = saveError,
                    onDismiss = handleDismiss,
                    onSave = handleSave
                )
            }
        }
    }
}

private fun List<Profile>.findById(id: String?): Profile? =
    id?.let { targetId -> find { it.id == targetId } }
