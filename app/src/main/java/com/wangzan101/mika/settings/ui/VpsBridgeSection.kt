package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.vpsbridge.VpsBridgeClient
import com.wangzan101.mika.vpsbridge.VpsBridgeConfig
import com.wangzan101.mika.vpsbridge.VpsBridgeHeartbeat
import com.wangzan101.mika.vpsbridge.VpsDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Separador Ponte VPS: endereço, id do telemóvel, token encriptado (nunca
 * mostrado depois de guardado), teste de heartbeat, dispositivos na ponte e
 * remover token com confirmação. Guardar agenda o heartbeat; remover o
 * token cancela-o.
 */
@Composable
internal fun VpsBridgeSection() {
    val context = LocalContext.current
    val config = remember { VpsBridgeConfig(context) }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(config.load()) }
    var url by remember { mutableStateOf(saved.baseUrl) }
    var deviceId by remember { mutableStateOf(saved.deviceId) }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<List<VpsDevice>>(emptyList()) }
    var confirmClear by remember { mutableStateOf(false) }

    HubNote(stringResource(R.string.remote_hub_vps_note))
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_vps_url), url, { url = it },
                placeholder = "https://ponte.exemplo.com")
            HubField(stringResource(R.string.remote_hub_vps_device), deviceId, { deviceId = it })
            HubField(
                stringResource(R.string.remote_hub_vps_token), token, { token = it },
                secret = true,
                supporting = stringResource(
                    if (saved.token.isNullOrEmpty()) R.string.remote_hub_token_none
                    else R.string.remote_hub_token_saved,
                ),
            )
            HubError(error)
            HubOk(message)
            HubPrimaryButton(stringResource(R.string.remote_hub_vps_save), enabled = !busy) {
                busy = true; error = null; message = null
                scope.launch {
                    val failure = withContext(Dispatchers.IO) {
                        config.save(url, deviceId, token.takeIf { it.isNotBlank() })
                    }
                    busy = false
                    if (failure != null) {
                        error = failure
                    } else {
                        token = ""
                        saved = config.load()
                        if (saved.configured) VpsBridgeHeartbeat.schedule(context)
                        message = "OK"
                    }
                }
            }
            HubSecondaryButton(stringResource(R.string.remote_hub_vps_test), enabled = !busy && saved.configured) {
                busy = true; error = null; message = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val client = VpsBridgeClient.fromConfig(config)
                                ?: error("Ponte VPS não configurada.")
                            client.heartbeat()
                            client.devices()
                        }
                    }
                    busy = false
                    result.onSuccess {
                        devices = it
                        message = "OK · ${it.size}"
                    }.onFailure { error = it.message ?: it.javaClass.simpleName }
                }
            }
            if (!saved.token.isNullOrEmpty()) {
                HubSecondaryButton(stringResource(R.string.remote_hub_vps_clear_token), enabled = !busy) {
                    confirmClear = true
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (devices.isNotEmpty()) {
        HubSectionLabel(stringResource(R.string.remote_hub_vps_devices))
        GroupCard {
            devices.forEachIndexed { index, device ->
                ListRow(
                    null,
                    device.name.ifBlank { device.deviceId },
                    "${device.deviceId} · ${device.kind}",
                    first = index == 0,
                ) {
                    StatusPill(
                        stringResource(
                            if (device.online) R.string.remote_hub_vps_online
                            else R.string.remote_hub_vps_offline,
                        ),
                        if (device.online) PillTone.Ok else PillTone.Neutral,
                    )
                }
            }
        }
    }

    if (confirmClear) {
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_vps_clear_token),
            body = stringResource(R.string.remote_hub_vps_clear_body),
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.launch {
                    withContext(Dispatchers.IO) { config.clearToken() }
                    VpsBridgeHeartbeat.cancel(context)
                    saved = config.load()
                    devices = emptyList()
                    message = null
                }
            },
        )
    }
}
