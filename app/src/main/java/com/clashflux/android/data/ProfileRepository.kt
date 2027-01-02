package com.clashflux.android.data

import android.annotation.SuppressLint
import android.content.Context
import com.clashflux.android.core.AtomicFileOps
import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.VlessParser
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class SubscriptionUserInfo(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireTimestamp: Long = 0L,
)

data class ResolvedConfigPayload(
    val yamlContent: String,
    val inferredName: String?,
    val userInfo: SubscriptionUserInfo = SubscriptionUserInfo(),
    val errorMessage: String? = null,
)

interface ProfileStore {
    suspend fun loadProfiles(): List<Profile>

    suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>>

    suspend fun addProfile(
        nameInput: String,
        rawInput: String,
    ): Result<Pair<List<Profile>, Profile>>

    suspend fun importLocalYamlProfile(
        nameInput: String,
        yamlText: String,
    ): Result<Pair<List<Profile>, Profile>>

    suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>>

    suspend fun editProfileInfo(
        profileId: String,
        name: String,
        url: String,
    ): Result<List<Profile>>

    suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>>

    suspend fun readProfileYaml(profileId: String): String

    suspend fun readProfileYamlResult(profileId: String): Result<String> = runSuspendCatching { readProfileYaml(profileId) }

    suspend fun writeProfileYaml(
        profileId: String,
        content: String,
    ): Result<Profile?>

    suspend fun hasProfileBackup(profileId: String): Boolean

    suspend fun restoreProfileBackup(profileId: String): Result<Profile>
}

/**
 * 本地配置仓储编排门面。
 *
 * 具体子域职责已按领域拆分至同包 `internal` 协作者：
 * - [RemoteSubscriptionFetcher]：远程订阅抓取、重定向安全校验与有界流读取
 * - [SubscriptionHeaderParser]：订阅响应头与配置名解析
 * - [ProfileIndexStore]：`profiles.json` 读写、损坏隔离与备份恢复
 */
class ProfileRepository
    @JvmOverloads
    internal constructor(
        private val baseDir: File,
        private val httpClient: OkHttpClient = defaultHttpClient(),
        private val allowCleartextForTesting: Boolean = false,
    ) : ProfileStore {
        private constructor(context: Context) : this(context.applicationContext.filesDir)

        private val storageMutex = Mutex()
        private val profileWriteMutexes = ConcurrentHashMap<String, Mutex>()
        private val indexStore = ProfileIndexStore(baseDir)
        private val subscriptionFetcher = RemoteSubscriptionFetcher(httpClient, allowCleartextForTesting)

        private sealed interface WriteCommitOutcome {
            data class Success(
                val profile: Profile,
            ) : WriteCommitOutcome

            data object Deleted : WriteCommitOutcome

            data object Conflict : WriteCommitOutcome
        }

        private fun mutexForProfile(profileId: String): Mutex = profileWriteMutexes.computeIfAbsent(profileId) { Mutex() }

        internal fun hasProfileWriteMutexForTesting(profileId: String): Boolean = profileWriteMutexes.containsKey(profileId)

        internal fun indexWriteDiskReadCountForTesting(): Int = indexStore.indexWriteDiskReadCountForTesting.get()

        internal fun resetIndexWriteDiskReadCountForTesting() {
            indexStore.indexWriteDiskReadCountForTesting.set(0)
        }

        override suspend fun loadProfiles(): List<Profile> =
            withContext(Dispatchers.IO) {
                storageMutex.withLock {
                    indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = false)
                }
            }

        override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> =
            withContext(Dispatchers.IO) {
                runSuspendCatching {
                    storageMutex.withLock {
                        val current = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                        val updated = current.map { it.copy(isSelected = it.id == profileId) }
                        indexStore.writeProfilesUnlocked(updated)
                        updated to updated.find { it.isSelected }
                    }
                }
            }

        override suspend fun addProfile(
            nameInput: String,
            rawInput: String,
        ): Result<Pair<List<Profile>, Profile>> =
            withContext(Dispatchers.IO) {
                val cleanInput = ClashConfigEditor.sanitizeYaml(rawInput).trim()
                if (cleanInput.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("请输入有效的订阅或节点链接"))
                }

                val cleanNameInput = SubscriptionHeaderParser.stripSingleLineControl(nameInput)
                val resolved =
                    subscriptionFetcher.fetchAndResolveConfig(
                        cleanInput,
                        cleanNameInput.ifBlank { "订阅配置" },
                    )
                if (resolved.yamlContent.isBlank()) {
                    val msg = resolved.errorMessage ?: "未能解析出有效代理节点，请检查链接或 YAML 格式"
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                val finalName =
                    cleanNameInput.ifBlank {
                        resolved.inferredName ?: deriveNameFromInput(cleanInput)
                    }

                persistNewProfile(
                    finalName = finalName,
                    url = cleanInput,
                    yamlContent = resolved.yamlContent,
                    userInfo = resolved.userInfo,
                )
            }

        override suspend fun importLocalYamlProfile(
            nameInput: String,
            yamlText: String,
        ): Result<Pair<List<Profile>, Profile>> =
            withContext(Dispatchers.IO) {
                val sanitized = ClashConfigEditor.sanitizeYaml(yamlText).trim()
                if (sanitized.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("所选文件内容为空"))
                }

                val cleanName = SubscriptionHeaderParser.stripSingleLineControl(nameInput).ifBlank { "本地导入配置" }
                val resolvedYaml = VlessParser.parseToClashYaml(sanitized, cleanName).ifBlank { sanitized }
                val syntaxError = ClashConfigEditor.validateYamlSyntax(resolvedYaml)
                if (syntaxError != null) {
                    return@withContext Result.failure(IllegalArgumentException(syntaxError))
                }

                persistNewProfile(
                    finalName = cleanName,
                    url = "",
                    yamlContent = resolvedYaml,
                )
            }

        private suspend fun persistNewProfile(
            finalName: String,
            url: String,
            yamlContent: String,
            userInfo: SubscriptionUserInfo = SubscriptionUserInfo(),
        ): Result<Pair<List<Profile>, Profile>> {
            val id = UUID.randomUUID().toString()
            val yamlFile = File(indexStore.profilesDir, "$id.yaml")
            var yamlWritten = false
            return try {
                // 先在全局锁外落盘新 YAML，避免大文件写入阻塞并发索引访问
                writeTextAtomic(yamlFile, yamlContent)
                yamlWritten = true
                if (!yamlFile.exists() || yamlFile.length() == 0L) {
                    runCatching { yamlFile.delete() }
                    return Result.failure(IllegalStateException("写入配置文件失败"))
                }

                storageMutex.withLock {
                    val current = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                    val newProfile =
                        Profile(
                            id = id,
                            name = finalName,
                            url = url,
                            filePath = yamlFile.absolutePath,
                            updatedAt = System.currentTimeMillis(),
                            uploadBytes = userInfo.uploadBytes,
                            downloadBytes = userInfo.downloadBytes,
                            totalBytes = userInfo.totalBytes,
                            expireTimestamp = userInfo.expireTimestamp,
                            isSelected = true,
                        )

                    val updated = current.map { it.copy(isSelected = false) } + newProfile
                    indexStore.writeProfilesUnlocked(updated)
                    Result.success(updated to newProfile)
                }
            } catch (e: CancellationException) {
                if (yamlWritten) {
                    runCatching { yamlFile.delete() }
                }
                throw e
            } catch (e: Throwable) {
                if (yamlWritten) {
                    runCatching { yamlFile.delete() }
                }
                Result.failure(e)
            }
        }

        override suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>> = updateProfileInternal(profileId = profileId)

        internal suspend fun updateProfileInternal(
            profileId: String,
            onAfterStageTwo: (suspend () -> Unit)? = null,
        ): Result<Pair<List<Profile>, Profile>> =
            withContext(Dispatchers.IO) {
                val targetResult =
                    runSuspendCatching {
                        storageMutex.withLock {
                            indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true).find { it.id == profileId }
                        }
                    }
                val target =
                    targetResult.getOrElse { err ->
                        return@withContext Result.failure(err)
                    } ?: return@withContext Result.failure(IllegalStateException("未找到该配置"))

                val cleanUrl = ClashConfigEditor.sanitizeYaml(target.url).trim()
                if (cleanUrl.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("订阅链接为空，无法更新"))
                }

                val resolved = subscriptionFetcher.fetchAndResolveConfig(cleanUrl, target.name)
                if (resolved.yamlContent.isBlank()) {
                    val msg = resolved.errorMessage ?: "更新未获取到有效节点"
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                runSuspendCatching {
                    // 严格遵守先按配置锁、后全局索引锁的单向锁序，防止与写删/恢复路径交错或死锁
                    val profileMutex = mutexForProfile(profileId)
                    var profileMissing = false
                    try {
                        profileMutex.withLock {
                            var attempt = 0
                            while (true) {
                                // 阶段一：短持有 storageMutex，确认配置未被删除并记录目标 YAML 快照指纹
                                val (yamlFile, expectedSnapshot) =
                                    storageMutex.withLock {
                                        val currentProfile =
                                            indexStore
                                                .readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                                .find { it.id == profileId }
                                        if (currentProfile == null) {
                                            profileMissing = true
                                            throw IllegalStateException("未找到该配置")
                                        }
                                        val file = File(currentProfile.filePath).also { it.parentFile?.mkdirs() }
                                        file to indexStore.snapshotYamlFile(file)
                                    }

                                // 阶段二：锁外读取旧配置、合并自定义规则，并将新配置与可选备份预写至同目录独立 .tmp 文件
                                var previousYaml: String? = null
                                val existingCustomRules =
                                    if (expectedSnapshot.exists) {
                                        val oldText = yamlFile.readText()
                                        previousYaml = oldText
                                        val mayHaveCustomRule =
                                            oldText.contains('#') &&
                                                oldText.contains("custom", ignoreCase = true)
                                        if (!mayHaveCustomRule) {
                                            emptyList()
                                        } else {
                                            val parsedRules = ClashConfigEditor.parseRules(oldText, generateIds = false)
                                            val customRules = parsedRules.filter { it.isCustom }
                                            if (oldText.contains("# custom", ignoreCase = true) && customRules.isEmpty()) {
                                                throw IllegalStateException("旧配置中的自定义规则解析失败，已中止更新")
                                            }
                                            customRules
                                        }
                                    } else {
                                        emptyList()
                                    }
                                val finalYaml = ClashConfigEditor.mergeCustomRules(resolved.yamlContent, existingCustomRules)

                                val parentDir = yamlFile.parentFile ?: indexStore.profilesDir
                                parentDir.mkdirs()
                                val stagedYamlTmp = File(parentDir, "${yamlFile.name}.${UUID.randomUUID()}.tmp")
                                var stagedBakTmp: File? = null
                                try {
                                    val oldYaml = previousYaml
                                    if (!oldYaml.isNullOrBlank() && oldYaml != finalYaml) {
                                        val bakFile = indexStore.backupFileFor(yamlFile)
                                        stagedBakTmp =
                                            File(parentDir, "${bakFile.name}.${UUID.randomUUID()}.tmp").also {
                                                it.writeText(oldYaml)
                                            }
                                    }
                                    stagedYamlTmp.writeText(finalYaml)
                                    onAfterStageTwo?.invoke()

                                    // 阶段三：短持有 storageMutex，校验指纹未变化后先落盘索引，再以 O(1) 原子重命名提交文件
                                    val committed =
                                        storageMutex.withLock {
                                            val current = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                            val latestProfile = current.find { it.id == profileId }
                                            if (latestProfile == null) {
                                                profileMissing = true
                                                throw IllegalStateException("未找到该配置")
                                            }
                                            val latestFile = File(latestProfile.filePath).also { it.parentFile?.mkdirs() }
                                            val currentSnapshot = indexStore.snapshotYamlFile(latestFile)
                                            if (latestFile.absolutePath != yamlFile.absolutePath || currentSnapshot != expectedSnapshot) {
                                                null
                                            } else {
                                                val hasUserInfo = resolved.userInfo != SubscriptionUserInfo()
                                                val updated =
                                                    current.map { profile ->
                                                        if (profile.id == profileId) {
                                                            profile.copy(
                                                                updatedAt = System.currentTimeMillis(),
                                                                uploadBytes = if (hasUserInfo) resolved.userInfo.uploadBytes else profile.uploadBytes,
                                                                downloadBytes = if (hasUserInfo) resolved.userInfo.downloadBytes else profile.downloadBytes,
                                                                totalBytes = if (hasUserInfo) resolved.userInfo.totalBytes else profile.totalBytes,
                                                                expireTimestamp =
                                                                    if (resolved.userInfo.expireTimestamp > 0L) {
                                                                        resolved.userInfo.expireTimestamp
                                                                    } else {
                                                                        profile.expireTimestamp
                                                                    },
                                                            )
                                                        } else {
                                                            profile
                                                        }
                                                    }
                                                indexStore.writeProfilesUnlocked(updated)
                                                try {
                                                    stagedBakTmp?.let { bakTmp ->
                                                        AtomicFileOps.moveAtomicOrReplace(bakTmp, indexStore.backupFileFor(latestFile))
                                                    }
                                                    AtomicFileOps.moveAtomicOrReplace(stagedYamlTmp, latestFile)
                                                } catch (e: Throwable) {
                                                    runCatching { indexStore.writeProfilesUnlocked(current) }
                                                    throw e
                                                }
                                                val refreshedTarget = updated.find { it.id == profileId } ?: latestProfile
                                                updated to refreshedTarget
                                            }
                                        }

                                    if (committed != null) {
                                        return@withLock committed
                                    }
                                    if (attempt >= 1) {
                                        throw IllegalStateException("配置文件在订阅更新合并期间被并发修改，请重试")
                                    }
                                    attempt++
                                } finally {
                                    if (stagedYamlTmp.exists()) runCatching { stagedYamlTmp.delete() }
                                    stagedBakTmp?.let { if (it.exists()) runCatching { it.delete() } }
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            error("Unreachable")
                        }
                    } finally {
                        if (profileMissing) {
                            profileWriteMutexes.remove(profileId, profileMutex)
                        }
                    }
                }
            }

        override suspend fun editProfileInfo(
            profileId: String,
            name: String,
            url: String,
        ): Result<List<Profile>> =
            withContext(Dispatchers.IO) {
                val cleanName = SubscriptionHeaderParser.stripSingleLineControl(name).ifBlank { "订阅配置" }
                val cleanUrl = ClashConfigEditor.sanitizeYaml(url).trim()
                runSuspendCatching {
                    storageMutex.withLock {
                        val updated =
                            indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true).map {
                                if (it.id == profileId) it.copy(name = cleanName, url = cleanUrl) else it
                            }
                        indexStore.writeProfilesUnlocked(updated)
                        updated
                    }
                }
            }

        override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> =
            withContext(Dispatchers.IO) {
                runSuspendCatching {
                    val profileMutex = mutexForProfile(profileId)
                    var deleted = false
                    val outcome =
                        profileMutex.withLock {
                            storageMutex.withLock {
                                val current = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                val target = current.find { it.id == profileId }

                                val remaining = current.filterNot { it.id == profileId }
                                val finalUpdated =
                                    if (remaining.isNotEmpty() && remaining.none { it.isSelected }) {
                                        remaining.mapIndexed { idx, p -> p.copy(isSelected = idx == 0) }
                                    } else {
                                        remaining
                                    }
                                indexStore.writeProfilesUnlocked(finalUpdated)

                                if (target != null) {
                                    val file = File(target.filePath)
                                    runSuspendCatching { file.delete() }
                                    runSuspendCatching { indexStore.backupFileFor(file).delete() }
                                }
                                deleted = true
                                finalUpdated to finalUpdated.find { it.isSelected }
                            }
                        }
                    // 仅在磁盘删除完成且离开临界区后，以引用比对方式安全清理锁条目
                    if (deleted) {
                        profileWriteMutexes.remove(profileId, profileMutex)
                    }
                    outcome
                }
            }

        override suspend fun readProfileYamlResult(profileId: String): Result<String> =
            withContext(Dispatchers.IO) {
                runSuspendCatching {
                    val file =
                        storageMutex.withLock {
                            val profile =
                                indexStore
                                    .readProfilesUnlocked(failOnUnrecoverableCorruption = false)
                                    .find { it.id == profileId }
                                    ?: throw NoSuchElementException("未找到该配置")
                            File(profile.filePath)
                        }
                    if (!file.exists()) {
                        throw FileNotFoundException("配置文件不存在: ${file.name}")
                    }
                    if (!file.isFile) {
                        throw IOException("配置路径不是有效文件: ${file.name}")
                    }
                    ClashConfigEditor.sanitizeYaml(file.readText())
                }
            }

        override suspend fun readProfileYaml(profileId: String): String = readProfileYamlResult(profileId).getOrDefault("")

        override suspend fun writeProfileYaml(
            profileId: String,
            content: String,
        ): Result<Profile?> = writeProfileYamlInternal(profileId = profileId, content = content)

        internal suspend fun writeProfileYamlInternal(
            profileId: String,
            content: String,
            onAfterStageTwo: (suspend () -> Unit)? = null,
        ): Result<Profile?> =
            withContext(Dispatchers.IO) {
                val sanitized = ClashConfigEditor.sanitizeYaml(content)
                runSuspendCatching {
                    val profileMutex = mutexForProfile(profileId)
                    var profileMissing = false
                    try {
                        profileMutex.withLock {
                            var attempt = 0
                            while (true) {
                                // 阶段一：短持 storageMutex，确认配置存在并记录目标 YAML 快照指纹
                                val stage1 =
                                    storageMutex.withLock {
                                        val list = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                        val profile = list.find { it.id == profileId }
                                        if (profile == null) {
                                            profileMissing = true
                                            return@withLock null
                                        }
                                        val file = File(profile.filePath).also { it.parentFile?.mkdirs() }
                                        file to indexStore.snapshotYamlFile(file)
                                    } ?: return@withLock null

                                val (yamlFile, expectedSnapshot) = stage1
                                val parentDir = yamlFile.parentFile ?: indexStore.profilesDir
                                parentDir.mkdirs()

                                // 阶段二：全局锁外读取旧内容并准备独立 .tmp 文件（新 YAML 与可选 .bak）
                                val stagedYamlTmp = File(parentDir, "${yamlFile.name}.${UUID.randomUUID()}.tmp")
                                var stagedBakTmp: File? = null
                                try {
                                    if (expectedSnapshot.exists && expectedSnapshot.isFile && expectedSnapshot.length > 0L) {
                                        val existingText = runCatching { yamlFile.readText() }.getOrNull()
                                        if (!existingText.isNullOrBlank() && existingText != sanitized) {
                                            val bakFile = indexStore.backupFileFor(yamlFile)
                                            stagedBakTmp =
                                                File(parentDir, "${bakFile.name}.${UUID.randomUUID()}.tmp").also {
                                                    it.writeText(existingText)
                                                }
                                        }
                                    }
                                    stagedYamlTmp.writeText(sanitized)
                                    onAfterStageTwo?.invoke()

                                    // 阶段三：短持 storageMutex，复核配置仍存在且指纹未变后原子重命名
                                    val committed =
                                        storageMutex.withLock {
                                            val latestProfile =
                                                indexStore
                                                    .readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                                    .find { it.id == profileId }
                                            if (latestProfile == null) {
                                                profileMissing = true
                                                return@withLock WriteCommitOutcome.Deleted
                                            }
                                            val latestFile = File(latestProfile.filePath).also { it.parentFile?.mkdirs() }
                                            val currentSnapshot = indexStore.snapshotYamlFile(latestFile)
                                            if (latestFile.absolutePath != yamlFile.absolutePath || currentSnapshot != expectedSnapshot) {
                                                return@withLock WriteCommitOutcome.Conflict
                                            }
                                            stagedBakTmp?.let { bakTmp ->
                                                AtomicFileOps.moveAtomicOrReplace(bakTmp, indexStore.backupFileFor(latestFile))
                                            }
                                            AtomicFileOps.moveAtomicOrReplace(stagedYamlTmp, latestFile)
                                            WriteCommitOutcome.Success(latestProfile)
                                        }

                                    when (committed) {
                                        is WriteCommitOutcome.Success -> {
                                            return@withLock committed.profile
                                        }

                                        WriteCommitOutcome.Deleted -> {
                                            return@withLock null
                                        }

                                        WriteCommitOutcome.Conflict -> {
                                            if (attempt >= 1) {
                                                throw IllegalStateException("配置文件在保存期间被并发修改，请重试")
                                            }
                                            attempt++
                                        }
                                    }
                                } finally {
                                    if (stagedYamlTmp.exists()) runCatching { stagedYamlTmp.delete() }
                                    stagedBakTmp?.let { if (it.exists()) runCatching { it.delete() } }
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            error("Unreachable")
                        }
                    } finally {
                        if (profileMissing) {
                            profileWriteMutexes.remove(profileId, profileMutex)
                        }
                    }
                }
            }

        override suspend fun hasProfileBackup(profileId: String): Boolean =
            withContext(Dispatchers.IO) {
                storageMutex.withLock {
                    val profile =
                        indexStore
                            .readProfilesUnlocked(failOnUnrecoverableCorruption = false)
                            .find { it.id == profileId }
                            ?: return@withLock false
                    val bak = indexStore.backupFileFor(File(profile.filePath))
                    bak.exists() && bak.length() > 0L
                }
            }

        override suspend fun restoreProfileBackup(profileId: String): Result<Profile> = restoreProfileBackupInternal(profileId = profileId)

        internal suspend fun restoreProfileBackupInternal(
            profileId: String,
            onAfterStageTwo: (suspend () -> Unit)? = null,
        ): Result<Profile> =
            withContext(Dispatchers.IO) {
                runSuspendCatching {
                    // 严格遵守先按配置锁、后全局索引锁的单向锁序，防止恢复备份与写删操作交错
                    val profileMutex = mutexForProfile(profileId)
                    var profileMissing = false
                    try {
                        profileMutex.withLock {
                            var attempt = 0
                            while (true) {
                                // 阶段一：短持有 storageMutex，定位目标文件与备份文件并记录快照指纹
                                val (target, bak, expectedFingerprint) =
                                    storageMutex.withLock {
                                        val profile =
                                            indexStore
                                                .readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                                .find { it.id == profileId }
                                        if (profile == null) {
                                            profileMissing = true
                                            throw IllegalStateException("未找到该配置")
                                        }
                                        val targetFile = File(profile.filePath).also { it.parentFile?.mkdirs() }
                                        val backupFile = indexStore.backupFileFor(targetFile)
                                        if (!backupFile.exists() || backupFile.length() == 0L) {
                                            throw IllegalStateException("暂无可恢复的备份文件")
                                        }
                                        Triple(targetFile, backupFile, backupFile.lastModified() to backupFile.length())
                                    }

                                // 阶段二：锁外读取、净化、校验备份内容，并预写至同目录独立 .tmp 文件
                                val backupYaml = ClashConfigEditor.sanitizeYaml(bak.readText())
                                val syntaxErr = ClashConfigEditor.validateYamlSyntax(backupYaml)
                                if (syntaxErr != null) {
                                    throw IllegalStateException("备份文件校验失败: $syntaxErr")
                                }

                                val parentDir = target.parentFile ?: indexStore.profilesDir
                                parentDir.mkdirs()
                                val stagedRestoreTmp = File(parentDir, "${target.name}.${UUID.randomUUID()}.tmp")
                                try {
                                    stagedRestoreTmp.writeText(backupYaml)
                                    onAfterStageTwo?.invoke()

                                    // 阶段三：再次短持有 storageMutex，校验路径与指纹未变化后 O(1) 原子重命名恢复并清理备份
                                    val committed =
                                        storageMutex.withLock {
                                            val latestProfile =
                                                indexStore
                                                    .readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                                                    .find { it.id == profileId }
                                            if (latestProfile == null) {
                                                profileMissing = true
                                                throw IllegalStateException("未找到该配置")
                                            }
                                            val latestTarget = File(latestProfile.filePath).also { it.parentFile?.mkdirs() }
                                            val latestBak = indexStore.backupFileFor(latestTarget)
                                            if (!latestBak.exists() || latestBak.length() == 0L) {
                                                throw IllegalStateException("暂无可恢复的备份文件")
                                            }
                                            val currentFingerprint = latestBak.lastModified() to latestBak.length()
                                            if (latestTarget.absolutePath != target.absolutePath ||
                                                latestBak.absolutePath != bak.absolutePath ||
                                                currentFingerprint != expectedFingerprint
                                            ) {
                                                null
                                            } else {
                                                AtomicFileOps.moveAtomicOrReplace(stagedRestoreTmp, latestTarget)
                                                runSuspendCatching { latestBak.delete() }
                                                latestProfile
                                            }
                                        }

                                    if (committed != null) {
                                        return@withLock committed
                                    }
                                    if (attempt >= 1) {
                                        throw IllegalStateException("备份文件在恢复期间被并发修改，请重试")
                                    }
                                    attempt++
                                } finally {
                                    if (stagedRestoreTmp.exists()) runCatching { stagedRestoreTmp.delete() }
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            error("Unreachable")
                        }
                    } finally {
                        if (profileMissing) {
                            profileWriteMutexes.remove(profileId, profileMutex)
                        }
                    }
                }
            }

        companion object {
            const val MAX_SUBSCRIPTION_BYTES = RemoteSubscriptionFetcher.MAX_SUBSCRIPTION_BYTES

            internal fun defaultHttpClient(): OkHttpClient = RemoteSubscriptionFetcher.defaultHttpClient()

            fun readBoundedUtf8Stream(
                stream: InputStream,
                maxBytes: Long = MAX_SUBSCRIPTION_BYTES,
                errorLabel: String = "配置文件",
            ): String = RemoteSubscriptionFetcher.readBoundedUtf8Stream(stream, maxBytes, errorLabel)

            fun writeTextAtomic(
                target: File,
                content: String,
            ) = AtomicFileOps.writeTextAtomic(target, content)

            @SuppressLint("StaticFieldLeak")
            @Volatile
            private var instance: ProfileRepository? = null

            fun getInstance(context: Context): ProfileRepository =
                instance ?: synchronized(this) {
                    instance ?: ProfileRepository(context.applicationContext).also { instance = it }
                }

            fun parseSubscriptionUserInfo(header: String?): SubscriptionUserInfo = SubscriptionHeaderParser.parseSubscriptionUserInfo(header)

            fun deriveNameFromInput(rawInput: String): String = SubscriptionHeaderParser.deriveNameFromInput(rawInput)

            internal fun parseContentDispositionName(header: String?): String? = SubscriptionHeaderParser.parseContentDispositionName(header)

            /**
             * Builds the active runtime configuration for `files/clash/config.yaml` from a user's
             * profile YAML without mutating the source profile file.
             */
            fun prepareRuntimeYaml(
                rawProfileYaml: String,
                bypassLan: Boolean,
                mixedPort: Int = SettingsRepository.DEFAULT_MIXED_PORT,
                httpPort: Int = SettingsRepository.DEFAULT_HTTP_PORT,
                socksPort: Int = SettingsRepository.DEFAULT_SOCKS_PORT,
            ): String =
                ClashConfigEditor.prepareRuntimeYaml(
                    rawProfileYaml = rawProfileYaml,
                    bypassLan = bypassLan,
                    mixedPort = mixedPort,
                    httpPort = httpPort,
                    socksPort = socksPort,
                )
        }
    }
