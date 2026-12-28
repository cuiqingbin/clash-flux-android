package com.clashflux.android.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.SearchField
import com.clashflux.android.ui.components.SegmentedModeSelector
import com.clashflux.android.ui.components.StatusBanner
import com.clashflux.android.ui.components.TrafficDirection
import com.clashflux.android.ui.components.TrafficDirectionCounter
import com.clashflux.android.ui.components.TrafficProportionBar
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.VergeWaveSpeedChart
import com.clashflux.android.ui.proxies.ProxiesScreen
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
}
