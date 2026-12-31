package com.clashflux.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme

/**
 * Shared WCAG 2.2 SC 2.2.2 pause/resume toggle button for auto-updating live streams
 * (connections, kernel logs, and dashboard telemetry) with a 48dp touch target and
 * explicit TalkBack contentDescription and stateDescription.
 */
@Composable
fun LiveStreamPauseButton(
    isPaused: Boolean,
    pauseContentDescription: String,
    resumeContentDescription: String,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 20.dp,
) {
    val actionLabel = if (isPaused) resumeContentDescription else pauseContentDescription
    val stateText = if (isPaused) "已暂停" else "实时刷新中"
    val tint = if (isPaused) ClashFluxTheme.colors.warning else MaterialTheme.colorScheme.primary

    AccessibleTouchTargetBox(
        modifier =
            modifier
                .clip(CircleShape)
                .semantics(mergeDescendants = true) {
                    contentDescription = actionLabel
                    stateDescription = stateText
                }.clickable(
                    role = Role.Button,
                    onClickLabel = actionLabel,
                    onClick = onToggle,
                ),
    ) {
        Icon(
            painter = painterResource(if (isPaused) R.drawable.ic_play_arrow else R.drawable.ic_pause),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}
