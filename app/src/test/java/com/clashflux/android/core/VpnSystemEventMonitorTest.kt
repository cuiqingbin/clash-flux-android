package com.clashflux.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import com.clashflux.android.model.ConnectionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe

@OptIn(ExperimentalCoroutinesApi::class)
class VpnSystemEventMonitorTest {
    @Before
    fun setUp() {
        VpnServiceStateBus.resetForTesting()
    }

    @After
    fun tearDown() {
        VpnServiceStateBus.resetForTesting()
    }

    private class FakeSystemEventPlatform : SystemEventPlatform {
        var interactive: Boolean = true
        var deviceIdleMode: Boolean = false
        var failPowerRegister: Boolean = false
        var failPackageRegister: Boolean = false

        var powerRegisterCount: Int = 0
        var powerUnregisterCount: Int = 0
        var packageRegisterCount: Int = 0
        var packageUnregisterCount: Int = 0

        var powerActionCallback: ((String?) -> Unit)? = null
        var packageBroadcastCallback: ((action: String?, isReplacing: Boolean) -> Unit)? = null

        override fun isInteractive(): Boolean = interactive

        override fun isDeviceIdleMode(): Boolean = deviceIdleMode

        override fun registerPowerReceiver(onAction: (String?) -> Unit): () -> Unit {
            powerRegisterCount++
            if (failPowerRegister) {
                throw SecurityException("cannot register power receiver")
            }
            powerActionCallback = onAction
            return {
                powerUnregisterCount++
                powerActionCallback = null
            }
        }

        override fun registerPackageReceiver(
            onPackageBroadcast: (action: String?, isReplacing: Boolean) -> Unit,
        ): () -> Unit {
            packageRegisterCount++
            if (failPackageRegister) {
                throw SecurityException("cannot register package receiver")
            }
            packageBroadcastCallback = onPackageBroadcast
            return {
                packageUnregisterCount++
                packageBroadcastCallback = null
            }
        }
    }

    @Test
    fun `initScreenInteractiveState initializes screen interactive flow from platform`() =
        runTest {
            val platform = FakeSystemEventPlatform().apply { interactive = false }
            val monitor =
                VpnSystemEventMonitor(
                    serviceScope = this,
                    platform = platform,
                    suspendCore = {},
                    syncInstalledApps = {},
                    logWarning = {},
                )

            assertTrue(monitor.isScreenInteractiveFlow.value)
            monitor.initScreenInteractiveState()
            assertFalse(monitor.isScreenInteractiveFlow.value)

            platform.interactive = true
            monitor.initScreenInteractiveState()
            assertTrue(monitor.isScreenInteractiveFlow.value)
        }

    @Test
    fun `power receiver prevents duplicate registration, swallows registration errors, and unregisters idempotently`() =
        runTest {
            val platform = FakeSystemEventPlatform().apply { failPowerRegister = true }
            val warnings = mutableListOf<String>()
            val monitor =
                VpnSystemEventMonitor(
                    serviceScope = this,
                    platform = platform,
                    suspendCore = {},
                    syncInstalledApps = {},
                    logWarning = { warnings.add(it) },
                )

            // Registration error is caught and logged
            monitor.registerPowerStateReceiver()
            assertEquals(1, platform.powerRegisterCount)
            assertEquals(1, warnings.size)

            // Subsequent registration succeeds and duplicate call is ignored
            platform.failPowerRegister = false
            monitor.registerPowerStateReceiver()
            monitor.registerPowerStateReceiver()
            assertEquals(2, platform.powerRegisterCount)

            // Idempotent unregister
            monitor.unregisterPowerStateReceiver()
            monitor.unregisterPowerStateReceiver()
            assertEquals(1, platform.powerUnregisterCount)
        }

    @Test
    fun `power broadcasts update interactive state and asynchronously suspend or resume core based on Doze and connection status`() =
        runTest {
            val platform = FakeSystemEventPlatform()
            val suspendCalls = mutableListOf<Boolean>()
            val monitor =
                VpnSystemEventMonitor(
                    serviceScope = this,
                    platform = platform,
                    suspendCore = { suspendCalls.add(it) },
                    syncInstalledApps = {},
                    logWarning = {},
                )

            monitor.registerPowerStateReceiver()
            val dispatchPower = requireNotNull(platform.powerActionCallback)

            // SCREEN_OFF updates flow without calling suspendCore
            dispatchPower(Intent.ACTION_SCREEN_OFF)
            runCurrent()
            assertFalse(monitor.isScreenInteractiveFlow.value)
            assertTrue(suspendCalls.isEmpty())

            // SCREEN_ON while Disconnected updates flow but does NOT call suspendCore
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
            platform.deviceIdleMode = false
            dispatchPower(Intent.ACTION_SCREEN_ON)
            runCurrent()
            assertTrue(monitor.isScreenInteractiveFlow.value)
            assertTrue(suspendCalls.isEmpty())

            // SCREEN_ON while Connected and NOT in Doze -> resume core (suspendCore(false))
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Connected)
            platform.deviceIdleMode = false
            dispatchPower(Intent.ACTION_SCREEN_ON)
            runCurrent()
            assertEquals(listOf(false), suspendCalls)

            // SCREEN_ON while Connected and IN Doze -> stays suspended (suspendCore(true))
            platform.deviceIdleMode = true
            dispatchPower(Intent.ACTION_SCREEN_ON)
            runCurrent()
            assertEquals(listOf(false, true), suspendCalls)

            // DEVICE_IDLE_MODE_CHANGED when exiting Doze while Connected -> resume core
            platform.deviceIdleMode = false
            dispatchPower(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            runCurrent()
            assertEquals(listOf(false, true, false), suspendCalls)

            // DEVICE_IDLE_MODE_CHANGED when entering Doze while Disconnected -> suspendCore(false)
            VpnServiceStateBus.updateServiceState(ConnectionStatus.Disconnected)
            platform.deviceIdleMode = true
            dispatchPower(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            runCurrent()
            assertEquals(listOf(false, true, false, false), suspendCalls)
        }

    @Test
    fun `shouldSyncPackagesForBroadcast filters EXTRA_REPLACING and unrelated actions`() {
        assertTrue(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = Intent.ACTION_PACKAGE_ADDED,
                isReplacing = false,
            ),
        )
        assertTrue(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = Intent.ACTION_PACKAGE_REMOVED,
                isReplacing = false,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = Intent.ACTION_PACKAGE_ADDED,
                isReplacing = true,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = Intent.ACTION_PACKAGE_REMOVED,
                isReplacing = true,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = Intent.ACTION_PACKAGE_REPLACED,
                isReplacing = false,
            ),
        )
        assertFalse(
            VpnSystemEventMonitor.shouldSyncPackagesForBroadcast(
                action = null,
                isReplacing = false,
            ),
        )
    }

    @Test
    fun `package change receiver filters replacing broadcasts, debounces bursts over 2000ms, and cancels pending job on unregister`() =
        runTest {
            val platform = FakeSystemEventPlatform()
            var syncCount = 0
            val monitor =
                VpnSystemEventMonitor(
                    serviceScope = this,
                    platform = platform,
                    suspendCore = {},
                    syncInstalledApps = { syncCount++ },
                    logWarning = {},
                )

            monitor.registerPackageChangeReceiver()
            // Duplicate register is a no-op
            monitor.registerPackageChangeReceiver()
            assertEquals(1, platform.packageRegisterCount)

            val dispatchPackage = requireNotNull(platform.packageBroadcastCallback)

            // Unrelated action and in-place update (isReplacing = true) must NOT schedule sync
            dispatchPackage(Intent.ACTION_PACKAGE_CHANGED, false)
            dispatchPackage(Intent.ACTION_PACKAGE_REMOVED, true)
            dispatchPackage(Intent.ACTION_PACKAGE_ADDED, true)
            advanceTimeBy(VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS + 500L)
            runCurrent()
            assertEquals(0, syncCount)

            // Rapid burst of real install/uninstall broadcasts coalesces into a single sync after 2000ms
            dispatchPackage(Intent.ACTION_PACKAGE_ADDED, false)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(0, syncCount)

            dispatchPackage(Intent.ACTION_PACKAGE_REMOVED, false)
            advanceTimeBy(1_999L)
            runCurrent()
            assertEquals(0, syncCount)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, syncCount)

            // Unregistering before debounce elapses cancels pending sync job
            dispatchPackage(Intent.ACTION_PACKAGE_ADDED, false)
            advanceTimeBy(500L)
            monitor.unregisterPackageChangeReceiver()
            monitor.unregisterPackageChangeReceiver() // idempotent
            advanceTimeBy(VpnSystemEventMonitor.PACKAGE_CHANGE_SYNC_DEBOUNCE_MS + 500L)
            runCurrent()
            assertEquals(1, syncCount)
            assertEquals(1, platform.packageUnregisterCount)
        }

    private class RecordingContext : ContextWrapper(null) {
        var appContextRef: Context? = null
        val unregisteredReceivers: MutableList<BroadcastReceiver> = mutableListOf()

        override fun getApplicationContext(): Context? = appContextRef

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            if (receiver != null) {
                unregisteredReceivers.add(receiver)
            }
        }
    }

    private fun allocateRecordingContext(appContext: Context? = null): RecordingContext {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return (unsafe.allocateInstance(RecordingContext::class.java) as RecordingContext).apply {
            appContextRef = appContext
            // Initialize list field because Unsafe.allocateInstance bypasses constructors
            val listField = RecordingContext::class.java.getDeclaredField("unregisteredReceivers")
            listField.isAccessible = true
            listField.set(this, mutableListOf<BroadcastReceiver>())
        }
    }

    @Test
    fun `resolveAppContext normalizes to applicationContext and safely falls back when null`() {
        val appContext = allocateRecordingContext()
        val serviceContext = allocateRecordingContext(appContext = appContext)

        assertSame(appContext, VpnSystemEventMonitor.resolveAppContext { serviceContext })

        val nullAppContext = allocateRecordingContext(appContext = null)
        assertSame(nullAppContext, VpnSystemEventMonitor.resolveAppContext { nullAppContext })
    }

    @Test
    fun `default unregisterReceiver normalizes contextProvider to applicationContext and falls back when null`() =
        runTest {
            val appContext = allocateRecordingContext()
            val serviceContext = allocateRecordingContext(appContext = appContext)
            val registeredPower = mutableListOf<BroadcastReceiver>()
            val registeredPackage = mutableListOf<BroadcastReceiver>()

            val monitor =
                VpnSystemEventMonitor(
                    contextProvider = { serviceContext },
                    serviceScope = this,
                    readScreenInteractive = { true },
                    readDeviceIdleMode = { false },
                    registerPowerReceiver = { registeredPower.add(it) },
                    registerPackageReceiver = { registeredPackage.add(it) },
                )

            monitor.registerPowerStateReceiver()
            monitor.registerPackageChangeReceiver()
            monitor.unregisterPowerStateReceiver()
            monitor.unregisterPackageChangeReceiver()

            assertEquals(1, registeredPower.size)
            assertEquals(1, registeredPackage.size)
            assertEquals(registeredPower + registeredPackage, appContext.unregisteredReceivers)
            assertTrue(serviceContext.unregisteredReceivers.isEmpty())

            // Fallback when applicationContext returns null
            val fallbackContext = allocateRecordingContext(appContext = null)
            val fallbackRegistered = mutableListOf<BroadcastReceiver>()
            val fallbackMonitor =
                VpnSystemEventMonitor(
                    contextProvider = { fallbackContext },
                    serviceScope = this,
                    readScreenInteractive = { true },
                    readDeviceIdleMode = { false },
                    registerPowerReceiver = { fallbackRegistered.add(it) },
                    registerPackageReceiver = { fallbackRegistered.add(it) },
                )

            fallbackMonitor.registerPowerStateReceiver()
            fallbackMonitor.registerPackageChangeReceiver()
            fallbackMonitor.close()

            assertEquals(2, fallbackRegistered.size)
            assertEquals(fallbackRegistered.toSet(), fallbackContext.unregisteredReceivers.toSet())
        }
}
