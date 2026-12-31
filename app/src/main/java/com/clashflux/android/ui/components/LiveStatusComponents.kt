package com.clashflux.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.clashflux.android.theme.ClashFluxTheme

/**
 * Dynamic status text that announces updates to TalkBack without moving focus.
 * Defaults to [LiveRegionMode.Polite]; use [LiveRegionMode.Assertive] strictly for validation or save errors.
 */
@Composable
fun LiveStatusText(
    text: String,
    modifier: Modifier = Modifier,
    mode: LiveRegionMode = LiveRegionMode.Polite,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    fontWeight: FontWeight? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Text(
        text = text,
        modifier =
            modifier.semantics {
                liveRegion = mode
            },
        color = color,
        fontSize = fontSize,
        style = style,
        fontWeight = fontWeight,
        maxLines = maxLines,
        overflow = overflow,
    )
}

/**
 * Dynamic status banner announcing status messages politely with optional trailing action(s).
 */
@Composable
fun StatusBanner(
    message: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    containerColor: Color = ClashFluxTheme.colors.warningContainer,
    contentColor: Color = ClashFluxTheme.colors.warning,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    mode: LiveRegionMode = LiveRegionMode.Polite,
    useCardContainer: Boolean = false,
    onClick: (() -> Unit)? = null,
    action: (@Composable RowScope.() -> Unit)? = null,
) {
    val bannerSemantics =
        Modifier.semantics(mergeDescendants = false) {
            liveRegion = mode
        }

    val innerContent: @Composable () -> Unit = {
        val textBlock: @Composable () -> Unit = {
            Column {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                    )
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (title.isNullOrBlank()) FontWeight.Medium else FontWeight.Normal,
                    color = contentColor,
                )
            }
        }

        if (action != null) {
            ResponsiveHeaderRow(
                leading = textBlock,
                trailing = action,
                spacing = 12.dp,
                verticalAlignment = Alignment.CenterVertically,
            )
        } else {
            textBlock()
        }
    }

    if (useCardContainer) {
        VergeCard(
            modifier =
                modifier
                    .fillMaxWidth()
                    .then(
                        if (onClick != null) {
                            Modifier.minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                        } else {
                            Modifier
                        },
                    ).then(bannerSemantics),
            contentPadding = PaddingValues(16.dp),
            onClick = onClick,
            role = Role.Button,
        ) {
            innerContent()
        }
    } else {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .then(
                        if (onClick != null) {
                            Modifier.minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                        } else {
                            Modifier
                        },
                    ).then(bannerSemantics)
                    .clip(RoundedCornerShape(10.dp))
                    .background(containerColor)
                    .then(
                        if (onClick != null) {
                            Modifier.clickable(role = Role.Button, onClick = onClick)
                        } else {
                            Modifier
                        },
                    ).padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            innerContent()
        }
    }
}

/**
 * Circular progress indicator with polite live-region semantics and a localized state description.
 */
@Composable
fun LiveProgressIndicator(
    stateDescriptionText: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 2.dp,
    mode: LiveRegionMode = LiveRegionMode.Polite,
) {
    CircularProgressIndicator(
        modifier =
            modifier.semantics {
                liveRegion = mode
                stateDescription = stateDescriptionText
            },
        color = color,
        strokeWidth = strokeWidth,
    )
}
