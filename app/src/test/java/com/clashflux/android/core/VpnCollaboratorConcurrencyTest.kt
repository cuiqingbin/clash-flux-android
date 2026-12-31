package com.clashflux.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import com.clashflux.android.model.ConnectionStatus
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
import sun.misc.Unsafe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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
    fun `VpnSystemEventMonitor immediately unregisters receiver when close races with register`() =
        runTest {
            val registerEntered = CountDownLatch(1)
            val allowRegisterFinish = CountDownLatch(1)
            val registeredReceivers = mutableListOf<BroadcastReceiver>()
            val unregisteredReceivers = mutableListOf<BroadcastReceiver>()

            val monitor =
                VpnSystemEventMonitor(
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
                    },
                )

            val worker =
                thread {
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
    fun `VpnUnderlyingNetworkMonitor instanceGeneration rejects concurrent register commit even when clearGlobalState is false`() =
        runTest {
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = {},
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
            val result =
                monitor.tryCommitCallbackGeneration(
                    globalToken = globalToken,
                    localToken = localToken,
                    onCommit = { committed.set(true) },
                    onReject = { rejected.set(true) },
                )
            assertFalse(result)
            assertFalse(committed.get())
            assertTrue(rejected.get())

            // After close(), beginRegistrationTokens returns null
            monitor.close(clearGlobalState = false)
            assertNull(monitor.beginRegistrationTokens())
        }

    @Test
    fun `VpnTrafficTracker close cancels active ticker and prevents subsequent startTicker`() =
        runTest {
            val queryCount = AtomicInteger(0)
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
            val tracker =
                VpnTrafficTracker(
                    elapsedRealtimeMs = { 1_000L },
                    queryTraffic = {
                        queryCount.incrementAndGet()
                        10L to 20L
                    },
                    queryTotalTraffic = { 100L to 200L },
                    persistTraffic = {},
                )

            val screenInteractive = MutableStateFlow(true)
            val hasSubscribers = MutableStateFlow(true)

            tracker.close()
            tracker.startTicker(
                scope = this,
                isScreenInteractiveFlow = screenInteractive,
                hasUiSubscribersFlow = hasSubscribers,
                pollIntervalMs = 500L,
            )
            runCurrent()
            advanceTimeBy(2_000L)
            runCurrent()

            assertEquals(0, queryCount.get())
        }

    @Test
    fun `VpnUnderlyingNetworkMonitor applySideEffectsUnlocked skips stale version or invalidated generation`() =
        runTest {
            val appliedNetworksCount = AtomicInteger(0)
            val notifiedDns = mutableListOf<List<String>>()
            val monitor =
                VpnUnderlyingNetworkMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    setUnderlyingNetworks = { appliedNetworksCount.incrementAndGet() },
                    notifyDnsChanged = { dns -> notifiedDns.add(dns) },
                )

            val (globalToken, localToken) = monitor.beginRegistrationTokens()!!
            val netVer = monitor.currentUnderlyingNetworkVersion()
            val dnsVer = monitor.currentDnsUpdateVersion()

            // Active generation + matching version executes side effects outside lock
            monitor.applySideEffectsUnlocked(
                globalToken = globalToken,
                localToken = localToken,
                effects =
                    VpnUnderlyingNetworkMonitor.PendingNetworkSideEffects(
                        shouldApplyUnderlyingNetworks = true,
                        underlyingNetworksToApply = null,
                        underlyingNetworkVersion = netVer,
                        dnsServersToNotify = listOf("223.5.5.5:53"),
                        dnsUpdateVersion = dnsVer,
                    ),
            )
            assertEquals(1, appliedNetworksCount.get())
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // Newer state bumps version -> stale snapshot must NOT overwrite network or DNS
            monitor.bumpSideEffectVersionsForTesting()
            monitor.applySideEffectsUnlocked(
                globalToken = globalToken,
                localToken = localToken,
                effects =
                    VpnUnderlyingNetworkMonitor.PendingNetworkSideEffects(
                        shouldApplyUnderlyingNetworks = true,
                        underlyingNetworksToApply = null,
                        underlyingNetworkVersion = netVer,
                        dnsServersToNotify = listOf("8.8.8.8:53"),
                        dnsUpdateVersion = dnsVer,
                    ),
            )
            assertEquals(1, appliedNetworksCount.get())
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)

            // Unregister invalidates generation -> even current version must be rejected
            val latestNetVer = monitor.currentUnderlyingNetworkVersion()
            val latestDnsVer = monitor.currentDnsUpdateVersion()
            monitor.unregister(clearGlobalState = false)
            monitor.applySideEffectsUnlocked(
                globalToken = globalToken,
                localToken = localToken,
                effects =
                    VpnUnderlyingNetworkMonitor.PendingNetworkSideEffects(
                        shouldApplyUnderlyingNetworks = true,
                        underlyingNetworksToApply = null,
                        underlyingNetworkVersion = latestNetVer,
                        dnsServersToNotify = listOf("1.1.1.1:53"),
                        dnsUpdateVersion = latestDnsVer,
                    ),
            )
            assertEquals(1, appliedNetworksCount.get())
            assertEquals(listOf(listOf("223.5.5.5:53")), notifiedDns)
        }

    @Test
    fun `VpnSystemEventMonitor powerStateReceiver offloads suspendCore asynchronously and coalesces rapid toggles`() =
        runTest {
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
            var capturedReceiver: BroadcastReceiver? = null
            var deviceIdle = true
            val suspendCalls = mutableListOf<Boolean>()

            val monitor =
                VpnSystemEventMonitor(
                    contextProvider = { throw UnsupportedOperationException("not needed") },
                    serviceScope = this,
                    readScreenInteractive = { true },
                    readDeviceIdleMode = { deviceIdle },
                    suspendCore = { suspend -> suspendCalls.add(suspend) },
                    registerPowerReceiver = { receiver -> capturedReceiver = receiver },
                    unregisterReceiver = {},
                )

            monitor.registerPowerStateReceiver()
            val receiver = capturedReceiver
            assertNotNull(receiver)

            // Rapid burst of broadcasts on receiver thread must NOT synchronously invoke suspendCore
            monitor.onPowerStateAction(android.content.Intent.ACTION_SCREEN_OFF)
            assertFalse(monitor.isScreenInteractiveFlow.value)
            monitor.onPowerStateAction(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            deviceIdle = false
            monitor.onPowerStateAction(android.content.Intent.ACTION_SCREEN_ON)
            assertTrue(monitor.isScreenInteractiveFlow.value)
            assertTrue("onReceive must not call suspendCore synchronously", suspendCalls.isEmpty())

            // Async coroutine runs once with coalesced latest state (idle = false -> resume)
            runCurrent()
            assertEquals(listOf(false), suspendCalls)

            // Pending power sync cancelled when monitor closes before coroutine runs
            deviceIdle = true
            monitor.onPowerStateAction(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            monitor.close()
            runCurrent()
            assertEquals(listOf(false), suspendCalls)
        }

    private class RecordingContext : ContextWrapper(null) {
        var appContextRef: Context? = null
        val unregisteredReceivers: MutableList<BroadcastReceiver> = mutableListOf()

        override fun getApplicationContext(): Context? = appContextRef

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            if (receiver != null) {
                synchronized(unregisteredReceivers) {
                    unregisteredReceivers.add(receiver)
                }
            }
        }
    }

    private fun allocateRecordingContext(appContext: Context? = null): RecordingContext {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return (unsafe.allocateInstance(RecordingContext::class.java) as RecordingContext).apply {
            appContextRef = appContext
            val listField = RecordingContext::class.java.getDeclaredField("unregisteredReceivers")
            listField.isAccessible = true
            listField.set(this, mutableListOf<BroadcastReceiver>())
        }
    }

    @Test
    fun `VpnSystemEventMonitor immediately unregisters package receiver on applicationContext when close races with registerPackageChangeReceiver`() =
        runTest {
            val registerEntered = CountDownLatch(1)
            val allowRegisterFinish = CountDownLatch(1)
            val registeredReceivers = mutableListOf<BroadcastReceiver>()
            val appContext = allocateRecordingContext()
            val serviceContext = allocateRecordingContext(appContext = appContext)

            val monitor =
                VpnSystemEventMonitor(
                    contextProvider = { serviceContext },
                    serviceScope = this,
                    readScreenInteractive = { true },
                    readDeviceIdleMode = { false },
                    registerPowerReceiver = { receiver ->
                        synchronized(registeredReceivers) { registeredReceivers.add(receiver) }
                    },
                    registerPackageReceiver = { receiver ->
                        synchronized(registeredReceivers) { registeredReceivers.add(receiver) }
                        registerEntered.countDown()
                        allowRegisterFinish.await(2, TimeUnit.SECONDS)
                    },
                )

            val worker =
                thread {
                    monitor.registerPackageChangeReceiver()
                }
            assertTrue(registerEntered.await(2, TimeUnit.SECONDS))

            // Close while registerPackageReceiver is in flight
            monitor.close()
            allowRegisterFinish.countDown()
            worker.join(2_000L)

            // Receiver registered during close race must be immediately unregistered on applicationContext
            assertEquals(1, registeredReceivers.size)
            assertEquals(registeredReceivers, appContext.unregisteredReceivers)
            assertTrue(serviceContext.unregisteredReceivers.isEmpty())

            // Subsequent register calls after close are no-ops
            monitor.registerPackageChangeReceiver()
            monitor.registerPowerStateReceiver()
            assertEquals(1, registeredReceivers.size)
        }
}
