package com.clashflux.android.data

import android.content.Context
import com.clashflux.android.core.AtomicFileOps
import com.clashflux.android.core.resolveActiveProfileConfig
import com.clashflux.android.model.Profile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Convenience [Context] overload that binds [ProfileRepository.loadProfiles] into the pure
 * 3-level fallback resolver in `core`, avoiding any `core -> data.ProfileRepository` dependency.
 */
internal suspend fun resolveActiveProfileConfig(context: Context): Pair<String?, File>? {
    val appContext = context.applicationContext
    return resolveActiveProfileConfig(
        filesDir = appContext.filesDir,
        loadProfiles = { ProfileRepository.getInstance(appContext).loadProfiles() },
    )
}

/**
 * Manages `profiles.json` persistence, corruption quarantine, `.bak` index/YAML backup, and
 * rollback helpers for [ProfileRepository].
 */
internal class ProfileIndexStore(
    private val baseDir: File,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val readIndexText: (File) -> String = { it.readText() },
) {
    private data class CachedIndexSnapshot(
        val rawJson: String,
        val profiles: List<Profile>,
        val lastModified: Long,
        val length: Long,
    )

    @Volatile
    private var unrecoveredCorruptIndexName: String? = null

    private var cachedIndexSnapshot: CachedIndexSnapshot? = null
    internal val indexWriteDiskReadCountForTesting = AtomicInteger(0)

    private val profilesIndexFile: File
        get() = File(baseDir, "profiles.json")

    private val profilesIndexBackupFile: File
        get() = backupFileFor(profilesIndexFile)

    internal val profilesDir: File
        get() = File(baseDir, "profiles").apply { mkdirs() }

    internal fun readProfilesUnlocked(failOnUnrecoverableCorruption: Boolean = false): List<Profile> {
        val file = profilesIndexFile
        if (!file.exists()) {
            clearIndexCache()
            var quarantined = unrecoveredCorruptIndexName
            if (quarantined == null || !File(baseDir, quarantined).exists()) {
                quarantined = findLatestQuarantinedCorruptIndexName()
                unrecoveredCorruptIndexName = quarantined
            }
            if (failOnUnrecoverableCorruption && quarantined != null) {
                throw IllegalStateException("配置索引已损坏且无可用备份（已隔离至 $quarantined），已拒绝静默覆盖")
            }
            return emptyList()
        }
        val cached = cachedIndexSnapshot
        val currentLength = file.length()
        if (cached != null &&
            currentLength > 0L &&
            cached.lastModified == file.lastModified() &&
            cached.length == currentLength
        ) {
            unrecoveredCorruptIndexName = null
            return cached.profiles
        }
        val raw =
            try {
                readIndexText(file)
            } catch (e: IOException) {
                // 瞬时磁盘读取异常不得隔离正常的 profiles.json
                clearIndexCache()
                if (failOnUnrecoverableCorruption) {
                    throw e
                }
                return emptyList()
            }
        if (raw.isBlank()) {
            return handleCorruptIndexUnlocked(
                file = file,
                cause = IllegalStateException("配置索引 profiles.json 为空或仅包含空白字符"),
                failOnUnrecoverableCorruption = failOnUnrecoverableCorruption,
            )
        }
        return try {
            val parsed = json.decodeFromString<List<Profile>>(raw)
            updateIndexCache(file, raw, parsed)
            unrecoveredCorruptIndexName = null
            parsed
        } catch (e: SerializationException) {
            handleCorruptIndexUnlocked(
                file = file,
                cause = e,
                failOnUnrecoverableCorruption = failOnUnrecoverableCorruption,
            )
        }
    }

    private fun handleCorruptIndexUnlocked(
        file: File,
        cause: Exception,
        failOnUnrecoverableCorruption: Boolean,
    ): List<Profile> {
        clearIndexCache()
        val corruptFile = quarantineCorruptIndexFile(file)
        val recovered = tryRecoverProfilesFromBackup(file)
        if (recovered != null) {
            unrecoveredCorruptIndexName = null
            return recovered
        }
        val corruptName = corruptFile?.name ?: file.name
        unrecoveredCorruptIndexName = corruptName
        if (failOnUnrecoverableCorruption) {
            throw IllegalStateException(
                "配置索引 profiles.json 已损坏且无可用备份（已隔离至 $corruptName），已拒绝静默覆盖",
                cause,
            )
        }
        return emptyList()
    }

    internal fun writeProfilesUnlocked(list: List<Profile>) {
        val encoded = json.encodeToString(list)
        val indexFile = profilesIndexFile
        if (indexFile.exists() && indexFile.length() > 0L) {
            val cached = cachedIndexSnapshot
            val existing =
                if (cached != null &&
                    cached.lastModified == indexFile.lastModified() &&
                    cached.length == indexFile.length()
                ) {
                    cached.rawJson
                } else {
                    indexWriteDiskReadCountForTesting.incrementAndGet()
                    val diskRaw = runCatching { indexFile.readText() }.getOrNull()
                    if (!diskRaw.isNullOrBlank() &&
                        runCatching { json.decodeFromString<List<Profile>>(diskRaw) }.isSuccess
                    ) {
                        diskRaw
                    } else {
                        null
                    }
                }
            if (!existing.isNullOrBlank() && existing != encoded) {
                AtomicFileOps.writeTextAtomic(profilesIndexBackupFile, existing)
            }
        }
        AtomicFileOps.writeTextAtomic(indexFile, encoded)
        updateIndexCache(indexFile, encoded, list)
        unrecoveredCorruptIndexName = null
    }

    private fun updateIndexCache(
        indexFile: File,
        rawJson: String,
        profiles: List<Profile>,
    ) {
        cachedIndexSnapshot =
            CachedIndexSnapshot(
                rawJson = rawJson,
                profiles = profiles.toList(),
                lastModified = indexFile.lastModified(),
                length = indexFile.length(),
            )
    }

    private fun clearIndexCache() {
        cachedIndexSnapshot = null
    }

    internal data class YamlFileSnapshot(
        val exists: Boolean,
        val isFile: Boolean,
        val lastModified: Long,
        val length: Long,
    )

    internal fun snapshotYamlFile(file: File): YamlFileSnapshot {
        val exists = file.exists()
        val isFile = exists && file.isFile
        return YamlFileSnapshot(
            exists = exists,
            isFile = isFile,
            lastModified = if (exists) file.lastModified() else 0L,
            length = if (isFile) file.length() else 0L,
        )
    }

    internal fun backupFileFor(target: File): File = File(target.parentFile, "${target.name}.bak")

    internal fun createBackupIfPresent(
        target: File,
        nextContent: String,
        existingContent: String? = null,
    ) {
        val existing =
            existingContent ?: run {
                if (!target.exists() || target.length() == 0L) return
                target.readText()
            }
        if (existing.isNotBlank() && existing != nextContent) {
            AtomicFileOps.writeTextAtomic(backupFileFor(target), existing)
        }
    }

    internal fun rollbackUpdatedYaml(
        yamlFile: File,
        previousYaml: String?,
    ) {
        if (previousYaml != null) {
            runCatching { AtomicFileOps.writeTextAtomic(yamlFile, previousYaml) }
        } else {
            runCatching { yamlFile.delete() }
        }
    }

    private fun findLatestQuarantinedCorruptIndexName(): String? {
        val prefix = "${profilesIndexFile.name}.corrupt."
        val candidates =
            baseDir
                .listFiles { entry ->
                    entry.isFile && entry.name.startsWith(prefix)
                }.orEmpty()
        return candidates
            .maxWithOrNull(
                compareBy<File> { it.lastModified() }.thenBy { it.name },
            )?.name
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
            AtomicFileOps.moveAtomicOrReplace(file, target)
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
            AtomicFileOps.writeTextAtomic(indexFile, raw)
            updateIndexCache(indexFile, raw, parsed)
            parsed
        }.getOrNull()
    }
}
