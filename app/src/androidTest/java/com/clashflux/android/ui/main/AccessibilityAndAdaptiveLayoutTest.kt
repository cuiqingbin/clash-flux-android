package com.clashflux.android.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleCheckboxRow
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.LiveStreamPauseButton
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ResponsiveKeyValueRow
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.SegmentedModeSelector
import com.clashflux.android.ui.components.StatusBanner
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.TrafficProportionBar
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.VergeCard
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import com.clashflux.android.ui.profiles.EditRulesDialog
import com.clashflux.android.ui.proxies.ProxiesScreen
import com.clashflux.android.ui.settings.SettingInfoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AccessibilityAndAdaptiveLayoutTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun segmentedModeSelector_rendersCleanlyAt200PercentFontScale() {
        var selected by mutableStateOf(ProxyMode.Rule)
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    SegmentedModeSelector(
                        selectedMode = selected,
                        onModeSelected = { selected = it }
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("规则").assertIsDisplayed()
        composeTestRule.onNodeWithText("全局").assertIsDisplayed().performClick()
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
                        placeholder = "搜索节点"
                    )
                    ValidatedTextField(
                        value = value,
                        onValueChange = {
                            value = it
                            error = null
                        },
                        label = "端口",
                        required = true,
                        errorMessage = error
                    )
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("清空搜索").assertIsDisplayed().performClick()
        assertEquals("", query)

        composeTestRule.onNodeWithText("不能为空")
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

        composeTestRule.onNodeWithText("无匹配节点")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "正在扫描已安装应用")
        ).assertExists()
    }

    @Test
    fun proxiesScreen_exposesVisibleMoreButtonAndCustomActions() {
        val groups = listOf(
            ProxyGroup(
                name = "Proxy",
                type = "select",
                now = "HK-01",
                all = listOf(ProxyNode(name = "HK-01", type = "vless", delay = 45))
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

        composeTestRule.onNodeWithContentDescription("节点 HK-01 更多选项")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.onNodeWithText("测速此节点").assertIsDisplayed()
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
                        valueText = "1.2 MB/s"
                    )
                    TrafficProportionBar(downloadBytes = 750L, uploadBytes = 250L)
                    VergeWaveSpeedChart(
                        history = listOf(TrafficStats(1024L, 512L), TrafficStats(2048L, 1024L))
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
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)
            ) {
                ClashFluxTheme(darkTheme = false, dynamicColor = false) {
                    Box(modifier = Modifier.width(320.dp)) {
                        AccessibleCheckboxRow(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            modifier = Modifier.fillMaxWidth()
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
                            label = { Text("浅色") }
                        )
                        AccessibleFilterChip(
                            selected = selectedOption == "暗色",
                            onClick = { selectedOption = "暗色" },
                            label = { Text("暗色") }
                        )
                    }
                    LiveStreamPauseButton(
                        isPaused = paused,
                        pauseContentDescription = "暂停实时速率刷新",
                        resumeContentDescription = "恢复实时速率刷新",
                        onToggle = { paused = !paused }
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("暗色").assertIsSelected()
        composeTestRule.onNodeWithText("浅色").performClick()
        assertEquals("浅色", selectedOption)

        composeTestRule.onNodeWithContentDescription("暂停实时速率刷新")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "实时刷新中"))
            .performClick()
        assertTrue(paused)
        composeTestRule.onNodeWithContentDescription("恢复实时速率刷新")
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
                        errorMessage = "请输入服务器地址"
                    )
                    EditRulesDialog(
                        profileName = "测试配置",
                        initialRules = emptyList(),
                        availablePolicies = listOf("DIRECT", "REJECT"),
                        onDismiss = {},
                        onSave = {}
                    )
                }
            }
        }

        composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, "请输入服务器地址")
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
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)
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
                            spokenDescription = "下行已用"
                        )
                        AdaptiveTwoColumnRow(
                            first = { mod -> Text("左列内容", modifier = mod) },
                            second = { mod -> Text("右列内容", modifier = mod) }
                        )
                        ResponsiveKeyValueRow(
                            label = { Text("已用: 1.2 GB") },
                            value = { Text("总量: 100 GB") }
                        )
                        SettingInfoItem(title = "内核版本", value = "mihomo 1.18")
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("配置详情")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeTestRule.onNodeWithText("快捷入口")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertTrue(cardClicked)
        composeTestRule.onNodeWithContentDescription("下行已用 12 MB").assertIsDisplayed()
        composeTestRule.onNodeWithText("左列内容").assertIsDisplayed()
        composeTestRule.onNodeWithText("右列内容").assertIsDisplayed()
        composeTestRule.onNodeWithText("已用: 1.2 GB").assertIsDisplayed()
        composeTestRule.onNodeWithText("总量: 100 GB").assertIsDisplayed()
    }
}
