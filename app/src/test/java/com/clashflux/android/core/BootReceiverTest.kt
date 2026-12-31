package com.clashflux.android.core

import android.content.Intent
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootReceiverTest {
    @Test
    fun isSupportedBootAction_acceptsOnlySystemBootCompleted() {
        assertTrue(BootReceiver.isSupportedBootAction(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(BootReceiver.isSupportedBootAction("android.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootReceiver.isSupportedBootAction("com.htc.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootReceiver.isSupportedBootAction(null))
        assertFalse(BootReceiver.isSupportedBootAction(""))
        assertFalse(BootReceiver.isSupportedBootAction("com.clashflux.android.CUSTOM_ACTION"))
    }

    @Test
    fun executeBootAutoStart_timesOutSafelyAndCallsFinishExactlyOnce() =
        runTest {
            var finishCalls = 0
            var startCalls = 0

            val started =
                BootReceiver.executeBootAutoStart(
                    timeoutMs = 200L,
                    shouldStartOnBoot = {
                        delay(5_000L)
                        true
                    },
                    currentState = { ConnectionStatus.Disconnected },
                    isVpnPermissionGranted = { true },
                    hasUsableProfile = { true },
                    onStartVpn = { startCalls++ },
                    onFinish = { finishCalls++ },
                )

            assertFalse(started)
            assertEquals(0, startCalls)
            assertEquals(1, finishCalls)
        }

    @Test
    fun executeBootAutoStart_startsVpnWhenAllPreconditionsMetAndHandlesExceptions() =
        runTest {
            var finishCalls = 0
            var startCalls = 0

            val started =
                BootReceiver.executeBootAutoStart(
                    timeoutMs = 1_000L,
                    shouldStartOnBoot = { true },
                    currentState = { ConnectionStatus.Disconnected },
                    isVpnPermissionGranted = { true },
                    hasUsableProfile = { true },
                    onStartVpn = { startCalls++ },
                    onFinish = { finishCalls++ },
                )
            assertTrue(started)
            assertEquals(1, startCalls)
            assertEquals(1, finishCalls)

            var errFinishCalls = 0
            val failed =
                BootReceiver.executeBootAutoStart(
                    timeoutMs = 1_000L,
                    shouldStartOnBoot = { throw IllegalStateException("prefs corrupted") },
                    currentState = { ConnectionStatus.Disconnected },
                    isVpnPermissionGranted = { true },
                    hasUsableProfile = { true },
                    onStartVpn = { startCalls++ },
                    onFinish = { errFinishCalls++ },
                )
            assertFalse(failed)
            assertEquals(1, startCalls)
            assertEquals(1, errFinishCalls)
        }

    @Test
    fun executeBootAutoStart_skipsWhenAnyPreconditionFails() =
        runTest {
            suspend fun runCase(
                shouldStart: Boolean = true,
                state: ConnectionStatus = ConnectionStatus.Disconnected,
                permission: Boolean = true,
                profile: Boolean = true,
            ): Pair<Boolean, Int> {
                var starts = 0
                var finishes = 0
                val result =
                    BootReceiver.executeBootAutoStart(
                        timeoutMs = 1_000L,
                        shouldStartOnBoot = { shouldStart },
                        currentState = { state },
                        isVpnPermissionGranted = { permission },
                        hasUsableProfile = { profile },
                        onStartVpn = { starts++ },
                        onFinish = { finishes++ },
                    )
                assertEquals(1, finishes)
                return result to starts
            }

            assertEquals(false to 0, runCase(shouldStart = false))
            assertEquals(false to 0, runCase(state = ConnectionStatus.Connected))
            assertEquals(false to 0, runCase(state = ConnectionStatus.Connecting))
            assertEquals(false to 0, runCase(permission = false))
            assertEquals(false to 0, runCase(profile = false))
        }

    @Test
    fun resolveActiveProfileConfig_followsThreeLevelFallbackOrder() =
        runTest {
            val root =
                java.nio.file.Files
                    .createTempDirectory("active_profile_fallback")
                    .toFile()
            try {
                val profilesDir = java.io.File(root, "profiles").apply { mkdirs() }
                val clashDir = java.io.File(root, "clash").apply { mkdirs() }
                val p1 = java.io.File(profilesDir, "p1.yaml").apply { writeText("proxies: []\n") }
                val p2 = java.io.File(profilesDir, "p2.yaml").apply { writeText("proxies: []\n") }
                val runtimeCfg = java.io.File(clashDir, "config.yaml").apply { writeText("proxies: []\n") }

                // Level 1a: Selected profile exists and non-empty
                val selected =
                    resolveActiveProfileConfig(root) {
                        listOf(
                            com.clashflux.android.model
                                .Profile(id = "1", name = "P1", url = "", filePath = p1.absolutePath, isSelected = false),
                            com.clashflux.android.model
                                .Profile(id = "2", name = "P2", url = "", filePath = p2.absolutePath, isSelected = true),
                        )
                    }
                assertEquals("2", selected?.first)
                assertEquals(p2.absolutePath, selected?.second?.absolutePath)

                // Level 1b: No selected profile -> first valid profile
                val firstValid =
                    resolveActiveProfileConfig(root) {
                        listOf(
                            com.clashflux.android.model
                                .Profile(id = "1", name = "P1", url = "", filePath = p1.absolutePath, isSelected = false),
                        )
                    }
                assertEquals("1", firstValid?.first)
                assertEquals(p1.absolutePath, firstValid?.second?.absolutePath)

                // Level 2: Empty profile list -> clash/config.yaml
                val fallbackRuntime = resolveActiveProfileConfig(root) { emptyList() }
                assertEquals(null, fallbackRuntime?.first)
                assertEquals(runtimeCfg.absolutePath, fallbackRuntime?.second?.absolutePath)

                // Level 3: clash/config.yaml missing -> profiles/*.yaml
                runtimeCfg.delete()
                val fallbackYaml = resolveActiveProfileConfig(root) { emptyList() }
                assertTrue(fallbackYaml?.second == p1 || fallbackYaml?.second == p2)

                // No files -> null
                p1.delete()
                p2.delete()
                assertEquals(null, resolveActiveProfileConfig(root) { emptyList() })
            } finally {
                root.deleteRecursively()
            }
        }
}
