package com.clashflux.android.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme

@Composable
fun LatencyBadge(
    delay: Int?,
    modifier: Modifier = Modifier,
    isTesting: Boolean = false,
    announceChanges: Boolean = false,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
) {
    val extendedColors = ClashFluxTheme.colors
    val baseSurface = MaterialTheme.colorScheme.surface
    val liveModifier =
        if (announceChanges) {
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        } else {
            Modifier
        }

    val badgeContent: @Composable (Modifier) -> Unit = { contentModifier ->
        when {
            isTesting -> {
                val testingDesc = stringResource(R.string.cd_latency_testing)
                CircularProgressIndicator(
                    modifier =
                        contentModifier
                            .size(16.dp)
                            .then(liveModifier)
                            .semantics {
                                contentDescription = testingDesc
                                stateDescription = testingDesc
                            },
                    strokeWidth = 2.dp,
                    color = extendedColors.latencyGood,
                )
            }

            delay == null -> {
                val untestedDesc = stringResource(R.string.cd_latency_untested)
                Box(
                    modifier =
                        contentModifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant
                                    .copy(alpha = 0.5f)
                                    .compositeOver(baseSurface),
                            ).then(liveModifier)
                            .semantics(mergeDescendants = true) {
                                contentDescription = untestedDesc
                            }.padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "-",
                        color = extendedColors.mutedText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            else -> {
                val timeoutLabel = stringResource(R.string.latency_timeout)
                val (color, icon, text, spokenDescription) =
                    when {
                        delay <= 0 -> {
                            LatencyTierVisual(
                                color = extendedColors.latencyTimeout,
                                icon = R.drawable.ic_wifi_off,
                                text = timeoutLabel,
                                description = stringResource(R.string.cd_latency_timeout),
                            )
                        }

                        delay < 300 -> {
                            LatencyTierVisual(
                                color = extendedColors.latencyGood,
                                icon = R.drawable.ic_check_circle,
                                text = "${delay}ms",
                                description = stringResource(R.string.cd_latency_measured, delay),
                            )
                        }

                        delay < 800 -> {
                            LatencyTierVisual(
                                color = extendedColors.latencyMedium,
                                icon = R.drawable.ic_warning_amber,
                                text = "${delay}ms",
                                description = stringResource(R.string.cd_latency_measured, delay),
                            )
                        }

                        else -> {
                            LatencyTierVisual(
                                color = extendedColors.latencyBad,
                                icon = R.drawable.ic_error_outline,
                                text = "${delay}ms",
                                description = stringResource(R.string.cd_latency_measured, delay),
                            )
                        }
                    }

                Box(
                    modifier =
                        contentModifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(color.copy(alpha = 0.15f).compositeOver(baseSurface))
                            .then(liveModifier)
                            .semantics(mergeDescendants = true) {
                                contentDescription = spokenDescription
                            }.padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(icon),
                            contentDescription = null,
                            tint = color,
                            modifier = Modifier.size(11.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = text,
                            color = color,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    if (onClick != null) {
        AccessibleTouchTargetBox(
            modifier =
                modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = onClickLabel ?: "测试节点延迟",
                        onClick = onClick,
                    ),
        ) {
            badgeContent(Modifier)
        }
    } else {
        badgeContent(modifier)
    }
}

private data class LatencyTierVisual(
    val color: androidx.compose.ui.graphics.Color,
    @param:DrawableRes val icon: Int,
    val text: String,
    val description: String,
)
