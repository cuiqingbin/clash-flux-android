package com.clashflux.android.core

import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ClashTileServiceTest {

    @Test
    fun executeTileProfileCheck_rollsBackToDisconnectedOnException() = runTest {
        var rollbackCalls = 0
        var startCalls = 0
        var openActivityCalls = 0

        ClashTileService.executeTileProfileCheck(
            isListening = { true },
            currentState = { ConnectionStatus.Disconnected },
            hasUsableProfile = { throw IllegalStateException("corrupt profiles index") },
            onStartVpn = { startCalls++ },
            onRollbackToDisconnected = { rollbackCalls++ },
            onOpenMainActivity = { openActivityCalls++ }
        )

        assertEquals(0, startCalls)
        assertEquals(0, openActivityCalls)
        assertEquals(1, rollbackCalls)
    }

    @Test
    fun executeTileProfileCheck_skipsCallbacksWhenStoppedListening() = runTest {
        var listening = true
        var startCalls = 0
        var rollbackCalls = 0

        ClashTileService.executeTileProfileCheck(
            isListening = { listening },
            currentState = { ConnectionStatus.Disconnected },
            hasUsableProfile = {
                listening = false
                true
            },
            onStartVpn = { startCalls++ },
            onRollbackToDisconnected = { rollbackCalls++ },
            onOpenMainActivity = {}
        )

        assertEquals(0, startCalls)
        assertEquals(0, rollbackCalls)
    }

    @Test
    fun executeTileProfileCheck_rethrowsCancellationException() = runTest {
        var rollbackCalls = 0
        try {
            ClashTileService.executeTileProfileCheck(
                isListening = { true },
                currentState = { ConnectionStatus.Disconnected },
                hasUsableProfile = { throw CancellationException("tile closed") },
                onStartVpn = {},
                onRollbackToDisconnected = { rollbackCalls++ },
                onOpenMainActivity = {}
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
        assertEquals(0, rollbackCalls)
        assertTrue(ClashTileService.canStartTileProfileCheck(ConnectionStatus.Disconnected, checkInFlight = false))
    }
}
