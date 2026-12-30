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
    fun executeBootAutoStart_timesOutSafelyAndCallsFinishExactlyOnce() = runTest {
        var finishCalls = 0
        var startCalls = 0

        val started = BootReceiver.executeBootAutoStart(
            timeoutMs = 200L,
            shouldStartOnBoot = {
                delay(5_000L)
                true
            },
            currentState = { ConnectionStatus.Disconnected },
            isVpnPermissionGranted = { true },
            hasUsableProfile = { true },
            onStartVpn = { startCalls++ },
            onFinish = { finishCalls++ }
        )

        assertFalse(started)
        assertEquals(0, startCalls)
        assertEquals(1, finishCalls)
    }

    @Test
    fun executeBootAutoStart_startsVpnWhenAllPreconditionsMetAndHandlesExceptions() = runTest {
        var finishCalls = 0
        var startCalls = 0

        val started = BootReceiver.executeBootAutoStart(
            timeoutMs = 1_000L,
            shouldStartOnBoot = { true },
            currentState = { ConnectionStatus.Disconnected },
            isVpnPermissionGranted = { true },
            hasUsableProfile = { true },
            onStartVpn = { startCalls++ },
            onFinish = { finishCalls++ }
        )
        assertTrue(started)
        assertEquals(1, startCalls)
        assertEquals(1, finishCalls)

        var errFinishCalls = 0
        val failed = BootReceiver.executeBootAutoStart(
            timeoutMs = 1_000L,
            shouldStartOnBoot = { throw IllegalStateException("prefs corrupted") },
            currentState = { ConnectionStatus.Disconnected },
            isVpnPermissionGranted = { true },
            hasUsableProfile = { true },
            onStartVpn = { startCalls++ },
            onFinish = { errFinishCalls++ }
        )
        assertFalse(failed)
        assertEquals(1, startCalls)
        assertEquals(1, errFinishCalls)
    }
}
