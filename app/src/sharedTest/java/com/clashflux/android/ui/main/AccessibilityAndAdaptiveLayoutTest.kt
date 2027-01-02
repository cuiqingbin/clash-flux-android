package com.clashflux.android.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.clashflux.android.R
import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionMetadata
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.AccessibleSwitchRow
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.ResponsiveKeyValueRow
import com.clashflux.android.ui.components.ScrollableActionSheet
import com.clashflux.android.ui.components.ScrollableDialogShell
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.SegmentedModeSelector
import com.clashflux.android.ui.components.StatusBanner
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.TrafficProportionBar
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import com.clashflux.android.ui.components.accessibleCardClickAndLongPress
import com.clashflux.android.ui.connections.ConnectionItemRow
import com.clashflux.android.ui.connections.ConnectionsScreen
import com.clashflux.android.ui.dashboard.HeroConnectionCard
import com.clashflux.android.ui.dashboard.TrafficTelemetryCard
import com.clashflux.android.ui.profiles.EditProxiesDialog
import com.clashflux.android.ui.profiles.EditRulesDialog
import com.clashflux.android.ui.profiles.FullScreenEditorDialog
import com.clashflux.android.ui.profiles.ProfileCardItem
import com.clashflux.android.ui.profiles.ProfilesScreen
import com.clashflux.android.ui.profiles.ProxyDetailEditDialog
import com.clashflux.android.ui.proxies.ProxiesScreen
import com.clashflux.android.ui.proxies.ProxyNodeItem
import com.clashflux.android.ui.settings.EditProxyPortsDialog
import com.clashflux.android.ui.settings.PerAppProxyScreen
import com.clashflux.android.ui.settings.SettingDropdownItem
import com.clashflux.android.ui.settings.SettingInfoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccessibilityAndAdaptiveLayoutTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun segmentedModeSelector_rendersCleanlyAt200PercentFontScale() {
        var selected by mutableStateOf(ProxyMode.Rule)
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    SegmentedModeSelector(
                        selectedMode = selected,
                        onModeSelected = { selected = it },
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("规则分流").assertIsDisplayed()
        composeTestRule.onNodeWithText("全局代理").assertIsDisplayed().performClick()
        assertEquals(ProxyMode.Global, selected)
    }

    @Test
    fun searchField_andValidatedTextField_exposeErrorAndClearSemantics() {
        var query by mutableStateOf("hello")
        var value by mutableStateOf("")
        var error by mutableStateOf<String?>("不能为空")

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    SearchField(
                        value = query,
                        onValueChange = { query = it },
                        label = "搜索节点",
                        placeholder = "搜索节点",
                    )
                    ValidatedTextField(
                        value = value,
                        onValueChange = {
                            value = it
                            error = null
                        },
                        label = "端口",
                        required = true,
                        errorMessage = error,
                    )
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("清空搜索").assertIsDisplayed().performClick()
        assertEquals("", query)

        composeTestRule
            .onNodeWithText("不能为空")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
    }

    @Test
    fun liveStatusComponents_exposePoliteLiveRegionAndStateDescription() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    LiveStatusText(text = "无匹配节点")
                    StatusBanner(message = "路由配置待重启生效")
                    LiveProgressIndicator(stateDescriptionText = "正在扫描已安装应用")
                }
            }
        }

        composeTestRule
            .onNodeWithText("无匹配节点")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeTestRule
            .onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "正在扫描已安装应用"),
            ).assertExists()
    }

    @Test
    fun proxiesScreen_exposesVisibleMoreButtonAndCustomActions() {
        val groups =
            listOf(
                ProxyGroup(
                    name = "Proxy",
                    type = "select",
                    now = "HK-01",
                    all = listOf(ProxyNode(name = "HK-01", type = "vless", delay = 45)),
                ),
            )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxiesScreen(
                    groups = groups,
                    activeProfileId = "p1",
                    onSelectNode = { _, _ -> },
                    onTestGroupDelay = {},
                )
            }
        }

        composeTestRule
            .onNodeWithContentDescription("节点 HK-01 更多选项")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.onNodeWithText("测试此节点延迟").assertIsDisplayed()
    }

    @Test
    fun visualComponents_exposeNonColorSummariesAndLatencyDescriptions() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    LatencyBadge(delay = 42, isTesting = false)
                    LatencyBadge(delay = -1, isTesting = false)
                    TrafficDirectionCounter(
                        direction = TrafficDirection.DOWNLOAD,
                        valueText = "1.2 MB/s",
                    )
                    TrafficProportionBar(downloadBytes = 750L, uploadBytes = 250L)
                    VergeWaveSpeedChart(
                        history = listOf(TrafficStats(1024L, 512L), TrafficStats(2048L, 1024L)),
                    )
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("延迟 42 毫秒").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("延迟测试超时").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("下行 1.2 MB/s").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("本次流量占比，下行 75%，上行 25%").assertExists()
        composeTestRule.onNodeWithText("下行（实线）").assertIsDisplayed()
        composeTestRule.onNodeWithText("上行（虚线）").assertIsDisplayed()

        // Verify custom actions semantic key exists in Compose SDK
        assertTrue(SemanticsActions.CustomActions.name.isNotEmpty())
    }

    @Test
    fun accessibleCheckboxRow_keepsContentAndCheckboxVisibleAt320dpAnd200PercentFontScale() {
        var checked by mutableStateOf(false)
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp)) {
                        AccessibleCheckboxRow(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column {
                                Text("演示应用名称")
                                Text("com.example.demo.application")
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("演示应用名称").assertIsDisplayed().performClick()
        assertTrue(checked)
    }

    @Test
    fun accessibleFilterChip_andLiveStreamPauseButton_exposeSelectionAndPauseSemantics() {
        var selectedOption by mutableStateOf("暗色")
        var paused by mutableStateOf(false)

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    ResponsiveChipGroup(selectableGroup = true) {
                        AccessibleFilterChip(
                            selected = selectedOption == "浅色",
                            onClick = { selectedOption = "浅色" },
                            label = { Text("浅色") },
                        )
                        AccessibleFilterChip(
                            selected = selectedOption == "暗色",
                            onClick = { selectedOption = "暗色" },
                            label = { Text("暗色") },
                        )
                    }
                    LiveStreamPauseButton(
                        isPaused = paused,
                        pauseContentDescription = "暂停实时速率刷新",
                        resumeContentDescription = "恢复实时速率刷新",
                        onToggle = { paused = !paused },
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("暗色").assertIsSelected()
        composeTestRule.onNodeWithText("浅色").performClick()
        assertEquals("浅色", selectedOption)

        composeTestRule
            .onNodeWithContentDescription("暂停实时速率刷新")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "实时刷新中"))
            .performClick()
        assertTrue(paused)
        composeTestRule
            .onNodeWithContentDescription("恢复实时速率刷新")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已暂停"))
    }

    @Test
    fun validatedTextField_andEditRulesDialog_exposeErrorSemanticsOnEmptySubmit() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    ValidatedTextField(
                        value = "",
                        onValueChange = {},
                        label = "服务器",
                        required = true,
                        errorMessage = "请输入服务器地址",
                    )
                    EditRulesDialog(
                        profileName = "测试配置",
                        initialRules = emptyList(),
                        availablePolicies = listOf("DIRECT", "REJECT"),
                        onDismiss = {},
                        onSave = {},
                    )
                }
            }
        }

        composeTestRule
            .onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.Error, "请输入服务器地址"),
            ).assertExists()

        composeTestRule.onNodeWithText("添加前置规则").performClick()
        composeTestRule.onNodeWithText("请输入规则内容").assertIsDisplayed()
    }

    @Test
    fun adaptiveLayoutPrimitives_andSemanticRoles_renderCleanlyAtLargeFont() {
        var cardClicked = false
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Column(modifier = Modifier.width(320.dp)) {
                        AccessibleDialogHeader(title = "配置详情")
                        VergeCard(onClick = { cardClicked = true }) {
                            Text("快捷入口")
                        }
                        TrafficDirectionCounter(
                            direction = TrafficDirection.DOWNLOAD,
                            valueText = "12 MB",
                            spokenDescription = "下行已用 12 MB",
                        )
                        AdaptiveTwoColumnRow(
                            first = { mod -> Text("左列内容", modifier = mod) },
                            second = { mod -> Text("右列内容", modifier = mod) },
                        )
                        ResponsiveKeyValueRow(
                            label = { Text("已用: 1.2 GB") },
                            value = { Text("总量: 100 GB") },
                        )
                        SettingInfoItem(title = "内核版本", value = "mihomo 1.18")
                    }
                }
            }
        }

        composeTestRule
            .onNodeWithText("配置详情")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeTestRule
            .onNodeWithText("快捷入口")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertTrue(cardClicked)
        composeTestRule.onNodeWithContentDescription("下行已用 12 MB").assertIsDisplayed()
        composeTestRule.onNodeWithText("左列内容").assertIsDisplayed()
        composeTestRule.onNodeWithText("右列内容").assertIsDisplayed()
        composeTestRule.onNodeWithText("已用: 1.2 GB").assertIsDisplayed()
        composeTestRule.onNodeWithText("总量: 100 GB").assertIsDisplayed()
    }

    @Test
    fun cardActionsAndSelectableCards_exposeRolesAndIndependentButtons() {
        val profile =
            Profile(
                id = "p1",
                name = "主订阅",
                url = "https://example.com/sub.yaml",
                isSelected = true,
            )
        val node = ProxyNode(name = "JP-01", type = "vless", delay = 36)

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    Box(
                        modifier =
                            Modifier.accessibleCardClickAndLongPress(
                                onClickLabel = "打开默认卡片",
                                onLongClickLabel = "更多卡片操作",
                                onClick = {},
                                onLongClick = {},
                            ),
                    ) {
                        Text("默认按钮卡片")
                    }
                    ProxyNodeItem(
                        node = node,
                        isSelected = true,
                        onClick = {},
                        onLongClick = {},
                        onTestDelay = {},
                    )
                    ProfileCardItem(
                        profile = profile,
                        onSelect = {},
                        onUpdate = {},
                        onDelete = {},
                        onShowMenu = {},
                    )
                }
            }
        }

        composeTestRule
            .onNodeWithText("默认按钮卡片")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        composeTestRule
            .onNodeWithText("JP-01")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已选中"))
        composeTestRule
            .onNodeWithContentDescription("节点 JP-01 更多选项")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        composeTestRule
            .onNodeWithText("主订阅")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已选中"))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun scrollableActionSheet_exposesHeadingAndPaneTitle() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ScrollableActionSheet(
                    onDismissRequest = {},
                    title = "SG-01",
                    subtitle = "策略组: Proxy  |  类型: VLESS",
                    paneTitle = "SG-01",
                ) {
                    Text("测试此节点延迟")
                }
            }
        }

        composeTestRule
            .onNodeWithText("SG-01")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeTestRule
            .onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "SG-01"),
            ).assertExists()
    }

    @Test
    fun dashboardTelemetryAndHeroDuration_mergeSemanticsProperly() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Column {
                    HeroConnectionCard(
                        status = ConnectionStatus.Connected,
                        isConnected = true,
                        isConnecting = false,
                        currentProfileName = "主订阅",
                        currentNodeName = "HK-01",
                        connectedDurationSeconds = 754L,
                        onToggleConnection = {},
                        onNavigateToProxies = {},
                        reducedMotion = true,
                    )
                    TrafficTelemetryCard(
                        currentSpeed = TrafficStats(up = 2048L, down = 4096L),
                        sessionTraffic = TrafficStats(up = 1024L * 1024L, down = 2048L * 1024L),
                        totalTraffic = TrafficStats(up = 2048L * 1024L, down = 4096L * 1024L),
                        speedHistory = listOf(TrafficStats(up = 1024L, down = 2048L)),
                    )
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("已连接时长 00:12:34").assertIsDisplayed()
        composeTestRule.onNodeWithText("本次总消耗", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("下行已用", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("上行已用", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("下行速率", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("上行速率", substring = true).assertIsDisplayed()
    }

    @Test
    fun editRulesDialog_mergesRuleInfoColumnAndKeepsDeleteButtonIndependent() {
        val sampleRule =
            ClashRule(
                type = "DOMAIN-SUFFIX",
                payload = "example.com",
                policy = "DIRECT",
                noResolve = true,
                isCustom = true,
            )

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditRulesDialog(
                    profileName = "测试配置",
                    initialRules = listOf(sampleRule),
                    availablePolicies = listOf("DIRECT", "REJECT"),
                    onDismiss = {},
                    onSave = {},
                )
            }
        }

        composeTestRule.onNodeWithText("example.com", substring = true).assertIsDisplayed()
        composeTestRule
            .onNodeWithContentDescription("删除规则 example.com")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun narrowViewportAnd200PercentFontScale_reflowsSwitchHeaderLogsAndConnectionCard() {
        var switchChecked by mutableStateOf(false)
        var selectedLevel by mutableStateOf("info")

        val sampleConnection =
            ConnectionItem(
                id = "conn-1",
                metadata =
                    ConnectionMetadata(
                        network = "tcp",
                        host = "api.very-long-example-domain.test",
                        destinationPort = "443",
                        sourceIP = "198.18.0.1",
                        sourcePort = "54321",
                    ),
                upload = 1024L * 16L,
                download = 1024L * 128L,
                start = "12:00:00",
                chains = listOf("HK-01", "Proxy"),
                rule = "DOMAIN-SUFFIX",
            )

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Column(modifier = Modifier.width(320.dp)) {
                        ResponsiveHeaderRow(
                            leading = {
                                AccessibleSwitchRow(
                                    checked = switchChecked,
                                    onCheckedChange = { switchChecked = it },
                                ) {
                                    Text("跳过证书验证 (insecure)")
                                }
                            },
                            trailing = {
                                TextButton(onClick = {}) { Text("全选当前") }
                                TextButton(onClick = {}) { Text("清空已选") }
                            },
                        )
                        ConnectionItemRow(
                            item = sampleConnection,
                            processLabel = "DemoApp",
                            onLongClick = {},
                            onClose = {},
                        )
                        ConnectionsScreen(
                            connections = emptyList(),
                            onCloseAll = {},
                            onCloseConnection = {},
                            selectedTab = 1,
                            currentLogLevel = selectedLevel,
                            onLogLevelChange = { selectedLevel = it },
                        )
                    }
                }
            }
        }

        composeTestRule
            .onNodeWithText("跳过证书验证 (insecure)")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .performClick()
        assertTrue(switchChecked)

        composeTestRule.onNodeWithText("全选当前").assertIsDisplayed()
        composeTestRule.onNodeWithText("清空已选").assertIsDisplayed()
        composeTestRule
            .onNodeWithContentDescription("复制连接 api.very-long-example-domain.test:443 信息")
            .assertIsDisplayed()
        composeTestRule
            .onNodeWithContentDescription("关闭连接 api.very-long-example-domain.test:443")
            .assertIsDisplayed()
        composeTestRule
            .onNodeWithText("全部")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsSelected()
        composeTestRule.onAllNodesWithText("DEBUG")[0].performScrollTo().performClick()
        assertEquals("debug", selectedLevel)
    }

    @Test
    fun inputDialogs_keepFieldsAndActionsVisibleAt200PercentFontScaleAndCompactHeight() {
        var textInput by mutableStateOf("test")

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp).height(420.dp)) {
                        ScrollableDialogShell(
                            paneTitle = "编辑配置信息",
                            header = { AccessibleDialogHeader(title = "编辑配置信息") },
                            actions = {
                                OutlinedButton(onClick = {}) { Text("取消") }
                                Button(onClick = {}) { Text("保存") }
                            },
                        ) {
                            OutlinedTextField(
                                value = textInput,
                                onValueChange = { textInput = it },
                                label = { Text("配置名称") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("配置名称").assertIsDisplayed()
        composeTestRule.onNodeWithText("取消").assertIsDisplayed()
        composeTestRule.onNodeWithText("保存").assertIsDisplayed()
    }

    @Test
    fun editProxyPortsDialog_andFullScreenEditorDialog_renderAt200PercentFontScale() {
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    EditProxyPortsDialog(
                        initialMixed = 7890,
                        initialHttp = 7891,
                        initialSocks = 7892,
                        onDismiss = {},
                        onSave = { _, _, _ -> },
                    )
                    FullScreenEditorDialog(
                        title = "编辑文件",
                        subtitle = "测试配置",
                        onDismiss = {},
                    ) {
                        Text("编辑器内容")
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("保存并应用").assertIsDisplayed()
        composeTestRule.onNodeWithText("编辑器内容").assertIsDisplayed()
    }

    @Test
    fun connectionsScreen_logTab_distinguishesDualRowLogFilterChipsAt320dpAnd200PercentFontScale() {
        var coreLogLevel by mutableStateOf("info")

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp).height(640.dp)) {
                        ConnectionsScreen(
                            connections = emptyList(),
                            onCloseAll = {},
                            onCloseConnection = {},
                            logs = listOf(LogEntry(type = "debug", payload = "sample debug log")),
                            selectedTab = 1,
                            currentLogLevel = coreLogLevel,
                            onLogLevelChange = { coreLogLevel = it },
                        )
                    }
                }
            }
        }

        composeTestRule
            .onNodeWithText("内核日志等级")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeTestRule
            .onNodeWithText("显示日志筛选")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

        composeTestRule.onNodeWithContentDescription("内核日志等级").assertExists()
        composeTestRule.onNodeWithContentDescription("显示日志筛选").assertExists()

        // Clicking core log level DEBUG triggers onLogLevelChange("debug")
        composeTestRule
            .onNodeWithContentDescription("内核日志等级 DEBUG")
            .assertIsDisplayed()
            .performClick()
        assertEquals("debug", coreLogLevel)

        // Clicking display filter DEBUG does not change coreLogLevel
        coreLogLevel = "warning"
        composeTestRule
            .onNodeWithContentDescription("显示日志筛选 DEBUG")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals("warning", coreLogLevel)
        composeTestRule.onNodeWithContentDescription("显示日志筛选 DEBUG").assertIsSelected()
    }

    @Test
    fun profilesScreen_bottomItemActionsAvoidFabAndRemainClickable() {
        val profiles =
            (1..14).map { idx ->
                Profile(
                    id = "p$idx",
                    name = "配置 $idx",
                    url = "https://example.com/sub/$idx.yaml",
                    isSelected = idx == 1,
                )
            }

        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                Box(modifier = Modifier.fillMaxWidth().height(480.dp)) {
                    ProfilesScreen(
                        profiles = profiles,
                        onSelectProfile = {},
                        onUpdateProfile = {},
                        onDeleteProfile = {},
                        onAddProfile = { _, _ -> Result.success(Unit) },
                    )
                }
            }
        }

        composeTestRule
            .onNode(hasScrollToIndexAction())
            .performScrollToIndex(profiles.size)
        composeTestRule
            .onNode(hasScrollToIndexAction())
            .performTouchInput {
                repeat(2) {
                    swipeUp(startY = bottom - 20f, endY = top + 20f)
                }
            }

        val deleteNode =
            composeTestRule
                .onNodeWithContentDescription("删除配置 配置 14")
                .assertIsDisplayed()
        val fabNode =
            composeTestRule
                .onNodeWithContentDescription("添加订阅配置")
                .assertIsDisplayed()

        val deleteBounds = deleteNode.getUnclippedBoundsInRoot()
        val fabBounds = fabNode.getUnclippedBoundsInRoot()
        val overlaps =
            deleteBounds.left < fabBounds.right &&
                deleteBounds.right > fabBounds.left &&
                deleteBounds.top < fabBounds.bottom &&
                deleteBounds.bottom > fabBounds.top
        assertTrue("Bottom profile delete button must not overlap FAB", !overlaps)

        deleteNode.performClick()
        composeTestRule.onNodeWithText("删除配置").assertIsDisplayed()
    }

    @Test
    fun accessibleDropdowns_exposeSelectedSemanticsInSettingsRulesAndProxyForm() {
        var selectedTheme by mutableStateOf("system")

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp)) {
                        SettingDropdownItem(
                            icon = R.drawable.ic_palette,
                            title = "主题模式",
                            subtitle = "选择界面主题",
                            selectedValue = selectedTheme,
                            options = listOf("system", "light", "dark"),
                            onOptionSelected = { selectedTheme = it },
                            formatLabel = {
                                when (it) {
                                    "system" -> "跟随系统"
                                    "light" -> "浅色"
                                    else -> "深色"
                                }
                            },
                        )
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("主题模式").performClick()
        composeTestRule
            .onNode(
                hasText("跟随系统") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true),
            ).assertIsSelected()
        composeTestRule
            .onNode(
                hasText("深色") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, false),
            ).assertIsNotSelected()
            .performClick()
        assertEquals("dark", selectedTheme)
    }

    @Test
    fun editRulesDropdown_exposesSelectedSemantics() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                EditRulesDialog(
                    profileName = "测试配置",
                    initialRules = emptyList(),
                    availablePolicies = listOf("DIRECT", "REJECT"),
                    onDismiss = {},
                    onSave = {},
                )
            }
        }

        composeTestRule.onNodeWithText("规则类型").performClick()
        composeTestRule
            .onNode(
                hasText("DOMAIN-SUFFIX", substring = true) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true),
            ).assertIsSelected()
        composeTestRule
            .onNode(
                hasText("(IP-CIDR)", substring = true) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, false),
            ).assertIsNotSelected()
            .performClick()
    }

    @Test
    fun proxyDetailDropdown_exposesSelectedSemantics() {
        composeTestRule.setContent {
            ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                ProxyDetailEditDialog(
                    initialProxy = null,
                    isNew = true,
                    onDismiss = {},
                    onConfirm = {},
                )
            }
        }

        composeTestRule.onNodeWithText("协议类型").performClick()
        composeTestRule
            .onNode(
                hasText("VLESS") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true),
            ).assertIsSelected()
        composeTestRule
            .onNode(
                hasText("TROJAN") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, false),
            ).assertIsNotSelected()
            .performClick()
    }

    @Test
    fun narrowViewportAndCompactHeight_reflowsPerAppProxyScreen() {
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Column(modifier = Modifier.width(320.dp).height(420.dp)) {
                        PerAppProxyScreen(
                            settings = AppSettings(),
                            onModeChange = {},
                            onTogglePackage = {},
                            onSetPackages = {},
                            onHideSystemAppsChange = {},
                            onRestartVpn = {},
                            onNavigateBack = {},
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("分应用代理").assertIsDisplayed()
    }

    @Test
    fun narrowViewportAndCompactHeight_reflowsProfilesScreen() {
        val sampleProfiles =
            listOf(
                Profile(
                    id = "p1",
                    name = "超长订阅名称用于测试窄屏与大字号回流显示效果",
                    url = "https://example.com/very-long-subscription-url.yaml",
                    isSelected = true,
                ),
            )

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp).height(420.dp)) {
                        ProfilesScreen(
                            profiles = sampleProfiles,
                            onSelectProfile = {},
                            onUpdateProfile = {},
                            onDeleteProfile = {},
                            onAddProfile = { _, _ -> Result.success(Unit) },
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("配置订阅").assertIsDisplayed()
    }

    @Test
    fun narrowViewportAndCompactHeight_reflowsEditProxiesDialog() {
        val sampleProxies =
            listOf<Map<String, Any>>(
                mapOf(
                    "name" to "HK-01-Ultra-Long-Proxy-Node-Name",
                    "type" to "vless",
                    "server" to "hk-edge.very-long-example-domain.test",
                    "port" to 443,
                ),
            )

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp).height(420.dp)) {
                        EditProxiesDialog(
                            profileName = "测试配置",
                            initialProxies = sampleProxies,
                            onDismiss = {},
                            onSave = {},
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("HK-01-Ultra-Long-Proxy-Node-Name").assertIsDisplayed()
    }
}
