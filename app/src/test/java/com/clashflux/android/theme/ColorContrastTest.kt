package com.clashflux.android.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ColorContrastTest {

    private fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @Test
    fun lightModeChartAndStatusColors_meetWcagNonTextContrastMinimum() {
        val lightSurfaces = listOf(VergeLightSurface, VergeLightSurfaceVariant)
        val semanticColors = listOf(
            "TrafficDownloadLight" to TrafficDownloadLight,
            "TrafficUploadLight" to TrafficUploadLight,
            "StatusConnectedLight" to StatusConnectedLight,
            "LatencyGoodLight" to LatencyGoodLight,
            "LatencyMediumLight" to LatencyMediumLight,
            "LatencyBadLight" to LatencyBadLight,
            "LatencyTimeoutLight" to LatencyTimeoutLight
        )

        for ((name, fg) in semanticColors) {
            for (bg in lightSurfaces) {
                val ratio = contrastRatio(fg, bg)
                assertTrue(
                    "$name contrast ratio ($ratio) must be >= 3.0 on light surface",
                    ratio >= 3.0
                )
            }
        }
    }
}
