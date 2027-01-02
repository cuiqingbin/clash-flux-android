package com.clashflux.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [InstalledAppsUidSync] 独立纯 JVM 单元测试。
 */
class InstalledAppsUidSyncTest {
    @Before
    fun setUp() {
        InstalledAppsUidSync.resetLastNotifiedAppsPayloadForTest()
    }

    @After
    fun tearDown() {
        InstalledAppsUidSync.resetLastNotifiedAppsPayloadForTest()
    }

    @Test
    fun notifyInstalledAppsIfChanged_deduplicatesIdenticalPayloadAndNotifiesOnChange() {
        val notified = mutableListOf<String>()

        assertTrue(InstalledAppsUidSync.notifyInstalledAppsIfChanged("10001:com.example.a") { notified.add(it) })
        assertFalse(InstalledAppsUidSync.notifyInstalledAppsIfChanged("10001:com.example.a") { notified.add(it) })
        assertTrue(
            InstalledAppsUidSync.notifyInstalledAppsIfChanged("10001:com.example.a,10002:com.example.b") {
                notified.add(it)
            },
        )
        assertEquals(
            listOf("10001:com.example.a", "10001:com.example.a,10002:com.example.b"),
            notified,
        )
    }

    @Test
    fun notifyInstalledAppsIfChanged_doesNotCachePayloadWhenNativeCallThrows() {
        var attempts = 0
        val error =
            runCatching {
                InstalledAppsUidSync.notifyInstalledAppsIfChanged("10001:com.example.a") {
                    attempts++
                    throw IllegalStateException("bridge not ready")
                }
            }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(1, attempts)

        // 失败后不得更新缓存，下一次使用相同 payload 重试仍应触发通知
        val delivered = mutableListOf<String>()
        assertTrue(
            InstalledAppsUidSync.notifyInstalledAppsIfChanged("10001:com.example.a") {
                attempts++
                delivered.add(it)
            },
        )
        assertEquals(2, attempts)
        assertEquals(listOf("10001:com.example.a"), delivered)
    }

    @Test
    fun formatInstalledAppsUidList_mergesSingleUserSharedUserIdAndPreservesSinglePackageName() {
        val entries =
            listOf(
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10020,
                    packageName = "com.example.solo",
                    sharedUserId = "com.example.solo.shared",
                ),
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10010,
                    packageName = "com.google.android.gms",
                    sharedUserId = "com.google.uid.shared",
                ),
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10010,
                    packageName = "com.google.android.gsf",
                    sharedUserId = "com.google.uid.shared",
                ),
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10005,
                    packageName = "com.example.plain",
                    sharedUserId = null,
                ),
            )

        // 按 UID 升序排列；多包共享同一 sharedUserId 合并为 sharedUserId；单包声明 sharedUserId 保留具体包名
        val formatted = InstalledAppsUidSync.formatInstalledAppsUidList(entries)
        assertEquals(
            "10005:com.example.plain,10010:com.google.uid.shared,10020:com.example.solo",
            formatted,
        )
    }

    @Test
    fun formatInstalledAppsUidList_sanitizesDelimitersAndReturnsEmptyForAllInvalidInputs() {
        val allInvalid =
            listOf(
                MihomoCoreManager.InstalledAppEntry(uid = -1, packageName = "com.example.neg", sharedUserId = null),
                MihomoCoreManager.InstalledAppEntry(uid = 10001, packageName = "  , : \t ", sharedUserId = null),
                MihomoCoreManager.InstalledAppEntry(uid = 10002, packageName = "", sharedUserId = "shared.only"),
            )
        assertEquals("", InstalledAppsUidSync.formatInstalledAppsUidList(allInvalid))

        val dirtyTokens =
            listOf(
                MihomoCoreManager.InstalledAppEntry(
                    uid = 10030,
                    packageName = " com.example:dirty,app ",
                    sharedUserId = " , : ",
                ),
            )
        assertEquals("10030:com.exampledirtyapp", InstalledAppsUidSync.formatInstalledAppsUidList(dirtyTokens))
    }
}
