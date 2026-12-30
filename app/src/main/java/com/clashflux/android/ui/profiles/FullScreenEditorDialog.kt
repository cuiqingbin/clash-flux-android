package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.AccessibleDialogSurface

internal fun isInsecureHttpSubscriptionUrl(url: String): Boolean =
    url.trim().startsWith("http://", ignoreCase = true)

@Composable
internal fun FullScreenEditorDialog(
    title: String,
    subtitle: String,
    paneTitle: String = title,
    widthFraction: Float = 0.96f,
    dismissEnabled: Boolean = true,
    onDismiss: () -> Unit,
    headerAction: @Composable () -> Unit = {
        IconButton(onClick = onDismiss, enabled = dismissEnabled) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.cd_close_dialog)
            )
        }
    },
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = dismissEnabled,
            dismissOnClickOutside = dismissEnabled
        )
    ) {
        AccessibleDialogSurface(
            paneTitle = paneTitle,
            modifier = Modifier
                .imePadding()
                .fillMaxWidth(widthFraction)
                .fillMaxHeight(0.92f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                AccessibleDialogHeader(
                    title = title,
                    subtitle = subtitle,
                    trailingAction = headerAction
                )
                content()
            }
        }
    }
}
