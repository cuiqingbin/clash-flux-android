package com.clashflux.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpnSelectorRestorerTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        YamlProxyGroupParser.clearCacheForTesting()
        MihomoCoreManager.resetRuntimeStateForTesting()
    }

    @After
    fun tearDown() {
        YamlProxyGroupParser.clearCacheForTesting()
        MihomoCoreManager.resetRuntimeStateForTesting()
    }

    @Test
    fun `patchSelectorInternal enforces init and non-blank guards and catches JNI throwables`() {
        val patchedCalls = mutableListOf<Pair<String, String>>()

        // Uninitialized core returns false without invoking JNI
        assertFalse(
            MihomoCoreManager.patchSelectorInternal(
                group = "Proxy",
                name = "HK-01",
                initialized = false,
                nativePatch = { g, n ->
                    patchedCalls.add(g to n)
                    true
                },
            ),
        )
        assertTrue(patchedCalls.isEmpty())

        // Blank group or target returns false without invoking JNI
        assertFalse(
            MihomoCoreManager.patchSelectorInternal(
                group = "  ",
                name = "HK-01",
                initialized = true,
                nativePatch = { g, n ->
                    patchedCalls.add(g to n)
                    true
                },
            ),
        )
        assertFalse(
            MihomoCoreManager.patchSelectorInternal(
                group = "Proxy",
                name = "",
                initialized = true,
                nativePatch = { g, n ->
                    patchedCalls.add(g to n)
                    true
                },
            ),
        )
        assertTrue(patchedCalls.isEmpty())

        // Valid call forwards return value
        assertTrue(
            MihomoCoreManager.patchSelectorInternal(
                group = "Proxy",
                name = "HK-01",
                initialized = true,
                nativePatch = { g, n ->
                    patchedCalls.add(g to n)
                    true
                },
            ),
        )
        assertFalse(
            MihomoCoreManager.patchSelectorInternal(
                group = "Proxy",
                name = "Missing",
                initialized = true,
                nativePatch = { g, n ->
                    patchedCalls.add(g to n)
                    false
                },
            ),
        )
        assertEquals(listOf("Proxy" to "HK-01", "Proxy" to "Missing"), patchedCalls)

        // Throwable from JNI is caught and returns false
        assertFalse(
            MihomoCoreManager.patchSelectorInternal(
                group = "Proxy",
                name = "JP-01",
                initialized = true,
                nativePatch = { _, _ -> throw UnsatisfiedLinkError("simulated jni failure") },
            ),
        )
    }

    @Test
    fun `restoreSavedSelectors patches manual groups with scoped preference and ignores legacy DIRECT fallback`() {
        val yaml =
            """
            proxies:
              - name: HK-01
                type: ss
                server: 198.51.100.1
                port: 443
                cipher: aes-128-gcm
                password: pwd
              - name: JP-01
                type: ss
                server: 198.51.100.2
                port: 443
                cipher: aes-128-gcm
                password: pwd
            proxy-groups:
              - name: 节点选择
                type: select
                proxies:
                  - HK-01
                  - JP-01
                  - DIRECT
              - name: 自动选择
                type: url-test
                proxies:
                  - HK-01
                  - JP-01
              - name: 流媒体
                type: select
                proxies:
                  - HK-01
                  - JP-01
                  - DIRECT
            rules:
              - MATCH,节点选择
            """.trimIndent()
        val configFile = tempFolder.newFile("selectors.yaml").apply { writeText(yaml) }
        val prefs =
            mapOf(
                "profile:p1:节点选择" to "JP-01",
                // Legacy unscoped DIRECT must be ignored when profileId is present
                "流媒体" to "DIRECT",
            )
        val calls = mutableListOf<Pair<String, String>>()

        VpnSelectorRestorer.restoreSavedSelectors(
            profileId = "p1",
            configFile = configFile,
            readPreference = { key -> prefs[key] },
            readAllPreferences = { prefs },
            patchSelector = { group, target ->
                calls.add(group to target)
                true
            },
        )

        // Manual groups patched (url-test skipped); 节点选择 uses scoped JP-01, 流媒体 keeps default HK-01
        assertEquals(
            listOf(
                "节点选择" to "JP-01",
                "流媒体" to "HK-01",
                YamlProxyGroupParser.GLOBAL_GROUP_NAME to "JP-01",
            ),
            calls,
        )
    }

    @Test
    fun `restoreSavedSelectors falls back to primary group name when GLOBAL target patch returns false`() {
        val yaml =
            """
            proxies:
              - name: SG-01
                type: ss
                server: 198.51.100.3
                port: 443
                cipher: aes-128-gcm
                password: pwd
            proxy-groups:
              - name: 节点选择
                type: select
                proxies:
                  - SG-01
            rules:
              - MATCH,节点选择
            """.trimIndent()
        val configFile = tempFolder.newFile("global_fallback.yaml").apply { writeText(yaml) }
        val calls = mutableListOf<Pair<String, String>>()

        VpnSelectorRestorer.restoreSavedSelectors(
            profileId = "p2",
            configFile = configFile,
            readPreference = { null },
            readAllPreferences = { emptyMap<String, Any>() },
            patchSelector = { group, target ->
                calls.add(group to target)
                // Simulate GLOBAL -> SG-01 failing so restorer falls back to GLOBAL -> 节点选择
                !(group == YamlProxyGroupParser.GLOBAL_GROUP_NAME && target == "SG-01")
            },
        )

        assertEquals(
            listOf(
                "节点选择" to "SG-01",
                YamlProxyGroupParser.GLOBAL_GROUP_NAME to "SG-01",
                YamlProxyGroupParser.GLOBAL_GROUP_NAME to "节点选择",
            ),
            calls,
        )
    }

    @Test
    fun `restoreSavedSelectors falls back to saved preferences when config has no parseable groups`() {
        val configFile =
            tempFolder.newFile("providers_only.yaml").apply {
                writeText("proxy-providers:\n  airport:\n    type: http\n")
            }
        val prefs =
            linkedMapOf<String, Any>(
                "profile:p1:Proxy" to "US-01",
                "profile:p2:Proxy" to "ShouldSkipOtherProfile",
                "LegacyGroup" to "TW-01",
                "BlankTarget" to "   ",
                "NonString" to 123,
            )
        val calls = mutableListOf<Pair<String, String>>()

        VpnSelectorRestorer.restoreSavedSelectors(
            profileId = "p1",
            configFile = configFile,
            readPreference = { key -> prefs[key] as? String },
            readAllPreferences = { prefs },
            patchSelector = { group, target ->
                calls.add(group to target)
                true
            },
        )

        assertEquals(
            listOf(
                "Proxy" to "US-01",
                "LegacyGroup" to "TW-01",
            ),
            calls,
        )
    }

    @Test
    fun `restoreSavedSelectors swallows unexpected exceptions safely`() {
        val configFile = File(tempFolder.root, "missing.yaml")
        val calls = mutableListOf<Pair<String, String>>()

        VpnSelectorRestorer.restoreSavedSelectors(
            profileId = "p1",
            configFile = configFile,
            readText = { throw IllegalStateException("io boom") },
            readPreference = { null },
            readAllPreferences = { emptyMap<String, Any>() },
            patchSelector = { group, target ->
                calls.add(group to target)
                true
            },
        )

        assertTrue(calls.isEmpty())
    }
}
