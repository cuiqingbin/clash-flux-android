package com.clashflux.android.data

import android.content.Context
import com.clashflux.android.core.AtomicFileOps
import com.clashflux.android.core.resolveActiveProfileConfig
import com.clashflux.android.model.Profile
import java.io.File
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Convenience [Context] overload that binds [ProfileRepository.loadProfiles] into the pure
 * 3-level fallback resolver in `core`, avoiding any `core -> data.ProfileRepository` dependency.
 */
internal suspend fun resolveActiveProfileConfig(context: Context): Pair<String?, File>? {
    val appContext = context.applicationContext
    return resolveActiveProfileConfig(
        filesDir = appContext.filesDir,
        loadProfiles = { ProfileRepository.getInstance(appContext).loadProfiles() }
    )
}

/**
 * Manages `profiles.json` persistence, corruption quarantine, `.bak` index/YAML backup, and
 * rollback helpers for [ProfileRepository].
 */
internal class ProfileIndexStore(
    private val baseDir: File,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {

    @Volatile
    private var unrecoveredCorruptIndexName: String? = null

    private val profilesIndexFile: File
        get() = File(baseDir, "profiles.json")

    private val profilesIndexBackupFile: File
        get() = backupFileFor(profilesIndexFile)

    internal val profilesDir: File
        get() = File(baseDir, "profiles").apply { mkdirs() }

    internal fun readProfilesUnlocked(failOnUnrecoverableCorruption: Boolean = false): List<Profile> {
        val file = profilesIndexFile
        if (!file.exists()) {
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
        return try {
            val raw = file.readText()
            if (raw.isBlank()) {
                throw IllegalStateException("配置索引 profiles.json 为空或仅包含空白字符")
            }
            val parsed = json.decodeFromString<List<Profile>>(raw)
            unrecoveredCorruptIndexName = null
            parsed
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

    internal fun writeProfilesUnlocked(list: List<Profile>) {
        val encoded = json.encodeToString(list)
        val indexFile = profilesIndexFile
        if (indexFile.exists() && indexFile.length() > 0L) {
            val existing = runCatching { indexFile.readText() }.getOrNull()
            if (!existing.isNullOrBlank() && existing != encoded) {
                val existingValid = runCatching { json.decodeFromString<List<Profile>>(existing) }.isSuccess
                if (existingValid) {
                    AtomicFileOps.writeTextAtomic(profilesIndexBackupFile, existing)
                }
            }
        }
        AtomicFileOps.writeTextAtomic(indexFile, encoded)
        unrecoveredCorruptIndexName = null
    }

    internal data class YamlFileSnapshot(
        val exists: Boolean,
        val isFile: Boolean,
        val lastModified: Long,
        val length: Long
    )

    internal fun snapshotYamlFile(file: File): YamlFileSnapshot {
        val exists = file.exists()
        val isFile = exists && file.isFile
        return YamlFileSnapshot(
            exists = exists,
            isFile = isFile,
            lastModified = if (exists) file.lastModified() else 0L,
            length = if (isFile) file.length() else 0L
        )
    }

    internal fun backupFileFor(target: File): File = File(target.parentFile, "${target.name}.bak")

    internal fun createBackupIfPresent(
        target: File,
        nextContent: String,
        existingContent: String? = null
    ) {
        val existing = existingContent ?: run {
            if (!target.exists() || target.length() == 0L) return
            target.readText()
        }
        if (existing.isNotBlank() && existing != nextContent) {
            AtomicFileOps.writeTextAtomic(backupFileFor(target), existing)
        }
    }

    internal fun rollbackUpdatedYaml(yamlFile: File, previousYaml: String?) {
        if (previousYaml != null) {
            runCatching { AtomicFileOps.writeTextAtomic(yamlFile, previousYaml) }
        } else {
            runCatching { yamlFile.delete() }
        }
    }

    private fun findLatestQuarantinedCorruptIndexName(): String? {
        val prefix = "${profilesIndexFile.name}.corrupt."
        val candidates = baseDir.listFiles { entry ->
            entry.isFile && entry.name.startsWith(prefix)
        }.orEmpty()
        return candidates.maxWithOrNull(
            compareBy<File> { it.lastModified() }.thenBy { it.name }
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
            parsed
        }.getOrNull()
    }
}
