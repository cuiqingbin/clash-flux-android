package com.clashflux.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.model.ConnectionStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (!isSupportedBootAction(intent?.action)) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                pendingResult.finish()
            }
        }
        val receiverScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        receiverScope.launch {
            try {
                executeBootAutoStart(
                    timeoutMs = BOOT_CHECK_TIMEOUT_MS,
                    shouldStartOnBoot = { SettingsRepository.getInstance(appContext).getSnapshot().startOnBoot },
                    currentState = { ClashVpnService.serviceState.value },
                    isVpnPermissionGranted = { VpnService.prepare(appContext) == null },
                    hasUsableProfile = {
                        ProfileRepository.getInstance(appContext)
                            .loadProfiles()
                            .any { File(it.filePath).let { f -> f.exists() && f.length() > 0L } }
                    },
                    onStartVpn = { ClashVpnService.start(appContext) },
                    onFinish = finishOnce
                )
            } finally {
                finishOnce()
                receiverScope.cancel()
            }
        }
    }

    internal companion object {
        private const val TAG = "BootReceiver"
        internal const val BOOT_CHECK_TIMEOUT_MS = 8_000L

        internal fun isSupportedBootAction(action: String?): Boolean {
            return action == Intent.ACTION_BOOT_COMPLETED
        }

        internal suspend fun executeBootAutoStart(
            timeoutMs: Long = BOOT_CHECK_TIMEOUT_MS,
            shouldStartOnBoot: suspend () -> Boolean,
            currentState: () -> ConnectionStatus,
            isVpnPermissionGranted: () -> Boolean,
            hasUsableProfile: suspend () -> Boolean,
            onStartVpn: () -> Unit,
            onFinish: () -> Unit
        ): Boolean {
            val finished = AtomicBoolean(false)
            try {
                return withTimeout(timeoutMs) {
                    if (!shouldStartOnBoot()) return@withTimeout false
                    if (currentState() != ConnectionStatus.Disconnected) return@withTimeout false
                    if (!isVpnPermissionGranted()) {
                        runCatching { Log.w(TAG, "VPN permission not granted; skipping auto-start on boot") }
                        return@withTimeout false
                    }
                    if (!hasUsableProfile()) {
                        runCatching { Log.i(TAG, "No usable profile files found; skipping auto-start on boot") }
                        return@withTimeout false
                    }
                    onStartVpn()
                    true
                }
            } catch (e: TimeoutCancellationException) {
                runCatching { Log.w(TAG, "Auto-start on boot timed out after ${timeoutMs}ms: ${e.message}") }
                return false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                runCatching { Log.e(TAG, "Auto-start on boot failed", e) }
                return false
            } finally {
                if (finished.compareAndSet(false, true)) {
                    onFinish()
                }
            }
        }
    }
}
