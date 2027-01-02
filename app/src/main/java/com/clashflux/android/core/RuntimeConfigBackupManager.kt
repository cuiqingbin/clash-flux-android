package com.clashflux.android.core

import android.util.Log
import com.clashflux.android.data.AppSettings
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Manages runtime `config.yaml` backup, atomic rollback, cleanup, fingerprint calculation,
 * and default config generation for [MihomoCoreManager].
 */
internal object RuntimeConfigBackupManager {
    private const val TAG = "MihomoCoreManager"

    internal fun computeRuntimeSettingsHash(settings: AppSettings): Int {
        var result = settings.bypassLan.hashCode()
        result = 31 * result + settings.mixedPort
        result = 31 * result + settings.httpPort
        result = 31 * result + settings.socksPort
        result = 31 * result + settings.proxyMode.hashCode()
        result = 31 * result + settings.allowLan.hashCode()
        result = 31 * result + settings.ipv6Enabled.hashCode()
        result = 31 * result + settings.logLevel.hashCode()
        return result
    }

    internal fun buildConfigFingerprint(
        configFile: File,
        settings: AppSettings,
    ): MihomoCoreManager.LoadedConfigFingerprint {
        val canonicalPath = runCatching { configFile.canonicalPath }.getOrDefault(configFile.absolutePath)
        return MihomoCoreManager.LoadedConfigFingerprint(
            canonicalPath = canonicalPath,
            fileLength = configFile.length(),
            lastModified = configFile.lastModified(),
            runtimeSettingsHash = computeRuntimeSettingsHash(settings),
            bypassLan = settings.bypassLan,
            ipv6Enabled = settings.ipv6Enabled,
        )
    }

    /**
     * Prepares runtime YAML from [configFile] and atomically writes it to [targetFile].
     * Returns `null` on success, or an error message on failure (cleaning up [backupFile]).
     */
    internal fun prepareAndStageRuntimeConfig(
        configFile: File,
        targetFile: File,
        backupFile: File,
        settings: AppSettings,
    ): String? {
        return try {
            val rawText = configFile.readText()
            val runtimeYaml =
                ClashConfigEditor.prepareRuntimeYaml(
                    rawProfileYaml = rawText,
                    bypassLan = settings.bypassLan,
                    mixedPort = settings.mixedPort,
                    httpPort = settings.httpPort,
                    socksPort = settings.socksPort,
                )
            if (runtimeYaml.isBlank()) {
                cleanupRuntimeBackupFile(backupFile)
                return "生成的运行时配置为空"
            }
            AtomicFileOps.writeTextAtomic(targetFile, runtimeYaml)
            null
        } catch (e: CancellationException) {
            cleanupRuntimeBackupFile(backupFile)
            throw e
        } catch (e: Exception) {
            cleanupRuntimeBackupFile(backupFile)
            runCatching { Log.e(TAG, "Failed preparing runtime config.yaml", e) }
            e.message ?: "生成运行时配置失败"
        }
    }

    internal fun createRuntimeBackupFile(
        targetFile: File,
        backupFile: File,
    ): Boolean {
        if (!targetFile.exists() || targetFile.length() == 0L) {
            cleanupRuntimeBackupFile(backupFile)
            return false
        }
        return runCatching {
            AtomicFileOps.copyFileAtomic(targetFile, backupFile, requireNonEmpty = true) &&
                backupFile.exists() &&
                backupFile.length() > 0L
        }.getOrElse {
            cleanupRuntimeBackupFile(backupFile)
            false
        }
    }

    internal fun cleanupRuntimeBackupFile(backupFile: File) {
        if (backupFile.exists()) {
            runCatching { backupFile.delete() }
        }
    }

    internal fun restorePreviousConfig(
        targetFile: File,
        backupFile: File,
        hasBackup: Boolean,
    ) {
        if (!hasBackup || !backupFile.exists() || backupFile.length() == 0L) {
            cleanupRuntimeBackupFile(backupFile)
            return
        }
        val restored =
            runCatching {
                AtomicFileOps.copyFileAtomic(backupFile, targetFile, requireNonEmpty = true)
            }.onFailure { err ->
                runCatching { Log.e(TAG, "Failed restoring previous config.yaml from backup", err) }
            }.getOrDefault(false)
        if (restored) {
            cleanupRuntimeBackupFile(backupFile)
        } else {
            runCatching { Log.w(TAG, "Keeping runtime backup file because restore failed: ${backupFile.name}") }
        }
    }

    internal fun getDefaultConfig(): String =
        buildString {
            appendLine("port: 7890")
            appendLine("socks-port: 7891")
            appendLine("mixed-port: 7892")
            appendLine("allow-lan: false")
            appendLine("mode: rule")
            appendLine("log-level: info")
            appendLine("unified-delay: true")
            appendLine("tcp-concurrent: true")
            appendLine(ClashConfigEditor.buildDefaultMobileDnsSection())
            appendLine("proxies: []")
            appendLine("proxy-groups:")
            appendLine("  - name: 🚀 节点选择")
            appendLine("    type: select")
            appendLine("    proxies:")
            appendLine("      - DIRECT")
            appendLine("rules:")
            append("  - MATCH,🚀 节点选择")
        }
}
