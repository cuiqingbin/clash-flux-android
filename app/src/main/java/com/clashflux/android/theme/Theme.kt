package com.clashflux.android.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

@Immutable
data class ClashFluxExtendedColors(
    val success: Color,
    val warning: Color,
    val danger: Color,
    val neutral: Color,
    val mutedText: Color,
    val mutedIcon: Color,
    val info: Color,
    val warningContainer: Color,
    val brandGradientStart: Color,
    val brandGradientEnd: Color,
    val onBrandGradient: Color,
    val trafficDownload: Color = success,
    val trafficUpload: Color = warning,
    val trafficUploadHatch: Color = Color.White.copy(alpha = 0.55f),
    val statusConnected: Color = success,
    val latencyGood: Color = success,
    val latencyMedium: Color = warning,
    val latencyBad: Color = danger,
    val latencyTimeout: Color = neutral,
)

internal val LightClashFluxExtendedColors =
    ClashFluxExtendedColors(
        success = ClashLightSuccess,
        warning = ClashLightWarning,
        danger = ClashLightDanger,
        neutral = ClashLightNeutral,
        mutedText = ClashLightMutedText,
        mutedIcon = ClashLightMutedIcon,
        info = ClashLightInfo,
        warningContainer = WarningBannerContainer,
        brandGradientStart = BrandGradientStart,
        brandGradientEnd = BrandGradientEnd,
        onBrandGradient = BrandOnGradient,
        trafficDownload = TrafficDownloadLight,
        trafficUpload = TrafficUploadLight,
        trafficUploadHatch = Color.White.copy(alpha = 0.55f),
        statusConnected = StatusConnectedLight,
        latencyGood = LatencyGoodLight,
        latencyMedium = LatencyMediumLight,
        latencyBad = LatencyBadLight,
        latencyTimeout = LatencyTimeoutLight,
    )

internal val DarkClashFluxExtendedColors =
    ClashFluxExtendedColors(
        success = ClashDarkSuccess,
        warning = ClashDarkWarning,
        danger = ClashDarkDanger,
        neutral = ClashDarkNeutral,
        mutedText = ClashDarkMutedText,
        mutedIcon = ClashDarkMutedIcon,
        info = ClashDarkInfo,
        warningContainer = WarningBannerContainer,
        brandGradientStart = BrandGradientStart,
        brandGradientEnd = BrandGradientEnd,
        onBrandGradient = BrandOnGradient,
        trafficDownload = TrafficDownload,
        trafficUpload = TrafficUpload,
        trafficUploadHatch = VergeDarkSurface.copy(alpha = 0.80f),
        statusConnected = StatusConnected,
        latencyGood = LatencyGood,
        latencyMedium = LatencyMedium,
        latencyBad = LatencyBad,
        latencyTimeout = LatencyTimeout,
    )

internal val LocalClashFluxExtendedColors =
    staticCompositionLocalOf {
        LightClashFluxExtendedColors
    }

object ClashFluxTheme {
    val colors: ClashFluxExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalClashFluxExtendedColors.current
}

internal val DarkColorScheme =
    darkColorScheme(
        primary = ClashDarkPrimary,
        onPrimary = ClashDarkOnPrimary,
        primaryContainer = ClashDarkPrimaryContainer,
        onPrimaryContainer = ClashDarkOnPrimaryContainer,
        secondary = ClashDarkSecondary,
        onSecondary = ClashDarkOnSecondary,
        error = ClashDarkError,
        onError = ClashDarkOnError,
        background = VergeDarkBackground,
        surface = VergeDarkSurface,
        surfaceContainer = VergeDarkSurfaceContainer,
        surfaceContainerHigh = VergeDarkSurfaceContainerHigh,
        surfaceContainerHighest = VergeDarkSurfaceContainerHighest,
        surfaceVariant = VergeDarkSurfaceVariant,
        onBackground = VergeDarkTextPrimary,
        onSurface = VergeDarkTextPrimary,
        onSurfaceVariant = ClashDarkMutedText,
        outline = ClashDarkOutline,
        outlineVariant = VergeDarkBorder,
    )

internal val LightColorScheme =
    lightColorScheme(
        primary = ClashLightPrimary,
        onPrimary = ClashLightOnPrimary,
        primaryContainer = ClashLightPrimaryContainer,
        onPrimaryContainer = ClashLightOnPrimaryContainer,
        secondary = ClashLightSecondary,
        onSecondary = ClashLightOnSecondary,
        error = ClashLightError,
        onError = ClashLightOnError,
        background = VergeLightBackground,
        surface = VergeLightSurface,
        surfaceContainer = VergeLightSurfaceContainer,
        surfaceContainerHigh = VergeLightSurfaceContainerHigh,
        surfaceContainerHighest = VergeLightSurfaceContainerHighest,
        surfaceVariant = VergeLightSurfaceVariant,
        onBackground = VergeLightTextPrimary,
        onSurface = VergeLightTextPrimary,
        onSurfaceVariant = ClashLightMutedText,
        outline = ClashLightOutline,
        outlineVariant = VergeLightBorder,
    )

@Composable
fun ClashFluxTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false, // Default to true ClashFlux branding instead of generic dynamic color
    content: @Composable () -> Unit,
) {
    val colorScheme =
        when {
            dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val context = LocalContext.current
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }

            darkTheme -> {
                DarkColorScheme
            }

            else -> {
                LightColorScheme
            }
        }
    val extendedColors = if (darkTheme) DarkClashFluxExtendedColors else LightClashFluxExtendedColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalClashFluxExtendedColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content,
        )
    }
}

@Composable
fun clashFluxSwitchColors(): SwitchColors {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return SwitchDefaults.colors(
        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
        checkedTrackColor = MaterialTheme.colorScheme.primary,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = if (isDark) SwitchDarkUncheckedThumb else SwitchLightUncheckedThumb,
        uncheckedTrackColor = if (isDark) SwitchDarkUncheckedTrack else SwitchLightUncheckedTrack,
        uncheckedBorderColor = if (isDark) SwitchDarkUncheckedBorder else SwitchLightUncheckedBorder,
    )
}
