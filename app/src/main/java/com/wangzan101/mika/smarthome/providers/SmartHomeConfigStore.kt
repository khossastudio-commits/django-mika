package com.wangzan101.mika.smarthome.providers

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Configuração não-secreta dos providers de casa inteligente (endereços,
 * tópicos, nomes), para o ecrã de definições. Os segredos (token HA,
 * password MQTT) NUNCA vivem aqui: ficam em [SmartHomeSecretStore],
 * encriptados com chave do Android Keystore, e a UI nunca os volta a
 * mostrar depois de guardados — só sabe se existem.
 *
 * Uma configuração de cada tipo (casa do utilizador); ids fixos
 * [HA_ID]/[MQTT_ID] para as chaves de segredo serem estáveis.
 */
class SmartHomeConfigStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class HomeAssistantSettings(
        val displayName: String = "Home Assistant",
        val baseUrl: String = "",
    ) {
        val configured: Boolean get() = baseUrl.isNotBlank()
    }

    data class MqttSettings(
        val displayName: String = "MQTT",
        val host: String = "",
        val port: Int = 1883,
        val useTls: Boolean = false,
        val username: String = "",
        val devices: List<MqttDeviceConfig> = emptyList(),
    ) {
        val configured: Boolean get() = host.isNotBlank()
    }

    private val mutableHa = MutableStateFlow(readHa())
    val homeAssistant: StateFlow<HomeAssistantSettings> = mutableHa.asStateFlow()

    private val mutableMqtt = MutableStateFlow(readMqtt())
    val mqtt: StateFlow<MqttSettings> = mutableMqtt.asStateFlow()

    /** Devolve erro legível ou null se guardou. Token tratado à parte (segredo). */
    fun saveHomeAssistant(settings: HomeAssistantSettings): String? {
        val url = settings.baseUrl.trim().trimEnd('/')
        if (url.isNotEmpty()) HomeAssistantUrls.validate(url)?.let { return it }
        prefs.edit()
            .putString(KEY_HA_NAME, settings.displayName.trim().ifBlank { "Home Assistant" })
            .putString(KEY_HA_URL, url)
            .apply()
        mutableHa.value = readHa()
        return null
    }

    fun clearHomeAssistant() {
        prefs.edit().remove(KEY_HA_NAME).remove(KEY_HA_URL).apply()
        mutableHa.value = readHa()
    }

    /** Devolve erro legível ou null se guardou. Password tratada à parte (segredo). */
    fun saveMqtt(settings: MqttSettings): String? {
        val host = settings.host.trim()
        if (host.isNotEmpty()) {
            if (host.contains("://") || host.contains('/') || host.any { it.isWhitespace() })
                return "Host MQTT inválido: use só o endereço (ex.: 192.168.1.10 ou broker.exemplo.com), sem esquema."
            if (settings.port !in 1..65535) return "Porta MQTT inválida (1–65535)."
            val ids = settings.devices.map { it.id }
            if (ids.distinct().size != ids.size) return "Há dispositivos MQTT com o mesmo identificador."
            settings.devices.forEach { device ->
                if (device.name.isBlank()) return "Dispositivo MQTT sem nome."
                runCatching { MqttWire.validatePublishTopic(device.commandTopic) }
                    .onFailure { return "Tópico de comando inválido em «${device.name}»: ${it.message}" }
            }
        }
        val devicesJson = buildJsonArray {
            settings.devices.forEach { d ->
                add(buildJsonObject {
                    put("id", d.id); put("name", d.name); put("kind", d.kind.name)
                    put("commandTopic", d.commandTopic)
                    d.stateTopic?.let { put("stateTopic", it) }
                    put("onPayload", d.onPayload); put("offPayload", d.offPayload)
                    d.lockPayload?.let { put("lockPayload", it) }
                    d.unlockPayload?.let { put("unlockPayload", it) }
                    put("qos", d.qos); put("retainCommand", d.retainCommand)
                })
            }
        }
        prefs.edit()
            .putString(KEY_MQTT_NAME, settings.displayName.trim().ifBlank { "MQTT" })
            .putString(KEY_MQTT_HOST, host)
            .putInt(KEY_MQTT_PORT, settings.port)
            .putBoolean(KEY_MQTT_TLS, settings.useTls)
            .putString(KEY_MQTT_USER, settings.username.trim())
            .putString(KEY_MQTT_DEVICES, devicesJson.toString())
            .apply()
        mutableMqtt.value = readMqtt()
        return null
    }

    fun clearMqtt() {
        prefs.edit()
            .remove(KEY_MQTT_NAME).remove(KEY_MQTT_HOST).remove(KEY_MQTT_PORT)
            .remove(KEY_MQTT_TLS).remove(KEY_MQTT_USER).remove(KEY_MQTT_DEVICES)
            .apply()
        mutableMqtt.value = readMqtt()
    }

    private fun readHa(): HomeAssistantSettings = HomeAssistantSettings(
        displayName = prefs.getString(KEY_HA_NAME, "Home Assistant") ?: "Home Assistant",
        baseUrl = prefs.getString(KEY_HA_URL, "") ?: "",
    )

    private fun readMqtt(): MqttSettings {
        val devices = runCatching {
            val raw = prefs.getString(KEY_MQTT_DEVICES, null) ?: return@runCatching emptyList()
            (Json.parseToJsonElement(raw) as? JsonArray).orEmpty().map { element ->
                val o = element.jsonObject
                MqttDeviceConfig(
                    id = o.str("id") ?: error("id em falta"),
                    name = o.str("name") ?: "",
                    kind = runCatching {
                        SmartHomeDeviceKind.valueOf(o.str("kind") ?: "SWITCH")
                    }.getOrDefault(SmartHomeDeviceKind.SWITCH),
                    commandTopic = o.str("commandTopic") ?: "",
                    stateTopic = o.str("stateTopic"),
                    onPayload = o.str("onPayload") ?: "ON",
                    offPayload = o.str("offPayload") ?: "OFF",
                    lockPayload = o.str("lockPayload"),
                    unlockPayload = o.str("unlockPayload"),
                    qos = o["qos"]?.jsonPrimitive?.intOrNull ?: 1,
                    retainCommand = o["retainCommand"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
        }.getOrDefault(emptyList())
        return MqttSettings(
            displayName = prefs.getString(KEY_MQTT_NAME, "MQTT") ?: "MQTT",
            host = prefs.getString(KEY_MQTT_HOST, "") ?: "",
            port = prefs.getInt(KEY_MQTT_PORT, 1883),
            useTls = prefs.getBoolean(KEY_MQTT_TLS, false),
            username = prefs.getString(KEY_MQTT_USER, "") ?: "",
            devices = devices,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        const val HA_ID = "ha-casa"
        const val MQTT_ID = "mqtt-casa"
        private const val PREFS = "smarthome-config"
        private const val KEY_HA_NAME = "ha_name"
        private const val KEY_HA_URL = "ha_url"
        private const val KEY_MQTT_NAME = "mqtt_name"
        private const val KEY_MQTT_HOST = "mqtt_host"
        private const val KEY_MQTT_PORT = "mqtt_port"
        private const val KEY_MQTT_TLS = "mqtt_tls"
        private const val KEY_MQTT_USER = "mqtt_user"
        private const val KEY_MQTT_DEVICES = "mqtt_devices"
    }
}
