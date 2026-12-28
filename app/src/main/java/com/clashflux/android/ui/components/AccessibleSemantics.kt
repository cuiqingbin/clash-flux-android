package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxColors
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.theme.clashFluxSwitchColors

/**
 * Marks a screen title or section header as an accessibility heading for TalkBack heading navigation.
 */
fun Modifier.semanticHeading(): Modifier = semantics { heading() }

/**
 * Merged switch row that exposes a single toggleable accessibility node with Role.Switch
 * and at least 48dp touch height.
 */
@Composable
fun AccessibleSwitchRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.SpaceBetween,
    labelContent: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = modifier
            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
            .clip(RoundedCornerShape(8.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        labelContent()
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = clashFluxSwitchColors()
        )
    }
}

/**
 * Merged checkbox row that exposes a single toggleable accessibility node with Role.Checkbox
 * and at least 48dp touch height.
 */
@Composable
fun AccessibleCheckboxRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    checkboxLeading: Boolean = false,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.SpaceBetween,
    checkboxColors: CheckboxColors = CheckboxDefaults.colors(
        checkedColor = MaterialTheme.colorScheme.primary,
        checkmarkColor = MaterialTheme.colorScheme.onPrimary
    ),
    labelContent: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = modifier
            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
            .clip(RoundedCornerShape(8.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange
            ),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (checkboxLeading) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                colors = checkboxColors
            )
            labelContent()
        } else {
            labelContent()
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                colors = checkboxColors
            )
        }
    }
}

/**
 * Custom dialog container that exposes a localized paneTitle for screen readers on dialog open.
 */
@Composable
fun AccessibleDialogSurface(
    paneTitle: String,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(16.dp),
    color: Color = MaterialTheme.colorScheme.surface,
    tonalElevation: Dp = 6.dp,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.semantics { this.paneTitle = paneTitle },
        shape = shape,
        color = color,
        tonalElevation = tonalElevation,
        content = content
    )
}
