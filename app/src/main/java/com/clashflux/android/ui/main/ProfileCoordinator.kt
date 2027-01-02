package com.clashflux.android.ui.main

import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.data.ProfileStore
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * 负责配置文件的加载、切换、导入/回滚、订阅并发更新、删除保护以及 YAML/规则/节点编辑协调。
 */
internal class ProfileCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val profileStore: ProfileStore,
    private val coreEnv: CoreControlEnvironment,
    private val vpnEnv: VpnServiceEnvironment,
    private val feedbackEnv: UiFeedbackEnvironment,
    private val proxyGroupCoordinator: ProxyGroupCoordinator,
    private val shouldAutoUpdateProfiles: suspend () -> Boolean,
    private val onCloseAllConnections: suspend () -> Unit,
    private val fileExists: (String) -> Boolean,
    private val nowMillis: () -> Long,
) {
    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _isAddingProfile = MutableStateFlow(false)
    val isAddingProfile: StateFlow<Boolean> = _isAddingProfile.asStateFlow()

    private val _busyProfileIds = MutableStateFlow<Set<String>>(emptySet())
    val busyProfileIds: StateFlow<Set<String>> = _busyProfileIds.asStateFlow()

    private var selectProfileJob: Job? = null
    private val selectProfileRequestSeq = AtomicLong(0L)

    fun activeProfile(): Profile? = _profiles.value.find { it.isSelected }

    fun loadSavedProfiles() {
        scope.launch(ioDispatcher) {
            val list =
                runSuspendCatching { profileStore.loadProfiles() }
                    .getOrElse { err ->
                        feedbackEnv.showToast(err.message ?: "加载配置列表失败", long = true)
                        emptyList()
                    }
            _profiles.value = list
            val selected = list.find { it.isSelected } ?: list.firstOrNull()
            if (selected != null) {
                if (fileExists(selected.filePath)) {
                    runSuspendCatching {
                        if (vpnEnv.serviceState.value == ConnectionStatus.Disconnected) {
                            val (loaded, preParsed) =
                                coroutineScope {
                                    val loadDeferred = async { coreEnv.loadCoreConfig(selected.filePath) }
                                    val parseDeferred =
                                        async(ioDispatcher) {
                                            proxyGroupCoordinator.preparseProxyGroups(
                                                filePath = selected.filePath,
                                                profileId = selected.id,
                                                resolveProfileIdByPath = ::resolveProfileIdByPath,
                                            )
                                        }
                                    val isLoaded = loadDeferred.await()
                                    if (!isLoaded) {
                                        parseDeferred.cancel()
                                        false to null
                                    } else {
                                        true to parseDeferred.await()
                                    }
                                }
                            if (loaded) {
                                proxyGroupCoordinator.resetForConfigChange()
                                if (preParsed != null) {
                                    proxyGroupCoordinator.commitParsedProxyGroups(preParsed, resetDelayEpoch = false)
                                }
                                proxyGroupCoordinator.syncSelectorsToCore()
                                val targetBeforeLiveSync =
                                    YamlProxyGroupParser.resolveGlobalTarget(
                                        proxyGroupCoordinator.proxyGroups.value,
                                    )
                                proxyGroupCoordinator.syncLiveProxyGroupsFromCore()
                                val targetAfterLiveSync =
                                    YamlProxyGroupParser.resolveGlobalTarget(
                                        proxyGroupCoordinator.proxyGroups.value,
                                    )
                                if (targetAfterLiveSync != null && targetAfterLiveSync != targetBeforeLiveSync) {
                                    proxyGroupCoordinator.syncGlobalSelectorToCore()
                                }
                                proxyGroupCoordinator.scheduleWarmUpPrimaryGroupDelays()
                            }
                        } else {
                            proxyGroupCoordinator.parseProxyGroupsFromYamlPath(
                                filePath = selected.filePath,
                                profileId = selected.id,
                                resolveProfileIdByPath = ::resolveProfileIdByPath,
                            )
                            proxyGroupCoordinator.syncLiveProxyGroupsFromCore()
                            proxyGroupCoordinator.syncGlobalSelectorToCoreIfNeeded()
                            proxyGroupCoordinator.scheduleWarmUpPrimaryGroupDelays()
                        }
                    }.onFailure { err ->
                        feedbackEnv.showToast(err.message ?: "加载当前配置失败", long = true)
                    }
                } else if (selected.url.isNotBlank()) {
                    updateProfile(selected.id)
                }
            }

            if (runSuspendCatching { shouldAutoUpdateProfiles() }.getOrDefault(false)) {
                runSuspendCatching { autoUpdateStaleRemoteProfiles() }
            }
        }
    }

    fun selectProfile(profileId: String) {
        val previousJob = selectProfileJob
        val requestSeq = selectProfileRequestSeq.incrementAndGet()
        val nextJob =
            scope.launch(ioDispatcher) {
                previousJob?.cancelAndJoin()
                if (requestSeq != selectProfileRequestSeq.get()) return@launch
                val previousProfiles = _profiles.value
                val previousSelectedId = previousProfiles.find { it.isSelected }?.id
                val (updatedList, selected) =
                    profileStore.selectProfile(profileId).getOrElse { err ->
                        feedbackEnv.showToast(err.message ?: "切换配置失败", long = true)
                        return@launch
                    }
                _profiles.value = updatedList
                if (requestSeq != selectProfileRequestSeq.get()) return@launch
                if (selected != null && fileExists(selected.filePath)) {
                    val applied = applyActiveProfilePath(selected.filePath, profileId = selected.id)
                    if (!applied && requestSeq == selectProfileRequestSeq.get()) {
                        rollbackSelectedProfile(
                            previousSelectedId = previousSelectedId,
                            failedProfileId = selected.id,
                            currentList = updatedList,
                            previousProfiles = previousProfiles,
                        )
                    }
                }
            }
        selectProfileJob = nextJob
        nextJob.invokeOnCompletion {
            if (selectProfileJob === nextJob) {
                selectProfileJob = null
            }
        }
    }

    suspend fun addProfile(
        name: String,
        url: String,
    ): Result<Unit> =
        executeProfileImport(
            errorFallback = "导入失败",
            successToast = { "导入成功，已切换至「${it.name}」" },
            action = { profileStore.addProfile(name, url) },
        )

    suspend fun importLocalProfile(
        name: String,
        yamlText: String,
    ): Result<Unit> =
        executeProfileImport(
            errorFallback = "本地配置导入失败",
            successToast = { "本地配置「${it.name}」导入成功" },
            preloadedYaml = yamlText,
            action = { profileStore.importLocalYamlProfile(name, yamlText) },
        )

    fun updateProfile(profileId: String) {
        scope.launch(ioDispatcher) {
            runSuspendCatching {
                updateProfileInternal(profileId, silent = false)
            }.onFailure { err ->
                feedbackEnv.showToast(err.message ?: "更新失败", long = true)
            }
        }
    }

    fun updateAllRemoteProfiles() {
        scope.launch(ioDispatcher) {
            val remoteTargets = _profiles.value.filter { isRemoteUrl(it.url) }
            if (remoteTargets.isEmpty()) {
                feedbackEnv.showToast("暂无可从远端更新的 HTTP(S) 订阅")
                return@launch
            }
            val outcomes = updateProfilesConcurrently(remoteTargets.map { it.id }, silent = true)
            val successCount = outcomes.count { it }
            val failCount = outcomes.size - successCount
            val msg =
                if (failCount == 0) {
                    "全部 $successCount 个订阅更新成功"
                } else {
                    "更新完成：成功 $successCount 个，失败 $failCount 个"
                }
            feedbackEnv.showToast(msg, long = failCount > 0)
        }
    }

    fun editProfileInfo(
        profileId: String,
        name: String,
        url: String,
    ) {
        scope.launch(ioDispatcher) {
            profileStore
                .editProfileInfo(profileId, name, url)
                .onSuccess { updatedList ->
                    _profiles.value = updatedList
                    feedbackEnv.showToast("配置信息已更新")
                }.onFailure { err ->
                    feedbackEnv.showToast(err.message ?: "更新配置信息失败", long = true)
                }
        }
    }

    fun deleteProfile(profileId: String) {
        if (profileId in _busyProfileIds.value) {
            scope.launch {
                feedbackEnv.showToast("配置正在更新中，请稍后删除")
            }
            return
        }
        val activeSwitchJob = selectProfileJob
        selectProfileRequestSeq.incrementAndGet()
        selectProfileJob = null
        scope.launch(ioDispatcher) {
            activeSwitchJob?.cancelAndJoin()
            if (!tryAcquireBusyProfile(profileId)) {
                feedbackEnv.showToast("配置正在更新中，请稍后删除")
                return@launch
            }
            try {
                val previousSelectedId = _profiles.value.find { it.isSelected }?.id
                val (updatedList, active) =
                    profileStore.deleteProfile(profileId).getOrElse { err ->
                        feedbackEnv.showToast(err.message ?: "删除配置失败", long = true)
                        return@launch
                    }
                _profiles.value = updatedList
                // 删除未选中配置且激活配置未变更时直接返回，保留现有代理组、测速结果与活跃 VPN 连接
                if (previousSelectedId != null &&
                    profileId != previousSelectedId &&
                    active?.id == previousSelectedId
                ) {
                    return@launch
                }
                val applied =
                    if (active != null && fileExists(active.filePath)) {
                        applyActiveProfilePath(active.filePath, profileId = active.id)
                    } else {
                        false
                    }
                if (!applied) {
                    proxyGroupCoordinator.clearAll()
                    val isConnecting = vpnEnv.serviceState.value == ConnectionStatus.Connecting
                    if (vpnEnv.isVpnRunning || isConnecting) {
                        vpnEnv.stopVpn()
                        feedbackEnv.showToast(
                            when {
                                active == null && isConnecting -> "已删除最后一份配置，已取消 VPN 连接"
                                active == null -> "已删除最后一份配置，VPN 连接已断开"
                                isConnecting -> "当前配置不可用，已取消 VPN 连接"
                                else -> "当前配置不可用，VPN 连接已断开"
                            },
                        )
                    }
                }
            } finally {
                _busyProfileIds.update { it - profileId }
            }
        }
    }

    suspend fun hasProfileBackup(profileId: String): Boolean = profileStore.hasProfileBackup(profileId)

    suspend fun restoreProfileBackup(profileId: String): Boolean =
        scope
            .async(ioDispatcher) {
                val result = profileStore.restoreProfileBackup(profileId)
                val restored =
                    result.getOrElse { err ->
                        feedbackEnv.showToast(err.message ?: "恢复备份失败", long = true)
                        return@async false
                    }
                val applied =
                    if (restored.isSelected) {
                        applyActiveProfilePath(restored.filePath, profileId = restored.id, toastOnFailure = true)
                    } else {
                        true
                    }
                if (applied) {
                    feedbackEnv.showToast("已恢复「${restored.name}」到上次备份")
                }
                applied
            }.await()

    suspend fun loadProfileYaml(profileId: String): String =
        profileStore.readProfileYamlResult(profileId).getOrElse { err ->
            feedbackEnv.showToast(err.message ?: "读取配置文件失败", long = true)
            ""
        }

    suspend fun saveProfileYaml(
        profileId: String,
        content: String,
    ): Boolean =
        scope
            .async(ioDispatcher) {
                val sanitized = ClashConfigEditor.sanitizeYaml(content)
                val syntaxErr = ClashConfigEditor.validateYamlSyntax(sanitized)
                if (syntaxErr != null) {
                    feedbackEnv.showToast(syntaxErr, long = true)
                    return@async false
                }
                persistAndApplyProfileYaml(profileId, sanitized)
            }.await()

    suspend fun loadProfileRulesData(profileId: String): Pair<List<ClashRule>, List<String>> =
        withContext(ioDispatcher) {
            val yaml =
                profileStore.readProfileYamlResult(profileId).getOrElse { err ->
                    feedbackEnv.showToast(err.message ?: "读取配置文件失败", long = true)
                    ""
                }
            val rules = ClashConfigEditor.parseRules(yaml)
            val policies = linkedSetOf("DIRECT", "REJECT")
            policies.addAll(ClashConfigEditor.extractAvailablePolicies(yaml))
            proxyGroupCoordinator.proxyGroups.value.forEach { group ->
                policies.add(group.name)
                group.all.forEach { policies.add(it.name) }
            }
            rules to policies.toList()
        }

    suspend fun saveProfileRules(
        profileId: String,
        rules: List<ClashRule>,
    ): Boolean =
        saveProfileSections(
            profileId = profileId,
            emptyContentMessage = "配置文件内容为空，无法保存规则",
        ) { yaml ->
            val (updatedYaml, renderedRulesSection) = ClashConfigEditor.saveRulesWithSection(yaml, rules)
            updatedYaml to listOf(renderedRulesSection)
        }

    suspend fun loadProfileProxies(profileId: String): List<Map<String, Any>> =
        withContext(ioDispatcher) {
            val yaml =
                profileStore.readProfileYamlResult(profileId).getOrElse { err ->
                    feedbackEnv.showToast(err.message ?: "读取配置文件失败", long = true)
                    ""
                }
            ClashConfigEditor.extractProxies(yaml)
        }

    suspend fun saveProfileProxies(
        profileId: String,
        proxies: List<Map<String, Any>>,
    ): Boolean =
        saveProfileSections(
            profileId = profileId,
            emptyContentMessage = "配置文件内容为空，无法保存节点",
        ) { yaml ->
            ClashConfigEditor.saveProxiesWithSections(yaml, proxies)
        }

    private suspend fun saveProfileSections(
        profileId: String,
        emptyContentMessage: String,
        render: (String) -> Pair<String, List<String>>,
    ): Boolean =
        scope
            .async(ioDispatcher) {
                val yaml =
                    profileStore.readProfileYamlResult(profileId).getOrElse { err ->
                        feedbackEnv.showToast(err.message ?: "读取配置文件失败，已中止保存", long = true)
                        return@async false
                    }
                if (yaml.isBlank()) {
                    feedbackEnv.showToast(emptyContentMessage, long = true)
                    return@async false
                }
                val (updatedYaml, renderedSections) = render(yaml)
                val syntaxErr =
                    if (ClashConfigEditor.isBlockStyleTopLevelMapping(yaml)) {
                        renderedSections.firstNotNullOfOrNull { ClashConfigEditor.validateYamlSectionSyntax(it) }
                    } else {
                        ClashConfigEditor.validateYamlSyntax(updatedYaml)
                    }
                if (syntaxErr != null) {
                    feedbackEnv.showToast(syntaxErr, long = true)
                    return@async false
                }
                persistAndApplyProfileYaml(profileId, updatedYaml)
            }.await()

    private suspend fun executeProfileImport(
        errorFallback: String,
        successToast: (Profile) -> String,
        preloadedYaml: String? = null,
        action: suspend () -> Result<Pair<List<Profile>, Profile>>,
    ): Result<Unit> {
        if (!_isAddingProfile.compareAndSet(expect = false, update = true)) {
            return Result.failure(IllegalStateException("正在导入配置，请稍候"))
        }
        val deferred =
            scope.async(ioDispatcher) {
                try {
                    val previousSelectedId = _profiles.value.find { it.isSelected }?.id
                    val result = action()
                    val newProfile =
                        result.getOrElse { err ->
                            val msg = err.message ?: errorFallback
                            feedbackEnv.showToast(msg, long = true)
                            return@async Result.failure(IllegalStateException(msg, err))
                        }
                    val (updatedList, createdProfile) = newProfile
                    applyWithTransactionRollback(
                        apply = {
                            applyActiveProfilePath(
                                filePath = createdProfile.filePath,
                                profileId = createdProfile.id,
                                toastOnFailure = false,
                                preloadedYaml = preloadedYaml,
                                onCoreLoaded = { _profiles.value = updatedList },
                            )
                        },
                        onSuccess = {
                            feedbackEnv.showToast(successToast(createdProfile))
                            Result.success(Unit)
                        },
                        onRollback = { failure, cause ->
                            val rollbackErrors = mutableListOf<String>()
                            profileStore
                                .deleteProfile(createdProfile.id)
                                .onSuccess { (afterDelete, fallbackActive) ->
                                    val restoredList =
                                        if (
                                            previousSelectedId != null &&
                                            afterDelete.any { it.id == previousSelectedId } &&
                                            fallbackActive?.id != previousSelectedId
                                        ) {
                                            profileStore
                                                .selectProfile(previousSelectedId)
                                                .map { it.first }
                                                .getOrElse { err ->
                                                    rollbackErrors.add(err.message ?: "恢复原配置选中状态失败")
                                                    afterDelete
                                                }
                                        } else {
                                            afterDelete
                                        }
                                    _profiles.value = restoredList
                                }.onFailure { err ->
                                    rollbackErrors.add(err.message ?: "清理临时配置失败")
                                }
                            if (failure == WriteTransactionFailure.CANCELLED) {
                                Result.failure(cause ?: CancellationException("导入已取消"))
                            } else {
                                val detail =
                                    cause?.message?.takeIf { it.isNotBlank() }
                                        ?: coreEnv.lastCoreLoadError()?.takeIf { it.isNotBlank() }
                                val baseMsg =
                                    if (detail != null) {
                                        "内核加载配置失败，未导入列表：$detail"
                                    } else {
                                        "内核加载配置失败，未导入列表，请检查链接或 YAML 内容"
                                    }
                                val msg =
                                    if (rollbackErrors.isNotEmpty()) {
                                        "$baseMsg（回滚失败：${rollbackErrors.joinToString("；")}）"
                                    } else {
                                        baseMsg
                                    }
                                feedbackEnv.showToast(msg, long = true)
                                Result.failure(IllegalStateException(msg, cause))
                            }
                        },
                    )
                } finally {
                    _isAddingProfile.value = false
                }
            }
        deferred.invokeOnCompletion { _isAddingProfile.value = false }
        return deferred.await()
    }

    private suspend fun autoUpdateStaleRemoteProfiles() {
        val now = nowMillis()
        val staleRemoteIds =
            _profiles.value
                .filter { profile ->
                    isRemoteUrl(profile.url) && (now - profile.updatedAt) >= MainCoordinator.AUTO_UPDATE_INTERVAL_MS
                }.map { it.id }

        if (staleRemoteIds.isEmpty()) return
        updateProfilesConcurrently(staleRemoteIds, silent = true)
    }

    private suspend fun updateProfilesConcurrently(
        profileIds: List<String>,
        silent: Boolean,
        maxConcurrency: Int = MainCoordinator.MAX_CONCURRENT_PROFILE_UPDATES,
    ): List<Boolean> =
        supervisorScope {
            val semaphore = Semaphore(maxConcurrency)
            profileIds
                .map { profileId ->
                    async {
                        semaphore.withPermit {
                            // 单项异常不取消兄弟更新任务，由 updateProfileInternal 的 finally 清理忙碌状态
                            runSuspendCatching {
                                updateProfileInternal(profileId, silent = silent)
                            }.getOrDefault(false)
                        }
                    }
                }.awaitAll()
        }

    private suspend fun updateProfileInternal(
        profileId: String,
        silent: Boolean,
    ): Boolean {
        if (!tryAcquireBusyProfile(profileId)) return false
        return try {
            val result = profileStore.updateProfile(profileId)
            var ok = false
            result
                .onSuccess { (_, updatedProfile) ->
                    var stillPresent = false
                    _profiles.update { current ->
                        if (current.any { it.id == updatedProfile.id }) {
                            stillPresent = true
                            current.map { if (it.id == updatedProfile.id) updatedProfile else it }
                        } else {
                            stillPresent = false
                            current
                        }
                    }
                    if (!stillPresent) {
                        return@onSuccess
                    }
                    ok =
                        if (updatedProfile.isSelected) {
                            applyWithTransactionRollback(
                                apply = {
                                    applyActiveProfilePath(
                                        filePath = updatedProfile.filePath,
                                        profileId = updatedProfile.id,
                                        toastOnFailure = !silent,
                                    )
                                },
                                onSuccess = {
                                    if (!silent) {
                                        feedbackEnv.showToast("配置更新成功")
                                    }
                                    true
                                },
                                onRollback = { failure, _ ->
                                    val rolledBack = profileStore.restoreProfileBackup(profileId)
                                    if (rolledBack.isSuccess) {
                                        val restored = rolledBack.getOrNull() ?: updatedProfile
                                        val refreshedList =
                                            runSuspendCatching { profileStore.loadProfiles() }
                                                .getOrNull()
                                                ?.takeIf { list -> list.any { it.id == restored.id } }
                                        if (refreshedList != null) {
                                            _profiles.value = refreshedList
                                        } else {
                                            _profiles.update { current ->
                                                current.map { if (it.id == restored.id) restored else it }
                                            }
                                        }
                                        applyActiveProfilePath(
                                            filePath = restored.filePath,
                                            profileId = restored.id,
                                            toastOnFailure = false,
                                        )
                                        if (!silent && failure != WriteTransactionFailure.CANCELLED) {
                                            feedbackEnv.showToast("配置加载失败，已自动恢复到更新前版本", long = true)
                                        }
                                    } else if (!silent && failure == WriteTransactionFailure.FAILED_WITH_EXCEPTION) {
                                        feedbackEnv.showToast("配置加载失败，且恢复备份失败", long = true)
                                    }
                                    false
                                },
                            )
                        } else {
                            if (!silent) {
                                feedbackEnv.showToast("配置更新成功")
                            }
                            true
                        }
                }.onFailure { err ->
                    if (!silent) {
                        feedbackEnv.showToast(err.message ?: "更新失败", long = true)
                    }
                }
            ok
        } finally {
            _busyProfileIds.update { it - profileId }
        }
    }

    private fun tryAcquireBusyProfile(profileId: String): Boolean {
        while (true) {
            val current = _busyProfileIds.value
            if (profileId in current) return false
            if (_busyProfileIds.compareAndSet(current, current + profileId)) return true
        }
    }

    private suspend fun rollbackSelectedProfile(
        previousSelectedId: String?,
        failedProfileId: String,
        currentList: List<Profile>,
        previousProfiles: List<Profile>,
    ) {
        withContext(NonCancellable) {
            if (previousSelectedId != null &&
                previousSelectedId != failedProfileId &&
                currentList.any { it.id == previousSelectedId }
            ) {
                val restoredList =
                    profileStore
                        .selectProfile(previousSelectedId)
                        .map { it.first }
                        .getOrElse { previousProfiles }
                _profiles.value = restoredList
            } else if (previousSelectedId != failedProfileId) {
                _profiles.value = previousProfiles
            }
        }
    }

    private enum class WriteTransactionFailure {
        LOAD_RETURNED_FALSE,
        CANCELLED,
        FAILED_WITH_EXCEPTION,
    }

    /**
     * 统一封装配置写入后的内核加载与 [NonCancellable] 回滚边界：
     * 集中处理加载返回 `false`、协程取消（回滚后原样重抛 [CancellationException]）以及非取消异常三种失败路径。
     */
    private suspend fun <T> applyWithTransactionRollback(
        apply: suspend () -> Boolean,
        onSuccess: suspend () -> T,
        onRollback: suspend (failure: WriteTransactionFailure, cause: Throwable?) -> T,
    ): T {
        val applied =
            try {
                apply()
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    onRollback(WriteTransactionFailure.CANCELLED, ce)
                }
                throw ce
            } catch (e: Exception) {
                return withContext(NonCancellable) {
                    onRollback(WriteTransactionFailure.FAILED_WITH_EXCEPTION, e)
                }
            }
        return if (applied) {
            onSuccess()
        } else {
            withContext(NonCancellable) {
                onRollback(WriteTransactionFailure.LOAD_RETURNED_FALSE, null)
            }
        }
    }

    private suspend fun applyActiveProfilePath(
        filePath: String,
        profileId: String? = null,
        toastOnFailure: Boolean = true,
        preloadedYaml: String? = null,
        onCoreLoaded: (() -> Unit)? = null,
    ): Boolean {
        val (loaded, preParsed) =
            coroutineScope {
                val loadDeferred = async { coreEnv.loadCoreConfig(filePath) }
                val parseDeferred =
                    async(ioDispatcher) {
                        proxyGroupCoordinator.preparseProxyGroups(
                            filePath = filePath,
                            profileId = profileId,
                            resolveProfileIdByPath = ::resolveProfileIdByPath,
                            preloadedYaml = preloadedYaml,
                        )
                    }
                val isLoaded = loadDeferred.await()
                if (!isLoaded) {
                    parseDeferred.cancel()
                    false to null
                } else {
                    true to parseDeferred.await()
                }
            }
        if (!loaded) {
            if (toastOnFailure) {
                val detail = coreEnv.lastCoreLoadError()?.takeIf { it.isNotBlank() }
                val msg =
                    if (detail != null) {
                        "内核加载配置失败：$detail"
                    } else {
                        "内核加载配置失败，请检查 YAML 语法或代理节点字段"
                    }
                feedbackEnv.showToast(msg, long = true)
            }
            return false
        }
        onCoreLoaded?.invoke()
        proxyGroupCoordinator.resetForConfigChange()
        if (preParsed != null) {
            proxyGroupCoordinator.commitParsedProxyGroups(preParsed, resetDelayEpoch = false)
        }
        proxyGroupCoordinator.syncSelectorsToCore()
        proxyGroupCoordinator.syncLiveProxyGroupsFromCore()
        if (vpnEnv.isVpnRunning) {
            runSuspendCatching { onCloseAllConnections() }
        }
        proxyGroupCoordinator.scheduleWarmUpPrimaryGroupDelays()
        return true
    }

    private suspend fun persistAndApplyProfileYaml(
        profileId: String,
        sanitizedYaml: String,
    ): Boolean {
        val savedProfile =
            profileStore.writeProfileYaml(profileId, sanitizedYaml).getOrElse { err ->
                feedbackEnv.showToast(err.message ?: "配置文件保存失败", long = true)
                return false
            } ?: return false
        if (!savedProfile.isSelected) {
            return true
        }
        return applyWithTransactionRollback(
            apply = {
                applyActiveProfilePath(
                    filePath = savedProfile.filePath,
                    profileId = savedProfile.id,
                    toastOnFailure = true,
                    preloadedYaml = sanitizedYaml,
                )
            },
            onSuccess = { true },
            onRollback = { failure, _ ->
                val rolledBack = profileStore.restoreProfileBackup(profileId)
                if (rolledBack.isSuccess) {
                    val restored = rolledBack.getOrNull() ?: savedProfile
                    applyActiveProfilePath(restored.filePath, profileId = restored.id, toastOnFailure = false)
                    if (failure != WriteTransactionFailure.CANCELLED) {
                        feedbackEnv.showToast("配置加载失败，已自动恢复到修改前版本", long = true)
                    }
                }
                false
            },
        )
    }

    private fun resolveProfileIdByPath(filePath: String): String? = _profiles.value.find { it.filePath == filePath }?.id

    private fun isRemoteUrl(url: String): Boolean {
        val clean = url.trim()
        return clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)
    }
}
