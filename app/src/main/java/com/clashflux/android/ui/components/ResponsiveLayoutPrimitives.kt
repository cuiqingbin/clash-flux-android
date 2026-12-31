package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.theme.ClashFluxTheme

internal fun shouldStackResponsiveHeader(
    availableWidth: Dp,
    stackThreshold: Dp,
    fontScale: Float,
    fontScaleStackThreshold: Float,
): Boolean = availableWidth < stackThreshold || fontScale >= fontScaleStackThreshold

/**
 * Shared right-aligned wrapping dialog footer action bar backed by [FlowRow] so action buttons
 * wrap cleanly onto multiple lines under narrow viewports or 200% font scale without clipping.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResponsiveDialogActionBar(
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 12.dp,
    verticalSpacing: Dp = 8.dp,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        itemVerticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * Shared modal dialog container that keeps the header and action buttons visible while
 * allowing the body content to scroll vertically at up to 200% font scale and avoiding IME overlap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScrollableDialogShell(
    header: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    paneTitle: String? = null,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    bodySpacing: Dp = 12.dp,
    body: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val maxDialogHeight =
        with(density) {
            (LocalWindowInfo.current.containerSize.height * 0.90f).toDp()
        }

    Surface(
        modifier =
            modifier
                .imePadding()
                .fillMaxWidth(0.92f)
                .heightIn(max = maxDialogHeight)
                .then(
                    if (!paneTitle.isNullOrBlank()) {
                        Modifier.semantics { this.paneTitle = paneTitle }
                    } else {
                        Modifier
                    },
                ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(contentPadding),
        ) {
            header()
            Spacer(modifier = Modifier.height(16.dp))
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(bodySpacing),
                content = body,
            )
            Spacer(modifier = Modifier.height(20.dp))
            ResponsiveDialogActionBar(content = actions)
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
    selectableGroup: Boolean = false,
    groupLabel: String? = null,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier =
            modifier
                .fillMaxWidth()
                .then(if (selectableGroup) Modifier.selectableGroup() else Modifier)
                .then(
                    if (!groupLabel.isNullOrBlank()) {
                        Modifier.semantics { contentDescription = groupLabel }
                    } else {
                        Modifier
                    },
                ),
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = verticalArrangement,
        itemVerticalAlignment = itemVerticalAlignment,
        content = content,
    )
}

/**
 * Shared horizontal header/summary row that constrains the leading content with [Modifier.weight]
 * in standard viewports and automatically stacks [trailing] below [leading] (with wrapping
 * support via [FlowRow]) when the container width falls below [stackThreshold] or the system
 * font scale reaches [fontScaleStackThreshold].
 *
 * When [availableWidth] is supplied by an ancestor container, [BoxWithConstraints] subcomposition
 * is skipped to avoid nested [androidx.compose.ui.layout.SubcomposeLayout] overhead inside lists.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResponsiveHeaderRow(
    leading: @Composable () -> Unit,
    trailing: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    verticalSpacing: Dp = 6.dp,
    trailingSpacing: Dp = 0.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    stackThreshold: Dp = 300.dp,
    fontScaleStackThreshold: Float = 1.5f,
    shouldStackOverride: Boolean? = null,
    availableWidth: Dp? = null,
) {
    when {
        shouldStackOverride != null -> {
            ResponsiveHeaderRowContent(
                shouldStack = shouldStackOverride,
                leading = leading,
                trailing = trailing,
                modifier = modifier.fillMaxWidth(),
                spacing = spacing,
                verticalSpacing = verticalSpacing,
                trailingSpacing = trailingSpacing,
                verticalAlignment = verticalAlignment,
            )
        }

        availableWidth != null -> {
            val fontScale = LocalDensity.current.fontScale
            val shouldStack =
                shouldStackResponsiveHeader(
                    availableWidth = availableWidth,
                    stackThreshold = stackThreshold,
                    fontScale = fontScale,
                    fontScaleStackThreshold = fontScaleStackThreshold,
                )
            ResponsiveHeaderRowContent(
                shouldStack = shouldStack,
                leading = leading,
                trailing = trailing,
                modifier = modifier.fillMaxWidth(),
                spacing = spacing,
                verticalSpacing = verticalSpacing,
                trailingSpacing = trailingSpacing,
                verticalAlignment = verticalAlignment,
            )
        }

        else -> {
            val fontScale = LocalDensity.current.fontScale
            BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
                val shouldStack =
                    shouldStackResponsiveHeader(
                        availableWidth = maxWidth,
                        stackThreshold = stackThreshold,
                        fontScale = fontScale,
                        fontScaleStackThreshold = fontScaleStackThreshold,
                    )
                ResponsiveHeaderRowContent(
                    shouldStack = shouldStack,
                    leading = leading,
                    trailing = trailing,
                    modifier = Modifier.fillMaxWidth(),
                    spacing = spacing,
                    verticalSpacing = verticalSpacing,
                    trailingSpacing = trailingSpacing,
                    verticalAlignment = verticalAlignment,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResponsiveHeaderRowContent(
    shouldStack: Boolean,
    leading: @Composable () -> Unit,
    trailing: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    verticalSpacing: Dp = 6.dp,
    trailingSpacing: Dp = 0.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
) {
    if (shouldStack) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                leading()
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(trailingSpacing),
                verticalArrangement = Arrangement.spacedBy(verticalSpacing),
                itemVerticalAlignment = Alignment.CenterVertically,
                content = trailing,
            )
        }
    } else {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = verticalAlignment,
        ) {
            Box(modifier = Modifier.weight(1f)) {
                leading()
            }
            Spacer(modifier = Modifier.width(spacing))
            Row(
                horizontalArrangement = Arrangement.spacedBy(trailingSpacing),
                verticalAlignment = Alignment.CenterVertically,
                content = trailing,
            )
        }
    }
}

/**
 * Shared modal bottom sheet wrapper that provides vertical scrolling, navigation bar inset
 * padding, optional [paneTitle] semantics, and an optional structured [title] marked with
 * [semanticHeading] so action sheets remain accessible at 200% font scale.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScrollableActionSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    title: String? = null,
    subtitle: String? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    subtitleStyle: TextStyle = MaterialTheme.typography.bodySmall,
    subtitleColor: Color = ClashFluxTheme.colors.mutedText,
    headerBottomSpacing: Dp = 16.dp,
    paneTitle: String? = title,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
    contentSpacing: Dp = 8.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(contentPadding)
                    .then(
                        if (!paneTitle.isNullOrBlank()) {
                            Modifier.semantics { this.paneTitle = paneTitle }
                        } else {
                            Modifier
                        },
                    ),
            verticalArrangement = Arrangement.spacedBy(contentSpacing),
        ) {
            if (!title.isNullOrBlank()) {
                Text(
                    text = title,
                    style = titleStyle,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semanticHeading(),
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = subtitleStyle,
                        color = subtitleColor,
                    )
                }
                if (headerBottomSpacing > 0.dp) {
                    Spacer(modifier = Modifier.height(headerBottomSpacing))
                }
            }
            content()
        }
    }
}

/**
 * Shared two-column row that automatically stacks its two slots vertically when the available
 * width falls below [stackThreshold] or the system font scale reaches [fontScaleStackThreshold].
 */
@Composable
fun AdaptiveTwoColumnRow(
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    firstWeight: Float = 1f,
    secondWeight: Float? = 1f,
    horizontalSpacing: Dp = 10.dp,
    verticalSpacing: Dp = 8.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    stackThreshold: Dp = 360.dp,
    fontScaleStackThreshold: Float = 1.5f,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val shouldStack = maxWidth < stackThreshold || fontScale >= fontScaleStackThreshold
        if (shouldStack) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(verticalSpacing),
            ) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
                verticalAlignment = verticalAlignment,
            ) {
                first(Modifier.weight(firstWeight))
                second(if (secondWeight != null) Modifier.weight(secondWeight) else Modifier)
            }
        }
    }
}

/**
 * Shared key-value row backed by [FlowRow] so long labels or values wrap cleanly onto a second
 * line under narrow viewports or 200% font scale instead of clipping or squeezing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResponsiveKeyValueRow(
    label: @Composable () -> Unit,
    value: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 12.dp,
    verticalSpacing: Dp = 4.dp,
    itemVerticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        itemVerticalAlignment = itemVerticalAlignment,
    ) {
        Box(modifier = Modifier.padding(end = horizontalSpacing)) {
            label()
        }
        value()
    }
}
