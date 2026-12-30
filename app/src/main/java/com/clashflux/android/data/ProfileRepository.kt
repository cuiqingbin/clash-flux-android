package com.clashflux.android.data

import android.annotation.SuppressLint
import android.content.Context
import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.NetworkClients
import com.clashflux.android.core.VlessParser
import com.clashflux.android.core.awaitResponse
import com.clashflux.android.core.runSuspendCatching
import com.clashflux.android.model.Profile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

data class SubscriptionUserInfo(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireTimestamp: Long = 0L
)

data class ResolvedConfigPayload(
    val yamlContent: String,
    val inferredName: String?,
    val userInfo: SubscriptionUserInfo = SubscriptionUserInfo(),
    val errorMessage: String? = null
)

interface ProfileStore {
    suspend fun loadProfiles(): List<Profile>
    suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>>
    suspend fun addProfile(nameInput: String, rawInput: String): Result<Pair<List<Profile>, Profile>>
    suspend fun importLocalYamlProfile(nameInput: String, yamlText: String): Result<Pair<List<Profile>, Profile>>
    suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>>
    suspend fun editProfileInfo(profileId: String, name: String, url: String): Result<List<Profile>>
    suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>>
    suspend fun readProfileYaml(profileId: String): String
    suspend fun writeProfileYaml(profileId: String, content: String): Result<Profile?>
    suspend fun hasProfileBackup(profileId: String): Boolean
    suspend fun restoreProfileBackup(profileId: String): Result<Profile>
}

class ProfileRepository @JvmOverloads internal constructor(
    private val baseDir: File,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val allowCleartextForTesting: Boolean = false
) : ProfileStore {

    private constructor(context: Context) : this(context.applicationContext.filesDir)

    private val json = Json { ignoreUnknownKeys = true }
    private val storageMutex = Mutex()
    @Volatile
    private var unrecoveredCorruptIndexName: String? = null

    private val profilesIndexFile: File
        get() = File(baseDir, "profiles.json")

    private val profilesIndexBackupFile: File
        get() = backupFileFor(profilesIndexFile)

    private val profilesDir: File
        get() = File(baseDir, "profiles").apply { mkdirs() }

    override suspend fun loadProfiles(): List<Profile> = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            readProfilesUnlocked(failOnUnrecoverableCorruption = false)
        }
    }

    override suspend fun selectProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                storageMutex.withLock {
                    val current = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                    val updated = current.map { it.copy(isSelected = it.id == profileId) }
                    writeProfilesUnlocked(updated)
                    updated to updated.find { it.isSelected }
                }
            }
        }

    override suspend fun addProfile(nameInput: String, rawInput: String): Result<Pair<List<Profile>, Profile>> =
        withContext(Dispatchers.IO) {
            val cleanInput = ClashConfigEditor.sanitizeYaml(rawInput).trim()
            if (cleanInput.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("请输入有效的订阅或节点链接"))
            }

            val cleanNameInput = stripSingleLineControl(nameInput)
            val resolved = fetchAndResolveConfig(cleanInput, cleanNameInput.ifBlank { "订阅配置" })
            if (resolved.yamlContent.isBlank()) {
                val msg = resolved.errorMessage ?: "未能解析出有效代理节点，请检查链接或 YAML 格式"
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val finalName = cleanNameInput.ifBlank {
                resolved.inferredName ?: deriveNameFromInput(cleanInput)
            }

            storageMutex.withLock {
                persistNewProfileLocked(
                    finalName = finalName,
                    url = cleanInput,
                    yamlContent = resolved.yamlContent,
                    userInfo = resolved.userInfo
                )
            }
        }

    override suspend fun importLocalYamlProfile(nameInput: String, yamlText: String): Result<Pair<List<Profile>, Profile>> =
        withContext(Dispatchers.IO) {
            val sanitized = ClashConfigEditor.sanitizeYaml(yamlText).trim()
            if (sanitized.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("所选文件内容为空"))
            }

            val cleanName = stripSingleLineControl(nameInput).ifBlank { "本地导入配置" }
            val resolvedYaml = VlessParser.parseToClashYaml(sanitized, cleanName).ifBlank { sanitized }
            val syntaxError = ClashConfigEditor.validateYamlSyntax(resolvedYaml)
            if (syntaxError != null) {
                return@withContext Result.failure(IllegalArgumentException(syntaxError))
            }

            storageMutex.withLock {
                persistNewProfileLocked(
                    finalName = cleanName,
                    url = "",
                    yamlContent = resolvedYaml
                )
            }
        }

    private fun persistNewProfileLocked(
        finalName: String,
        url: String,
        yamlContent: String,
        userInfo: SubscriptionUserInfo = SubscriptionUserInfo()
    ): Result<Pair<List<Profile>, Profile>> {
        val id = UUID.randomUUID().toString()
        val yamlFile = File(profilesDir, "$id.yaml")
        var yamlWritten = false
        return try {
            val current = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            writeTextAtomic(yamlFile, yamlContent)
            yamlWritten = true
            if (!yamlFile.exists() || yamlFile.length() == 0L) {
                runCatching { yamlFile.delete() }
                return Result.failure(IllegalStateException("写入配置文件失败"))
            }

            val newProfile = Profile(
                id = id,
                name = finalName,
                url = url,
                filePath = yamlFile.absolutePath,
                updatedAt = System.currentTimeMillis(),
                uploadBytes = userInfo.uploadBytes,
                downloadBytes = userInfo.downloadBytes,
                totalBytes = userInfo.totalBytes,
                expireTimestamp = userInfo.expireTimestamp,
                isSelected = true
            )

            val updated = current.map { it.copy(isSelected = false) } + newProfile
            writeProfilesUnlocked(updated)
            Result.success(updated to newProfile)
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

    private data class YamlFileSnapshot(
        val exists: Boolean,
        val isFile: Boolean,
        val lastModified: Long,
        val length: Long
    )

    private fun snapshotYamlFile(file: File): YamlFileSnapshot {
        val exists = file.exists()
        val isFile = exists && file.isFile
        return YamlFileSnapshot(
            exists = exists,
            isFile = isFile,
            lastModified = if (exists) file.lastModified() else 0L,
            length = if (isFile) file.length() else 0L
        )
    }

    override suspend fun updateProfile(profileId: String): Result<Pair<List<Profile>, Profile>> =
        withContext(Dispatchers.IO) {
            val targetResult = runSuspendCatching {
                storageMutex.withLock {
                    readProfilesUnlocked(failOnUnrecoverableCorruption = true).find { it.id == profileId }
                }
            }
            val target = targetResult.getOrElse { err ->
                return@withContext Result.failure(err)
            } ?: return@withContext Result.failure(IllegalStateException("未找到该配置"))

            val cleanUrl = ClashConfigEditor.sanitizeYaml(target.url).trim()
            if (cleanUrl.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("订阅链接为空，无法更新"))
            }

            val resolved = fetchAndResolveConfig(cleanUrl, target.name)
            if (resolved.yamlContent.isBlank()) {
                val msg = resolved.errorMessage ?: "更新未获取到有效节点"
                return@withContext Result.failure(IllegalStateException(msg))
            }

            runSuspendCatching {
                var attempt = 0
                while (true) {
                    // 阶段一：短持有 storageMutex，确认配置未被删除并记录目标 YAML 快照指纹
                    val (yamlFile, expectedSnapshot) = storageMutex.withLock {
                        val currentProfile = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                            .find { it.id == profileId }
                            ?: throw IllegalStateException("未找到该配置")
                        val file = File(currentProfile.filePath).also { it.parentFile?.mkdirs() }
                        file to snapshotYamlFile(file)
                    }

                    // 阶段二：锁外读取旧配置、快速短路或解析自定义规则并合并新订阅
                    var previousYaml: String? = null
                    val existingCustomRules = if (expectedSnapshot.exists) {
                        val oldText = yamlFile.readText()
                        previousYaml = oldText
                        val mayHaveCustomRule = oldText.contains('#') &&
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

                    // 阶段三：再次短持有 storageMutex，校验配置未被删除且指纹未变化后备份并原子写入
                    val committed = storageMutex.withLock {
                        val current = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                        val latestProfile = current.find { it.id == profileId }
                            ?: throw IllegalStateException("未找到该配置")
                        val latestFile = File(latestProfile.filePath).also { it.parentFile?.mkdirs() }
                        val currentSnapshot = snapshotYamlFile(latestFile)
                        if (latestFile.absolutePath != yamlFile.absolutePath || currentSnapshot != expectedSnapshot) {
                            null
                        } else {
                            var yamlWritten = false
                            try {
                                createBackupIfPresent(latestFile, finalYaml, existingContent = previousYaml)
                                writeTextAtomic(latestFile, finalYaml)
                                yamlWritten = true

                                val hasUserInfo = resolved.userInfo != SubscriptionUserInfo()
                                val updated = current.map { profile ->
                                    if (profile.id == profileId) {
                                        profile.copy(
                                            updatedAt = System.currentTimeMillis(),
                                            uploadBytes = if (hasUserInfo) resolved.userInfo.uploadBytes else profile.uploadBytes,
                                            downloadBytes = if (hasUserInfo) resolved.userInfo.downloadBytes else profile.downloadBytes,
                                            totalBytes = if (hasUserInfo) resolved.userInfo.totalBytes else profile.totalBytes,
                                            expireTimestamp = if (resolved.userInfo.expireTimestamp > 0L) {
                                                resolved.userInfo.expireTimestamp
                                            } else {
                                                profile.expireTimestamp
                                            }
                                        )
                                    } else {
                                        profile
                                    }
                                }
                                writeProfilesUnlocked(updated)
                                val refreshedTarget = updated.find { it.id == profileId } ?: latestProfile
                                updated to refreshedTarget
                            } catch (e: CancellationException) {
                                if (yamlWritten) {
                                    rollbackUpdatedYaml(latestFile, previousYaml)
                                }
                                throw e
                            } catch (e: Throwable) {
                                if (yamlWritten) {
                                    rollbackUpdatedYaml(latestFile, previousYaml)
                                }
                                throw e
                            }
                        }
                    }

                    if (committed != null) {
                        return@runSuspendCatching committed
                    }
                    if (attempt >= 1) {
                        throw IllegalStateException("配置文件在订阅更新合并期间被并发修改，请重试")
                    }
                    attempt++
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            }
        }

    private fun rollbackUpdatedYaml(yamlFile: File, previousYaml: String?) {
        val backup = backupFileFor(yamlFile)
        val restored = when {
            backup.exists() && backup.length() > 0L -> runCatching { backup.readText() }.getOrNull() ?: previousYaml
            else -> previousYaml
        }
        if (restored != null) {
            runCatching { writeTextAtomic(yamlFile, restored) }
        }
    }

    override suspend fun editProfileInfo(profileId: String, name: String, url: String): Result<List<Profile>> =
        withContext(Dispatchers.IO) {
            val cleanName = stripSingleLineControl(name).ifBlank { "订阅配置" }
            val cleanUrl = ClashConfigEditor.sanitizeYaml(url).trim()
            runSuspendCatching {
                storageMutex.withLock {
                    val updated = readProfilesUnlocked(failOnUnrecoverableCorruption = true).map {
                        if (it.id == profileId) it.copy(name = cleanName, url = cleanUrl) else it
                    }
                    writeProfilesUnlocked(updated)
                    updated
                }
            }
        }

    override suspend fun deleteProfile(profileId: String): Result<Pair<List<Profile>, Profile?>> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                storageMutex.withLock {
                    val current = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                    val target = current.find { it.id == profileId }
                    if (target != null) {
                        val file = File(target.filePath)
                        runSuspendCatching { file.delete() }
                        runSuspendCatching { backupFileFor(file).delete() }
                    }

                    val remaining = current.filterNot { it.id == profileId }
                    val finalUpdated = if (remaining.isNotEmpty() && remaining.none { it.isSelected }) {
                        remaining.mapIndexed { idx, p -> p.copy(isSelected = idx == 0) }
                    } else {
                        remaining
                    }
                    writeProfilesUnlocked(finalUpdated)
                    finalUpdated to finalUpdated.find { it.isSelected }
                }
            }
        }

    override suspend fun readProfileYaml(profileId: String): String = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val profile = readProfilesUnlocked(failOnUnrecoverableCorruption = false)
                .find { it.id == profileId }
                ?: return@withLock ""
            val file = File(profile.filePath)
            if (file.exists()) ClashConfigEditor.sanitizeYaml(file.readText()) else ""
        }
    }

    override suspend fun writeProfileYaml(profileId: String, content: String): Result<Profile?> =
        withContext(Dispatchers.IO) {
            val sanitized = ClashConfigEditor.sanitizeYaml(content)
            runSuspendCatching {
                storageMutex.withLock {
                    val list = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                    val profile = list.find { it.id == profileId } ?: return@withLock null
                    val file = File(profile.filePath).also { it.parentFile?.mkdirs() }
                    createBackupIfPresent(file, sanitized)
                    writeTextAtomic(file, sanitized)
                    profile
                }
            }
        }

    override suspend fun hasProfileBackup(profileId: String): Boolean = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val profile = readProfilesUnlocked(failOnUnrecoverableCorruption = false)
                .find { it.id == profileId }
                ?: return@withLock false
            val bak = backupFileFor(File(profile.filePath))
            bak.exists() && bak.length() > 0L
        }
    }

    override suspend fun restoreProfileBackup(profileId: String): Result<Profile> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            var attempt = 0
            while (true) {
                // 阶段一：短持有 storageMutex，定位备份并记录快照指纹
                val (bak, expectedFingerprint) = storageMutex.withLock {
                    val profile = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                        .find { it.id == profileId }
                        ?: throw IllegalStateException("未找到该配置")
                    val target = File(profile.filePath)
                    val backupFile = backupFileFor(target)
                    if (!backupFile.exists() || backupFile.length() == 0L) {
                        throw IllegalStateException("暂无可恢复的备份文件")
                    }
                    backupFile to (backupFile.lastModified() to backupFile.length())
                }

                // 阶段二：锁外读取、净化并流式校验备份内容，避免阻塞并发配置读写
                val backupYaml = ClashConfigEditor.sanitizeYaml(bak.readText())
                val syntaxErr = ClashConfigEditor.validateYamlSyntax(backupYaml)
                if (syntaxErr != null) {
                    throw IllegalStateException("备份文件校验失败: $syntaxErr")
                }

                // 阶段三：再次短持有 storageMutex，校验指纹未变化后原子恢复并清理备份
                val committed = storageMutex.withLock {
                    val latestProfile = readProfilesUnlocked(failOnUnrecoverableCorruption = true)
                        .find { it.id == profileId }
                        ?: throw IllegalStateException("未找到该配置")
                    val latestTarget = File(latestProfile.filePath)
                    val latestBak = backupFileFor(latestTarget)
                    if (!latestBak.exists() || latestBak.length() == 0L) {
                        throw IllegalStateException("暂无可恢复的备份文件")
                    }
                    val currentFingerprint = latestBak.lastModified() to latestBak.length()
                    if (latestBak.absolutePath != bak.absolutePath || currentFingerprint != expectedFingerprint) {
                        null
                    } else {
                        writeTextAtomic(latestTarget, backupYaml)
                        runSuspendCatching { latestBak.delete() }
                        latestProfile
                    }
                }
                if (committed != null) {
                    return@runSuspendCatching committed
                }
                if (attempt >= 1) {
                    throw IllegalStateException("备份文件在校验期间被并发修改，请重试")
                }
                attempt++
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    /**
     * Resolves an input URL / node URI / YAML text into validated Clash YAML + optional metadata.
     * Shared by both [addProfile] and [updateProfile].
     */
    private suspend fun fetchAndResolveConfig(input: String, defaultName: String): ResolvedConfigPayload {
        if (VlessParser.isNodeUri(input)) {
            return ResolvedConfigPayload(
                yamlContent = VlessParser.parseToClashYaml(input, defaultName),
                inferredName = null
            )
        }

        if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
            if (!allowCleartextForTesting && input.startsWith("http://", ignoreCase = true)) {
                return ResolvedConfigPayload(
                    yamlContent = "",
                    inferredName = null,
                    errorMessage = "为保障传输安全，远程订阅仅支持 HTTPS 链接，请使用 https:// 开头"
                )
            }
            val initialUrl = input.toHttpUrlOrNull() ?: return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = "订阅链接格式无效"
            )
            return fetchRemoteSubscription(initialUrl, defaultName)
        }

        val resolvedYaml = VlessParser.parseToClashYaml(input, defaultName)
        if (resolvedYaml.isBlank()) {
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = "未能解析出有效代理节点，请检查链接或 YAML 格式"
            )
        }
        val syntaxError = ClashConfigEditor.validateYamlSyntax(resolvedYaml)
        if (syntaxError != null) {
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = syntaxError
            )
        }
        return ResolvedConfigPayload(
            yamlContent = resolvedYaml,
            inferredName = null
        )
    }

    private suspend fun fetchRemoteSubscription(initialUrl: HttpUrl, defaultName: String): ResolvedConfigPayload {
        try {
            var currentUrl = initialUrl
            var redirectCount = 0

            while (true) {
                val request = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", "ClashMeta/1.18.0 ClashFlux/1.0.0 clash")
                    .build()

                var nextRedirectUrl: HttpUrl? = null
                val finalPayload: ResolvedConfigPayload? = httpClient.newCall(request).awaitResponse().use { response ->
                    if (response.code in REDIRECT_STATUS_CODES) {
                        if (redirectCount >= MAX_REDIRECT_HOPS) {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "订阅重定向次数过多（超过 $MAX_REDIRECT_HOPS 次）"
                            )
                        }
                        val location = response.header("Location")?.trim()
                        if (location.isNullOrEmpty()) {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "订阅重定向缺少目标地址"
                            )
                        }
                        val resolvedUrl = currentUrl.resolve(location)
                            ?: return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "订阅重定向目标地址无效"
                            )
                        if (resolvedUrl.scheme != "https" && resolvedUrl.scheme != "http") {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "不支持的订阅重定向协议: ${resolvedUrl.scheme}"
                            )
                        }
                        if (currentUrl.isHttps && !resolvedUrl.isHttps) {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "已拦截不安全的 HTTPS 到 HTTP 降级重定向"
                            )
                        }
                        if (!allowCleartextForTesting && !resolvedUrl.isHttps) {
                            return@use ResolvedConfigPayload(
                                yamlContent = "",
                                inferredName = null,
                                errorMessage = "为保障传输安全，订阅重定向仅支持 HTTPS 链接"
                            )
                        }
                        nextRedirectUrl = resolvedUrl
                        return@use null
                    }

                    if (!response.isSuccessful) {
                        return@use ResolvedConfigPayload(
                            yamlContent = "",
                            inferredName = null,
                            errorMessage = "订阅请求失败: HTTP ${response.code}"
                        )
                    }

                    val body = readBoundedUtf8(response.body).getOrElse { err ->
                        return@use ResolvedConfigPayload(
                            yamlContent = "",
                            inferredName = null,
                            errorMessage = err.message ?: "读取订阅响应失败"
                        )
                    }
                    val yaml = VlessParser.parseToClashYaml(body, defaultName)
                    if (yaml.isBlank()) {
                        return@use ResolvedConfigPayload(
                            yamlContent = "",
                            inferredName = null,
                            errorMessage = "订阅内容不包含有效的节点或 Clash 配置"
                        )
                    }
                    val syntaxError = ClashConfigEditor.validateYamlSyntax(yaml)
                    if (syntaxError != null) {
                        return@use ResolvedConfigPayload(
                            yamlContent = "",
                            inferredName = null,
                            errorMessage = syntaxError
                        )
                    }

                    val userInfo = parseSubscriptionUserInfo(response.header("Subscription-Userinfo"))
                    val headerName = parseContentDispositionName(response.header("Content-Disposition"))
                    ResolvedConfigPayload(
                        yamlContent = yaml,
                        inferredName = headerName,
                        userInfo = userInfo,
                        errorMessage = null
                    )
                }

                if (finalPayload != null) {
                    return finalPayload
                }
                currentUrl = nextRedirectUrl ?: return ResolvedConfigPayload(
                    yamlContent = "",
                    inferredName = null,
                    errorMessage = "订阅重定向处理异常"
                )
                redirectCount++
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ResolvedConfigPayload(
                yamlContent = "",
                inferredName = null,
                errorMessage = "网络错误: ${e.message}"
            )
        }
    }

    private fun readProfilesUnlocked(failOnUnrecoverableCorruption: Boolean = false): List<Profile> {
        val file = profilesIndexFile
        if (!file.exists()) {
            val quarantined = unrecoveredCorruptIndexName
            if (failOnUnrecoverableCorruption && quarantined != null) {
                throw IllegalStateException("配置索引已损坏且无可用备份（已隔离至 $quarantined），已拒绝静默覆盖")
            }
            return emptyList()
        }
        return try {
            val raw = file.readText()
            if (raw.isBlank()) {
                unrecoveredCorruptIndexName = null
                emptyList()
            } else {
                val parsed = json.decodeFromString<List<Profile>>(raw)
                unrecoveredCorruptIndexName = null
                parsed
            }
        } catch (e: Exception) {
            val corruptFile = quarantineCorruptIndexFile(file)
            val recovered = tryRecoverProfilesFromBackup(file)
            if (recovered != null) {
                unrecoveredCorruptIndexName = null
                recovered
            } else {
                val corruptName = corruptFile?.name ?: file.name
                unrecoveredCorruptIndexName = corruptName
                if (failOnUnrecoverableCorruption) {
                    throw IllegalStateException(
                        "配置索引 profiles.json 已损坏且无可用备份（已隔离至 $corruptName），已拒绝静默覆盖",
                        e
                    )
                }
                emptyList()
            }
        }
    }

    private fun quarantineCorruptIndexFile(file: File): File? {
        if (!file.exists()) return null
        val parent = file.parentFile ?: baseDir
        parent.mkdirs()
        val baseName = "${file.name}.corrupt.${System.currentTimeMillis()}"
        var target = File(parent, baseName)
        if (target.exists()) {
            target = File(parent, "$baseName.${UUID.randomUUID()}")
        }
        return runCatching {
            try {
                Files.move(
                    file.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            target
        }.getOrNull()
    }

    private fun tryRecoverProfilesFromBackup(indexFile: File): List<Profile>? {
        val backup = profilesIndexBackupFile
        if (!backup.exists() || backup.length() == 0L) return null
        return runCatching {
            val raw = backup.readText()
            if (raw.isBlank()) return@runCatching null
            val parsed = json.decodeFromString<List<Profile>>(raw)
            writeTextAtomic(indexFile, raw)
            parsed
        }.getOrNull()
    }

    private fun writeProfilesUnlocked(list: List<Profile>) {
        val encoded = json.encodeToString(list)
        val indexFile = profilesIndexFile
        if (indexFile.exists() && indexFile.length() > 0L) {
            val existing = runCatching { indexFile.readText() }.getOrNull()
            if (!existing.isNullOrBlank() && existing != encoded) {
                val existingValid = runCatching { json.decodeFromString<List<Profile>>(existing) }.isSuccess
                if (existingValid) {
                    writeTextAtomic(profilesIndexBackupFile, existing)
                }
            }
        }
        writeTextAtomic(indexFile, encoded)
        unrecoveredCorruptIndexName = null
    }

    private fun backupFileFor(target: File): File = File(target.parentFile, "${target.name}.bak")

    private fun createBackupIfPresent(
        target: File,
        nextContent: String,
        existingContent: String? = null
    ) {
        val existing = existingContent ?: run {
            if (!target.exists() || target.length() == 0L) return
            target.readText()
        }
        if (existing.isNotBlank() && existing != nextContent) {
            writeTextAtomic(backupFileFor(target), existing)
        }
    }

    private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Long = MAX_SUBSCRIPTION_BYTES): Result<String> {
        if (body == null) return Result.success("")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            return Result.failure(IllegalArgumentException("订阅响应超过 ${maxBytes / (1024 * 1024)}MB 大小限制"))
        }
        return runCatching {
            body.byteStream().use { input ->
                readBoundedUtf8Stream(input, maxBytes = maxBytes, errorLabel = "订阅响应")
            }
        }
    }

    companion object {
        const val MAX_SUBSCRIPTION_BYTES = 16L * 1024L * 1024L
        const val MAX_REDIRECT_HOPS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        internal fun defaultHttpClient(): OkHttpClient = NetworkClients.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(NetworkClients.publicOnlyDns())
            .addInterceptor(NetworkClients.publicOnlyHostInterceptor())
            .build()

        fun readBoundedUtf8Stream(
            stream: InputStream,
            maxBytes: Long = MAX_SUBSCRIPTION_BYTES,
            errorLabel: String = "配置文件"
        ): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("${errorLabel}超过 ${maxBytes / (1024 * 1024)}MB 大小限制")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }

        fun writeTextAtomic(target: File, content: String) {
            val parent = target.parentFile ?: target.absoluteFile.parentFile
            parent?.mkdirs()
            val tmp = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                tmp.writeText(content)
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (tmp.exists()) {
                    runCatching { tmp.delete() }
                }
            }
        }
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: ProfileRepository? = null

        fun getInstance(context: Context): ProfileRepository {
            return instance ?: synchronized(this) {
                instance ?: ProfileRepository(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Parses `Subscription-Userinfo` headers such as:
         * `upload=1024; download=2048; total=10737418240; expire=1790000000`
         * Normalizes [expireTimestamp] to epoch milliseconds cleanly.
         */
        fun parseSubscriptionUserInfo(header: String?): SubscriptionUserInfo {
            if (header.isNullOrBlank()) return SubscriptionUserInfo()
            var upload = 0L
            var download = 0L
            var total = 0L
            var expire = 0L

            header.split(";").forEach { part ->
                val eqIdx = part.indexOf('=')
                if (eqIdx > 0) {
                    val key = part.substring(0, eqIdx).trim().lowercase()
                    val value = part.substring(eqIdx + 1).trim().toLongOrNull() ?: 0L
                    when (key) {
                        "upload" -> upload = value.coerceAtLeast(0L)
                        "download" -> download = value.coerceAtLeast(0L)
                        "total" -> total = value.coerceAtLeast(0L)
                        "expire" -> {
                            expire = when {
                                value <= 0L -> 0L
                                value < 100_000_000_000L -> value * 1000L
                                else -> value
                            }
                        }
                    }
                }
            }
            return SubscriptionUserInfo(
                uploadBytes = upload,
                downloadBytes = download,
                totalBytes = total,
                expireTimestamp = expire
            )
        }

        fun deriveNameFromInput(rawInput: String): String {
            val clean = rawInput.trim()
            if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                return try {
                    URI(clean).host?.takeIf { it.isNotBlank() } ?: "远程订阅"
                } catch (_: Exception) {
                    "远程订阅"
                }
            }
            if (VlessParser.isNodeUri(clean)) {
                val firstLine = clean.lines().firstOrNull { it.isNotBlank() } ?: ""
                val hashPart = firstLine.substringAfter('#', "").trim()
                if (hashPart.isNotEmpty()) {
                    val decoded = VlessParser.percentDecodeUtf8(hashPart)
                    if (decoded.isNotBlank()) return decoded.take(32)
                }
                return "导入节点"
            }
            return "本地配置"
        }

        internal fun parseContentDispositionName(header: String?): String? {
            if (header.isNullOrBlank()) return null
            val filenameStar = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)""")
                .find(header)?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'')
            val rawName = filenameStar ?: Regex("""filename\s*=\s*"?([^";\r\n]+)"?""")
                .find(header)?.groupValues?.getOrNull(1)?.trim()
            val decoded = rawName?.let { VlessParser.percentDecodeUtf8(it) }
            return decoded?.removeSuffix(".yaml")?.removeSuffix(".yml")?.trim()?.takeIf { it.isNotBlank() }
        }

        private fun stripSingleLineControl(input: String): String {
            return input.filter { it >= ' ' }.trim()
        }

        /**
         * Builds the active runtime configuration for `files/clash/config.yaml` from a user's
         * profile YAML without mutating the source profile file.
         */
        fun prepareRuntimeYaml(
            rawProfileYaml: String,
            bypassLan: Boolean,
            mixedPort: Int = SettingsRepository.DEFAULT_MIXED_PORT,
            httpPort: Int = SettingsRepository.DEFAULT_HTTP_PORT,
            socksPort: Int = SettingsRepository.DEFAULT_SOCKS_PORT
        ): String {
            return ClashConfigEditor.prepareRuntimeYaml(
                rawProfileYaml = rawProfileYaml,
                bypassLan = bypassLan,
                mixedPort = mixedPort,
                httpPort = httpPort,
                socksPort = socksPort
            )
        }
    }
}
