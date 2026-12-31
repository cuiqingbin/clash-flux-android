package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clashflux.android.R
import com.clashflux.android.theme.ClashFluxTheme

enum class TrafficDirection {
    DOWNLOAD,
    UPLOAD,
}

/**
 * Shared accessible traffic direction counter pairing a decorative directional Material icon
 * with a formatted traffic value inside a merged TalkBack semantic node.
 */
@Composable
fun TrafficDirectionCounter(
    direction: TrafficDirection,
    valueText: String,
    modifier: Modifier = Modifier,
    labelPrefix: String? = null,
    color: Color =
        when (direction) {
            TrafficDirection.DOWNLOAD -> ClashFluxTheme.colors.trafficDownload
            TrafficDirection.UPLOAD -> ClashFluxTheme.colors.trafficUpload
        },
    textStyle: TextStyle =
        MaterialTheme.typography.labelSmall.copy(
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
        ),
    iconSize: Dp = 13.dp,
    maxLines: Int = 1,
    spokenDescription: String? = null,
    mergeSemantics: Boolean = true,
) {
    val resolvedSpokenDescription =
        if (mergeSemantics) {
            spokenDescription ?: when (direction) {
                TrafficDirection.DOWNLOAD -> stringResource(R.string.cd_traffic_download, valueText)
                TrafficDirection.UPLOAD -> stringResource(R.string.cd_traffic_upload, valueText)
            }
        } else {
            null
        }
    val icon =
        when (direction) {
            TrafficDirection.DOWNLOAD -> R.drawable.ic_arrow_downward
            TrafficDirection.UPLOAD -> R.drawable.ic_arrow_upward
        }
    val visibleText = if (labelPrefix.isNullOrBlank()) valueText else "$labelPrefix $valueText"

    Row(
        modifier =
            modifier.then(
                if (resolvedSpokenDescription != null) {
                    Modifier.semantics(mergeDescendants = true) {
                        contentDescription = resolvedSpokenDescription
                    }
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(iconSize),
        )
        Spacer(modifier = Modifier.width(3.dp))
        Text(
            text = visibleText,
            style = textStyle,
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
