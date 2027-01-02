package com.clashflux.android.theme

import androidx.compose.ui.graphics.Color

// WCAG 2.2 AA Theme Primary / Secondary / Error Tokens
val ClashLightPrimary = Color(0xFF4338CA)
val ClashLightOnPrimary = Color(0xFFFFFFFF)
val ClashLightPrimaryContainer = Color(0xFFE0E7FF)
val ClashLightOnPrimaryContainer = Color(0xFF312E81)
val ClashLightSecondary = Color(0xFF6D28D9)
val ClashLightOnSecondary = Color(0xFFFFFFFF)
val ClashLightError = Color(0xFFB91C1C)
val ClashLightOnError = Color(0xFFFFFFFF)

val ClashDarkPrimary = Color(0xFF818CF8)
val ClashDarkOnPrimary = Color(0xFF0F172A)
val ClashDarkPrimaryContainer = Color(0xFF272B52)
val ClashDarkOnPrimaryContainer = Color(0xFFE0E7FF)
val ClashDarkSecondary = Color(0xFFA78BFA)
val ClashDarkOnSecondary = Color(0xFF0F172A)
val ClashDarkError = Color(0xFFFCA5A5)
val ClashDarkOnError = Color(0xFF450A0A)

// Brand Gradient Tokens (white text on gradient >= 7.1:1)
val BrandGradientStart = Color(0xFF4338CA)
val BrandGradientEnd = Color(0xFF6D28D9)
val BrandOnGradient = Color(0xFFFFFFFF)

// Semantic Extended Palette (Light)
val ClashLightSuccess = Color(0xFF065F46)
val ClashLightWarning = Color(0xFF92400E)
val ClashLightDanger = Color(0xFFB91C1C)
val ClashLightNeutral = Color(0xFF4B5563)
val ClashLightMutedText = Color(0xFF475569)
val ClashLightMutedIcon = Color(0xFF475569)
val ClashLightInfo = Color(0xFF1D4ED8)

// Semantic Extended Palette (Dark)
val ClashDarkSuccess = Color(0xFF34D399)
val ClashDarkWarning = Color(0xFFFBBF24)
val ClashDarkDanger = Color(0xFFF87171)
val ClashDarkNeutral = Color(0xFF9CA3AF)
val ClashDarkMutedText = Color(0xFF9CA3AF)
val ClashDarkMutedIcon = Color(0xFF9CA3AF)
val ClashDarkInfo = Color(0xFF60A5FA)

// Shared Warning Container Tint (14% Amber)
val WarningBannerTintBase = Color(0xFFF59E0B)
val WarningBannerContainer = WarningBannerTintBase.copy(alpha = 0.14f)

// Switch Unchecked Tokens (SC 1.4.11 >= 3.0:1 against surface & track)
val SwitchLightUncheckedThumb = Color(0xFF64748B)
val SwitchLightUncheckedTrack = Color(0xFFE2E8F0)
val SwitchLightUncheckedBorder = Color(0xFF64748B)
val SwitchDarkUncheckedThumb = Color(0xFFCBD5E1)
val SwitchDarkUncheckedTrack = Color(0xFF283044)
val SwitchDarkUncheckedBorder = Color(0xFF94A3B8)

// Interactive Control Outline Tokens (SC 1.4.11 >= 3.0:1 against surface, background, surfaceVariant)
val ClashLightOutline = Color(0xFF64748B)
val ClashDarkOutline = Color(0xFF7C8AA0)

// Dark Theme Surfaces
val VergeDarkBackground = Color(0xFF0F1117)
val VergeDarkSurface = Color(0xFF161922)
val VergeDarkSurfaceContainer = Color(0xFF191D28)
val VergeDarkSurfaceContainerHigh = Color(0xFF1E2230)
val VergeDarkSurfaceContainerHighest = Color(0xFF252A3A)
val VergeDarkSurfaceVariant = Color(0xFF1E2230)
val VergeDarkBorder = Color(0xFF282E40)
val VergeDarkTextPrimary = Color(0xFFF3F4F6)

// Light Theme Surfaces
val VergeLightBackground = Color(0xFFF3F6FC)
val VergeLightSurface = Color(0xFFFFFFFF)
val VergeLightSurfaceContainer = Color(0xFFF5F7FC)
val VergeLightSurfaceContainerHigh = Color(0xFFEEF2FA)
val VergeLightSurfaceContainerHighest = Color(0xFFE6ECF7)
val VergeLightSurfaceVariant = Color(0xFFEAEFF8)
val VergeLightBorder = Color(0xFFDCE3F0)
val VergeLightTextPrimary = Color(0xFF0F172A)

// Traffic & Status Colors (Dark / Light high-contrast tokens)
val TrafficDownload = ClashDarkSuccess
val TrafficUpload = ClashDarkWarning
val TrafficDownloadLight = ClashLightSuccess
val TrafficUploadLight = ClashLightWarning
val StatusConnected = ClashDarkSuccess
val StatusConnectedLight = ClashLightSuccess

// Latency Colors (Dark / Light high-contrast tokens)
val LatencyGood = ClashDarkSuccess
val LatencyMedium = ClashDarkWarning
val LatencyBad = ClashDarkDanger
val LatencyTimeout = ClashDarkNeutral
val LatencyGoodLight = ClashLightSuccess
val LatencyMediumLight = ClashLightWarning
val LatencyBadLight = ClashLightDanger
val LatencyTimeoutLight = ClashLightNeutral
