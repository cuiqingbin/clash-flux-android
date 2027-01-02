package com.clashflux.android.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.clashflux.android.R

/**
 * Shared WCAG 2.2 SC 1.4.1 compliant [FilterChip] wrapper that always renders a decorative
 * checkmark leading icon when [selected] is true so selection never relies on color alone.
 */
@Composable
fun AccessibleFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes unselectedIcon: Int? = null,
    shape: Shape = RoundedCornerShape(8.dp),
    colors: SelectableChipColors =
        FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    border: BorderStroke? =
        FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            selectedBorderColor = MaterialTheme.colorScheme.primary,
            selectedBorderWidth = 1.dp,
        ),
) {
    val leadingIconContent: (@Composable () -> Unit)? =
        when {
            selected -> {
                {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            unselectedIcon != null -> {
                {
                    Icon(
                        painter = painterResource(unselectedIcon),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            else -> {
                null
            }
        }

    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = leadingIconContent,
        shape = shape,
        colors = colors,
        border = border,
    )
}
