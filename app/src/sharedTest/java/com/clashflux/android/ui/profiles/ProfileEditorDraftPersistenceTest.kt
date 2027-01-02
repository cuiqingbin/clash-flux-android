package com.clashflux.android.ui.profiles

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.Profile
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.proxies.ProxyQuickRulesHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfileEditorDraftPersistenceTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun addProfileDialog_preservesInputsAndErrorAcrossStateRestoration() {
        val restorationTester = StateRestorationTester(composeTestRule)
        restorationTester.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                AddProfileDialog(
                    onDismiss = {},
                    onConfirm = { _, _ -> Result.failure(IllegalStateException("网络超时")) },
                    onImportLocalFile = { _, _ -> Result.success(Unit) },
                )
            }
        }

        composeTestRule.onNodeWithText("配置名称 (可选)").performTextInput("我的机场")
        composeTestRule.onNodeWithText("订阅 URL / 节点链接 / Base64 *").performTextInput("https://example.com/sub")
        composeTestRule.onNodeWithText("添加并导入").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("网络超时").assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("我的机场").assertIsDisplayed()
        composeTestRule.onNodeWithText("https://example.com/sub").assertIsDisplayed()
        composeTestRule.onNodeWithText("网络超时").assertIsDisplayed()
    }

    @Test
    fun editProfileInfoDialog_preservesDraftAcrossStateRestorationKeyedByProfileId() {
        val restorationTester = StateRestorationTester(composeTestRule)
        restorationTester.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditProfileInfoDialog(
                    profileId = "profile-1",
                    initialName = "OldName",
                    initialUrl = "https://old.example.com",
                    onDismiss = {},
                    onSave = { _, _ -> },
                )
            }
        }

        composeTestRule.onNodeWithText("OldName").performTextReplacement("OldName-Edited")

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("OldName-Edited").assertIsDisplayed()
    }

    @Test
    fun profileEditFileHost_preservesLargeFileForceEditAndSaveFailureWithoutReloadingDisk() {
        val restorationTester = StateRestorationTester(composeTestRule)
        val draftStore = ProfileEditorDraftStore()
        val profile =
            Profile(
                id = "p-large",
                name = "LargeProfile",
                url = "https://example.com/large",
                filePath = "/tmp/large.yaml",
            )
        val oversizedYaml =
            buildString(260_000) {
                append("port: 7890\n")
                while (length <= 250_500) {
                    append("# large yaml padding line\n")
                }
            }
        var loadCalls = 0
        var shouldSaveSucceed = false
        var dismissed = false

        restorationTester.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                if (!dismissed) {
                    ProfileEditFileHost(
                        profile = profile,
                        draftStore = draftStore,
                        loadProfileYaml = {
                            loadCalls++
                            oversizedYaml
                        },
                        onSaveProfileYaml = { _, _ -> shouldSaveSucceed },
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithText("仍要编辑").performClick()
        composeTestRule.waitForIdle()

        // 触发一次保存失败，保留 saveError 与 forceEditLargeFile
        composeTestRule.onNodeWithText("保存").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("配置文件保存失败，请检查配置内容或重试（当前修改已保留）").assertIsDisplayed()

        // 模拟配置变更重建，不应重读磁盘且不应退回只读预览
        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithText("编辑文件").assertIsDisplayed()
        composeTestRule.onNodeWithText("仍要编辑").assertDoesNotExist()
        composeTestRule.onNodeWithText("配置文件保存失败，请检查配置内容或重试（当前修改已保留）").assertIsDisplayed()

        // 重试保存成功后应清理草稿存储
        shouldSaveSucceed = true
        composeTestRule.onNodeWithText("保存").performClick()
        composeTestRule.waitForIdle()
        assertNull(draftStore.currentDraft())
    }

    @Test
    fun proxyQuickRulesHost_preservesRuleDraftAcrossRestorationAndClearsOnCancel() {
        val restorationTester = StateRestorationTester(composeTestRule)
        val draftStore = ProfileEditorDraftStore()
        var loadCalls = 0
        var dismissed = false

        restorationTester.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                if (!dismissed) {
                    ProxyQuickRulesHost(
                        profileId = "p1",
                        currentProfileName = "MainProfile",
                        targetNode = "HK-01",
                        draftStore = draftStore,
                        loadProfileRulesData = {
                            loadCalls++
                            listOf(
                                ClashRule(type = "DOMAIN-SUFFIX", payload = "init.com", policy = "DIRECT"),
                            ) to listOf("DIRECT", "HK-01")
                        },
                        onSaveProfileRules = { _, _ -> true },
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithText("规则内容 *").performTextInput("custom.example.com")
        composeTestRule.onNodeWithText("添加前置规则").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("custom.example.com").assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithText("custom.example.com").assertIsDisplayed()

        composeTestRule.onNodeWithText("取消").performClick()
        composeTestRule.waitForIdle()
        assertNull(draftStore.currentDraft())
    }

    @Test
    fun profileEditProxiesHost_preservesInnerProxyDetailDialogDraftAcrossRestoration() {
        val restorationTester = StateRestorationTester(composeTestRule)
        val draftStore = ProfileEditorDraftStore()
        val profile =
            Profile(
                id = "p-proxies",
                name = "ProxyProfile",
                url = "https://example.com/proxies",
                filePath = "/tmp/proxies.yaml",
            )
        var loadCalls = 0

        restorationTester.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProfileEditProxiesHost(
                    profile = profile,
                    draftStore = draftStore,
                    loadProfileProxies = {
                        loadCalls++
                        listOf(
                            mapOf("name" to "HK-01", "type" to "vless", "server" to "1.1.1.1", "port" to 443),
                        )
                    },
                    onSaveProfileProxies = { _, _ -> true },
                    onDismiss = {},
                )
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithContentDescription("编辑节点 HK-01").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("SNI / Servername (可选)").performTextInput("sni.keep.example")

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        assertEquals(1, loadCalls)
        composeTestRule.onNodeWithText("编辑代理节点").assertIsDisplayed()
        composeTestRule.onNodeWithText("sni.keep.example").assertIsDisplayed()
    }
}
