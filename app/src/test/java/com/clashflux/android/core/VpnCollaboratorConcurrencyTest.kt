package com.clashflux.android.core

import android.content.BroadcastReceiver
import com.clashflux.android.model.ConnectionStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnCollaboratorConcurrencyTest {

    @Before
    fun setUp() {
        VpnServiceStateBus.resetForTesting()
    }

    @After
    fun tearDown() {
        VpnServiceStateBus.resetForTesting()
    }

    @Test
    fun `VpnSystemEventMonitor immediately unregisters receiver when close races with register`() = runTest {
        val registerEntered = CountDownLatch(1)
        val allowRegisterFinish = CountDownLatch(1)
        val registeredReceivers = mutableListOf<BroadcastReceiver>()
        val unregisteredReceivers = mutableListOf<BroadcastReceiver>()

        val monitor = VpnSystemEventMonitor(
            contextProvider = { throw UnsupportedOperationException("not needed") },
            serviceScope = this,
            readScreenInteractive = { true },
            registerPowerReceiver = { receiver ->
                synchronized(registeredReceivers) { registeredReceivers.add(receiver) }
                registerEntered.countDown()
                allowRegisterFinish.await(2, TimeUnit.SECONDS)
            },
            registerPackageReceiver = { receiver ->
                synchronized(registeredReceivers) { registeredReceivers.add(receiver) }
            },
            unregisterReceiver = { receiver ->
                synchronized(unregisteredReceivers) { unregisteredReceivers.add(receiver) }
            }
        )

        val worker = thread {
            monitor.registerPowerStateReceiver()
        }
        assertTrue(registerEntered.await(2, TimeUnit.SECONDS))

        // Close while registerPowerReceiver is in flight
        monitor.close()
        allowRegisterFinish.countDown()
        worker.join(2_000L)

        // Receiver registered during close race must be immediately unregistered
        assertEquals(1, registeredReceivers.size)
        assertEquals(registeredReceivers, unregisteredReceivers)

        // Subsequent register calls after close are no-ops
        monitor.registerPackageChangeReceiver()
        monitor.registerPowerStateReceiver()
        assertEquals(1, registeredReceivers.size)
    }

    @Test
    fun `VpnUnderlyingNetworkMonitor instanceGeneration rejects concurrent register commit even when clearGlobalState is false`() = runTest {
        val monitor = VpnUnderlyingNetworkMonitor(
            contextProvider = { throw UnsupportedOperationException("not needed") },
            serviceScope = this,
            setUnderlyingNetworks = {}
        )

        val tokens = monitor.beginRegistrationTokens()
        assertNotNull(tokens)
        val (globalToken, localToken) = tokens!!
        assertTrue(monitor.isDualGenerationActive(globalToken, localToken))

        // Non-active instance unregister(clearGlobalState = false) still bumps instanceGeneration
        monitor.unregister(clearGlobalState = false)
        assertFalse(monitor.isDualGenerationActive(globalToken, localToken))

        val committed = AtomicBoolean(false)
        val rejected = AtomicBoolean(false)
        val result = monitor.tryCommitCallbackGeneration(
            globalToken = globalToken,
            localToken = localToken,
            onCommit = { committed.set(true) },
            onReject = { rejected.set(true) }
        )
        assertFalse(result)
        assertFalse(committed.get())
        assertTrue(rejected.get())

        // After close(), beginRegistrationTokens returns null
        monitor.close(clearGlobalState = false)
        assertNull(monitor.beginRegistrationTokens())
    }

    @Test
    fun `VpnTrafficTracker close cancels active ticker and prevents subsequent startTicker`() = runTest {
        val queryCount = AtomicInteger(0)
        VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
        val tracker = VpnTrafficTracker(
            elapsedRealtimeMs = { 1_000L },
            queryTraffic = {
                queryCount.incrementAndGet()
                10L to 20L
            },
            queryTotalTraffic = { 100L to 200L },
            persistTraffic = {}
        )

        val screenInteractive = MutableStateFlow(true)
        val hasSubscribers = MutableStateFlow(true)

        tracker.close()
        tracker.startTicker(
            scope = this,
            isScreenInteractiveFlow = screenInteractive,
            hasUiSubscribersFlow = hasSubscribers,
            pollIntervalMs = 500L
        )
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(0, queryCount.get())
    }
}
