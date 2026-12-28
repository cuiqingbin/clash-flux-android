package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared modal dialog container that keeps the header and action buttons visible while
 * allowing the body content to scroll vertically at up to 200% font scale.
 */
@Composable
fun ScrollableDialogShell(
    header: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    paneTitle: String? = null,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    bodySpacing: Dp = 12.dp,
    body: @Composable ColumnScope.() -> Unit
) {
    val density = LocalDensity.current
    val maxDialogHeight = with(density) {
        (LocalWindowInfo.current.containerSize.height * 0.90f).toDp()
    }

    Surface(
        modifier = modifier
            .fillMaxWidth(0.92f)
            .heightIn(max = maxDialogHeight)
            .then(
                if (!paneTitle.isNullOrBlank()) {
                    Modifier.semantics { this.paneTitle = paneTitle }
                } else {
                    Modifier
                }
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding)
        ) {
            header()
            Spacer(modifier = Modifier.height(16.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(bodySpacing),
                content = body
            )
            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
                content = actions
            )
        }
    }
}

/**
 * Shared wrapping chip/control group backed by [FlowRow] so controls wrap cleanly across
 * multiple lines under narrow viewports or 200% font scaling.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResponsiveChipGroup(
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 8.dp,
    verticalSpacing: Dp = 6.dp,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(horizontalSpacing),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(verticalSpacing),
    itemVerticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    content: @Composable FlowRowScope.() -> Unit
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = verticalArrangement,
        itemVerticalAlignment = itemVerticalAlignment,
        content = content
    )
}

/**
 * Shared horizontal header/summary row that constrains the leading content with [Modifier.weight]
 * so trailing action buttons, badges, or metrics are never pushed off-screen at 200% font scale.
 */
@Composable
fun ResponsiveHeaderRow(
    leading: @Composable () -> Unit,
    trailing: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = verticalAlignment
    ) {
        Box(modifier = Modifier.weight(1f)) {
            leading()
        }
        Spacer(modifier = Modifier.width(spacing))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            content = trailing
        )
    }
}
