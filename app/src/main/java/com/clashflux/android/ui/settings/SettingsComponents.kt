package com.clashflux.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.theme.ClashFluxTheme
import com.clashflux.android.theme.clashFluxSwitchColors
import com.clashflux.android.ui.components.LiveProgressIndicator
import com.clashflux.android.ui.components.MIN_TOUCH_TARGET_SIZE
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ResponsiveKeyValueRow
import com.clashflux.android.ui.components.ValidatedTextField
import com.clashflux.android.ui.components.minTouchTarget
import androidx.annotation.DrawableRes
import androidx.compose.ui.res.painterResource
import com.clashflux.android.R

internal data class ProxyPortsValidationResult(
    val mixedPort: Int? = null,
    val httpPort: Int? = null,
    val socksPort: Int? = null,
    val mixedError: String? = null,
    val httpError: String? = null,
    val socksError: String? = null
) {
    val isValid: Boolean
        get() = mixedError == null &&
            httpError == null &&
            socksError == null &&
            mixedPort != null &&
            httpPort != null &&
            socksPort != null
}

internal fun validateProxyPortsInput(
    mixedInput: String,
    httpInput: String,
    socksInput: String,
    controllerPort: Int = MihomoControllerClient.CONTROLLER_PORT
): ProxyPortsValidationResult {
    val m = mixedInput.toIntOrNull()
    val h = httpInput.toIntOrNull()
    val s = socksInput.toIntOrNull()
    val rangeError = "端口必须为 1024 到 65535 之间的数字"
    val controllerError = "端口不能与控制端口 ($controllerPort) 冲突"

    val nextMixedErr = when {
        m == null || m !in 1024..65535 -> rangeError
        m == controllerPort -> controllerError
        else -> null
    }
    var nextHttpErr = when {
        h == null || h !in 1024..65535 -> rangeError
        h == controllerPort -> controllerError
        else -> null
    }
    var nextSocksErr = when {
        s == null || s !in 1024..65535 -> rangeError
        s == controllerPort -> controllerError
        else -> null
    }

    if (nextMixedErr == null && nextHttpErr == null && m == h) {
        nextHttpErr = "不能与混合端口重复"
    }
    if (nextMixedErr == null && nextSocksErr == null && m == s) {
        nextSocksErr = "不能与混合端口重复"
    }
    if (nextHttpErr == null && nextSocksErr == null && h == s) {
        nextSocksErr = "不能与 HTTP 端口重复"
    }

    return ProxyPortsValidationResult(
        mixedPort = m,
        httpPort = h,
        socksPort = s,
        mixedError = nextMixedErr,
        httpError = nextHttpErr,
        socksError = nextSocksErr
    )
}

@Composable
internal fun EditProxyPortsDialog(
    initialMixed: Int,
    initialHttp: Int,
    initialSocks: Int,
    isSaving: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (mixedPort: Int, httpPort: Int, socksPort: Int) -> Unit
) {
    var mixed by remember { mutableStateOf(initialMixed.toString()) }
    var http by remember { mutableStateOf(initialHttp.toString()) }
    var socks by remember { mutableStateOf(initialSocks.toString()) }
    var mixedError by remember { mutableStateOf<String?>(null) }
    var httpError by remember { mutableStateOf<String?>(null) }
    var socksError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        modifier = Modifier.imePadding(),
        properties = DialogProperties(
            decorFitsSystemWindows = false,
            dismissOnBackPress = !isSaving,
            dismissOnClickOutside = !isSaving
        ),
        title = { Text("配置本地代理端口", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RequiredFieldLegend()

                ValidatedTextField(
                    value = mixed,
                    onValueChange = {
                        mixed = it.filter { ch -> ch.isDigit() }
                        mixedError = null
                    },
                    label = "混合端口 (Mixed Port)",
                    required = true,
                    errorMessage = mixedError,
                    enabled = !isSaving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                ValidatedTextField(
                    value = http,
                    onValueChange = {
                        http = it.filter { ch -> ch.isDigit() }
                        httpError = null
                    },
                    label = "HTTP 端口",
                    required = true,
                    errorMessage = httpError,
                    enabled = !isSaving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                ValidatedTextField(
                    value = socks,
                    onValueChange = {
                        socks = it.filter { ch -> ch.isDigit() }
                        socksError = null
                    },
                    label = "SOCKS5 端口",
                    required = true,
                    errorMessage = socksError,
                    enabled = !isSaving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isSaving) return@Button
                    val result = validateProxyPortsInput(mixed, http, socks)
                    mixedError = result.mixedError
                    httpError = result.httpError
                    socksError = result.socksError

                    if (result.isValid) {
                        onSave(result.mixedPort!!, result.httpPort!!, result.socksPort!!)
                    }
                },
                enabled = !isSaving,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                if (isSaving) {
                    LiveProgressIndicator(
                        stateDescriptionText = "正在保存代理端口",
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("保存中...")
                } else {
                    Text("保存并应用")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSaving) {
                Text("取消")
            }
        }
    )
}

@Composable
internal fun SettingClickableInfoItem(
    title: String,
    value: String,
    onClick: () -> Unit
) {
    ResponsiveKeyValueRow(
        modifier = Modifier
            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
            .clickable(role = Role.Button) { onClick() }
            .padding(vertical = 2.dp),
        label = {
            Text(
                text = title,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        value = {
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    )
}

@Composable
private fun SettingItemRow(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .minTouchTarget(minWidth = 0.dp, minHeight = MIN_TOUCH_TARGET_SIZE)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.size(12.dp))
            Column {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = ClashFluxTheme.colors.mutedText
                )
            }
        }
        trailing()
    }
}

@Composable
internal fun SettingNavigationItem(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    SettingItemRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = Modifier.clickable(role = Role.Button) { onClick() }
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = ClashFluxTheme.colors.mutedIcon,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
internal fun SettingSwitchItem(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SettingItemRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = Modifier.toggleable(
            value = checked,
            role = Role.Switch,
            onValueChange = onCheckedChange
        )
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = clashFluxSwitchColors()
        )
    }
}

@Composable
internal fun SettingDropdownItem(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    selectedValue: String,
    options: List<String>,
    onOptionSelected: (String) -> Unit,
    formatLabel: (String) -> String = { it }
) {
    var expanded by remember { mutableStateOf(false) }

    SettingItemRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = Modifier
            .semantics { stateDescription = formatLabel(selectedValue) }
            .clickable(role = Role.Button) { expanded = true }
    ) {
        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(10.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatLabel(selectedValue),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    painter = painterResource(R.drawable.ic_keyboard_arrow_down),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                options.forEach { option ->
                    val isSelected = option.equals(selectedValue, ignoreCase = true)
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = formatLabel(option),
                                fontSize = 13.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            expanded = false
                            onOptionSelected(option)
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingInfoItem(title: String, value: String) {
    ResponsiveKeyValueRow(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        label = {
            Text(
                text = title,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        value = {
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = ClashFluxTheme.colors.mutedText
            )
        }
    )
}
