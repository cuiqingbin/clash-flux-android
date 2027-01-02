package com.clashflux.android.ui.settings

import com.clashflux.android.data.PerAppMode
import com.clashflux.android.model.AppInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PerAppProxyLogicTest {
    private val sampleApps =
        listOf(
            AppInfo(packageName = "com.android.settings", appName = "Settings", isSystemApp = true),
            AppInfo(packageName = "org.mozilla.firefox", appName = "Firefox", isSystemApp = false),
            AppInfo(packageName = "com.android.chrome", appName = "chrome", isSystemApp = false),
            AppInfo(packageName = "com.google.android.gms", appName = "Google Play Services", isSystemApp = true),
        )

    @Test
    fun `hasPendingPerAppVpnChanges only reports true when VPN is running and mode or packages differ`() {
        assertFalse(
            hasPendingPerAppVpnChanges(
                isVpnRunning = false,
                currentMode = PerAppMode.PROXY_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.ALL,
                baselinePackages = emptySet(),
            ),
        )
        assertFalse(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.BYPASS_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a"),
            ),
        )
        assertTrue(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.PROXY_SELECTED,
                currentPackages = setOf("com.a"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a"),
            ),
        )
        assertTrue(
            hasPendingPerAppVpnChanges(
                isVpnRunning = true,
                currentMode = PerAppMode.BYPASS_SELECTED,
                currentPackages = setOf("com.a", "com.b"),
                baselineMode = PerAppMode.BYPASS_SELECTED,
                baselinePackages = setOf("com.a"),
            ),
        )
    }

    @Test
    fun `sortInstalledApps places user apps before system apps and sorts case-insensitively`() {
        val sorted = sortInstalledApps(sampleApps)
        assertEquals(
            listOf("chrome", "Firefox", "Google Play Services", "Settings"),
            sorted.map { it.appName },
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
    fun `loadInstalledAppsSafely propagates CancellationException and falls back to emptyList on failure`() =
        runTest {
            var caughtCancel = false
            try {
                loadInstalledAppsSafely {
                    throw CancellationException("scan cancelled")
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("CancellationException must propagate", caughtCancel)

            val fallback =
                loadInstalledAppsSafely {
                    throw SecurityException("pm unavailable")
                }
            assertTrue(fallback.isEmpty())
        }

    @Test
    fun `loadAppIconSafely propagates CancellationException and falls back to null on failure`() =
        runTest {
            var caughtCancel = false
            try {
                loadAppIconSafely<String> {
                    throw CancellationException("icon cancelled")
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("CancellationException must propagate", caughtCancel)

            val fallback =
                loadAppIconSafely<String> {
                    throw IllegalStateException("icon missing")
                }
            assertNull(fallback)
        }

    @Test
    fun `buildInstalledApps skips system app label resolution when includeSystemApps is false and excludes self`() {
        data class RawApp(
            val pkg: String,
            val label: String,
            val isSystem: Boolean,
        )

        val candidates =
            listOf(
                RawApp("com.clashflux.android", "ClashFlux", isSystem = false),
                RawApp("com.android.settings", "Settings", isSystem = true),
                RawApp("org.mozilla.firefox", "Firefox", isSystem = false),
                RawApp("com.google.android.gms", "Google Play Services", isSystem = true),
                RawApp("com.android.chrome", "chrome", isSystem = false),
            )
        val resolvedPackages = mutableListOf<String>()

        val userApps =
            buildInstalledApps(
                candidates = candidates,
                packageNameOf = { it.pkg },
                isSystemAppOf = { it.isSystem },
                selfPackageName = "com.clashflux.android",
                includeSystemApps = false,
                resolveLabel = {
                    resolvedPackages.add(it.pkg)
                    it.label
                },
            )

        assertEquals(listOf("com.android.chrome", "org.mozilla.firefox"), userApps.map { it.packageName })
        assertEquals(setOf("org.mozilla.firefox", "com.android.chrome"), resolvedPackages.toSet())
        assertFalse(resolvedPackages.contains("com.android.settings"))
        assertFalse(resolvedPackages.contains("com.google.android.gms"))
        assertFalse(resolvedPackages.contains("com.clashflux.android"))
    }

    @Test
    fun `buildInstalledApps onlySystemApps and mergeInstalledApps deduplicate and match full sort`() {
        data class RawApp(
            val pkg: String,
            val label: String,
            val isSystem: Boolean,
        )

        val candidates =
            listOf(
                RawApp("com.android.settings", "Settings", isSystem = true),
                RawApp("org.mozilla.firefox", "Firefox", isSystem = false),
                RawApp("com.android.chrome", "chrome", isSystem = false),
                RawApp("com.google.android.gms", "Google Play Services", isSystem = true),
            )

        val userApps =
            buildInstalledApps(
                candidates = candidates,
                packageNameOf = { it.pkg },
                isSystemAppOf = { it.isSystem },
                selfPackageName = "com.clashflux.android",
                includeSystemApps = false,
                resolveLabel = { it.label },
            )

        val systemResolved = mutableListOf<String>()
        val systemApps =
            buildInstalledApps(
                candidates = candidates,
                packageNameOf = { it.pkg },
                isSystemAppOf = { it.isSystem },
                selfPackageName = "com.clashflux.android",
                includeSystemApps = true,
                onlySystemApps = true,
                resolveLabel = {
                    systemResolved.add(it.pkg)
                    it.label
                },
            )

        assertEquals(setOf("com.android.settings", "com.google.android.gms"), systemResolved.toSet())

        // Include a duplicate entry to verify deduplication
        val merged =
            mergeInstalledApps(
                existing = userApps,
                additional = systemApps + AppInfo(packageName = "org.mozilla.firefox", appName = "Firefox", isSystemApp = false),
            )
        assertEquals(sortInstalledApps(sampleApps), merged)
    }

    @Test
    fun `AppInfo precomputed normalized fields preserve sorting and filtering equivalence on large lists`() {
        val largeApps =
            (1..2000).map { idx ->
                AppInfo(
                    packageName = "com.example.App$idx",
                    appName = if (idx % 2 == 0) "Beta App $idx" else "Alpha App $idx",
                    isSystemApp = idx % 5 == 0,
                )
            }

        val sample = largeApps.first()
        assertEquals("alpha app 1", sample.normalizedAppName)
        assertEquals("com.example.app1", sample.normalizedPackageName)

        val filtered = filterInstalledApps(largeApps, searchQuery = "APP199", hideSystemApps = false)
        assertEquals(11, filtered.size) // 199, 1990..1999
        assertTrue(filtered.all { it.packageName.contains("App199", ignoreCase = true) })

        val sorted = sortInstalledApps(largeApps)
        val firstSystemIdx = sorted.indexOfFirst { it.isSystemApp }
        assertTrue(firstSystemIdx > 0)
        assertTrue(sorted.subList(0, firstSystemIdx).none { it.isSystemApp })
        assertTrue(sorted.subList(firstSystemIdx, sorted.size).all { it.isSystemApp })
    }

    @Test
    fun `PerAppInstalledAppsCache retains system candidates avoids duplicate IPC and honors TTL and invalidation`() =
        runTest {
            data class RawApp(
                val pkg: String,
                val label: String,
                val isSystem: Boolean,
            )

            val allCandidates =
                buildList {
                    add(RawApp("com.clashflux.android", "ClashFlux", isSystem = false))
                    repeat(100) { idx ->
                        add(RawApp("com.user.app$idx", "User App $idx", isSystem = false))
                    }
                    repeat(300) { idx ->
                        add(RawApp("com.sys.app$idx", "System App $idx", isSystem = true))
                    }
                }

            var currentTimeMs = 1_000L
            val fetchCalls = AtomicInteger(0)
            val labelCalls = AtomicInteger(0)
            val cache = PerAppInstalledAppsCache<RawApp>(ttlMs = 60_000L, nowMs = { currentTimeMs })

            // 1. 首次在 hideSystemApps = true 下加载：仅触发 1 次包查询，仅解析 100 个用户应用，保留 300 个系统应用候选
            val initial =
                cache.loadInitial(
                    includeSystemApps = false,
                    fetchCandidates = {
                        fetchCalls.incrementAndGet()
                        allCandidates
                    },
                    packageNameOf = { it.pkg },
                    isSystemAppOf = { it.isSystem },
                    selfPackageName = "com.clashflux.android",
                    resolveLabel = {
                        labelCalls.incrementAndGet()
                        it.label
                    },
                )
            assertEquals(1, fetchCalls.get())
            assertEquals(100, labelCalls.get())
            assertEquals(100, initial.apps.size)
            assertEquals(300, initial.pendingSystemCandidates.size)
            assertFalse(initial.systemAppsLoaded)

            // 2. 切换到 hideSystemApps = false：触发 0 次额外包列表查询，合并结果与全量 sortInstalledApps 一致
            val withSystem =
                cache.loadSystemAppsIfNeeded(
                    fetchCandidates = {
                        fetchCalls.incrementAndGet()
                        allCandidates
                    },
                    packageNameOf = { it.pkg },
                    isSystemAppOf = { it.isSystem },
                    selfPackageName = "com.clashflux.android",
                    resolveLabel = {
                        labelCalls.incrementAndGet()
                        it.label
                    },
                )
            assertEquals(1, fetchCalls.get())
            assertEquals(400, labelCalls.get())
            assertTrue(withSystem.systemAppsLoaded)
            assertTrue(withSystem.pendingSystemCandidates.isEmpty())
            val expectedAll =
                sortInstalledApps(
                    allCandidates
                        .filter { it.pkg != "com.clashflux.android" }
                        .map { AppInfo(packageName = it.pkg, appName = it.label, isSystemApp = it.isSystem) },
                )
            assertEquals(expectedAll, withSystem.apps)

            // 3. TTL 内退出重进页面：触发 0 次包列表查询与 0 次标签解析
            currentTimeMs += 30_000L
            val reentered =
                cache.loadInitial(
                    includeSystemApps = false,
                    fetchCandidates = {
                        fetchCalls.incrementAndGet()
                        allCandidates
                    },
                    packageNameOf = { it.pkg },
                    isSystemAppOf = { it.isSystem },
                    selfPackageName = "com.clashflux.android",
                    resolveLabel = {
                        labelCalls.incrementAndGet()
                        it.label
                    },
                )
            assertEquals(1, fetchCalls.get())
            assertEquals(400, labelCalls.get())
            assertEquals(expectedAll, reentered.apps)

            // 4. 超过 TTL 后重进页面：自动触发刷新
            currentTimeMs += 30_001L
            assertNull(cache.peekValidSnapshot())
            cache.loadInitial(
                includeSystemApps = false,
                fetchCandidates = {
                    fetchCalls.incrementAndGet()
                    allCandidates
                },
                packageNameOf = { it.pkg },
                isSystemAppOf = { it.isSystem },
                selfPackageName = "com.clashflux.android",
                resolveLabel = {
                    labelCalls.incrementAndGet()
                    it.label
                },
            )
            assertEquals(2, fetchCalls.get())
            assertEquals(500, labelCalls.get())

            // 5. 显式 invalidate() 后可再次刷新
            cache.invalidate()
            assertNull(cache.peekValidSnapshot())
            cache.loadInitial(
                includeSystemApps = false,
                fetchCandidates = {
                    fetchCalls.incrementAndGet()
                    allCandidates
                },
                packageNameOf = { it.pkg },
                isSystemAppOf = { it.isSystem },
                selfPackageName = "com.clashflux.android",
                resolveLabel = {
                    labelCalls.incrementAndGet()
                    it.label
                },
            )
            assertEquals(3, fetchCalls.get())
        }

    @Test
    fun `resolveInstalledAppsConcurrently bounds concurrency propagates CancellationException and degrades safely`() =
        runTest {
            data class RawApp(
                val pkg: String,
                val label: String,
                val isSystem: Boolean,
            )

            val candidates =
                (1..20).map { idx ->
                    RawApp("com.example.app$idx", "App $idx", isSystem = idx % 2 == 0)
                }
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)

            val resolved =
                resolveInstalledAppsConcurrently(
                    candidates = candidates,
                    packageNameOf = { it.pkg },
                    isSystemAppOf = { it.isSystem },
                    selfPackageName = "com.clashflux.android",
                    includeSystemApps = true,
                    concurrency = 4,
                    resolveLabel = { app ->
                        val active = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(active, ::maxOf)
                        try {
                            delay(5)
                            app.label
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    },
                )
            assertEquals(20, resolved.size)
            assertTrue("Concurrency should not exceed 4, was ${maxConcurrent.get()}", maxConcurrent.get() <= 4)
            assertTrue("Concurrency should utilize > 1 worker, was ${maxConcurrent.get()}", maxConcurrent.get() > 1)

            // CancellationException 必须向上传播
            var caughtCancel = false
            try {
                loadInstalledAppsSafely {
                    resolveInstalledAppsConcurrently(
                        candidates = candidates,
                        packageNameOf = { it.pkg },
                        isSystemAppOf = { it.isSystem },
                        selfPackageName = "com.clashflux.android",
                        includeSystemApps = true,
                        resolveLabel = { throw CancellationException("label cancelled") },
                    )
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("CancellationException must propagate", caughtCancel)

            // 其他运行时异常降级返回空列表
            val fallback =
                loadInstalledAppsSafely {
                    resolveInstalledAppsConcurrently(
                        candidates = candidates,
                        packageNameOf = { it.pkg },
                        isSystemAppOf = { it.isSystem },
                        selfPackageName = "com.clashflux.android",
                        includeSystemApps = true,
                        resolveLabel = { throw SecurityException("pm error") },
                    )
                }
            assertTrue(fallback.isEmpty())
        }
}
