package com.clashflux.android.ui.main

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.SegmentedModeSelector
import com.clashflux.android.ui.connections.ConnectionsScreen
import com.clashflux.android.ui.dashboard.DashboardScreen
import com.clashflux.android.ui.profiles.EditProfileFileDialog
import com.clashflux.android.ui.profiles.EditProfileInfoDialog
import com.clashflux.android.ui.profiles.EditProxiesDialog
import com.clashflux.android.ui.profiles.EditRulesDialog
import com.clashflux.android.ui.profiles.ProfilesScreen
import com.clashflux.android.ui.proxies.ProxiesScreen
import com.clashflux.android.ui.settings.SettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ScreenComponentsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun dashboardScreen_onlyPowerOrbTriggersConnectionToggle_andDisplaysShortcuts() {
        var toggleCount = 0
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                DashboardScreen(
                    status = ConnectionStatus.Disconnected,
                    currentSpeed = TrafficStats(0, 0),
                    speedHistory = emptyList(),
                    selectedMode = ProxyMode.Rule,
                    currentProfileName = "Default",
                    currentNodeName = "HK-01",
                    onToggleConnection = { toggleCount++ },
                    onModeSelected = {},
                    onNavigateToProxies = {},
                    onNavigateToProfiles = {}
                )
            }
        }

        // Clicking outside the power orb on hero card status label must not toggle VPN accidentally
        composeTestRule.onNodeWithText("点击开启代理").performClick()
        assertEquals(0, toggleCount)

        // Clicking the dedicated power orb toggles connection
        composeTestRule.onNodeWithContentDescription("Toggle Connection").performClick()
        assertEquals(1, toggleCount)

        composeTestRule.onNodeWithText("Default").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("HK-01").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun profilesScreen_addDialogStaysOpenWithErrorOnFailureAndClosesOnSuccess() {
        var shouldFail = true
        var updateAllClicks = 0
        val profiles = listOf(
            Profile(
                id = "p1",
                name = "Airport",
                url = "https://example.com/sub",
                filePath = "/tmp/p1.yaml",
                isSelected = true
            )
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProfilesScreen(
                    profiles = profiles,
                    onSelectProfile = {},
                    onUpdateProfile = {},
                    onDeleteProfile = {},
                    onUpdateAllProfiles = { updateAllClicks++ },
                    onAddProfile = { _, _ ->
                        if (shouldFail) {
                            Result.failure(IllegalStateException("订阅解析失败"))
                        } else {
                            Result.success(Unit)
                        }
                    }
                )
            }
        }

        composeTestRule.onNodeWithText("更新全部").performClick()
        assertEquals(1, updateAllClicks)

        composeTestRule.onNodeWithContentDescription("Add Profile").performClick()
        composeTestRule.onNodeWithText("添加订阅配置").assertIsDisplayed()
        composeTestRule.onNodeWithText("订阅 URL / 节点链接 / Base64")
            .performTextInput("https://example.com/bad")

        composeTestRule.onNodeWithText("添加并导入").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("订阅解析失败").assertIsDisplayed()
        composeTestRule.onNodeWithText("添加订阅配置").assertIsDisplayed()

        shouldFail = false
        composeTestRule.onNodeWithText("添加并导入").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("添加订阅配置").assertDoesNotExist()
    }

    @Test
    fun proxiesScreen_displaysGroupAndNodeAndHandlesSelection() {
        var selectedPair: Pair<String, String>? = null
        val groups = listOf(
            ProxyGroup(
                name = "Proxy",
                type = "select",
                now = "HK-01",
                all = listOf(
                    ProxyNode(name = "HK-01", type = "vless", delay = 35),
                    ProxyNode(name = "JP-02", type = "trojan", delay = 80)
                )
            )
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxiesScreen(
                    groups = groups,
                    activeProfileId = "p1",
                    onSelectNode = { g, n -> selectedPair = g to n },
                    onTestGroupDelay = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Proxy").assertIsDisplayed()
        composeTestRule.onNodeWithText("JP-02").performClick()
        assertEquals("Proxy" to "JP-02", selectedPair)
    }

    @Test
    fun proxiesScreen_supportsCollapseExpandSearchSortLongPressAndDelayCallbacks() {
        var testedGroup: String? = null
        var testedNode: Pair<String, String>? = null
        val groups = listOf(
            ProxyGroup(
                name = "Proxy",
                type = "select",
                now = "HK-01",
                all = listOf(
                    ProxyNode(name = "JP-02", type = "trojan", delay = 80),
                    ProxyNode(name = "HK-01", type = "vless", delay = 35)
                )
            )
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxiesScreen(
                    groups = groups,
                    activeProfileId = "p1",
                    onSelectNode = { _, _ -> },
                    onTestGroupDelay = { testedGroup = it },
                    onTestNodeDelay = { g, n -> testedNode = g to n }
                )
            }
        }

        // Collapse group hides nodes
        composeTestRule.onNodeWithText("Proxy").performClick()
        composeTestRule.onNodeWithText("JP-02").assertDoesNotExist()

        // Search auto-expands matching group
        composeTestRule.onNodeWithText("搜索节点或策略组...").performTextInput("JP-02")
        composeTestRule.onNodeWithText("JP-02").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Clear").performClick()

        // Expand back
        composeTestRule.onNodeWithText("Proxy").performClick()
        composeTestRule.onNodeWithText("HK-01").assertIsDisplayed()

        // Sort toggle and delay callbacks
        composeTestRule.onNodeWithContentDescription("按延迟排序").performClick()
        composeTestRule.onNodeWithContentDescription("Test Delay").performClick()
        assertEquals("Proxy", testedGroup)

        composeTestRule.onNodeWithText("35 ms").performClick()
        assertEquals("Proxy" to "HK-01", testedNode)

        // Long-press opens bottom sheet menu
        composeTestRule.onNodeWithText("HK-01").performTouchInput { longClick() }
        composeTestRule.onNodeWithText("为此节点创建分流规则").assertIsDisplayed()
    }

    @Test
    fun proxiesScreen_virtualizesLargeNodeListUntilScrolledIntoView() {
        val largeNodes = (0 until 1_000).map { idx ->
            ProxyNode(name = "Node-$idx", type = "vless", delay = 20 + (idx % 100))
        }
        val groups = listOf(
            ProxyGroup(
                name = "MegaGroup",
                type = "select",
                now = "Node-0",
                all = largeNodes
            )
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxiesScreen(
                    groups = groups,
                    activeProfileId = "p1",
                    onSelectNode = { _, _ -> },
                    onTestGroupDelay = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Node-0").assertIsDisplayed()
        composeTestRule.onNodeWithText("Node-999").assertDoesNotExist()

        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasText("Node-999"))
        composeTestRule.onNodeWithText("Node-999").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_displaysPortsOpensDialogAndTriggersGeoUpdate() {
        var geoClicks = 0
        var selectedLogLevel = ""
        val settings = AppSettings(
            mixedPort = 9992,
            httpPort = 9990,
            socksPort = 9991,
            autoUpdateProfiles = true,
            logLevel = "info"
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                SettingsScreen(
                    settings = settings,
                    onNavigateToPerAppProxy = {},
                    onUpdateGeoDatabase = { geoClicks++ },
                    onLogLevelChange = { selectedLogLevel = it }
                )
            }
        }

        composeTestRule.onNodeWithText("启动时自动更新订阅").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("9992 (点击修改)").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("9990 / 9991").performScrollTo().assertIsDisplayed()

        composeTestRule.onNodeWithText("更新 GeoIP / GeoSite 数据库").performScrollTo().performClick()
        assertTrue(geoClicks == 1)

        composeTestRule.onNodeWithText("INFO").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("DEBUG").performClick()
        assertEquals("debug", selectedLogLevel)

        composeTestRule.onNodeWithText("混合端口 (Mixed Port)").performScrollTo().performClick()
        composeTestRule.onNodeWithText("保存并应用").assertIsDisplayed()
        composeTestRule.onNodeWithText("取消").performClick()
    }

    @Test
    fun connectionsScreen_displaysTabsAndSwitchesToRealtimeLogs() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ConnectionsScreen(
                    connections = emptyList(),
                    onCloseAll = {},
                    onCloseConnection = {},
                    logs = emptyList()
                )
            }
        }

        composeTestRule.onNodeWithText("连接记录 (0)").assertIsDisplayed()
        composeTestRule.onNodeWithText("暂无连接记录（访问网页后将实时显示）").assertIsDisplayed()

        composeTestRule.onNodeWithText("实时日志 (0)").performClick()
        composeTestRule.onNodeWithText("实时日志 (0)").assertIsDisplayed()
    }

    @Test
    fun segmentedModeSelector_exposesTabRoleSelectionAnd48dpHeight() {
        var selectedMode = ProxyMode.Rule
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                SegmentedModeSelector(
                    selectedMode = selectedMode,
                    onModeSelected = { selectedMode = it }
                )
            }
        }

        val ruleTab = composeTestRule.onNodeWithText("规则")
        ruleTab.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        ruleTab.assertIsSelected()
        ruleTab.assertHeightIsAtLeast(48.dp)

        val globalTab = composeTestRule.onNodeWithText("全局")
        globalTab.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        globalTab.assertIsNotSelected()
        globalTab.assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun dashboardScreen_exposesHeadingsSwitchSemanticsAndNodeChipTouchTarget() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                DashboardScreen(
                    status = ConnectionStatus.Connected,
                    currentSpeed = TrafficStats(0, 0),
                    speedHistory = emptyList(),
                    selectedMode = ProxyMode.Rule,
                    currentProfileName = "Default",
                    currentNodeName = "HK-01",
                    onToggleConnection = {},
                    onModeSelected = {},
                    onNavigateToProxies = {},
                    onNavigateToProfiles = {}
                )
            }
        }

        composeTestRule.onNodeWithContentDescription("Toggle Connection")
            .assertIsToggleable()
            .assertIsOn()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))

        composeTestRule.onNodeWithText("代理转发模式")
            .performScrollTo()
            .assert(isHeading())
        composeTestRule.onNodeWithText("实时速率与流量监控")
            .performScrollTo()
            .assert(isHeading())
    }

    @Test
    fun proxiesScreen_exposesHeadingToggleSortExpansionSelectionAnd48dpTargets() {
        val groups = listOf(
            ProxyGroup(
                name = "Proxy",
                type = "select",
                now = "HK-01",
                all = listOf(
                    ProxyNode(name = "HK-01", type = "vless", delay = 35),
                    ProxyNode(name = "JP-02", type = "trojan", delay = 80)
                )
            )
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxiesScreen(
                    groups = groups,
                    activeProfileId = "p1",
                    onSelectNode = { _, _ -> },
                    onTestGroupDelay = {}
                )
            }
        }

        composeTestRule.onNodeWithText("代理节点").assert(isHeading())

        composeTestRule.onNodeWithContentDescription("按延迟排序")
            .assertIsToggleable()
            .assertIsOff()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        composeTestRule.onNodeWithContentDescription("Test Delay")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        composeTestRule.onNodeWithText("HK-01", useUnmergedTree = false)
            .assertIsSelected()
            .assertHeightIsAtLeast(48.dp)

        composeTestRule.onNodeWithText("JP-02", useUnmergedTree = false)
            .assertIsNotSelected()
            .assertHeightIsAtLeast(48.dp)

        composeTestRule.onNodeWithText("35 ms")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun settingsScreen_exposesHeadingsMergedSwitchesAnd48dpRows() {
        val settings = AppSettings(
            mixedPort = 7890,
            httpPort = 7891,
            socksPort = 7892,
            startOnBoot = true,
            logLevel = "info"
        )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                SettingsScreen(
                    settings = settings,
                    onNavigateToPerAppProxy = {}
                )
            }
        }

        composeTestRule.onNodeWithText("系统设置").assert(isHeading())
        composeTestRule.onNodeWithText("移动端特化功能").assert(isHeading())

        composeTestRule.onNodeWithText("开机自启连接")
            .performScrollTo()
            .assertIsToggleable()
            .assertIsOn()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertHeightIsAtLeast(48.dp)

        composeTestRule.onNodeWithText("混合端口 (Mixed Port)")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun customDialogs_exposePaneTitleSemantics() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditProfileInfoDialog(
                    initialName = "Test",
                    initialUrl = "https://example.com",
                    onDismiss = {},
                    onSave = { _, _ -> }
                )
            }
        }
        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "编辑配置信息")
        ).assertIsDisplayed()
    }

    @Test
    fun editFileDialog_exposesPaneTitleSemantics() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditProfileFileDialog(
                    profileName = "Test",
                    initialContent = "port: 7890",
                    onDismiss = {},
                    onSave = {}
                )
            }
        }
        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "编辑文件")
        ).assertIsDisplayed()
    }

    @Test
    fun editProxiesAndRulesDialogs_exposePaneTitleAnd48dpIconButtons() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditProxiesDialog(
                    profileName = "Test",
                    initialProxies = listOf(
                        mapOf("name" to "HK-01", "type" to "vless", "server" to "1.1.1.1", "port" to 443)
                    ),
                    onDismiss = {},
                    onSave = {}
                )
            }
        }
        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "编辑节点")
        ).assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Edit")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithContentDescription("Delete")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun editRulesDialog_exposesPaneTitleAnd48dpDeleteButton() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditRulesDialog(
                    profileName = "Test",
                    initialRules = listOf(
                        ClashRule(type = "DOMAIN-SUFFIX", payload = "example.com", policy = "DIRECT")
                    ),
                    availablePolicies = listOf("DIRECT", "PROXY"),
                    onDismiss = {},
                    onSave = {}
                )
            }
        }
        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "编辑规则")
        ).assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Delete Rule")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }
}
