package com.clashflux.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.theme.ClashFluxTheme

@Composable
fun LatencyBadge(
    delay: Int?,
    modifier: Modifier = Modifier,
    isTesting: Boolean = false,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null
) {
    val extendedColors = ClashFluxTheme.colors

    val badgeContent: @Composable (Modifier) -> Unit = { contentModifier ->
        when {
            isTesting -> {
                CircularProgressIndicator(
                    modifier = contentModifier
                        .size(16.dp)
                        .semantics { contentDescription = "正在测试延迟" },
                    strokeWidth = 2.dp,
                    color = extendedColors.success
                )
            }

            delay == null -> {
                Box(
                    modifier = contentModifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "-",
                        color = extendedColors.mutedText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            else -> {
                val (color, text) = when {
                    delay <= 0 -> extendedColors.neutral to "Timeout"
                    delay < 300 -> extendedColors.success to "${delay}ms"
                    delay < 800 -> extendedColors.warning to "${delay}ms"
                    else -> extendedColors.danger to "${delay}ms"
                }

                Box(
                    modifier = contentModifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(color.copy(alpha = 0.15f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(color)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = text,
                            color = color,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }

    if (onClick != null) {
        AccessibleTouchTargetBox(
            modifier = modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(
                    role = Role.Button,
                    onClickLabel = onClickLabel ?: "测试节点延迟",
                    onClick = onClick
                )
        ) {
            badgeContent(Modifier)
        }
    } else {
        badgeContent(modifier)
    }
}
