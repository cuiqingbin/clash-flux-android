package com.clashflux.android.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Verifies WCAG 2.2 AA contrast ratios across Light and Dark theme palettes:
 * - SC 1.4.3 Contrast (Minimum): >= 4.5:1 for normal text
 * - SC 1.4.11 Non-text Contrast: >= 3.0:1 for UI controls, icons, and boundaries
 */
class ColorContrastTest {
    private fun linearizeChannel(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double {
        val r = linearizeChannel(color.red)
        val g = linearizeChannel(color.green)
        val b = linearizeChannel(color.blue)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun compositeOver(
        foreground: Color,
        background: Color,
    ): Color {
        val alpha = foreground.alpha
        val inv = 1f - alpha
        return Color(
            red = foreground.red * alpha + background.red * inv,
            green = foreground.green * alpha + background.green * inv,
            blue = foreground.blue * alpha + background.blue * inv,
            alpha = 1f,
        )
    }

    private fun contrastRatio(
        foreground: Color,
        background: Color,
    ): Double {
        val fg = if (foreground.alpha < 1f) compositeOver(foreground, background) else foreground
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    private fun assertContrastAtLeast(
        label: String,
        foreground: Color,
        background: Color,
        minRatio: Double,
    ) {
        val ratio = contrastRatio(foreground, background)
        assertTrue(
            "%s contrast ratio %.2f:1 is below required %.1f:1".format(label, ratio, minRatio),
            ratio >= minRatio,
        )
    }

    @Test
    fun lightColorScheme_textRolesMeetWcagAa() {
        val scheme = LightColorScheme
        val ext = LightClashFluxExtendedColors

        assertContrastAtLeast("Light onPrimary/primary", scheme.onPrimary, scheme.primary, 4.5)
        assertContrastAtLeast("Light onSecondary/secondary", scheme.onSecondary, scheme.secondary, 4.5)
        assertContrastAtLeast("Light onError/error", scheme.onError, scheme.error, 4.5)
        assertContrastAtLeast("Light primary/background", scheme.primary, scheme.background, 4.5)
        assertContrastAtLeast("Light primary/surface", scheme.primary, scheme.surface, 4.5)
        assertContrastAtLeast("Light primary/surfaceVariant", scheme.primary, scheme.surfaceVariant, 4.5)
        assertContrastAtLeast(
            "Light primary on 16% primary chip",
            scheme.primary,
            compositeOver(scheme.primary.copy(alpha = 0.16f), scheme.surface),
            4.5,
        )
        assertContrastAtLeast("Light mutedText/background", ext.mutedText, scheme.background, 4.5)
        assertContrastAtLeast("Light mutedText/surface", ext.mutedText, scheme.surface, 4.5)
        assertContrastAtLeast("Light mutedText/surfaceVariant", ext.mutedText, scheme.surfaceVariant, 4.5)
        assertContrastAtLeast("Light info/surface", ext.info, scheme.surface, 4.5)
    }

    @Test
    fun darkColorScheme_textRolesMeetWcagAa() {
        val scheme = DarkColorScheme
        val ext = DarkClashFluxExtendedColors

        assertContrastAtLeast("Dark onPrimary/primary", scheme.onPrimary, scheme.primary, 4.5)
        assertContrastAtLeast("Dark onSecondary/secondary", scheme.onSecondary, scheme.secondary, 4.5)
        assertContrastAtLeast("Dark onError/error", scheme.onError, scheme.error, 4.5)
        assertContrastAtLeast("Dark primary/background", scheme.primary, scheme.background, 4.5)
        assertContrastAtLeast("Dark primary/surface", scheme.primary, scheme.surface, 4.5)
        assertContrastAtLeast("Dark primary/surfaceVariant", scheme.primary, scheme.surfaceVariant, 4.5)
        assertContrastAtLeast(
            "Dark primary on 16% primary chip",
            scheme.primary,
            compositeOver(scheme.primary.copy(alpha = 0.16f), scheme.surface),
            4.5,
        )
        assertContrastAtLeast("Dark mutedText/background", ext.mutedText, scheme.background, 4.5)
        assertContrastAtLeast("Dark mutedText/surface", ext.mutedText, scheme.surface, 4.5)
        assertContrastAtLeast("Dark mutedText/surfaceVariant", ext.mutedText, scheme.surfaceVariant, 4.5)
        assertContrastAtLeast("Dark info/surface", ext.info, scheme.surface, 4.5)
    }

    @Test
    fun latencyBadgeAndSemanticStatusTokens_meetWcagAaOnTintedPills() {
        listOf(
            "Light" to (LightColorScheme to LightClashFluxExtendedColors),
            "Dark" to (DarkColorScheme to DarkClashFluxExtendedColors),
        ).forEach { (mode, pair) ->
            val (scheme, ext) = pair
            listOf(
                "success" to ext.success,
                "warning" to ext.warning,
                "danger" to ext.danger,
                "neutral" to ext.neutral,
            ).forEach { (name, token) ->
                val pillOverSurface = compositeOver(token.copy(alpha = 0.15f), scheme.surface)
                assertContrastAtLeast("$mode $name on 15% pill/surface", token, pillOverSurface, 4.5)
                assertContrastAtLeast("$mode $name on surfaceVariant", token, scheme.surfaceVariant, 4.5)
            }
        }
    }

    @Test
    fun warningBanner_meetsWcagAaInLightAndDark() {
        val lightBg = compositeOver(WarningBannerContainer, LightColorScheme.surface)
        assertContrastAtLeast("Light WarningBanner text", LightClashFluxExtendedColors.warning, lightBg, 4.5)
        assertContrastAtLeast("Light WarningBanner action", LightColorScheme.primary, lightBg, 4.5)

        val darkBg = compositeOver(WarningBannerContainer, DarkColorScheme.surface)
        assertContrastAtLeast("Dark WarningBanner text", DarkClashFluxExtendedColors.warning, darkBg, 4.5)
        assertContrastAtLeast("Dark WarningBanner action", DarkColorScheme.primary, darkBg, 4.5)
    }

    @Test
    fun brandGradient_meetsWcagAaWithWhiteForeground() {
        assertContrastAtLeast("BrandGradientStart", BrandOnGradient, BrandGradientStart, 4.5)
        assertContrastAtLeast("BrandGradientEnd", BrandOnGradient, BrandGradientEnd, 4.5)
    }

    @Test
    fun nonTextControlsAndIcons_meetWcagAaNonTextContrast() {
        // Light & Dark muted icons (>= 3.0:1)
        assertContrastAtLeast("Light mutedIcon/surface", LightClashFluxExtendedColors.mutedIcon, LightColorScheme.surface, 3.0)
        assertContrastAtLeast("Dark mutedIcon/surface", DarkClashFluxExtendedColors.mutedIcon, DarkColorScheme.surface, 3.0)

        // Switch unchecked borders & thumbs (SC 1.4.11 >= 3.0:1)
        assertContrastAtLeast("Light switch border/surface", SwitchLightUncheckedBorder, LightColorScheme.surface, 3.0)
        assertContrastAtLeast("Light switch border/track", SwitchLightUncheckedBorder, SwitchLightUncheckedTrack, 3.0)
        assertContrastAtLeast("Light switch thumb/track", SwitchLightUncheckedThumb, SwitchLightUncheckedTrack, 3.0)

        assertContrastAtLeast("Dark switch border/surface", SwitchDarkUncheckedBorder, DarkColorScheme.surface, 3.0)
        assertContrastAtLeast("Dark switch border/track", SwitchDarkUncheckedBorder, SwitchDarkUncheckedTrack, 3.0)
        assertContrastAtLeast("Dark switch thumb/track", SwitchDarkUncheckedThumb, SwitchDarkUncheckedTrack, 3.0)

        // Active filter chip borders at 1.0 alpha
        assertContrastAtLeast("Light active chip border/surface", LightColorScheme.primary, LightColorScheme.surface, 3.0)
        assertContrastAtLeast("Dark active chip border/surface", DarkColorScheme.primary, DarkColorScheme.surface, 3.0)

        // Material outline tokens for inputs, chips, and OutlinedButton (SC 1.4.11 >= 3.0:1)
        assertContrastAtLeast("Light outline/surface", LightColorScheme.outline, LightColorScheme.surface, 3.0)
        assertContrastAtLeast("Light outline/background", LightColorScheme.outline, LightColorScheme.background, 3.0)
        assertContrastAtLeast("Light outline/surfaceVariant", LightColorScheme.outline, LightColorScheme.surfaceVariant, 3.0)
        assertContrastAtLeast("Dark outline/surface", DarkColorScheme.outline, DarkColorScheme.surface, 3.0)
        assertContrastAtLeast("Dark outline/background", DarkColorScheme.outline, DarkColorScheme.background, 3.0)
        assertContrastAtLeast("Dark outline/surfaceVariant", DarkColorScheme.outline, DarkColorScheme.surfaceVariant, 3.0)

        // Upload traffic proportion bar hatch over upload fill (SC 1.4.11 >= 3.0:1)
        assertContrastAtLeast(
            "Light trafficUploadHatch/trafficUpload",
            LightClashFluxExtendedColors.trafficUploadHatch,
            LightClashFluxExtendedColors.trafficUpload,
            3.0,
        )
        assertContrastAtLeast(
            "Dark trafficUploadHatch/trafficUpload",
            DarkClashFluxExtendedColors.trafficUploadHatch,
            DarkClashFluxExtendedColors.trafficUpload,
            3.0,
        )

        // StatusBanner default warning container & content tokens (SC 1.4.3 >= 4.5:1)
        assertContrastAtLeast(
            "Light StatusBanner warning/surface",
            LightClashFluxExtendedColors.warning,
            compositeOver(LightClashFluxExtendedColors.warningContainer, LightColorScheme.surface),
            4.5,
        )
        assertContrastAtLeast(
            "Light StatusBanner warning/background",
            LightClashFluxExtendedColors.warning,
            compositeOver(LightClashFluxExtendedColors.warningContainer, LightColorScheme.background),
            4.5,
        )
        assertContrastAtLeast(
            "Dark StatusBanner warning/surface",
            DarkClashFluxExtendedColors.warning,
            compositeOver(DarkClashFluxExtendedColors.warningContainer, DarkColorScheme.surface),
            4.5,
        )
        assertContrastAtLeast(
            "Dark StatusBanner warning/background",
            DarkClashFluxExtendedColors.warning,
            compositeOver(DarkClashFluxExtendedColors.warningContainer, DarkColorScheme.background),
            4.5,
        )
    }

    @Test
    fun lightAndDarkChartAndTrafficSemanticColors_meetWcagAa() {
        val lightSurfaces = listOf(VergeLightSurface, VergeLightSurfaceVariant)
        val lightSemanticColors =
            listOf(
                "TrafficDownloadLight" to TrafficDownloadLight,
                "TrafficUploadLight" to TrafficUploadLight,
                "StatusConnectedLight" to StatusConnectedLight,
                "LatencyGoodLight" to LatencyGoodLight,
                "LatencyMediumLight" to LatencyMediumLight,
                "LatencyBadLight" to LatencyBadLight,
                "LatencyTimeoutLight" to LatencyTimeoutLight,
            )

        for ((name, fg) in lightSemanticColors) {
            for (bg in lightSurfaces) {
                assertContrastAtLeast("$name on light surface", fg, bg, 4.5)
            }
        }

        val darkSurfaces = listOf(VergeDarkSurface, VergeDarkSurfaceVariant)
        val darkSemanticColors =
            listOf(
                "TrafficDownload" to TrafficDownload,
                "TrafficUpload" to TrafficUpload,
                "StatusConnected" to StatusConnected,
                "LatencyGood" to LatencyGood,
                "LatencyMedium" to LatencyMedium,
                "LatencyBad" to LatencyBad,
                "LatencyTimeout" to LatencyTimeout,
            )

        for ((name, fg) in darkSemanticColors) {
            for (bg in darkSurfaces) {
                assertContrastAtLeast("$name on dark surface", fg, bg, 4.5)
            }
        }
    }

    private fun surfaceAtTonalElevation6dp(
        surface: Color,
        surfaceTint: Color,
    ): Color {
        // Material 3 6.dp 色调抬升公式：((4.5 * ln(elevation + 1)) + 2) / 100f ≈ 0.10756f
        val alpha = ((4.5 * kotlin.math.ln(6.0 + 1.0)) + 2.0).toFloat() / 100f
        return compositeOver(surfaceTint.copy(alpha = alpha), surface)
    }

    @Test
    fun primaryContainerAndDialogSurfaces_meetWcagAaInLightAndDark() {
        listOf(
            "Light" to (LightColorScheme to LightClashFluxExtendedColors),
            "Dark" to (DarkColorScheme to DarkClashFluxExtendedColors),
        ).forEach { (mode, pair) ->
            val (scheme, ext) = pair

            // 语义容器令牌对：选中态 AccessibleFilterChip 与 EditProxiesDialog 协议徽章（目标 >= 7.0:1，远超 4.5:1）
            assertContrastAtLeast(
                "$mode onPrimaryContainer/primaryContainer",
                scheme.onPrimaryContainer,
                scheme.primaryContainer,
                7.0,
            )

            // AlertDialog 默认容器表面 surfaceContainerHigh 上的常规文本与非文本控件
            assertContrastAtLeast("$mode primary/surfaceContainerHigh", scheme.primary, scheme.surfaceContainerHigh, 4.5)
            assertContrastAtLeast("$mode onSurface/surfaceContainerHigh", scheme.onSurface, scheme.surfaceContainerHigh, 4.5)
            assertContrastAtLeast("$mode mutedText/surfaceContainerHigh", ext.mutedText, scheme.surfaceContainerHigh, 4.5)
            assertContrastAtLeast("$mode outline/surfaceContainerHigh", scheme.outline, scheme.surfaceContainerHigh, 3.0)
            // 选中态芯片 1.dp primary 边框相对 surfaceContainerHigh 需满足 SC 1.4.11 (>= 3.0:1)
            assertContrastAtLeast("$mode active chip border/surfaceContainerHigh", scheme.primary, scheme.surfaceContainerHigh, 3.0)

            // AccessibleDialogSurface 默认 6.dp 抬升表面上的文本与非文本控件
            val elevatedDialogSurface = surfaceAtTonalElevation6dp(scheme.surface, scheme.primary)
            assertContrastAtLeast("$mode primary/6dp dialog surface", scheme.primary, elevatedDialogSurface, 4.5)
            assertContrastAtLeast("$mode onSurface/6dp dialog surface", scheme.onSurface, elevatedDialogSurface, 4.5)
            assertContrastAtLeast("$mode mutedText/6dp dialog surface", ext.mutedText, elevatedDialogSurface, 4.5)
            assertContrastAtLeast("$mode outline/6dp dialog surface", scheme.outline, elevatedDialogSurface, 3.0)
        }
    }

    @Test
    fun warningBanner_isolatedAndElevatedDialogSurfacesMeetWcagAaInLightAndDark() {
        listOf(
            "Light" to (LightColorScheme to LightClashFluxExtendedColors),
            "Dark" to (DarkColorScheme to DarkClashFluxExtendedColors),
        ).forEach { (mode, pair) ->
            val (scheme, ext) = pair

            // WarningBanner 内部基于 scheme.surface 执行单层不透明复合，隔离 6.dp 抬升弹窗底色
            val isolatedWarningBg = compositeOver(ext.warningContainer, scheme.surface)
            assertContrastAtLeast("$mode WarningBanner isolated warning text", ext.warning, isolatedWarningBg, 4.5)
            assertContrastAtLeast(
                "$mode WarningBanner isolated action (onPrimaryContainer)",
                scheme.onPrimaryContainer,
                isolatedWarningBg,
                7.0,
            )

            // 即使处于未隔离的 6.dp 色调抬升表面（FullScreenEditorDialog），warning 正文与 onPrimaryContainer 操作文本仍满足高对比度
            val elevatedDialogSurface = surfaceAtTonalElevation6dp(scheme.surface, scheme.primary)
            val unisolatedElevatedBg = compositeOver(ext.warningContainer, elevatedDialogSurface)
            assertContrastAtLeast("$mode WarningBanner 6dp elevated warning text", ext.warning, unisolatedElevatedBg, 4.5)
            assertContrastAtLeast(
                "$mode WarningBanner 6dp elevated action (onPrimaryContainer)",
                scheme.onPrimaryContainer,
                unisolatedElevatedBg,
                7.0,
            )
        }
    }

    @Test
    fun latencyBadge_isolatedOverSelectedProxyNodeItemMeetsWcagAaInLightAndDark() {
        listOf(
            "Light" to (LightColorScheme to LightClashFluxExtendedColors),
            "Dark" to (DarkColorScheme to DarkClashFluxExtendedColors),
        ).forEach { (mode, pair) ->
            val (scheme, ext) = pair

            // 选中态 ProxyNodeItem 使用 primary@12% 背景；LatencyBadge 通过 compositeOver(scheme.surface)
            // 生成单层不透明胶囊底色，避免与父容器发生双层半透明叠加退化，全部分级在亮暗模式下均 >= 5.01:1
            listOf(
                "latencyGood" to ext.latencyGood,
                "latencyMedium" to ext.latencyMedium,
                "latencyBad" to ext.latencyBad,
                "latencyTimeout" to ext.latencyTimeout,
            ).forEach { (tierName, token) ->
                val isolatedPillBg = compositeOver(token.copy(alpha = 0.15f), scheme.surface)
                assertContrastAtLeast(
                    "$mode LatencyBadge $tierName isolated pill (selected ProxyNodeItem)",
                    token,
                    isolatedPillBg,
                    4.5,
                )
            }

            // 未测速态（delay == null）同样基于 scheme.surface 执行单层不透明复合
            val isolatedUntestedBg = compositeOver(scheme.surfaceVariant.copy(alpha = 0.5f), scheme.surface)
            assertContrastAtLeast(
                "$mode LatencyBadge untested mutedText isolated pill (selected ProxyNodeItem)",
                ext.mutedText,
                isolatedUntestedBg,
                4.5,
            )
        }
    }
}
