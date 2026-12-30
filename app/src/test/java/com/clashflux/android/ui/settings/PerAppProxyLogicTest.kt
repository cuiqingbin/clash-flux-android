package com.clashflux.android.ui.settings

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.AppInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppProxyLogicTest {

    private val sampleApps = listOf(
        AppInfo(packageName = "com.android.settings", appName = "Settings", isSystemApp = true),
        AppInfo(packageName = "org.mozilla.firefox", appName = "Firefox", isSystemApp = false),
        AppInfo(packageName = "com.android.chrome", appName = "chrome", isSystemApp = false),
        AppInfo(packageName = "com.google.android.gms", appName = "Google Play Services", isSystemApp = true)
    )

    @Test
    fun `hasPendingPerAppVpnChanges only reports true when VPN is running and mode or packages differ`() {
        assertFalse(
            hasPendingPerAppVpnChanges(
                isVpnRunning = false,
                currentMode = PerAppMode.PROXY_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.ALL,
                baselinePackages = emptySet()
            )
        )
        assertFalse(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.BYPASS_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a")
            )
        )
        assertTrue(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.PROXY_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a")
            )
        )
        assertTrue(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.BYPASS_SELECTED,
                currentPackages = setOf("com.a", "com.b"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a")
            )
        )
    }

    @Test
    fun `sortInstalledApps places user apps before system apps and sorts case-insensitively`() {
        val sorted = sortInstalledApps(sampleApps)
        assertEquals(
            listOf("chrome", "Firefox", "Google Play Services", "Settings"),
            sorted.map { it.appName }
        )
    }

    @Test
    fun `filterInstalledApps supports hiding system apps and case-insensitive name or package matching`() {
        val userOnly = filterInstalledApps(sampleApps, searchQuery = "", hideSystemApps = true)
        assertEquals(listOf("org.mozilla.firefox", "com.android.chrome"), userOnly.map { it.packageName })

        val byAppName = filterInstalledApps(sampleApps, searchQuery = "  FIRE ", hideSystemApps = false)
        assertEquals(listOf("org.mozilla.firefox"), byAppName.map { it.packageName })

        val byPackageName = filterInstalledApps(sampleApps, searchQuery = "android.gms", hideSystemApps = false)
        assertEquals(listOf("com.google.android.gms"), byPackageName.map { it.packageName })

        val hiddenSystemQuery = filterInstalledApps(sampleApps, searchQuery = "Settings", hideSystemApps = true)
        assertTrue(hiddenSystemQuery.isEmpty())
    }

    @Test
    fun `loadInstalledAppsSafely propagates CancellationException and falls back to emptyList on failure`() = runTest {
        var caughtCancel = false
        try {
            loadInstalledAppsSafely {
                throw CancellationException("scan cancelled")
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)

        val fallback = loadInstalledAppsSafely {
            throw SecurityException("pm unavailable")
        }
        assertTrue(fallback.isEmpty())
    }

    @Test
    fun `loadAppIconSafely propagates CancellationException and falls back to null on failure`() = runTest {
        var caughtCancel = false
        try {
            loadAppIconSafely<String> {
                throw CancellationException("icon cancelled")
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)

        val fallback = loadAppIconSafely<String> {
            throw IllegalStateException("icon missing")
        }
        assertNull(fallback)
    }
}
