package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val MIN_TOUCH_TARGET_SIZE: Dp = 48.dp

/**
 * Enforces an accessible minimum interactive hit box while allowing inner visual elements
 * (badges, chips, spinners) to remain compact.
 */
fun Modifier.minTouchTarget(
    minWidth: Dp = MIN_TOUCH_TARGET_SIZE,
    minHeight: Dp = MIN_TOUCH_TARGET_SIZE,
): Modifier = defaultMinSize(minWidth = minWidth, minHeight = minHeight)

/**
 * Shared touch-target container ensuring at least 48dp x 48dp interactive hit bounds
 * around compact visual badges, chips, or indicators.
 */
@Composable
fun AccessibleTouchTargetBox(
    modifier: Modifier = Modifier,
    minWidth: Dp = MIN_TOUCH_TARGET_SIZE,
    minHeight: Dp = MIN_TOUCH_TARGET_SIZE,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier =
            Modifier
                .minTouchTarget(minWidth = minWidth, minHeight = minHeight)
                .then(modifier),
        contentAlignment = contentAlignment,
        content = content,
    )
}
