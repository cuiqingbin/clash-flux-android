package com.clashflux.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.theme.ClashFluxTheme

/**
 * 符合 WCAG 2.2 AA 标准的警示横幅组件：在主题 surface 上对琥珀容器色执行单层不透明复合，
 * 隔离父级抬升弹窗或半透明叠加底色，并使用 onPrimaryContainer 保证操作文本的高对比度。
 */
@Composable
fun WarningBanner(
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    onBannerClick: (() -> Unit)? = null,
    liveRegionMode: LiveRegionMode? = LiveRegionMode.Polite,
    fontSize: TextUnit = 12.sp,
    lineHeight: TextUnit = 16.sp,
) {
    val extendedColors = ClashFluxTheme.colors
    val containerColor = extendedColors.warningContainer.compositeOver(MaterialTheme.colorScheme.surface)
    val actionContentColor = MaterialTheme.colorScheme.onPrimaryContainer
    val rowModifier =
        modifier
            .fillMaxWidth()
            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
            .clip(RoundedCornerShape(10.dp))
            .background(containerColor)
            .then(
                if (liveRegionMode != null) {
                    Modifier.semantics { liveRegion = liveRegionMode }
                } else {
                    Modifier
                },
            ).then(
                if (onBannerClick != null) {
                    Modifier.clickable(role = Role.Button, onClick = onBannerClick)
                } else {
                    Modifier
                },
            ).padding(horizontal = 12.dp, vertical = 8.dp)

    Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Medium,
            color = extendedColors.warning,
            modifier = Modifier.weight(1f),
        )
        if (!actionLabel.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            if (onActionClick != null && onBannerClick == null) {
                TextButton(
                    onClick = onActionClick,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = actionLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = actionContentColor,
                    )
                }
            } else {
                Text(
                    text = actionLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = actionContentColor,
                )
            }
        }
    }
}
