package com.wangzan101.mika.smarthome

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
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
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * Aparelhos guardados pelo utilizador (renomeados, favoritos, manuais,
 * Wake-on-LAN) — persistente e encriptado, padrão de `remote/`:
 * um ficheiro em filesDir, todo ele AES-GCM com chave do AndroidKeyStore via
 * [KeystoreKeyCipher] (alias próprio "mika-smarthome-devices"), escrita
 * atómica via [AtomicFiles].
 *
 * Porquê encriptar metadados? A lista de aparelhos da casa (nomes, IPs, MACs,
 * entity_ids) é um mapa da casa do utilizador — trata-se como segredo.
 * Tokens de providers NÃO vivem aqui (ficam nos providers).
 *
 * Descobertos efémeros NÃO entram neste store: vivem só em memória no
 * [SmartDeviceRegistry] e desaparecem com o processo/scan.
 *
 * Nota: desinstalar a app destrói a chave do KeyStore e com ela este registo.
 */
class SmartDeviceStore(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    private val file = File(dir, "saved-devices.bin")

    private val mutable = MutableStateFlow(readAll())
    val savedDevices: StateFlow<List<SmartDevice>> = mutable.asStateFlow()

    @Synchronized
    fun device(idOrName: String): SmartDevice? =
        mutable.value.firstOrNull { it.id == idOrName }
            ?: mutable.value.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }

    /** Guarda (ou actualiza) um aparelho como guardado. Funde com um já guardado se for o mesmo. */
    @Synchronized
    fun save(device: SmartDevice): SmartDevice {
        val toSave = device.copy(saved = true)
        val existing = mutable.value.firstOrNull { DeviceDeduplication.isSameDevice(it, toSave) }
        val merged = if (existing != null) {
            // O guardado antigo manda no id/nome/favorito; o novo traz endereço/estado frescos.
            DeviceDeduplication.merge(existing, toSave).copy(saved = true)
        } else {
            toSave
        }
        val next = mutable.value.filterNot { it.id == existing?.id } + merged
        writeAll(next)
        return merged
    }

    @Synchronized
    fun rename(id: String, newName: String): SmartDevice? {
        val name = newName.trim()
        require(name.isNotEmpty() && name.length <= 64) { "Nome inválido (1–64 caracteres)." }
        val current = mutable.value.firstOrNull { it.id == id } ?: return null
        val renamed = current.copy(
            name = name,
            discoveredName = current.discoveredName ?: current.name.takeIf { it != name },
        )
        writeAll(mutable.value.map { if (it.id == id) renamed else it })
        return renamed
    }

    @Synchronized
    fun setFavourite(id: String, favourite: Boolean): SmartDevice? {
        val current = mutable.value.firstOrNull { it.id == id } ?: return null
        val updated = current.copy(favourite = favourite)
        writeAll(mutable.value.map { if (it.id == id) updated else it })
        return updated
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val next = mutable.value.filterNot { it.id == id }
        if (next.size == mutable.value.size) return false
        writeAll(next)
        return true
    }

    private fun readAll(): List<SmartDevice> {
        if (!file.isFile) return emptyList()
        // Se não desencripta (chave perdida/corrompido), falha fechado: lista
        // vazia em vez de inventar aparelhos ou expor texto simples.
        val plain = runCatching { cipher.decrypt(file.readBytes()) }.getOrNull() ?: return emptyList()
        return runCatching {
            val root = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject
            (root["devices"] as? JsonArray).orEmpty().mapNotNull { element ->
                runCatching { decodeDevice(element.jsonObject) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(devices: List<SmartDevice>) {
        dir.mkdirs()
        val root = buildJsonObject {
            put("version", 1)
            put("devices", buildJsonArray { devices.forEach { add(encodeDevice(it)) } })
        }
        val encrypted = cipher.encrypt(root.toString().toByteArray(Charsets.UTF_8))
        check(AtomicFiles.write(file, encrypted, durable = true)) {
            "Não foi possível guardar os dispositivos."
        }
        mutable.value = devices
    }

    private fun encodeDevice(d: SmartDevice): JsonObject = buildJsonObject {
        put("id", d.id)
        put("name", d.name)
        d.discoveredName?.let { put("discoveredName", it) }
        put("type", d.type.name)
        put("source", d.source.name)
        put("sources", buildJsonArray { d.sources.forEach { add(JsonPrimitive(it.name)) } })
        put("capabilities", buildJsonArray { d.capabilities.forEach { add(JsonPrimitive(it.name)) } })
        put("favourite", d.favourite)
        d.lastSeenMs?.let { put("lastSeenMs", it) }
        put("address", buildJsonObject {
            val a = d.address
            a.host?.let { put("host", it) }
            a.port?.let { put("port", it) }
            a.macAddress?.let { put("macAddress", it) }
            a.bluetoothAddress?.let { put("bluetoothAddress", it) }
            a.serviceType?.let { put("serviceType", it) }
            a.serviceName?.let { put("serviceName", it) }
            a.url?.let { put("url", it) }
            a.providerRef?.let { put("providerRef", it) }
            if (a.txtRecords.isNotEmpty()) {
                put("txtRecords", buildJsonObject { a.txtRecords.forEach { (k, v) -> put(k, v) } })
            }
        })
        // Estado guardado é só a última observação (pode estar velho — quem lê
        // deve olhar para lastSeenMs e refrescar via provider antes de afirmar).
        if (!d.state.isEmpty) {
            put("state", buildJsonObject {
                val s = d.state
                s.powerOn?.let { put("powerOn", it) }
                s.brightnessPercent?.let { put("brightnessPercent", it) }
                s.colorTemperatureK?.let { put("colorTemperatureK", it) }
                s.temperatureC?.let { put("temperatureC", it) }
                s.targetTemperatureC?.let { put("targetTemperatureC", it) }
                s.locked?.let { put("locked", it) }
                s.mediaPlaying?.let { put("mediaPlaying", it) }
                if (s.extra.isNotEmpty()) {
                    put("extra", buildJsonObject { s.extra.forEach { (k, v) -> put(k, v) } })
                }
            })
        }
        if (d.bleServiceUuids.isNotEmpty()) {
            put("bleServiceUuids", buildJsonArray { d.bleServiceUuids.forEach { add(JsonPrimitive(it)) } })
        }
    }

    private fun decodeDevice(o: JsonObject): SmartDevice {
        val source = enumOr(o.str("source"), SmartDeviceSource.MANUAL)
        val addressObj = (o["address"] as? JsonObject) ?: JsonObject(emptyMap())
        val stateObj = o["state"] as? JsonObject
        return SmartDevice(
            id = o.str("id") ?: error("id em falta"),
            name = o.str("name") ?: "",
            type = enumOr(o.str("type"), SmartDeviceType.UNKNOWN),
            source = source,
            sources = (o["sources"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .map { enumOr(it, source) }.toSet()
                .ifEmpty { setOf(source) },
            address = SmartDeviceAddress(
                host = addressObj.str("host"),
                port = addressObj["port"]?.jsonPrimitive?.intOrNull,
                macAddress = normalizeMacAddress(addressObj.str("macAddress")),
                bluetoothAddress = normalizeMacAddress(addressObj.str("bluetoothAddress")),
                serviceType = addressObj.str("serviceType"),
                serviceName = addressObj.str("serviceName"),
                url = addressObj.str("url"),
                providerRef = addressObj.str("providerRef"),
                txtRecords = (addressObj["txtRecords"] as? JsonObject)
                    ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: "" }
                    ?: emptyMap(),
            ),
            capabilities = (o["capabilities"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .mapNotNull { name -> SmartCapability.entries.firstOrNull { it.name == name } }
                .toSet(),
            state = if (stateObj == null) SmartDeviceState() else SmartDeviceState(
                powerOn = stateObj["powerOn"]?.jsonPrimitive?.booleanOrNull,
                brightnessPercent = stateObj["brightnessPercent"]?.jsonPrimitive?.intOrNull,
                colorTemperatureK = stateObj["colorTemperatureK"]?.jsonPrimitive?.intOrNull,
                temperatureC = stateObj["temperatureC"]?.jsonPrimitive?.doubleOrNull,
                targetTemperatureC = stateObj["targetTemperatureC"]?.jsonPrimitive?.doubleOrNull,
                locked = stateObj["locked"]?.jsonPrimitive?.booleanOrNull,
                mediaPlaying = stateObj["mediaPlaying"]?.jsonPrimitive?.booleanOrNull,
                extra = (stateObj["extra"] as? JsonObject)
                    ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: "" }
                    ?: emptyMap(),
            ),
            lastSeenMs = o["lastSeenMs"]?.jsonPrimitive?.longOrNull,
            bleServiceUuids = (o["bleServiceUuids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            saved = true,
            favourite = o["favourite"]?.jsonPrimitive?.booleanOrNull ?: false,
            discoveredName = o.str("discoveredName"),
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback

    companion object {
        const val KEY_ALIAS = "mika-smarthome-devices"

        fun create(context: Context): SmartDeviceStore =
            SmartDeviceStore(File(context.filesDir, "smarthome"), KeystoreKeyCipher(KEY_ALIAS))
    }
}
