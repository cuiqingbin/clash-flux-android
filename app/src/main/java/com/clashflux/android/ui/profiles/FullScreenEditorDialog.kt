package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.R
import com.clashflux.android.ui.components.AccessibleDialogHeader
import com.clashflux.android.ui.components.AccessibleDialogSurface
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.ResponsiveDialogActionBar

internal fun isInsecureHttpSubscriptionUrl(url: String): Boolean = url.trim().startsWith("http://", ignoreCase = true)

@Composable
internal fun FullScreenEditorDialog(
    title: String,
    subtitle: String,
    paneTitle: String = title,
    widthFraction: Float = 0.96f,
    dismissEnabled: Boolean = true,
    onDismiss: () -> Unit,
    saveError: String? = null,
    dismissLabel: String = "取消",
    saveLabel: String = "保存",
    isSaving: Boolean = false,
    saveEnabled: Boolean = dismissEnabled,
    onSave: (() -> Unit)? = null,
    headerAction: @Composable () -> Unit = {
        IconButton(onClick = onDismiss, enabled = dismissEnabled) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.cd_close_dialog),
            )
        }
    },
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                dismissOnBackPress = dismissEnabled,
                dismissOnClickOutside = dismissEnabled,
            ),
    ) {
        AccessibleDialogSurface(
            paneTitle = paneTitle,
            modifier =
                Modifier
                    .imePadding()
                    .fillMaxWidth(widthFraction)
                    .fillMaxHeight(0.92f),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(20.dp),
            ) {
                AccessibleDialogHeader(
                    title = title,
                    subtitle = subtitle,
                    trailingAction = headerAction,
                )
                content()

                if (!saveError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LiveStatusText(
                        text = saveError,
                        mode = LiveRegionMode.Assertive,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                ResponsiveDialogActionBar {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = dismissEnabled,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(dismissLabel)
                    }

                    if (onSave != null) {
                        Button(
                            onClick = onSave,
                            enabled = saveEnabled,
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            if (isSaving) {
                                LiveProgressIndicator(
                                    stateDescriptionText = stringResource(R.string.cd_loading_save_profile),
                                    modifier = Modifier.size(16.dp),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("保存中...")
                            } else {
                                Text(saveLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}
