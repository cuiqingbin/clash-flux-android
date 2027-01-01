package com.clashflux.android.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.clashflux.android.ui.components.AccessibleFilterChip
import com.clashflux.android.ui.components.AccessibleReadOnlyDropdownField
import com.clashflux.android.ui.components.AccessibleSwitchRow
import com.clashflux.android.ui.components.AdaptiveTwoColumnRow
import com.clashflux.android.ui.components.LiveStatusText
import com.clashflux.android.ui.components.RequiredFieldLegend
import com.clashflux.android.ui.components.ResponsiveChipGroup
import com.clashflux.android.ui.components.ValidatedTextField

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProxyDetailEditDialog(
    initialProxy: Map<String, Any>?,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (MutableMap<String, Any>) -> Unit,
    formDraft: ProxyFormDraft? = null,
    onUpdateFormDraft: (((ProxyFormDraft) -> ProxyFormDraft) -> Unit)? = null,
) {
    var localDraft by remember(initialProxy, isNew) {
        mutableStateOf(ProxyFormDraft.fromInitialProxy(initialProxy))
    }
    val currentDraft = formDraft ?: localDraft
    val updateDraft: ((ProxyFormDraft) -> ProxyFormDraft) -> Unit = { transform ->
        val externalUpdater = onUpdateFormDraft
        if (externalUpdater != null) {
            externalUpdater(transform)
        } else {
            localDraft = transform(localDraft)
        }
    }

    val name = currentDraft.name
    val type = currentDraft.type
    val server = currentDraft.server
    val port = currentDraft.port
    val credential = currentDraft.credential
    val secondarySecret = currentDraft.secondarySecret
    val username = currentDraft.username
    val cipher = currentDraft.cipher
    val alterId = currentDraft.alterId
    val network = currentDraft.network
    val wsPath = currentDraft.wsPath
    val wsHost = currentDraft.wsHost
    val grpcServiceName = currentDraft.grpcServiceName
    val sni = currentDraft.sni
    val tlsEnabled = currentDraft.tlsEnabled
    val skipCertVerify = currentDraft.skipCertVerify
    val udpEnabled = currentDraft.udpEnabled
    val fieldErrors = currentDraft.fieldErrors
    val generalError = currentDraft.generalError

    val normalizedType = type.trim().lowercase()
    val supportedTypes = listOf("vless", "vmess", "trojan", "ss", "hysteria2", "tuic", "socks5", "http")
    val ssPresetCiphers =
        listOf(
            "aes-128-gcm",
            "aes-256-gcm",
            "chacha20-ietf-poly1305",
            "2022-blake3-aes-128-gcm",
        )
    val transportOptions =
        remember(network) {
            val base = mutableListOf("tcp", "ws", "grpc")
            val cleanNet = network.trim().lowercase()
            if (cleanNet.isNotEmpty() && cleanNet !in base) base.add(cleanNet)
            base
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = {
            Text(
                text = if (isNew) "添加代理节点" else "编辑代理节点",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RequiredFieldLegend()

                OutlinedTextField(
                    value = name,
                    onValueChange = { updated -> updateDraft { it.copy(name = updated) } },
                    label = { Text("节点名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                AccessibleReadOnlyDropdownField(
                    label = "协议类型",
                    selectedText = normalizedType.uppercase(),
                    options = supportedTypes,
                    optionLabel = { it.uppercase() },
                    isSelected = { item -> item.equals(normalizedType, ignoreCase = true) },
                    onOptionSelected = { item ->
                        updateDraft { current ->
                            val nextTls =
                                if (item in setOf("trojan", "hysteria2", "tuic")) {
                                    true
                                } else {
                                    current.tlsEnabled
                                }
                            val nextCipher =
                                when {
                                    item == "vmess" && current.cipher == "aes-256-gcm" -> "auto"
                                    item == "ss" && current.cipher == "auto" -> "aes-256-gcm"
                                    else -> current.cipher
                                }
                            val nextPort = if (isNew) defaultPortForType(item).toString() else current.port
                            current.copy(
                                type = item,
                                tlsEnabled = nextTls,
                                cipher = nextCipher,
                                port = nextPort,
                                fieldErrors = emptyMap(),
                                generalError = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                AdaptiveTwoColumnRow(
                    modifier = Modifier.fillMaxWidth(),
                    firstWeight = 0.68f,
                    secondWeight = 0.32f,
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 10.dp,
                    verticalAlignment = Alignment.Top,
                    first = { fieldModifier ->
                        ValidatedTextField(
                            value = server,
                            onValueChange = { updated ->
                                updateDraft { current ->
                                    current.copy(
                                        server = updated,
                                        fieldErrors = current.fieldErrors - ProxyFormField.SERVER,
                                        generalError = null,
                                    )
                                }
                            },
                            label = "服务器地址",
                            required = true,
                            errorMessage = fieldErrors[ProxyFormField.SERVER],
                            singleLine = true,
                            modifier = fieldModifier,
                        )
                    },
                    second = { fieldModifier ->
                        ValidatedTextField(
                            value = port,
                            onValueChange = { updated ->
                                updateDraft { current ->
                                    current.copy(
                                        port = updated,
                                        fieldErrors = current.fieldErrors - ProxyFormField.PORT,
                                        generalError = null,
                                    )
                                }
                            },
                            label = "端口",
                            required = true,
                            errorMessage = fieldErrors[ProxyFormField.PORT],
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = fieldModifier,
                        )
                    },
                )

                if (normalizedType in setOf("socks5", "http")) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { updated ->
                            updateDraft { it.copy(username = updated, generalError = null) }
                        },
                        label = { Text("用户名 (可选)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (normalizedType != "wireguard") {
                    val credentialRequired = normalizedType !in setOf("socks5", "http")
                    val credentialLabel =
                        when (normalizedType) {
                            "vless", "vmess", "tuic" -> "UUID"
                            "socks5", "http" -> "密码 (可选)"
                            else -> "密码"
                        }
                    ValidatedTextField(
                        value = credential,
                        onValueChange = { updated ->
                            updateDraft { current ->
                                current.copy(
                                    credential = updated,
                                    fieldErrors = current.fieldErrors - ProxyFormField.CREDENTIAL,
                                    generalError = null,
                                )
                            }
                        },
                        label = credentialLabel,
                        required = credentialRequired,
                        errorMessage = fieldErrors[ProxyFormField.CREDENTIAL],
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (normalizedType == "tuic") {
                    OutlinedTextField(
                        value = secondarySecret,
                        onValueChange = { updated -> updateDraft { it.copy(secondarySecret = updated) } },
                        label = { Text("密码 (TUIC v5 可选)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (normalizedType == "ss" || normalizedType == "vmess") {
                    ValidatedTextField(
                        value = cipher,
                        onValueChange = { updated ->
                            updateDraft { current ->
                                current.copy(
                                    cipher = updated,
                                    fieldErrors = current.fieldErrors - ProxyFormField.CIPHER,
                                    generalError = null,
                                )
                            }
                        },
                        label = "加密方式 (Cipher)",
                        required = normalizedType == "ss",
                        errorMessage = fieldErrors[ProxyFormField.CIPHER],
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (normalizedType == "ss") {
                        ResponsiveChipGroup(
                            horizontalSpacing = 6.dp,
                            verticalSpacing = 4.dp,
                            selectableGroup = true,
                        ) {
                            ssPresetCiphers.forEach { preset ->
                                AccessibleFilterChip(
                                    selected = cipher.equals(preset, ignoreCase = true),
                                    onClick = {
                                        updateDraft { current ->
                                            current.copy(
                                                cipher = preset,
                                                fieldErrors = current.fieldErrors - ProxyFormField.CIPHER,
                                            )
                                        }
                                    },
                                    label = { Text(preset, fontSize = 11.sp) },
                                )
                            }
                        }
                    }
                }

                if (normalizedType == "vmess") {
                    ValidatedTextField(
                        value = alterId,
                        onValueChange = { updated ->
                            val digitsOnly = updated.filter { ch -> ch.isDigit() }
                            updateDraft { current ->
                                current.copy(
                                    alterId = digitsOnly,
                                    fieldErrors = current.fieldErrors - ProxyFormField.ALTER_ID,
                                    generalError = null,
                                )
                            }
                        },
                        label = "AlterId",
                        errorMessage = fieldErrors[ProxyFormField.ALTER_ID],
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (normalizedType in setOf("vless", "vmess", "trojan")) {
                    Text("传输方式 (Network)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ResponsiveChipGroup(
                        horizontalSpacing = 6.dp,
                        verticalSpacing = 4.dp,
                        selectableGroup = true,
                    ) {
                        transportOptions.forEach { option ->
                            AccessibleFilterChip(
                                selected = network.equals(option, ignoreCase = true),
                                onClick = { updateDraft { it.copy(network = option) } },
                                label = { Text(option.uppercase(), fontSize = 11.sp) },
                            )
                        }
                    }

                    if (network.equals("ws", ignoreCase = true)) {
                        OutlinedTextField(
                            value = wsPath,
                            onValueChange = { updated -> updateDraft { it.copy(wsPath = updated) } },
                            label = { Text("WebSocket Path (如 /ws)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = wsHost,
                            onValueChange = { updated -> updateDraft { it.copy(wsHost = updated) } },
                            label = { Text("WebSocket Host 请求头 (可选)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (network.equals("grpc", ignoreCase = true)) {
                        OutlinedTextField(
                            value = grpcServiceName,
                            onValueChange = { updated -> updateDraft { it.copy(grpcServiceName = updated) } },
                            label = { Text("gRPC Service Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                OutlinedTextField(
                    value = sni,
                    onValueChange = { updated -> updateDraft { it.copy(sni = updated) } },
                    label = { Text("SNI / Servername (可选)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                AccessibleSwitchRow(
                    checked = tlsEnabled,
                    onCheckedChange = { checked -> updateDraft { it.copy(tlsEnabled = checked) } },
                ) {
                    Text("启用 TLS", fontSize = 13.sp)
                }

                AccessibleSwitchRow(
                    checked = skipCertVerify,
                    onCheckedChange = { checked -> updateDraft { it.copy(skipCertVerify = checked) } },
                ) {
                    Text("跳过证书验证 (insecure)", fontSize = 13.sp)
                }

                AccessibleSwitchRow(
                    checked = udpEnabled,
                    onCheckedChange = { checked -> updateDraft { it.copy(udpEnabled = checked) } },
                ) {
                    Text("启用 UDP 转发", fontSize = 13.sp)
                }

                if (generalError != null) {
                    LiveStatusText(
                        text = generalError,
                        mode = LiveRegionMode.Assertive,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val formInput = currentDraft.toFormInput()
                    val errors = validateProxyFormInput(formInput)
                    if (errors.isNotEmpty()) {
                        updateDraft { it.copy(fieldErrors = errors, generalError = null) }
                    } else {
                        updateDraft { it.copy(fieldErrors = emptyMap(), generalError = null) }
                        buildEditedProxyMap(formInput, initialProxy)
                            .onSuccess(onConfirm)
                            .onFailure { err ->
                                updateDraft { it.copy(generalError = err.message) }
                            }
                    }
                },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
            ) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
