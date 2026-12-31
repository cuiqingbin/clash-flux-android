package com.clashflux.android.ui.proxies

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.model.ProxyNode
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.ui.components.LatencyBadge
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.ResponsiveHeaderRow
import com.clashflux.android.ui.components.accessibleCardClickAndLongPress
import com.clashflux.android.ui.components.minTouchTarget

@Composable
internal fun ProxyNodeListRow(
    row: ProxyListRow.NodeRow,
    containerColor: Color,
    borderColor: Color,
    announceLatencyChanges: Boolean,
    onSelectNode: () -> Unit,
    onOpenMenu: () -> Unit,
    onTestDelay: () -> Unit,
) {
    val nodeShape =
        if (row.isLastInGroup) {
            RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)
        } else {
            RectangleShape
        }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(nodeShape)
                .background(containerColor)
                .proxyCardSectionBorder(
                    color = borderColor,
                    cornerRadius = 20.dp,
                    roundTop = false,
                    roundBottom = row.isLastInGroup,
                    drawTop = false,
                    drawBottom = row.isLastInGroup,
                ).padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = if (row.isFirstInGroup) 0.dp else 8.dp,
                    bottom = if (row.isLastInGroup) 16.dp else 0.dp,
                ),
    ) {
        ProxyNodeItem(
            node = row.node,
            isSelected = row.isSelected,
            announceLatencyChanges = announceLatencyChanges,
            onClick = onSelectNode,
            onLongClick = onOpenMenu,
            onTestDelay = onTestDelay,
        )
    }
}

@Composable
internal fun ProxyGroupHeaderRow(
    row: ProxyListRow.GroupHeader,
    containerColor: Color,
    borderColor: Color,
    shouldStackHeader: Boolean,
    onToggleExpand: () -> Unit,
    onTestGroupDelay: () -> Unit,
) {
    val group = row.group
    val rotationState by animateFloatAsState(
        targetValue = if (row.isExpanded) 180f else 0f,
        label = "chevronRotation",
    )
    val isGroupTesting = row.isTesting
    val headerShape =
        if (row.hasVisibleNodes) {
            RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
        } else {
            RoundedCornerShape(20.dp)
        }
    val borderModifier =
        if (row.hasVisibleNodes) {
            Modifier.proxyCardSectionBorder(
                color = borderColor,
                cornerRadius = 20.dp,
                roundTop = true,
                roundBottom = false,
                drawTop = true,
                drawBottom = false,
            )
        } else {
            Modifier.border(1.dp, borderColor, headerShape)
        }
    val expandClickLabel =
        stringResource(
            if (row.isExpanded) R.string.cd_proxy_group_collapse else R.string.cd_proxy_group_expand,
            group.name,
        )

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp)
                .clip(headerShape)
                .background(containerColor)
                .then(borderModifier)
                .padding(
                    start = 16.dp,
                    top = 12.dp,
                    end = 8.dp,
                    bottom = 12.dp,
                ),
    ) {
        // Non-overlapping expand toggle & delay test button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier =
                    Modifier
                        .weight(1f)
                        .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                        .semantics {
                            stateDescription = if (row.isExpanded) "已展开" else "已折叠"
                        }.clickable(
                            role = Role.Button,
                            onClickLabel = expandClickLabel,
                            onClick = onToggleExpand,
                        ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    ResponsiveHeaderRow(
                        leading = {
                            Text(
                                text = group.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailing = {
                            Box(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = group.type,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ClashFluxTheme.colors.mutedText,
                                )
                            }
                        },
                        spacing = 6.dp,
                        stackThreshold = PROXY_GROUP_HEADER_STACK_THRESHOLD,
                        shouldStackOverride = shouldStackHeader,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "当前: ${group.now}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Icon(
                    painter = painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier =
                        Modifier
                            .size(24.dp)
                            .rotate(rotationState),
                )
            }

            // Test all nodes in group button (default 48dp touch target)
            IconButton(
                onClick = onTestGroupDelay,
                enabled = !isGroupTesting,
            ) {
                if (isGroupTesting) {
                    LiveProgressIndicator(
                        stateDescriptionText =
                            stringResource(
                                R.string.cd_loading_group_delay,
                                group.name,
                            ),
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_speed),
                        contentDescription =
                            stringResource(
                                R.string.cd_proxy_group_test_delay,
                                group.name,
                            ),
                        tint = ClashFluxTheme.colors.mutedIcon,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

internal fun Modifier.proxyCardSectionBorder(
    color: Color,
    cornerRadius: Dp,
    roundTop: Boolean,
    roundBottom: Boolean,
    drawTop: Boolean,
    drawBottom: Boolean,
    strokeWidth: Dp = 1.dp,
): Modifier =
    drawWithCache {
        val strokePx = strokeWidth.toPx()
        val halfStroke = strokePx / 2f
        val left = halfStroke
        val top = halfStroke
        val right = size.width - halfStroke
        val bottom = size.height - halfStroke
        val r = cornerRadius.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
        val stroke = Stroke(width = strokePx)

        val cachedPath =
            when {
                drawTop && roundTop -> {
                    Path().apply {
                        moveTo(left, size.height)
                        lineTo(left, top + r)
                        arcTo(
                            rect = Rect(left, top, left + 2 * r, top + 2 * r),
                            startAngleDegrees = 180f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                        lineTo(right - r, top)
                        arcTo(
                            rect = Rect(right - 2 * r, top, right, top + 2 * r),
                            startAngleDegrees = 270f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                        lineTo(right, size.height)
                    }
                }

                drawBottom && roundBottom -> {
                    Path().apply {
                        moveTo(left, 0f)
                        lineTo(left, bottom - r)
                        arcTo(
                            rect = Rect(left, bottom - 2 * r, left + 2 * r, bottom),
                            startAngleDegrees = 180f,
                            sweepAngleDegrees = -90f,
                            forceMoveTo = false,
                        )
                        lineTo(right - r, bottom)
                        arcTo(
                            rect = Rect(right - 2 * r, bottom - 2 * r, right, bottom),
                            startAngleDegrees = 90f,
                            sweepAngleDegrees = -90f,
                            forceMoveTo = false,
                        )
                        lineTo(right, 0f)
                    }
                }

                else -> {
                    null
                }
            }

        val leftStart = Offset(left, 0f)
        val leftEnd = Offset(left, size.height)
        val rightStart = Offset(right, 0f)
        val rightEnd = Offset(right, size.height)

        onDrawWithContent {
            drawContent()
            if (cachedPath != null) {
                drawPath(path = cachedPath, color = color, style = stroke)
            } else {
                drawLine(color = color, start = leftStart, end = leftEnd, strokeWidth = strokePx)
                drawLine(color = color, start = rightStart, end = rightEnd, strokeWidth = strokePx)
            }
        }
    }

@Composable
internal fun ProxyNodeItem(
    node: ProxyNode,
    isSelected: Boolean,
    announceLatencyChanges: Boolean = true,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTestDelay: () -> Unit,
) {
    val backgroundColor =
        if (isSelected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        }
    val selectLabel = stringResource(R.string.cd_proxy_node_select, node.name)
    val moreOptionsLabel = stringResource(R.string.cd_proxy_node_more_options, node.name)
    val testDelayLabel = stringResource(R.string.cd_proxy_node_test_delay, node.name)

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(backgroundColor),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
                    .accessibleCardClickAndLongPress(
                        onClickLabel = selectLabel,
                        onLongClickLabel = moreOptionsLabel,
                        role = Role.RadioButton,
                        selected = isSelected,
                        stateDescription = if (isSelected) "已选中" else "未选中",
                        onClick = onClick,
                        onLongClick = onLongClick,
                    ).padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSelected) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }

            Column {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = node.type.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = ClashFluxTheme.colors.mutedText,
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            LatencyBadge(
                delay = node.delay,
                isTesting = node.isTesting,
                announceChanges = announceLatencyChanges,
                onClick = onTestDelay,
                onClickLabel = testDelayLabel,
            )

            IconButton(onClick = onLongClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert),
                    contentDescription = moreOptionsLabel,
                    tint = ClashFluxTheme.colors.mutedIcon,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
