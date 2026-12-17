package com.wangzan101.mika.settings.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.smarthome.BleDiscovery
import com.wangzan101.mika.smarthome.DiscoveryResult
import com.wangzan101.mika.smarthome.MdnsDiscovery
import com.wangzan101.mika.smarthome.SmartDevice
import com.wangzan101.mika.smarthome.SmartDeviceRegistry
import com.wangzan101.mika.smarthome.SmartHomePermissions
import com.wangzan101.mika.smarthome.providers.HomeAssistantConfig
import com.wangzan101.mika.smarthome.providers.HomeAssistantProvider
import com.wangzan101.mika.smarthome.providers.MqttBrokerConfig
import com.wangzan101.mika.smarthome.providers.MqttDeviceConfig
import com.wangzan101.mika.smarthome.providers.MqttProvider
import com.wangzan101.mika.smarthome.providers.SmartHomeConfigStore
import com.wangzan101.mika.smarthome.providers.SmartHomeSecretKeys
import com.wangzan101.mika.smarthome.providers.SmartHomeSecretStore
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Separador Casa inteligente: descoberta mDNS/BLE (só scan), dispositivos
 * guardados/descobertos com guardar/renomear/favorito/remover, registo
 * manual, e configuração Home Assistant + MQTT com segredos encriptados e
 * nunca mostrados depois de guardados. Controlar aparelhos continua a
 * exigir confirmação do dono nas ferramentas do agente — aqui só se gere
 * registo e ligação.
 */
@Composable
internal fun SmartHomeSection() {
    val context = LocalContext.current
    val registry = remember { SmartDeviceRegistry.create(context) }
    val devices by registry.devices.collectAsState()
    val scope = rememberCoroutineScope()
    var discovering by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var addingManual by remember { mutableStateOf(false) }

    fun runDiscovery() {
        discovering = true; error = null; message = null
        scope.launch {
            val results = withContext(Dispatchers.IO) {
                coroutineScope {
                    val mdns = async { MdnsDiscovery(context).discover() }
                    val ble = async { BleDiscovery(context).discover() }
                    listOf(mdns.await(), ble.await())
                }
            }
            discovering = false
            val notes = mutableListOf<String>()
            results.forEach { result ->
                when (result) {
                    is DiscoveryResult.Found -> registry.ingestDiscovery(result.devices)
                    is DiscoveryResult.PermissionMissing -> notes += result.explanationPt
                    is DiscoveryResult.Unavailable -> notes += result.reasonPt
                    is DiscoveryResult.Failed -> notes += result.error
                }
            }
            if (notes.isNotEmpty()) error = notes.distinct().joinToString("\n")
            message = "${registry.devices.value.size}"
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { runDiscovery() }

    HubNote(stringResource(R.string.remote_hub_discover_note))
    HubError(error)
    HubOk(message)
    HubPrimaryButton(
        if (discovering) stringResource(R.string.remote_hub_discovering)
        else stringResource(R.string.remote_hub_discover),
        enabled = !discovering,
    ) {
        val missing = SmartHomePermissions.missingPermissions(
            context,
            SmartHomePermissions.bleScanRuntimePermissions(android.os.Build.VERSION.SDK_INT),
        )
        if (missing.isEmpty()) runDiscovery()
        else permissionLauncher.launch(missing.toTypedArray())
    }

    if (devices.isEmpty()) {
        StateCard(
            icon = MikaIcons.Home,
            title = stringResource(R.string.remote_hub_home_empty),
            subtitle = stringResource(R.string.remote_hub_home_empty_sub),
        )
    } else {
        GroupCard {
            devices.forEachIndexed { index, device ->
                ListRow(
                    MikaIcons.Home,
                    device.name,
                    listOfNotNull(
                        device.type.labelPt,
                        device.source.labelPt,
                        device.address.host ?: device.address.bluetoothAddress,
                    ).joinToString(" · "),
                    first = index == 0,
                    onClick = { selectedId = if (selectedId == device.id) null else device.id },
                ) {
                    StatusPill(
                        stringResource(
                            if (device.saved) R.string.remote_hub_saved else R.string.remote_hub_discovered,
                        ),
                        if (device.saved) PillTone.Ok else PillTone.Neutral,
                    )
                    RowChevron()
                }
            }
        }
    }

    devices.firstOrNull { it.id == selectedId }?.let { device ->
        SmartDeviceDetail(device, registry, onRemoved = { selectedId = null })
    }

    if (!addingManual) {
        HubSecondaryButton(stringResource(R.string.remote_hub_manual_add)) { addingManual = true }
    } else {
        ManualDeviceForm(
            onCancel = { addingManual = false },
            onSave = { name, host, mac ->
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { registry.addManual(name, host, macAddress = mac) }
                    }
                    result.onSuccess { addingManual = false; selectedId = it.id }
                        .onFailure { error = it.message }
                }
            },
        )
    }

    HomeAssistantForm()
    MqttForm()
}

@Composable
private fun SmartDeviceDetail(
    device: SmartDevice,
    registry: SmartDeviceRegistry,
    onRemoved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var renaming by remember(device.id) { mutableStateOf(false) }
    var newName by remember(device.id) { mutableStateOf(device.name) }
    var confirmRemove by remember(device.id) { mutableStateOf(false) }
    var error by remember(device.id) { mutableStateOf<String?>(null) }

    HubError(error)
    HubCard {
        if (!device.saved) {
            HubActionRow(stringResource(R.string.remote_hub_save_device), first = true) {
                scope.launch(Dispatchers.IO) { registry.save(device) }
            }
        }
        ListRow(null, stringResource(R.string.remote_hub_favourite), first = device.saved) {
            MikaSwitch(device.favourite, { favourite ->
                scope.launch(Dispatchers.IO) { registry.setFavourite(device.id, favourite) }
            })
        }
        HubActionRow(stringResource(R.string.remote_hub_rename)) { renaming = !renaming }
        if (renaming) {
            Column {
                HubField(stringResource(R.string.remote_hub_name), newName, { newName = it })
                HubPrimaryButton(stringResource(R.string.remote_hub_save)) {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { registry.rename(device.id, newName) }
                        }
                        result.onSuccess { renaming = false }.onFailure { error = it.message }
                    }
                }
            }
        }
        if (device.saved) {
            HubActionRow(stringResource(R.string.remote_hub_remove)) { confirmRemove = true }
        }
    }

    if (confirmRemove) {
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_remove),
            body = stringResource(R.string.remote_hub_remove_saved_body),
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { confirmRemove = false },
            onConfirm = {
                confirmRemove = false
                scope.launch {
                    withContext(Dispatchers.IO) { registry.removeSaved(device.id) }
                    onRemoved()
                }
            },
        )
    }
}

@Composable
private fun ManualDeviceForm(onCancel: () -> Unit, onSave: (String, String?, String?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var mac by remember { mutableStateOf("") }
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_name), name, { name = it })
            HubField(stringResource(R.string.remote_hub_manual_host), host, { host = it })
            HubField(stringResource(R.string.remote_hub_manual_mac), mac, { mac = it },
                placeholder = "AA:BB:CC:DD:EE:FF")
            HubPrimaryButton(stringResource(R.string.remote_hub_save)) {
                onSave(name, host.takeIf { it.isNotBlank() }, mac.takeIf { it.isNotBlank() })
            }
            HubSecondaryButton(stringResource(R.string.remote_hub_cancel), onClick = onCancel)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HomeAssistantForm() {
    val context = LocalContext.current
    val configStore = remember { SmartHomeConfigStore(context) }
    val secrets = remember { SmartHomeSecretStore(context) }
    val saved by configStore.homeAssistant.collectAsState()
    val scope = rememberCoroutineScope()
    var url by remember(saved.baseUrl) { mutableStateOf(saved.baseUrl) }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val hasToken = remember(saved) {
        secrets.hasSecret(SmartHomeSecretKeys.homeAssistantToken(SmartHomeConfigStore.HA_ID))
    }

    HubSectionLabel(stringResource(R.string.remote_hub_ha_title))
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_ha_url), url, { url = it },
                placeholder = "http://homeassistant.local:8123")
            HubField(
                stringResource(R.string.remote_hub_ha_token), token, { token = it },
                secret = true,
                supporting = if (hasToken) stringResource(R.string.remote_hub_secret_keep) else null,
            )
            HubError(error)
            HubOk(message)
            HubPrimaryButton(stringResource(R.string.remote_hub_ha_test), enabled = !busy) {
                busy = true; error = null; message = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            configStore.saveHomeAssistant(
                                SmartHomeConfigStore.HomeAssistantSettings(baseUrl = url),
                            )?.let { error(it) }
                            if (token.isNotBlank()) {
                                secrets.putSecret(
                                    SmartHomeSecretKeys.homeAssistantToken(SmartHomeConfigStore.HA_ID),
                                    token.trim(),
                                )
                            }
                            val effectiveToken = secrets.secret(
                                SmartHomeSecretKeys.homeAssistantToken(SmartHomeConfigStore.HA_ID),
                            ) ?: error("Token do Home Assistant em falta.")
                            val provider = HomeAssistantProvider(
                                HomeAssistantConfig(
                                    id = SmartHomeConfigStore.HA_ID,
                                    baseUrl = url.trim().trimEnd('/'),
                                    token = effectiveToken,
                                ),
                            )
                            provider.securityWarnings() to provider.listDevices().size
                        }
                    }
                    busy = false
                    result.onSuccess { (warnings, count) ->
                        token = ""
                        message = "OK · $count"
                        error = warnings.joinToString("\n").ifBlank { null }
                    }.onFailure { error = it.message ?: it.javaClass.simpleName }
                }
            }
            if (saved.configured || hasToken) {
                HubSecondaryButton(stringResource(R.string.remote_hub_ha_clear), enabled = !busy) {
                    confirmClear = true
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmClear) {
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_ha_clear),
            body = stringResource(R.string.remote_hub_ha_clear_body),
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.launch(Dispatchers.IO) {
                    configStore.clearHomeAssistant()
                    secrets.removeSecret(
                        SmartHomeSecretKeys.homeAssistantToken(SmartHomeConfigStore.HA_ID),
                    )
                }
                url = ""; token = ""; message = null
            },
        )
    }
}

@Composable
private fun MqttForm() {
    val context = LocalContext.current
    val configStore = remember { SmartHomeConfigStore(context) }
    val secrets = remember { SmartHomeSecretStore(context) }
    val saved by configStore.mqtt.collectAsState()
    val scope = rememberCoroutineScope()
    var host by remember(saved.host) { mutableStateOf(saved.host) }
    var portText by remember(saved.port) { mutableStateOf(saved.port.toString()) }
    var username by remember(saved.username) { mutableStateOf(saved.username) }
    var useTls by remember(saved.useTls) { mutableStateOf(saved.useTls) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var addingDevice by remember { mutableStateOf(false) }
    var removingDevice by remember { mutableStateOf<MqttDeviceConfig?>(null) }
    val hasPassword = remember(saved) {
        secrets.hasSecret(SmartHomeSecretKeys.mqttPassword(SmartHomeConfigStore.MQTT_ID))
    }

    fun currentSettings(devices: List<MqttDeviceConfig> = saved.devices) =
        SmartHomeConfigStore.MqttSettings(
            host = host,
            port = portText.toIntOrNull() ?: -1,
            useTls = useTls,
            username = username,
            devices = devices,
        )

    HubSectionLabel(stringResource(R.string.remote_hub_mqtt_title))
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_mqtt_host), host, { host = it },
                placeholder = "192.168.1.10")
            HubField(stringResource(R.string.remote_hub_mqtt_port), portText,
                { portText = it.filter { c -> c.isDigit() }.take(5) },
                keyboardType = KeyboardType.Number)
            HubField(stringResource(R.string.remote_hub_mqtt_user), username, { username = it })
            HubField(
                stringResource(R.string.remote_hub_mqtt_password), password, { password = it },
                secret = true,
                supporting = if (hasPassword) stringResource(R.string.remote_hub_secret_keep) else null,
            )
            ListRow(null, stringResource(R.string.remote_hub_mqtt_tls)) {
                MikaSwitch(useTls, { useTls = it })
            }
            HubError(error)
            HubOk(message)
            HubPrimaryButton(stringResource(R.string.remote_hub_mqtt_test), enabled = !busy) {
                busy = true; error = null; message = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            configStore.saveMqtt(currentSettings())?.let { error(it) }
                            if (password.isNotBlank()) {
                                secrets.putSecret(
                                    SmartHomeSecretKeys.mqttPassword(SmartHomeConfigStore.MQTT_ID),
                                    password,
                                )
                            }
                            val broker = MqttBrokerConfig(
                                id = SmartHomeConfigStore.MQTT_ID,
                                host = host.trim(),
                                port = portText.toIntOrNull() ?: 1883,
                                useTls = useTls,
                                username = username.trim().takeIf { it.isNotEmpty() },
                                password = secrets.secret(
                                    SmartHomeSecretKeys.mqttPassword(SmartHomeConfigStore.MQTT_ID),
                                ),
                            )
                            val provider = MqttProvider(broker, saved.devices)
                            // Teste real de ligação: ler estado do primeiro dispositivo
                            // com tópico de estado; sem dispositivos, só valida config.
                            val probe = saved.devices.firstOrNull { it.stateTopic != null }
                            if (probe != null) provider.readState(probe.id)
                            broker.warnings()
                        }
                    }
                    busy = false
                    result.onSuccess { warnings ->
                        password = ""
                        message = "OK"
                        error = warnings.joinToString("\n").ifBlank { null }
                    }.onFailure { error = it.message ?: it.javaClass.simpleName }
                }
            }
            if (saved.configured || hasPassword) {
                HubSecondaryButton(stringResource(R.string.remote_hub_mqtt_clear), enabled = !busy) {
                    confirmClear = true
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    HubSectionLabel(stringResource(R.string.remote_hub_mqtt_devices))
    GroupCard {
        if (saved.devices.isEmpty()) {
            ListRow(null, stringResource(R.string.remote_hub_home_empty), first = true)
        } else {
            saved.devices.forEachIndexed { index, device ->
                ListRow(
                    null, device.name, device.commandTopic, first = index == 0,
                    onClick = { removingDevice = device },
                ) {
                    StatusPill(stringResource(R.string.remote_hub_remove), PillTone.Warn)
                }
            }
        }
    }
    if (!addingDevice) {
        HubSecondaryButton(stringResource(R.string.remote_hub_mqtt_add_device)) { addingDevice = true }
    } else {
        MqttDeviceForm(
            onCancel = { addingDevice = false },
            onSave = { device ->
                scope.launch {
                    val failure = withContext(Dispatchers.IO) {
                        configStore.saveMqtt(currentSettings(saved.devices + device))
                    }
                    if (failure == null) addingDevice = false else error = failure
                }
            },
        )
    }

    removingDevice?.let { device ->
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_remove),
            body = device.name,
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { removingDevice = null },
            onConfirm = {
                removingDevice = null
                scope.launch(Dispatchers.IO) {
                    configStore.saveMqtt(
                        currentSettings(saved.devices.filterNot { it.id == device.id }),
                    )
                }
            },
        )
    }

    if (confirmClear) {
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_mqtt_clear),
            body = stringResource(R.string.remote_hub_mqtt_clear_body),
            confirmLabel = stringResource(R.string.remote_hub_remove),
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.launch(Dispatchers.IO) {
                    configStore.clearMqtt()
                    secrets.removeSecret(
                        SmartHomeSecretKeys.mqttPassword(SmartHomeConfigStore.MQTT_ID),
                    )
                }
                host = ""; password = ""; message = null
            },
        )
    }
}

@Composable
private fun MqttDeviceForm(onCancel: () -> Unit, onSave: (MqttDeviceConfig) -> Unit) {
    var name by remember { mutableStateOf("") }
    var commandTopic by remember { mutableStateOf("") }
    var stateTopic by remember { mutableStateOf("") }
    var onPayload by remember { mutableStateOf("ON") }
    var offPayload by remember { mutableStateOf("OFF") }
    GroupCard {
        Column {
            HubField(stringResource(R.string.remote_hub_name), name, { name = it })
            HubField(stringResource(R.string.remote_hub_mqtt_command_topic), commandTopic,
                { commandTopic = it }, placeholder = "cmnd/tomada/POWER")
            HubField(stringResource(R.string.remote_hub_mqtt_state_topic), stateTopic,
                { stateTopic = it }, placeholder = "stat/tomada/POWER")
            HubField(stringResource(R.string.remote_hub_mqtt_on_payload), onPayload, { onPayload = it })
            HubField(stringResource(R.string.remote_hub_mqtt_off_payload), offPayload, { offPayload = it })
            HubPrimaryButton(stringResource(R.string.remote_hub_save)) {
                onSave(
                    MqttDeviceConfig(
                        id = "mqtt-${UUID.randomUUID().toString().take(8)}",
                        name = name.trim(),
                        commandTopic = commandTopic.trim(),
                        stateTopic = stateTopic.trim().takeIf { it.isNotEmpty() },
                        onPayload = onPayload,
                        offPayload = offPayload,
                    ),
                )
            }
            HubSecondaryButton(stringResource(R.string.remote_hub_cancel), onClick = onCancel)
            Spacer(Modifier.height(8.dp))
        }
    }
}
