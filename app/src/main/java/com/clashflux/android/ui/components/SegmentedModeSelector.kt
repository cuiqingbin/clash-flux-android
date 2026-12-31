package com.clashflux.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.theme.ClashFluxTheme

@Composable
fun SegmentedModeSelector(
    selectedMode: ProxyMode,
    onModeSelected: (ProxyMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val modes = ProxyMode.entries
    val extendedColors = ClashFluxTheme.colors

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f))
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(18.dp),
                ).padding(5.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            modes.forEach { mode ->
                val isSelected = mode == selectedMode
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) extendedColors.onBrandGradient else MaterialTheme.colorScheme.onSurface,
                    animationSpec = tween(220),
                    label = "modeTextColor",
                )
                val subtitleColor =
                    if (isSelected) {
                        extendedColors.onBrandGradient.copy(alpha = 0.92f)
                    } else {
                        extendedColors.mutedText
                    }

                val (cnLabel, icon) =
                    when (mode) {
                        ProxyMode.Rule -> "规则分流" to R.drawable.ic_alt_route
                        ProxyMode.Global -> "全局代理" to R.drawable.ic_public
                        ProxyMode.Direct -> "全局直连" to R.drawable.ic_bolt
                    }

                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                            .then(
                                if (isSelected) {
                                    Modifier.shadow(
                                        elevation = 6.dp,
                                        shape = RoundedCornerShape(14.dp),
                                        ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                                        spotColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                                    )
                                } else {
                                    Modifier
                                },
                            ).clip(RoundedCornerShape(14.dp))
                            .background(
                                if (isSelected) {
                                    Brush.linearGradient(
                                        listOf(extendedColors.brandGradientStart, extendedColors.brandGradientEnd),
                                    )
                                } else {
                                    Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
                                },
                            ).selectable(
                                selected = isSelected,
                                role = Role.Tab,
                                onClick = { onModeSelected(mode) },
                            ).padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            painter = painterResource(icon),
                            contentDescription = null,
                            tint = textColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = cnLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = textColor,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = mode.label.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = subtitleColor,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
