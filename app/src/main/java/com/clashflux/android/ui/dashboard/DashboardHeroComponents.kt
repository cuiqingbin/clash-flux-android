package com.clashflux.android.ui.dashboard

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clashflux.android.R
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.AccessibleTouchTargetBox
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.rememberReducedMotionEnabled
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal const val HERO_PULSE_CONNECTED_DURATION_MS = 3200
internal const val HERO_PULSE_CONNECTING_DURATION_MS = 4800
private const val HERO_PULSE_HALF_CYCLE_MS = 800
internal const val HERO_STATIC_SCALE = 1.0f
internal const val HERO_STATIC_CONNECTED_ALPHA = 0.24f
internal const val HERO_STATIC_IDLE_ALPHA = 0.14f

@Immutable
internal class HeroPulseState(
    val scale: State<Float>,
    val alpha: State<Float>,
)

@Composable
internal fun rememberHeroPulse(
    isConnected: Boolean,
    isConnecting: Boolean,
    reducedMotion: Boolean,
): HeroPulseState {
    val staticAlpha = if (isConnected) HERO_STATIC_CONNECTED_ALPHA else HERO_STATIC_IDLE_ALPHA
    val active = isConnected || isConnecting

    val pulseScale = remember { Animatable(HERO_STATIC_SCALE) }
    val pulseAlpha = remember { Animatable(staticAlpha) }

    LaunchedEffect(isConnected, isConnecting, reducedMotion) {
        if (reducedMotion || !active) {
            pulseScale.snapTo(HERO_STATIC_SCALE)
            pulseAlpha.snapTo(staticAlpha)
            return@LaunchedEffect
        }

        pulseScale.snapTo(HERO_STATIC_SCALE)
        pulseAlpha.snapTo(0.32f)

        val totalCycles =
            if (isConnected) {
                HERO_PULSE_CONNECTED_DURATION_MS / (HERO_PULSE_HALF_CYCLE_MS * 2)
            } else {
                HERO_PULSE_CONNECTING_DURATION_MS / (HERO_PULSE_HALF_CYCLE_MS * 2)
            }

        repeat(totalCycles) { cycleIndex ->
            coroutineScope {
                launch {
                    pulseScale.animateTo(
                        targetValue = 1.16f,
                        animationSpec = tween(HERO_PULSE_HALF_CYCLE_MS, easing = FastOutSlowInEasing),
                    )
                }
                launch {
                    pulseAlpha.animateTo(
                        targetValue = 0.06f,
                        animationSpec = tween(HERO_PULSE_HALF_CYCLE_MS, easing = FastOutSlowInEasing),
                    )
                }
            }
            val returnAlpha = if (cycleIndex == totalCycles - 1) staticAlpha else 0.32f
            coroutineScope {
                launch {
                    pulseScale.animateTo(
                        targetValue = HERO_STATIC_SCALE,
                        animationSpec = tween(HERO_PULSE_HALF_CYCLE_MS, easing = FastOutSlowInEasing),
                    )
                }
                launch {
                    pulseAlpha.animateTo(
                        targetValue = returnAlpha,
                        animationSpec = tween(HERO_PULSE_HALF_CYCLE_MS, easing = FastOutSlowInEasing),
                    )
                }
            }
        }

        pulseScale.snapTo(HERO_STATIC_SCALE)
        pulseAlpha.snapTo(staticAlpha)
    }

    return remember(pulseScale, pulseAlpha) {
        HeroPulseState(
            scale = pulseScale.asState(),
            alpha = pulseAlpha.asState(),
        )
    }
}

@Composable
internal fun HeroConnectionCard(
    status: ConnectionStatus,
    isConnected: Boolean,
    isConnecting: Boolean,
    currentProfileName: String,
    currentNodeName: String,
    connectedDurationSeconds: Long = 0L,
    onToggleConnection: () -> Unit,
    onNavigateToProxies: () -> Unit,
    reducedMotion: Boolean = rememberReducedMotionEnabled(),
    connectedDurationSecondsFlow: StateFlow<Long>? = null,
) {
    val heroPulse =
        rememberHeroPulse(
            isConnected = isConnected,
            isConnecting = isConnecting,
            reducedMotion = reducedMotion,
        )
    val extendedColors = ClashFluxTheme.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surface
    val cardBackgroundBrush =
        remember(
            isConnected,
            extendedColors.brandGradientStart,
            extendedColors.brandGradientEnd,
            surfaceColor,
        ) {
            if (isConnected) {
                Brush.linearGradient(
                    colors =
                        listOf(
                            extendedColors.brandGradientStart,
                            extendedColors.brandGradientEnd,
                        ),
                    start = Offset(0f, 0f),
                    end = Offset(900f, 500f),
                )
            } else {
                Brush.linearGradient(
                    colors = listOf(surfaceColor, surfaceColor),
                )
            }
        }
    val powerButtonBrush =
        remember(
            isConnected,
            extendedColors.brandGradientStart,
            extendedColors.brandGradientEnd,
        ) {
            if (isConnected) {
                Brush.linearGradient(listOf(Color.White, Color(0xFFF0F4FF)))
            } else {
                Brush.linearGradient(
                    listOf(extendedColors.brandGradientStart, extendedColors.brandGradientEnd),
                )
            }
        }
    val statusStateText =
        when (status) {
            ConnectionStatus.Connected -> "已连接"
            ConnectionStatus.Connecting -> "正在连接"
            ConnectionStatus.Disconnecting -> "正在断开"
            ConnectionStatus.Disconnected -> "未连接"
        }

    val cardShape = RoundedCornerShape(24.dp)

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = if (isConnected) 14.dp else 3.dp,
                    shape = cardShape,
                    ambientColor = if (isConnected) primaryColor else Color.Black.copy(alpha = 0.08f),
                    spotColor = if (isConnected) primaryColor else Color.Black.copy(alpha = 0.08f),
                ).clip(cardShape)
                .background(cardBackgroundBrush)
                .border(
                    width = 1.dp,
                    color = if (isConnected) extendedColors.onBrandGradient.copy(alpha = 0.18f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                    shape = cardShape,
                ),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val circleColor =
                if (isConnected) {
                    extendedColors.onBrandGradient.copy(alpha = 0.07f)
                } else {
                    primaryColor.copy(alpha = 0.04f)
                }
            drawCircle(
                color = circleColor,
                radius = size.height * 0.85f,
                center = Offset(size.width * 0.88f, size.height * 0.2f),
            )
            drawCircle(
                color = circleColor,
                radius = size.height * 0.55f,
                center = Offset(size.width * 0.75f, size.height * 0.95f),
            )
        }

        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
            ) {
                LiveStatusText(
                    text =
                        when (status) {
                            ConnectionStatus.Connected -> "已连接"
                            ConnectionStatus.Connecting -> "正在连接..."
                            ConnectionStatus.Disconnecting -> "正在断开..."
                            ConnectionStatus.Disconnected -> "点击开启代理"
                        },
                    mode = LiveRegionMode.Polite,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (isConnected) extendedColors.onBrandGradient else MaterialTheme.colorScheme.onSurface,
                )

                Spacer(modifier = Modifier.height(10.dp))

                if (isConnected) {
                    ResponsiveChipGroup(
                        horizontalSpacing = 8.dp,
                        verticalSpacing = 6.dp,
                    ) {
                        Row(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black.copy(alpha = 0.22f))
                                    .semantics(mergeDescendants = true) {}
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_timer),
                                contentDescription = null,
                                tint = extendedColors.onBrandGradient.copy(alpha = 0.95f),
                                modifier = Modifier.size(13.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            HeroDurationText(
                                durationSecondsFlow = connectedDurationSecondsFlow,
                                fallbackDurationSeconds = connectedDurationSeconds,
                                color = extendedColors.onBrandGradient,
                            )
                        }

                        if (currentNodeName.isNotEmpty()) {
                            AccessibleTouchTargetBox(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "切换代理节点",
                                            onClick = onNavigateToProxies,
                                        ),
                            ) {
                                Box(
                                    modifier =
                                        Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color.Black.copy(alpha = 0.22f))
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = currentNodeName,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = extendedColors.onBrandGradient,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text =
                            if (currentNodeName.isNotEmpty()) {
                                "出站: $currentNodeName (${currentProfileName.ifEmpty { "默认" }})"
                            } else {
                                "轻触右侧按钮立即启动代理"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = extendedColors.mutedText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(86.dp),
            ) {
                val pulseBaseColor =
                    (if (isConnected) extendedColors.onBrandGradient else primaryColor)
                        .copy(alpha = 1f)
                Box(
                    modifier =
                        Modifier
                            .size(76.dp)
                            .graphicsLayer {
                                val scale = heroPulse.scale.value
                                scaleX = scale
                                scaleY = scale
                                alpha = heroPulse.alpha.value
                            }.clip(CircleShape)
                            .background(pulseBaseColor),
                )

                val powerButtonDescription =
                    when (status) {
                        ConnectionStatus.Connected -> stringResource(R.string.cd_vpn_disconnect)
                        ConnectionStatus.Connecting -> stringResource(R.string.cd_vpn_connecting)
                        ConnectionStatus.Disconnecting -> stringResource(R.string.cd_vpn_disconnecting)
                        ConnectionStatus.Disconnected -> stringResource(R.string.cd_vpn_connect)
                    }

                Box(
                    modifier =
                        Modifier
                            .size(68.dp)
                            .shadow(
                                elevation = if (isConnected) 8.dp else 6.dp,
                                shape = CircleShape,
                                ambientColor = if (isConnected) Color.Black.copy(alpha = 0.25f) else primaryColor,
                                spotColor = if (isConnected) Color.Black.copy(alpha = 0.25f) else primaryColor,
                            ).clip(CircleShape)
                            .background(powerButtonBrush)
                            .border(
                                width = 2.dp,
                                color = if (isConnected) Color.White else Color.White.copy(alpha = 0.25f),
                                shape = CircleShape,
                            ).semantics {
                                contentDescription = powerButtonDescription
                                stateDescription = statusStateText
                            }.toggleable(
                                value = isConnected,
                                role = Role.Switch,
                                onValueChange = { onToggleConnection() },
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_power_settings_new),
                        contentDescription = null,
                        tint = if (isConnected) extendedColors.brandGradientStart else extendedColors.onBrandGradient,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroDurationText(
    durationSecondsFlow: StateFlow<Long>?,
    fallbackDurationSeconds: Long,
    color: Color,
) {
    val durationSeconds =
        if (durationSecondsFlow != null) {
            durationSecondsFlow.collectAsStateWithLifecycle().value
        } else {
            fallbackDurationSeconds
        }
    val formattedDuration = formatDuration(durationSeconds)
    val durationDescription = stringResource(R.string.cd_connected_duration, formattedDuration)
    Text(
        text = formattedDuration,
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.Bold,
        color = color,
        modifier =
            Modifier.clearAndSetSemantics {
                contentDescription = durationDescription
            },
    )
}
