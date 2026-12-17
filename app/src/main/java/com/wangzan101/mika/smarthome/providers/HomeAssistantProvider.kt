package com.wangzan101.mika.smarthome.providers

import com.wangzan101.mika.remote.RemoteAddressKind
import com.wangzan101.mika.remote.classifyRemoteAddress
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Home Assistant por REST (API oficial, token de longa duração do utilizador).
 *
 * - `GET /api/states` lista; `GET /api/states/<entity_id>` lê um;
 *   `POST /api/services/<domain>/<service>` executa.
 * - O token vem de [SmartHomeSecretStore] (Keystore AES-GCM) e só viaja no
 *   cabeçalho Authorization. Nunca em logs/erros.
 * - HTTPS sempre aceite. HTTP só em rede local/tailnet/loopback, com aviso
 *   em [securityWarnings]; HTTP para endereço público é recusado na
 *   construção (o token iria em claro pela internet). A app já permite
 *   cleartext para serviços locais (network_security_config).
 * - Domains mapeados: light, switch, climate, lock, cover, media_player,
 *   sensor, binary_sensor. Outros domains são ignorados na listagem v1.
 *
 * WebSocket (desenho, não implementado — REST chega para v1):
 * `ws(s)://<host>/api/websocket`, auth `{"type":"auth","access_token":…}`,
 * depois `subscribe_events` com `event_type:"state_changed"` e ids
 * incrementais por pedido; resultados correlacionados por id; ping/pong do
 * protocolo; reconexão com backoff exponencial + jitter e re-subscrição.
 * Serviria para estado em tempo real sem polling; quando for preciso,
 * entra como fonte de eventos ao lado deste provider, sem mudar a interface.
 */

data class HomeAssistantConfig(
    /** Id da configuração/provider (ex.: "ha-casa"). */
    val id: String,
    val displayName: String = "Home Assistant",
    /** Ex.: "http://homeassistant.local:8123" ou "https://ha.exemplo.com". */
    val baseUrl: String,
    /** Long-lived access token criado pelo utilizador no perfil do HA. */
    val token: String,
    val timeoutMs: Long = 10_000,
)

object HomeAssistantUrls {
    /** Erro legível ou null se a URL é aceitável. */
    fun validate(baseUrl: String): String? {
        val url = baseUrl.trim()
        val uri = runCatching { URI(url) }.getOrNull()
            ?: return "URL inválida: $baseUrl"
        val host = uri.host ?: return "URL sem host: $baseUrl"
        return when (uri.scheme?.lowercase()) {
            "https" -> null
            "http" -> if (classifyRemoteAddress(host) == RemoteAddressKind.PUBLIC) {
                "HTTP para endereço público recusado: o token do Home Assistant " +
                    "viajaria em claro pela internet. Use HTTPS ou o endereço local/tailnet."
            } else null
            else -> "A URL do Home Assistant tem de começar por https:// ou http:// (local)."
        }
    }

    fun warnings(baseUrl: String): List<String> {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return emptyList()
        if (uri.scheme?.lowercase() != "http") return emptyList()
        return listOf(
            "Home Assistant por HTTP sem encriptação (${uri.host}): o token viaja em claro " +
                "dentro da rede local/tailnet. Aceitável em casa; prefira HTTPS se puder.",
        )
    }

    fun normalize(baseUrl: String): String = baseUrl.trim().trimEnd('/')
}

/** Chamada de serviço HA já resolvida (pura, testável). */
data class HaServiceCall(val domain: String, val service: String, val data: JsonObject)

/**
 * Mapeamento puro HA ⇄ tipos do provider: parsing de `/api/states` e
 * construção de chamadas de serviço. Sem rede, sem Android — testável.
 */
object HomeAssistantMapping {

    val SUPPORTED_DOMAINS = setOf(
        "light", "switch", "climate", "lock", "cover",
        "media_player", "sensor", "binary_sensor",
    )

    fun parseStates(json: String, providerId: String): List<Pair<SmartHomeDevice, SmartHomeState>> {
        val root = runCatching { Json.parseToJsonElement(json).jsonArray }.getOrNull()
            ?: throw SmartHomeException(
                "Resposta do Home Assistant não é a lista de estados esperada.",
                SmartHomeErrorKind.PROTOCOL,
            )
        return root.mapNotNull { element ->
            runCatching { parseStateObject(element.jsonObject, providerId) }.getOrNull()
        }
    }

    /** Null = domain não suportado na v1 (ignorar na listagem). */
    fun parseStateObject(
        obj: JsonObject,
        providerId: String,
    ): Pair<SmartHomeDevice, SmartHomeState>? {
        val entityId = obj.str("entity_id") ?: return null
        val domain = entityId.substringBefore('.', "")
        if (domain !in SUPPORTED_DOMAINS) return null
        val state = obj.str("state") ?: "unknown"
        val attrs = (obj["attributes"] as? JsonObject) ?: JsonObject(emptyMap())
        val available = state != "unavailable"
        val name = attrs.str("friendly_name")?.takeIf { it.isNotBlank() }
            ?: entityId.substringAfter('.', entityId).replace('_', ' ')

        val kind = when (domain) {
            "light" -> SmartHomeDeviceKind.LIGHT
            "switch" -> SmartHomeDeviceKind.SWITCH
            "climate" -> SmartHomeDeviceKind.CLIMATE
            "lock" -> SmartHomeDeviceKind.LOCK
            "cover" -> SmartHomeDeviceKind.COVER
            "media_player" -> SmartHomeDeviceKind.MEDIA_PLAYER
            else -> SmartHomeDeviceKind.SENSOR
        }

        val device = SmartHomeDevice(
            id = entityId,
            providerId = providerId,
            name = name,
            kind = kind,
            capabilities = capabilities(domain, attrs),
            available = available,
        )
        return device to stateOf(entityId, domain, state, attrs, available)
    }

    private fun capabilities(domain: String, attrs: JsonObject): Set<SmartHomeCapability> {
        val caps = mutableSetOf<SmartHomeCapability>()
        when (domain) {
            "light" -> {
                caps += SmartHomeCapability.ON_OFF
                val modes = (attrs["supported_color_modes"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty().toSet()
                if (modes.any { it != "onoff" } || attrs["brightness"] != null) {
                    caps += SmartHomeCapability.BRIGHTNESS
                }
                if (modes.any { it in setOf("rgb", "hs", "xy", "rgbw", "rgbww") }) {
                    caps += SmartHomeCapability.COLOR_RGB
                }
                if ("color_temp" in modes) caps += SmartHomeCapability.COLOR_TEMPERATURE
            }
            "switch" -> caps += SmartHomeCapability.ON_OFF
            "climate" -> {
                caps += SmartHomeCapability.ON_OFF
                caps += SmartHomeCapability.TARGET_TEMPERATURE
            }
            "lock" -> caps += SmartHomeCapability.LOCK
            "cover" -> {
                caps += SmartHomeCapability.ON_OFF // ligar=abrir, desligar=fechar
                caps += SmartHomeCapability.COVER_POSITION
            }
            "media_player" -> {
                caps += SmartHomeCapability.ON_OFF
                caps += SmartHomeCapability.MEDIA_PLAY_PAUSE
                // supported_features bit 2 (4) = VOLUME_SET; sem atributo, só
                // promete volume se houver volume_level actual.
                val features = attrs["supported_features"]?.jsonPrimitive?.intOrNull
                if ((features != null && features and 4 != 0) || attrs["volume_level"] != null) {
                    caps += SmartHomeCapability.MEDIA_VOLUME
                }
            }
            // sensor/binary_sensor: só leitura.
        }
        return caps
    }

    private fun stateOf(
        entityId: String,
        domain: String,
        state: String,
        attrs: JsonObject,
        available: Boolean,
    ): SmartHomeState {
        val base = SmartHomeState(
            deviceId = entityId,
            available = available,
            raw = state.take(128),
        )
        if (!available || state == "unknown") return base
        return when (domain) {
            "light", "switch" -> base.copy(
                on = state == "on",
                brightnessPercent = attrs["brightness"]?.jsonPrimitive?.intOrNull
                    ?.let { (it * 100.0 / 255.0).roundToInt().coerceIn(0, 100) },
                color = (attrs["rgb_color"] as? JsonArray)?.let { arr ->
                    val rgb = arr.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    if (rgb.size == 3 && rgb.all { it in 0..255 }) {
                        RgbColor(rgb[0], rgb[1], rgb[2])
                    } else null
                },
                colorTemperatureKelvin = attrs["color_temp_kelvin"]?.jsonPrimitive?.intOrNull,
            )
            "climate" -> base.copy(
                on = state != "off",
                mode = state,
                currentTemperatureCelsius = attrs["current_temperature"]?.jsonPrimitive?.doubleOrNull,
                targetTemperatureCelsius = attrs["temperature"]?.jsonPrimitive?.doubleOrNull,
            )
            "lock" -> base.copy(
                locked = when (state) {
                    "locked" -> true
                    "unlocked" -> false
                    else -> null // ex.: "jammed" — não inventar
                },
                mode = state,
            )
            "cover" -> base.copy(
                on = state == "open" || state == "opening",
                mode = state,
                coverPositionPercent = attrs["current_position"]?.jsonPrimitive?.intOrNull
                    ?.coerceIn(0, 100),
            )
            "media_player" -> base.copy(
                on = state !in setOf("off", "standby"),
                mode = state,
                volumePercent = attrs["volume_level"]?.jsonPrimitive?.doubleOrNull
                    ?.let { (it * 100).roundToInt().coerceIn(0, 100) },
                detail = attrs.str("media_title"),
            )
            "binary_sensor" -> base.copy(on = state == "on", mode = attrs.str("device_class"))
            else -> base.copy( // sensor
                sensorValue = state,
                sensorUnit = attrs.str("unit_of_measurement"),
                mode = attrs.str("device_class"),
            )
        }
    }

    /**
     * Acção → serviço HA. Null = acção não suportada neste domain
     * (o provider devolve [SmartHomeOutcome.Unsupported], sem rede).
     */
    fun serviceCall(entityId: String, action: SmartHomeAction): HaServiceCall? {
        val domain = entityId.substringBefore('.', "")
        if (domain !in SUPPORTED_DOMAINS) return null
        fun call(service: String, extra: JsonObject = JsonObject(emptyMap())) = HaServiceCall(
            domain = domain,
            service = service,
            data = buildJsonObject {
                put("entity_id", entityId)
                extra.forEach { (k, v) -> put(k, v) }
            },
        )
        return when (action) {
            SmartHomeAction.TurnOn -> when (domain) {
                "light", "switch", "climate", "media_player" -> call("turn_on")
                "cover" -> call("open_cover")
                else -> null // lock/sensor: ligar não faz sentido
            }
            SmartHomeAction.TurnOff -> when (domain) {
                "light", "switch", "climate", "media_player" -> call("turn_off")
                "cover" -> call("close_cover")
                else -> null
            }
            SmartHomeAction.Toggle -> when (domain) {
                // media_player.toggle é play/pause, não power — não mapear.
                // climate não tem toggle fiável — não mapear.
                "light", "switch", "cover", "lock" -> call("toggle")
                else -> null
            }
            is SmartHomeAction.SetBrightness ->
                if (domain == "light") {
                    call("turn_on", buildJsonObject { put("brightness_pct", action.percent) })
                } else null
            is SmartHomeAction.SetColor ->
                if (domain == "light") {
                    call("turn_on", buildJsonObject {
                        put("rgb_color", buildJsonArray {
                            add(JsonPrimitive(action.color.red))
                            add(JsonPrimitive(action.color.green))
                            add(JsonPrimitive(action.color.blue))
                        })
                    })
                } else null
            is SmartHomeAction.SetColorTemperature ->
                if (domain == "light") {
                    call("turn_on", buildJsonObject { put("color_temp_kelvin", action.kelvin) })
                } else null
            is SmartHomeAction.SetTargetTemperature ->
                if (domain == "climate") {
                    call("set_temperature", buildJsonObject { put("temperature", action.celsius) })
                } else null
            SmartHomeAction.Lock -> if (domain == "lock") call("lock") else null
            SmartHomeAction.Unlock -> if (domain == "lock") call("unlock") else null
            SmartHomeAction.OpenCover -> if (domain == "cover") call("open_cover") else null
            SmartHomeAction.CloseCover -> if (domain == "cover") call("close_cover") else null
            is SmartHomeAction.SetCoverPosition ->
                if (domain == "cover") {
                    call("set_cover_position", buildJsonObject { put("position", action.percent) })
                } else null
            SmartHomeAction.MediaPlay ->
                if (domain == "media_player") call("media_play") else null
            SmartHomeAction.MediaPause ->
                if (domain == "media_player") call("media_pause") else null
            SmartHomeAction.MediaStop ->
                if (domain == "media_player") call("media_stop") else null
            SmartHomeAction.MediaNext ->
                if (domain == "media_player") call("media_next_track") else null
            SmartHomeAction.MediaPrevious ->
                if (domain == "media_player") call("media_previous_track") else null
            is SmartHomeAction.SetVolume ->
                if (domain == "media_player") {
                    call("volume_set", buildJsonObject {
                        put("volume_level", action.percent / 100.0)
                    })
                } else null
            SmartHomeAction.Wake -> null
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}

class HomeAssistantProvider(
    private val config: HomeAssistantConfig,
    private val http: OkHttpClient = defaultHttp(config.timeoutMs),
) : BaseSmartHomeProvider() {

    override val providerId: String get() = config.id
    override val displayName: String get() = config.displayName
    override val kind: SmartProviderKind get() = SmartProviderKind.HOME_ASSISTANT

    private val baseUrl = HomeAssistantUrls.normalize(config.baseUrl)

    init {
        HomeAssistantUrls.validate(config.baseUrl)?.let { throw IllegalArgumentException(it) }
        require(config.token.isNotBlank()) {
            "Token do Home Assistant em falta (criar long-lived token no perfil do HA)."
        }
    }

    override fun securityWarnings(): List<String> = HomeAssistantUrls.warnings(config.baseUrl)

    override suspend fun listDevices(): List<SmartHomeDevice> =
        HomeAssistantMapping.parseStates(get("/api/states"), providerId).map { it.first }

    override suspend fun readState(deviceId: String): SmartHomeState {
        val body = get("/api/states/$deviceId")
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SmartHomeException(
                "Resposta do Home Assistant não é JSON de estado.",
                SmartHomeErrorKind.PROTOCOL,
            )
        return HomeAssistantMapping.parseStateObject(obj, providerId)?.second
            ?: throw SmartHomeException(
                "Entidade $deviceId é de um domain não suportado na v1.",
                SmartHomeErrorKind.PROTOCOL,
            )
    }

    override suspend fun execute(
        deviceId: String,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
    ): SmartHomeOutcome {
        // Nome/kind para o pedido de confirmação sem ir à rede primeiro:
        // o entity_id chega; o nome bonito vem da listagem na UI/registo.
        val device = SmartHomeDevice(
            id = deviceId,
            providerId = providerId,
            name = deviceId,
            kind = SmartHomeDeviceKind.OTHER,
        )
        confirmationGate(device, action, confirmation)?.let { return it }
        val call = HomeAssistantMapping.serviceCall(deviceId, action)
            ?: return SmartHomeOutcome.Unsupported(
                "Acção ${action.describe(deviceId)} não suportada para $deviceId no Home Assistant.",
            )
        return try {
            post("/api/services/${call.domain}/${call.service}", call.data)
            // Relê para devolver o estado real; se a releitura falhar, a acção
            // já foi aceite pelo HA — reportar sucesso sem estado, não falhar.
            val state = runCatching { readState(deviceId) }.getOrNull()
            SmartHomeOutcome.Completed(state = state)
        } catch (e: SmartHomeException) {
            SmartHomeOutcome.Failed(e.message ?: "Falha no Home Assistant.", e.kind)
        }
    }

    // -- transporte ---------------------------------------------------------

    private suspend fun get(path: String): String = execute(
        Request.Builder().url(baseUrl + path).get(),
    )

    private suspend fun post(path: String, body: JsonObject): String = execute(
        Request.Builder().url(baseUrl + path)
            .post(body.toString().toRequestBody(JSON_MEDIA)),
    )

    private suspend fun execute(builder: Request.Builder): String =
        withContext(Dispatchers.IO) {
            val request = builder
                .header("Authorization", "Bearer ${config.token}")
                .header("Accept", "application/json")
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful -> text
                        response.code == 401 || response.code == 403 -> throw SmartHomeException(
                            "Home Assistant recusou o token (HTTP ${response.code}). " +
                                "Verifique o long-lived token nas definições.",
                            SmartHomeErrorKind.AUTH_FAILED,
                        )
                        response.code == 404 -> throw SmartHomeException(
                            "Home Assistant respondeu 404 (entidade ou serviço inexistente).",
                            SmartHomeErrorKind.NOT_FOUND,
                        )
                        else -> throw SmartHomeException(
                            "Home Assistant respondeu HTTP ${response.code}.",
                            SmartHomeErrorKind.HTTP_ERROR,
                        )
                    }
                }
            } catch (e: SocketTimeoutException) {
                throw SmartHomeException(
                    "Home Assistant não respondeu a tempo (${config.timeoutMs} ms). " +
                        "Está ligado e no mesmo alcance de rede?",
                    SmartHomeErrorKind.TIMEOUT, e,
                )
            } catch (e: IOException) {
                throw SmartHomeException(
                    "Não foi possível ligar ao Home Assistant em $baseUrl: " +
                        (e.message ?: e.javaClass.simpleName),
                    SmartHomeErrorKind.UNREACHABLE, e,
                )
            }
        }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultHttp(timeoutMs: Long): OkHttpClient {
            val bounded = timeoutMs.coerceIn(1_000, 60_000)
            return OkHttpClient.Builder()
                .connectTimeout(bounded, TimeUnit.MILLISECONDS)
                .readTimeout(bounded, TimeUnit.MILLISECONDS)
                .writeTimeout(bounded, TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
