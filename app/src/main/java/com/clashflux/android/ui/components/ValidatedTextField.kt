package com.clashflux.android.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import com.clashflux.android.R

/**
 * Top-level legend explaining the required field indicator (*) before the first form input.
 */
@Composable
fun RequiredFieldLegend(
    modifier: Modifier = Modifier,
    text: String = stringResource(R.string.label_required_field_legend),
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * Accessible shared form input wrapping Material 3 [OutlinedTextField] with a persistent [label],
 * optional [required] indicator, and field-linked [errorMessage] / [helperText] via `isError` and
 * `supportingText` (announced assertively on error).
 */
@Composable
fun ValidatedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    required: Boolean = false,
    errorMessage: String? = null,
    helperText: String? = null,
    placeholder: String? = null,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    textStyle: TextStyle = LocalTextStyle.current,
    shape: Shape = OutlinedTextFieldDefaults.shape,
    trailingIcon: @Composable (() -> Unit)? = null,
) {
    val hasError = !errorMessage.isNullOrBlank()
    val displayLabel = if (required) "$label *" else label

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier =
            modifier
                .fillMaxWidth()
                .semantics {
                    if (hasError) {
                        error(errorMessage.orEmpty())
                    }
                },
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        shape = shape,
        label = { Text(text = displayLabel) },
        placeholder = placeholder?.let { { Text(text = it) } },
        trailingIcon = trailingIcon,
        isError = hasError,
        supportingText =
            when {
                hasError -> {
                    {
                        LiveStatusText(
                            text = errorMessage.orEmpty(),
                            mode = LiveRegionMode.Assertive,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                !helperText.isNullOrBlank() -> {
                    {
                        Text(
                            text = helperText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                else -> {
                    null
                }
            },
        singleLine = singleLine,
        maxLines = maxLines,
        keyboardOptions = keyboardOptions,
    )
}
