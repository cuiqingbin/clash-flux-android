package com.clashflux.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxThemeDefaults
import kotlin.math.roundToInt

/**
 * Shared accessible download/upload proportion bar that distinguishes the upload segment with
 * a diagonal hatch pattern, separates segments with a high-contrast divider, and exposes a
 * spoken download/upload percentage summary for TalkBack.
 */
@Composable
fun TrafficProportionBar(
    downloadBytes: Long,
    uploadBytes: Long,
    modifier: Modifier = Modifier,
    height: Dp = 7.dp
) {
    val total = (downloadBytes + uploadBytes).coerceAtLeast(0L)
    val downRatio = if (total > 0L) (downloadBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0.5f
    val visualDownFraction = if (total > 0L) downRatio.coerceIn(0.08f, 0.92f) else 0.5f
    val downPercent = (downRatio * 100f).roundToInt()
    val upPercent = 100 - downPercent

    val downloadColor = ClashFluxThemeDefaults.colors.trafficDownload
    val uploadColor = ClashFluxThemeDefaults.colors.trafficUpload
    val dividerColor = MaterialTheme.colorScheme.surface
    val hatchColor = Color.White.copy(alpha = 0.55f)
    val summary = stringResource(R.string.cd_traffic_proportion_summary, downPercent, upPercent)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .semantics {
                contentDescription = summary
            }
    ) {
        val dividerWidth = 2.dp.toPx()
        val availableWidth = (size.width - dividerWidth).coerceAtLeast(0f)
        val downWidth = availableWidth * visualDownFraction
        val uploadStartX = downWidth + dividerWidth
        val uploadWidth = (size.width - uploadStartX).coerceAtLeast(0f)

        // Solid download segment
        drawRect(
            color = downloadColor,
            topLeft = Offset.Zero,
            size = Size(downWidth, size.height)
        )

        // High-contrast divider
        drawRect(
            color = dividerColor,
            topLeft = Offset(downWidth, 0f),
            size = Size(dividerWidth, size.height)
        )

        // Upload segment with diagonal hatch pattern (WCAG 1.4.1 / G111)
        if (uploadWidth > 0f) {
            drawRect(
                color = uploadColor,
                topLeft = Offset(uploadStartX, 0f),
                size = Size(uploadWidth, size.height)
            )
            clipRect(
                left = uploadStartX,
                top = 0f,
                right = size.width,
                bottom = size.height
            ) {
                val step = 5.dp.toPx()
                val strokeWidth = 1.25.dp.toPx()
                var x = uploadStartX - size.height
                while (x < size.width + size.height) {
                    drawLine(
                        color = hatchColor,
                        start = Offset(x, size.height),
                        end = Offset(x + size.height, 0f),
                        strokeWidth = strokeWidth
                    )
                    x += step
                }
            }
        }
    }
}
