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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.theme.VergePrimary
import com.clashflux.android.theme.clashFluxSwitchColors
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ValidatedTextField

@Composable
internal fun EditProxyPortsDialog(
    initialMixed: Int,
    initialHttp: Int,
    initialSocks: Int,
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
        onDismissRequest = onDismiss,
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
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val m = mixed.toIntOrNull()
                    val h = http.toIntOrNull()
                    val s = socks.toIntOrNull()
                    val rangeError = "端口必须为 1024 到 65535 之间的数字"
                    val controllerError = "端口不能与控制端口 (${MihomoControllerClient.CONTROLLER_PORT}) 冲突"

                    var nextMixedErr = when {
                        m == null || m !in 1024..65535 -> rangeError
                        m == MihomoControllerClient.CONTROLLER_PORT -> controllerError
                        else -> null
                    }
                    var nextHttpErr = when {
                        h == null || h !in 1024..65535 -> rangeError
                        h == MihomoControllerClient.CONTROLLER_PORT -> controllerError
                        else -> null
                    }
                    var nextSocksErr = when {
                        s == null || s !in 1024..65535 -> rangeError
                        s == MihomoControllerClient.CONTROLLER_PORT -> controllerError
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

                    mixedError = nextMixedErr
                    httpError = nextHttpErr
                    socksError = nextSocksErr

                    if (nextMixedErr == null && nextHttpErr == null && nextSocksErr == null &&
                        m != null && h != null && s != null
                    ) {
                        onSave(m, h, s)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = VergePrimary)
            ) {
                Text("保存并应用", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = value,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = VergePrimary
        )
    }
}

@Composable
private fun SettingItemRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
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
                imageVector = icon,
                contentDescription = null,
                tint = VergePrimary,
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
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
            }
        }
        trailing()
    }
}

@Composable
internal fun SettingNavigationItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    SettingItemRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = Modifier.clickable { onClick() }
    ) {
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
internal fun SettingSwitchItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SettingItemRow(
        icon = icon,
        title = title,
        subtitle = subtitle
    ) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = clashFluxSwitchColors()
        )
    }
}

@Composable
internal fun SettingDropdownItem(
    icon: ImageVector,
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
        modifier = Modifier.clickable { expanded = true }
    ) {
        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(VergePrimary.copy(alpha = 0.10f))
                    .border(
                        width = 1.dp,
                        color = VergePrimary.copy(alpha = 0.28f),
                        shape = RoundedCornerShape(10.dp)
                    )
                    .clickable { expanded = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatLabel(selectedValue),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = VergePrimary
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = VergePrimary,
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
                                color = if (isSelected) VergePrimary else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = VergePrimary,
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = value,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        )
    }
}
