package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.remote.RemoteAuditLog
import com.wangzan101.mika.remote.RemoteAuthMethod
import com.wangzan101.mika.remote.RemoteDevice
import com.wangzan101.mika.remote.RemoteDeviceService
import com.wangzan101.mika.remote.RemoteDeviceStatus
import com.wangzan101.mika.remote.RemoteDeviceStore
import com.wangzan101.mika.remote.RemoteExecOutcome
import com.wangzan101.mika.remote.validateRemoteDevice
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Separador Computadores: lista, adicionar/editar/remover, fluxo de primeira
 * ligação (testar → verificar fingerprint → autenticar), chave pública para
 * copiar/partilhar, esquecer host key, rodar chave e auditoria recente.
 * Tudo passa por [RemoteDeviceService]; segredos nunca voltam à UI.
 */
@Composable
internal fun RemoteDevicesSection() {
    val context = LocalContext.current
    val store = remember { RemoteDeviceStore.create(context) }
    val service = remember { RemoteDeviceService(store, audit = RemoteAuditLog.create(context)) }
    val devices by store.devices.collectAsState()
    val scope = rememberCoroutineScope()

    var editing by remember { mutableStateOf<RemoteDevice?>(null) }
    var adding by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var formError by remember { mutableStateOf<String?>(null) }
    val selected = devices.firstOrNull { it.id == selectedId }

    if (devices.isEmpty() && !adding) {
        StateCard(
            icon = MikaIcons.Terminal,
            title = stringResource(R.string.remote_hub_computers_empty),
            subtitle = stringResource(R.string.remote_hub_computers_empty_sub),
            modifier = Modifier.testTag("remote-devices-empty"),
        )
    } else if (devices.isNotEmpty()) {
        GroupCard {
            devices.forEachIndexed { index, device ->
                ListRow(
                    MikaIcons.Terminal,
                    device.name,
                    "${device.username}@${device.host}:${device.port}",
                    first = index == 0,
                    detail = device.lastStatusAtMs?.let {
                        stringResource(R.string.remote_hub_last_check, hubFormatDateTime(it))
                    },
                    onClick = { selectedId = if (selectedId == device.id) null else device.id },
                ) {
                    StatusPill(remoteStatusLabel(device.lastStatus), remoteStatusTone(device.lastStatus))
                    RowChevron()
                }
            }
        }
    }

    if (!adding && editing == null) {
        HubPrimaryButton(stringResource(R.string.remote_hub_add_computer)) { adding = true }
    }

    if (adding || editing != null) {
        RemoteDeviceForm(
            initial = editing,
            externalError = formError,
            onCancel = { adding = false; editing = null },
            onSave = { name, host, port, username, auth, secret ->
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val current = editing
                            if (current == null) service.add(name, host, port, username, auth, secret)
                            else service.edit(current.id, name, host, port, username, auth, secret)
                        }
                    }
                    result.onSuccess { saved ->
                        adding = false; editing = null; selectedId = saved.id; formError = null
                    }.onFailure { formError = it.message ?: it.javaClass.simpleName }
                }
            },
        )
    }

    selected?.let { device ->
        RemoteDeviceDetail(
            device = device,
            service = service,
            onEdit = { editing = device },
            onRemoved = { selectedId = null },
        )
    }

    val audit = remember(devices) { service.auditEntries(20) }
    HubSectionLabel(stringResource(R.string.remote_hub_audit))
    GroupCard {
        if (audit.isEmpty()) {
            ListRow(null, stringResource(R.string.remote_hub_audit_empty), first = true)
        } else {
            audit.forEachIndexed { index, entry ->
                ListRow(
                    null,
                    "${entry.deviceName} · ${entry.commandPreview}",
                    "${hubFormatDateTime(entry.atMs)} · ${entry.outcome}" +
                        (entry.exitCode?.let { " · exit $it" } ?: ""),
                    first = index == 0,
                )
            }
        }
    }
}

@Composable
private fun remoteStatusLabel(status: RemoteDeviceStatus): String = stringResource(
    when (status) {
        RemoteDeviceStatus.UNKNOWN -> R.string.remote_hub_status_unknown
        RemoteDeviceStatus.REACHABLE -> R.string.remote_hub_status_reachable
        RemoteDeviceStatus.UNREACHABLE -> R.string.remote_hub_status_unreachable
        RemoteDeviceStatus.CONNECTED -> R.string.remote_hub_status_connected
        RemoteDeviceStatus.AUTH_FAILED -> R.string.remote_hub_status_auth_failed
        RemoteDeviceStatus.HOST_KEY_MISMATCH -> R.string.remote_hub_status_mismatch
    },
)

private fun remoteStatusTone(status: RemoteDeviceStatus): PillTone = when (status) {
    RemoteDeviceStatus.CONNECTED, RemoteDeviceStatus.REACHABLE -> PillTone.Ok
    RemoteDeviceStatus.UNREACHABLE, RemoteDeviceStatus.AUTH_FAILED,
    RemoteDeviceStatus.HOST_KEY_MISMATCH -> PillTone.Warn
    RemoteDeviceStatus.UNKNOWN -> PillTone.Neutral
}

@Composable
private fun RemoteDeviceForm(
    initial: RemoteDevice?,
    externalError: String? = null,
    onCancel: () -> Unit,
    onSave: (String, String, Int, String, RemoteAuthMethod, String?) -> Unit,
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name ?: "") }
    var host by remember(initial?.id) { mutableStateOf(initial?.host ?: "") }
    var portText by remember(initial?.id) { mutableStateOf((initial?.port ?: 22).toString()) }
    var username by remember(initial?.id) { mutableStateOf(initial?.username ?: "") }
    var authIndex by remember(initial?.id) {
        mutableStateOf(if (initial?.authMethod == RemoteAuthMethod.PASSWORD) 1 else 0)
    }
    var password by remember(initial?.id) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val auth = if (authIndex == 1) RemoteAuthMethod.PASSWORD else RemoteAuthMethod.KEY
    val port = portText.toIntOrNull() ?: -1

    HubSectionLabel(
        stringResource(
            if (initial == null) R.string.remote_hub_add_computer else R.string.remote_hub_edit_computer,
        ),
    )
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_name), name, { name = it },
                placeholder = stringResource(R.string.remote_hub_name_hint))
            HubField(stringResource(R.string.remote_hub_host), host, { host = it },
                placeholder = stringResource(R.string.remote_hub_host_hint))
            HubField(stringResource(R.string.remote_hub_port), portText,
                { portText = it.filter { c -> c.isDigit() }.take(5) },
                keyboardType = KeyboardType.Number)
            HubField(stringResource(R.string.remote_hub_username), username, { username = it })
            SegmentedControl(
                options = listOf(
                    stringResource(R.string.remote_hub_auth_key),
                    stringResource(R.string.remote_hub_auth_password),
                ),
                selected = authIndex,
                onSelect = { authIndex = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (auth == RemoteAuthMethod.KEY) {
                HubNote(stringResource(R.string.remote_hub_key_note))
            } else {
                HubField(
                    stringResource(R.string.remote_hub_password), password, { password = it },
                    secret = true,
                    supporting = if (initial?.authMethod == RemoteAuthMethod.PASSWORD)
                        stringResource(R.string.remote_hub_password_keep) else null,
                )
                HubNote(stringResource(R.string.remote_hub_password_note))
            }
            HubError(error ?: externalError)
            HubPrimaryButton(stringResource(R.string.remote_hub_save)) {
                val errors = validateRemoteDevice(name, host, port, username).toMutableList()
                if (auth == RemoteAuthMethod.PASSWORD && password.isEmpty() &&
                    initial?.authMethod != RemoteAuthMethod.PASSWORD
                ) errors += "Password obrigatória."
                if (errors.isNotEmpty()) {
                    error = errors.joinToString("\n")
                } else {
                    error = null
                    runCatching {
                        onSave(name, host, port, username, auth, password.takeIf { it.isNotEmpty() })
                    }.onFailure { error = it.message }
                }
            }
            HubSecondaryButton(stringResource(R.string.remote_hub_cancel), onClick = onCancel)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun RemoteDeviceDetail(
    device: RemoteDevice,
    service: RemoteDeviceService,
    onEdit: () -> Unit,
    onRemoved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(device.id) { mutableStateOf<String?>(null) }
    var message by remember(device.id) { mutableStateOf<String?>(null) }
    var error by remember(device.id) { mutableStateOf<String?>(null) }
    var confirmAction by remember(device.id) { mutableStateOf<String?>(null) }
    // Fingerprint à espera de decisão do utilizador durante a primeira ligação.
    var pendingFingerprint by remember(device.id) { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }

    device.publicAddressWarning?.let { HubError(it) }
    HubError(error)
    HubOk(message)

    // Passos da primeira ligação, estado real a partir do registo.
    HubCard {
        ListRow(null, stringResource(R.string.remote_hub_step_reachable), first = true) {
            RowValue(
                when (device.lastStatus) {
                    RemoteDeviceStatus.REACHABLE, RemoteDeviceStatus.CONNECTED,
                    RemoteDeviceStatus.AUTH_FAILED, RemoteDeviceStatus.HOST_KEY_MISMATCH -> "✓"
                    else -> stringResource(R.string.remote_hub_step_pending)
                },
            )
        }
        ListRow(
            null, stringResource(R.string.remote_hub_step_hostkey),
            device.hostKeyFingerprint ?: stringResource(R.string.remote_hub_hostkey_none),
        ) {
            RowValue(if (device.hostKeyFingerprint != null) "✓" else stringResource(R.string.remote_hub_step_pending))
        }
        ListRow(null, stringResource(R.string.remote_hub_step_auth)) {
            RowValue(
                if (device.lastStatus == RemoteDeviceStatus.CONNECTED) "✓"
                else stringResource(R.string.remote_hub_step_pending),
            )
        }
    }

    device.publicKeyLine?.let { publicKey ->
        HubSectionLabel(stringResource(R.string.remote_hub_public_key))
        HubCard {
            Column {
                HubNote(stringResource(R.string.remote_hub_public_key_help))
                Text(
                    publicKey,
                    style = MikaType.Caption.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                val copied = stringResource(R.string.remote_hub_key_copied)
                val keyLabel = stringResource(R.string.remote_hub_public_key)
                HubSecondaryButton(stringResource(R.string.remote_hub_copy_key)) {
                    hubCopyText(context, keyLabel, publicKey, copied)
                }
                HubSecondaryButton(stringResource(R.string.remote_hub_share_key)) {
                    hubShareText(context, keyLabel, publicKey)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    HubSecondaryButton(
        if (busy == "test") stringResource(R.string.remote_hub_testing)
        else stringResource(R.string.remote_hub_test_connection),
        enabled = busy == null,
    ) {
        busy = "test"; error = null; message = null
        scope.launch {
            val probe = withContext(Dispatchers.IO) { service.testConnection(device.id) }
            busy = null
            if (probe.reachable) {
                message = listOfNotNull(probe.sshBanner, probe.latencyMs?.let { "${it} ms" })
                    .joinToString(" · ").ifBlank { null }
                error = probe.error
            } else {
                error = probe.error ?: "Inalcançável."
            }
        }
    }

    HubPrimaryButton(
        if (busy == "connect") stringResource(R.string.remote_hub_connecting)
        else stringResource(R.string.remote_hub_first_connect),
        enabled = busy == null,
    ) {
        busy = "connect"; error = null; message = null
        scope.launch {
            // Comando de leitura inofensivo: prova host key + autenticação sem alterar nada.
            val outcome = withContext(Dispatchers.IO) {
                service.execute(
                    device.id, "hostname",
                    confirmFirstHostKeyOverride = { _, fingerprint ->
                        val deferred = CompletableDeferred<Boolean>()
                        withContext(Dispatchers.Main) { pendingFingerprint = fingerprint to deferred }
                        deferred.await()
                    },
                )
            }
            busy = null
            when (outcome) {
                is RemoteExecOutcome.Completed -> {
                    message = outcome.result.stdout.trim().takeIf { it.isNotEmpty() }
                        ?.let { "hostname: $it" } ?: "OK"
                    error = outcome.warning
                }
                is RemoteExecOutcome.Failed -> error = outcome.error
                is RemoteExecOutcome.Invalid -> error = outcome.reason
                is RemoteExecOutcome.ConfirmationRequired -> error = outcome.request.reason
                is RemoteExecOutcome.ConfirmationDenied -> error = outcome.request.reason
            }
        }
    }

    HubCard {
        HubActionRow(stringResource(R.string.remote_hub_edit), first = true, onClick = onEdit)
        if (device.hostKeyFingerprint != null) {
            HubActionRow(stringResource(R.string.remote_hub_forget_hostkey)) { confirmAction = "forget" }
        }
        if (device.authMethod == RemoteAuthMethod.KEY) {
            HubActionRow(stringResource(R.string.remote_hub_regen_key)) { confirmAction = "regen" }
        }
        HubActionRow(stringResource(R.string.remote_hub_remove_computer)) { confirmAction = "remove" }
    }

    pendingFingerprint?.let { (fingerprint, deferred) ->
        MikaDialog(
            onDismissRequest = {
                pendingFingerprint = null
                if (!deferred.isCompleted) deferred.complete(false)
            },
            title = { Text(stringResource(R.string.remote_hub_hostkey_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.remote_hub_hostkey_body))
                    Spacer(Modifier.height(8.dp))
                    Text(fingerprint, style = MikaType.Caption.copy(fontFamily = FontFamily.Monospace))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingFingerprint = null
                    if (!deferred.isCompleted) deferred.complete(true)
                }) { Text(stringResource(R.string.remote_hub_accept)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingFingerprint = null
                    if (!deferred.isCompleted) deferred.complete(false)
                }) { Text(stringResource(R.string.remote_hub_refuse)) }
            },
        )
    }

    when (confirmAction) {
        "forget" -> HubConfirmDialog(
            title = stringResource(R.string.remote_hub_forget_hostkey),
            body = stringResource(R.string.remote_hub_forget_hostkey_body),
            confirmLabel = stringResource(R.string.remote_hub_confirm),
            onDismiss = { confirmAction = null },
            onConfirm = {
                confirmAction = null
                scope.launch(Dispatchers.IO) { service.forgetHostKey(device.id) }
            },
        )
        "regen" -> HubConfirmDialog(
            title = stringResource(R.string.remote_hub_regen_key),
            body = stringResource(R.string.remote_hub_regen_key_body),
            confirmLabel = stringResource(R.string.remote_hub_confirm),
            onDismiss = { confirmAction = null },
            onConfirm = {
                confirmAction = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { service.regenerateKey(device.id) } }
                        .onFailure { error = it.message }
                }
            },
        )
        "remove" -> HubConfirmDialog(
            title = stringResource(R.string.remote_hub_remove_computer),
            body = stringResource(R.string.remote_hub_remove_computer_body),
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { confirmAction = null },
            onConfirm = {
                confirmAction = null
                scope.launch {
                    withContext(Dispatchers.IO) { service.remove(device.id) }
                    onRemoved()
                }
            },
        )
    }
}
