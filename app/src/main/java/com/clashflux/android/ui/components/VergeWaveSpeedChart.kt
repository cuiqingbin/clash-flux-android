package com.clashflux.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme

@Composable
fun VergeWaveSpeedChart(
    history: List<TrafficStats>,
    modifier: Modifier = Modifier,
    height: Dp = 116.dp
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
    val extendedColors = ClashFluxTheme.colors
    val downloadColor = extendedColors.trafficDownload
    val uploadColor = extendedColors.trafficUpload
    val gridDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f) }
    val uploadDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) }
    val seriesPath = remember { Path() }
    val seriesFillPath = remember { Path() }

    val latest = history.lastOrNull() ?: TrafficStats(0, 0)
    val peakSpeedBytes = history.maxOfOrNull { maxOf(it.down, it.up) } ?: 0L
    val chartSummary = stringResource(
        R.string.cd_speed_chart_summary,
        latest.formatDownSpeed(),
        latest.formatUpSpeed(),
        "${TrafficStats.formatBytes(peakSpeedBytes)}/s"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = chartSummary
            },
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
        ) {
            val width = size.width
            val h = size.height
            val usableHeight = h * 0.82f
            val bottomY = h - 4.dp.toPx()

            // Draw subtle dashed horizontal grid lines
            for (i in 0..3) {
                val y = bottomY - usableHeight * (i / 3f)
                drawLine(
                    color = if (i == 0) gridColor.copy(alpha = 0.4f) else gridColor,
                    start = Offset(0f, y),
                    end = Offset(width, y),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = if (i == 0) null else gridDashEffect
                )
            }

            if (history.size < 2) return@Canvas

            // Find max speed for scaling (minimum 32 KB/s scale so small fluctuations look natural)
            val maxSpeed = (history.maxOfOrNull { maxOf(it.down, it.up) } ?: 1024L)
                .coerceAtLeast(1024L * 32)
                .toFloat()

            val stepX = width / (history.size - 1)

            fun drawSpeedSeries(
                values: List<Long>,
                lineColor: Color,
                fillBrush: Brush,
                dashed: Boolean,
                squareEndpoint: Boolean
            ) {
                seriesPath.reset()
                seriesFillPath.reset()

                fun getY(value: Long): Float {
                    val ratio = (value.toFloat() / maxSpeed).coerceIn(0f, 1f)
                    return bottomY - ratio * usableHeight
                }

                val startY = getY(values[0])
                seriesPath.moveTo(0f, startY)
                seriesFillPath.moveTo(0f, bottomY)
                seriesFillPath.lineTo(0f, startY)

                for (i in 0 until values.size - 1) {
                    val x1 = i * stepX
                    val y1 = getY(values[i])
                    val x2 = (i + 1) * stepX
                    val y2 = getY(values[i + 1])

                    val cx = (x1 + x2) / 2f
                    seriesPath.cubicTo(cx, y1, cx, y2, x2, y2)
                    seriesFillPath.cubicTo(cx, y1, cx, y2, x2, y2)
                }

                seriesFillPath.lineTo(width, bottomY)
                seriesFillPath.close()

                // Area gradient fill
                drawPath(path = seriesFillPath, brush = fillBrush)

                // Smooth curve stroke (solid for download, dashed for upload)
                drawPath(
                    path = seriesPath,
                    color = lineColor,
                    style = Stroke(
                        width = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = if (dashed) uploadDashEffect else null
                    )
                )

                // Live endpoint indicator on the right edge (circle for download, square for upload)
                val lastY = getY(values.last())
                val endCenter = Offset(width - 4.dp.toPx(), lastY)
                if (squareEndpoint) {
                    val outerHalf = 5.dp.toPx()
                    val innerHalf = 3.dp.toPx()
                    drawRect(
                        color = lineColor.copy(alpha = 0.25f),
                        topLeft = Offset(endCenter.x - outerHalf, endCenter.y - outerHalf),
                        size = Size(outerHalf * 2f, outerHalf * 2f)
                    )
                    drawRect(
                        color = lineColor,
                        topLeft = Offset(endCenter.x - innerHalf, endCenter.y - innerHalf),
                        size = Size(innerHalf * 2f, innerHalf * 2f)
                    )
                } else {
                    drawCircle(
                        color = lineColor.copy(alpha = 0.25f),
                        radius = 6.dp.toPx(),
                        center = endCenter
                    )
                    drawCircle(
                        color = lineColor,
                        radius = 3.dp.toPx(),
                        center = endCenter
                    )
                }
            }

            // 1. Upload series (dashed stroke + square endpoint) drawn first in back
            drawSpeedSeries(
                values = history.map { it.up },
                lineColor = uploadColor,
                fillBrush = Brush.verticalGradient(
                    colors = listOf(
                        uploadColor.copy(alpha = 0.18f),
                        uploadColor.copy(alpha = 0.03f),
                        Color.Transparent
                    ),
                    startY = 0f,
                    endY = bottomY
                ),
                dashed = true,
                squareEndpoint = true
            )

            // 2. Download series (solid stroke + circle endpoint) drawn in front
            drawSpeedSeries(
                values = history.map { it.down },
                lineColor = downloadColor,
                fillBrush = Brush.verticalGradient(
                    colors = listOf(
                        downloadColor.copy(alpha = 0.24f),
                        downloadColor.copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    startY = 0f,
                    endY = bottomY
                ),
                dashed = false,
                squareEndpoint = false
            )
        }

        // Compact inline legend matching stroke & endpoint shape
        ResponsiveChipGroup(
            horizontalSpacing = 12.dp,
            verticalSpacing = 4.dp
        ) {
            ChartLegendItem(
                label = stringResource(R.string.label_chart_download),
                color = downloadColor,
                dashed = false
            )
            ChartLegendItem(
                label = stringResource(R.string.label_chart_upload),
                color = uploadColor,
                dashed = true
            )
        }
    }
}

@Composable
private fun ChartLegendItem(
    label: String,
    color: Color,
    dashed: Boolean
) {
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(
            modifier = Modifier
                .width(18.dp)
                .height(8.dp)
        ) {
            val midY = size.height / 2f
            drawLine(
                color = color,
                start = Offset(0f, midY),
                end = Offset(size.width - 4.dp.toPx(), midY),
                strokeWidth = 2.dp.toPx(),
                pathEffect = if (dashed) dashEffect else null
            )
            if (dashed) {
                val half = 2.2.dp.toPx()
                drawRect(
                    color = color,
                    topLeft = Offset(size.width - half * 2f, midY - half),
                    size = Size(half * 2f, half * 2f)
                )
            } else {
                drawCircle(
                    color = color,
                    radius = 2.4.dp.toPx(),
                    center = Offset(size.width - 2.4.dp.toPx(), midY)
                )
            }
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
        )
    }
}
