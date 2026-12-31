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
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.R
import com.clashflux.android.model.TrafficStats
import com.clashflux.android.theme.ClashFluxTheme
import kotlinx.coroutines.flow.StateFlow

internal const val MIN_CHART_SCALE_BYTES = 1024L * 32

internal fun calculatePeakSpeedBytes(history: List<TrafficStats>): Long {
    var peak = 0L
    for (i in 0 until history.size) {
        val item = history[i]
        val samplePeak = if (item.down >= item.up) item.down else item.up
        if (samplePeak > peak) peak = samplePeak
    }
    return peak
}

internal fun resolveChartMaxSpeed(peakSpeedBytes: Long): Float = peakSpeedBytes.coerceAtLeast(MIN_CHART_SCALE_BYTES).toFloat()

@Composable
fun VergeWaveSpeedChart(
    speedHistoryFlow: StateFlow<List<TrafficStats>>,
    modifier: Modifier = Modifier,
    height: Dp = 116.dp,
    isTelemetryPaused: Boolean = false,
    pausedHistory: List<TrafficStats>? = null,
) {
    VergeWaveSpeedChartLayout(
        speedHistoryFlow = speedHistoryFlow,
        fallbackHistory = emptyList(),
        peakSpeedBytes = null,
        isTelemetryPaused = isTelemetryPaused,
        pausedHistory = pausedHistory,
        modifier = modifier,
        height = height,
    )
}

@Composable
fun VergeWaveSpeedChart(
    history: List<TrafficStats>,
    modifier: Modifier = Modifier,
    height: Dp = 116.dp,
    peakSpeedBytes: Long? = null,
) {
    VergeWaveSpeedChartLayout(
        speedHistoryFlow = null,
        fallbackHistory = history,
        peakSpeedBytes = peakSpeedBytes,
        isTelemetryPaused = false,
        pausedHistory = null,
        modifier = modifier,
        height = height,
    )
}

@Composable
private fun VergeWaveSpeedChartLayout(
    speedHistoryFlow: StateFlow<List<TrafficStats>>?,
    fallbackHistory: List<TrafficStats>,
    peakSpeedBytes: Long?,
    isTelemetryPaused: Boolean,
    pausedHistory: List<TrafficStats>?,
    modifier: Modifier = Modifier,
    height: Dp = 116.dp,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
    val baseGridColor = gridColor.copy(alpha = 0.4f)
    val extendedColors = ClashFluxTheme.colors
    val downloadColor = extendedColors.trafficDownload
    val uploadColor = extendedColors.trafficUpload

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        WaveSpeedChartCanvas(
            speedHistoryFlow = speedHistoryFlow,
            fallbackHistory = fallbackHistory,
            peakSpeedBytes = peakSpeedBytes,
            isTelemetryPaused = isTelemetryPaused,
            pausedHistory = pausedHistory,
            height = height,
            gridColor = gridColor,
            baseGridColor = baseGridColor,
            downloadColor = downloadColor,
            uploadColor = uploadColor,
        )

        // Compact inline legend matching stroke & endpoint shape
        ResponsiveChipGroup(
            horizontalSpacing = 12.dp,
            verticalSpacing = 4.dp,
        ) {
            ChartLegendItem(
                label = stringResource(R.string.label_chart_download),
                color = downloadColor,
                dashed = false,
            )
            ChartLegendItem(
                label = stringResource(R.string.label_chart_upload),
                color = uploadColor,
                dashed = true,
            )
        }
    }
}

@Composable
private fun WaveSpeedChartCanvas(
    speedHistoryFlow: StateFlow<List<TrafficStats>>?,
    fallbackHistory: List<TrafficStats>,
    peakSpeedBytes: Long?,
    isTelemetryPaused: Boolean,
    pausedHistory: List<TrafficStats>?,
    height: Dp,
    gridColor: Color,
    baseGridColor: Color,
    downloadColor: Color,
    uploadColor: Color,
) {
    val resources = LocalResources.current
    val density = LocalDensity.current
    val gridDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f) }
    val uploadDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) }
    val downloadStroke =
        remember(density) {
            Stroke(
                width = with(density) { 2.5.dp.toPx() },
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            )
        }
    val uploadStroke =
        remember(density, uploadDashEffect) {
            Stroke(
                width = with(density) { 2.5.dp.toPx() },
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
                pathEffect = uploadDashEffect,
            )
        }
    val seriesPath = remember { Path() }
    val seriesFillPath = remember { Path() }

    val historyState: State<List<TrafficStats>> =
        when {
            isTelemetryPaused && pausedHistory != null -> rememberUpdatedState(pausedHistory)
            speedHistoryFlow != null -> speedHistoryFlow.collectAsStateWithLifecycle()
            else -> rememberUpdatedState(fallbackHistory)
        }
    val peakSpeedState: State<Long> =
        remember(peakSpeedBytes, historyState) {
            derivedStateOf { peakSpeedBytes ?: calculatePeakSpeedBytes(historyState.value) }
        }

    Spacer(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(height)
                .semantics(mergeDescendants = true) {
                    val samples = historyState.value
                    val latest = samples.lastOrNull() ?: TrafficStats(0, 0)
                    val resolvedPeakSpeedBytes = peakSpeedState.value
                    contentDescription =
                        resources.getString(
                            R.string.cd_speed_chart_summary,
                            latest.formatDownSpeed(),
                            latest.formatUpSpeed(),
                            "${TrafficStats.formatBytes(resolvedPeakSpeedBytes)}/s",
                        )
                }.drawWithCache {
                    val width = size.width
                    val h = size.height
                    val usableHeight = h * 0.82f
                    val bottomY = h - 4.dp.toPx()
                    val gridStrokeWidth = 1.dp.toPx()
                    val endpointInset = 4.dp.toPx()
                    val outerSquareHalf = 5.dp.toPx()
                    val innerSquareHalf = 3.dp.toPx()
                    val outerCircleRadius = 6.dp.toPx()
                    val innerCircleRadius = 3.dp.toPx()

                    val uploadFillBrush =
                        Brush.verticalGradient(
                            colors =
                                listOf(
                                    uploadColor.copy(alpha = 0.18f),
                                    uploadColor.copy(alpha = 0.03f),
                                    Color.Transparent,
                                ),
                            startY = 0f,
                            endY = bottomY,
                        )
                    val downloadFillBrush =
                        Brush.verticalGradient(
                            colors =
                                listOf(
                                    downloadColor.copy(alpha = 0.24f),
                                    downloadColor.copy(alpha = 0.05f),
                                    Color.Transparent,
                                ),
                            startY = 0f,
                            endY = bottomY,
                        )
                    val uploadGlowColor = uploadColor.copy(alpha = 0.25f)
                    val downloadGlowColor = downloadColor.copy(alpha = 0.25f)

                    fun DrawScope.drawSpeedSeries(
                        samples: List<TrafficStats>,
                        isUpload: Boolean,
                        maxSpeed: Float,
                        stepX: Float,
                        lineColor: Color,
                        glowColor: Color,
                        fillBrush: Brush,
                        stroke: Stroke,
                    ) {
                        seriesPath.reset()
                        seriesFillPath.reset()

                        fun sampleValue(index: Int): Long = if (isUpload) samples[index].up else samples[index].down

                        fun getY(value: Long): Float {
                            val ratio = (value.toFloat() / maxSpeed).coerceIn(0f, 1f)
                            return bottomY - ratio * usableHeight
                        }

                        val startY = getY(sampleValue(0))
                        seriesPath.moveTo(0f, startY)
                        seriesFillPath.moveTo(0f, bottomY)
                        seriesFillPath.lineTo(0f, startY)

                        for (i in 0 until samples.size - 1) {
                            val x1 = i * stepX
                            val y1 = getY(sampleValue(i))
                            val x2 = (i + 1) * stepX
                            val y2 = getY(sampleValue(i + 1))

                            val cx = (x1 + x2) / 2f
                            seriesPath.cubicTo(cx, y1, cx, y2, x2, y2)
                            seriesFillPath.cubicTo(cx, y1, cx, y2, x2, y2)
                        }

                        seriesFillPath.lineTo(width, bottomY)
                        seriesFillPath.close()

                        drawPath(path = seriesFillPath, brush = fillBrush)
                        drawPath(path = seriesPath, color = lineColor, style = stroke)

                        val lastY = getY(sampleValue(samples.size - 1))
                        val endCenter = Offset(width - endpointInset, lastY)
                        if (isUpload) {
                            drawRect(
                                color = glowColor,
                                topLeft = Offset(endCenter.x - outerSquareHalf, endCenter.y - outerSquareHalf),
                                size = Size(outerSquareHalf * 2f, outerSquareHalf * 2f),
                            )
                            drawRect(
                                color = lineColor,
                                topLeft = Offset(endCenter.x - innerSquareHalf, endCenter.y - innerSquareHalf),
                                size = Size(innerSquareHalf * 2f, innerSquareHalf * 2f),
                            )
                        } else {
                            drawCircle(
                                color = glowColor,
                                radius = outerCircleRadius,
                                center = endCenter,
                            )
                            drawCircle(
                                color = lineColor,
                                radius = innerCircleRadius,
                                center = endCenter,
                            )
                        }
                    }

                    onDrawBehind {
                        // Draw subtle dashed horizontal grid lines
                        for (i in 0..3) {
                            val y = bottomY - usableHeight * (i / 3f)
                            drawLine(
                                color = if (i == 0) baseGridColor else gridColor,
                                start = Offset(0f, y),
                                end = Offset(width, y),
                                strokeWidth = gridStrokeWidth,
                                pathEffect = if (i == 0) null else gridDashEffect,
                            )
                        }

                        val samples = historyState.value
                        if (samples.size < 2) return@onDrawBehind

                        val maxSpeed = resolveChartMaxSpeed(peakSpeedState.value)
                        val stepX = width / (samples.size - 1)

                        // 1. Upload series (dashed stroke + square endpoint) drawn first in back
                        drawSpeedSeries(
                            samples = samples,
                            isUpload = true,
                            maxSpeed = maxSpeed,
                            stepX = stepX,
                            lineColor = uploadColor,
                            glowColor = uploadGlowColor,
                            fillBrush = uploadFillBrush,
                            stroke = uploadStroke,
                        )

                        // 2. Download series (solid stroke + circle endpoint) drawn in front
                        drawSpeedSeries(
                            samples = samples,
                            isUpload = false,
                            maxSpeed = maxSpeed,
                            stepX = stepX,
                            lineColor = downloadColor,
                            glowColor = downloadGlowColor,
                            fillBrush = downloadFillBrush,
                            stroke = downloadStroke,
                        )
                    }
                },
    )
}

@Composable
private fun ChartLegendItem(
    label: String,
    color: Color,
    dashed: Boolean,
) {
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(
            modifier =
                Modifier
                    .width(18.dp)
                    .height(8.dp),
        ) {
            val midY = size.height / 2f
            drawLine(
                color = color,
                start = Offset(0f, midY),
                end = Offset(size.width - 4.dp.toPx(), midY),
                strokeWidth = 2.dp.toPx(),
                pathEffect = if (dashed) dashEffect else null,
            )
            if (dashed) {
                val half = 2.2.dp.toPx()
                drawRect(
                    color = color,
                    topLeft = Offset(size.width - half * 2f, midY - half),
                    size = Size(half * 2f, half * 2f),
                )
            } else {
                drawCircle(
                    color = color,
                    radius = 2.4.dp.toPx(),
                    center = Offset(size.width - 2.4.dp.toPx(), midY),
                )
            }
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
        )
    }
}
