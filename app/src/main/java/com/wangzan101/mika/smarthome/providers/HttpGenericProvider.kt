package com.wangzan101.mika.smarthome.providers

import com.wangzan101.mika.remote.RemoteAddressKind
import com.wangzan101.mika.remote.classifyRemoteAddress
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Dispositivos DIY por HTTP genérico: URLs configuráveis por acção
 * (ligar/desligar/estado/brilho/trancar), método/headers/body com templates.
 * Cobre Tasmota, Shelly e ESPHome (presets em [HttpPresets]) e qualquer
 * tomada/luz caseira com um endpoint HTTP — sem contas cloud.
 *
 * Placeholders nos templates: {value} e {percent} (brilho 0..100).
 * Headers de autenticação (ex.: Authorization) devem vir de
 * [SmartHomeSecretStore] ao construir a configuração — nunca escritos no
 * código nem em logs. HTTP em claro só faz sentido na rede local; URLs
 * http para endereços públicos geram aviso em [securityWarnings].
 */

data class HttpRequestTemplate(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    /** Body template (placeholders {value}/{percent}); null = sem body. */
    val body: String? = null,
    val contentType: String? = null,
)

/** Como interpretar a resposta do endpoint de estado. */
data class HttpStatusRule(
    /** Chave JSON de topo (ex.: "POWER" Tasmota, "ison" Shelly Gen1, "output" Gen2). */
    val jsonKey: String? = null,
    /** Valor dessa chave quando ligado (ex.: "ON", "true"). Comparação sem maiúsculas. */
    val jsonOnValue: String? = null,
    /** Alternativa sem JSON: substring presente quando ligado. */
    val onContains: String? = null,
    /** Substring presente quando desligado (verificada primeiro). */
    val offContains: String? = null,
)

data class HttpDeviceConfig(
    val id: String,
    val name: String,
    val kind: SmartHomeDeviceKind = SmartHomeDeviceKind.SWITCH,
    val on: HttpRequestTemplate? = null,
    val off: HttpRequestTemplate? = null,
    /** Endpoint de estado; a resposta é lida com [statusRule]. */
    val status: HttpRequestTemplate? = null,
    val statusRule: HttpStatusRule = HttpStatusRule(),
    /** Template de brilho com {value}/{percent} = 0..100. */
    val brightness: HttpRequestTemplate? = null,
    val lock: HttpRequestTemplate? = null,
    val unlock: HttpRequestTemplate? = null,
    /** Headers aplicados a todos os pedidos (ex.: Authorization vindo do cofre). */
    val headers: Map<String, String> = emptyMap(),
)

/** Templates e parsing de estado puros (testável sem rede). */
object HttpTemplates {

    fun render(template: String, percent: Int? = null): String {
        var result = template
        if (percent != null) {
            result = result.replace("{value}", percent.toString())
                .replace("{percent}", percent.toString())
        }
        return result
    }

    fun render(template: HttpRequestTemplate, percent: Int? = null): HttpRequestTemplate =
        template.copy(
            url = render(template.url, percent),
            headers = template.headers.mapValues { render(it.value, percent) },
            body = template.body?.let { render(it, percent) },
        )

    /** True/false/null (desconhecido) a partir do corpo da resposta de estado. */
    fun parseOnOff(body: String, rule: HttpStatusRule): Boolean? {
        if (rule.jsonKey != null) {
            val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return null
            val value = (obj[rule.jsonKey] as? JsonPrimitive)?.contentOrNull ?: return null
            val onValue = rule.jsonOnValue ?: "ON"
            return value.equals(onValue, ignoreCase = true)
        }
        // Desligado primeiro: "OFF" contém letras de "ON" em alguns formatos.
        if (rule.offContains != null && body.contains(rule.offContains, ignoreCase = true)) {
            return false
        }
        if (rule.onContains != null && body.contains(rule.onContains, ignoreCase = true)) {
            return true
        }
        return null
    }

    /** Erro legível ou null. Só http/https com host. */
    fun validateUrl(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull()
            ?: return "URL inválida: $url"
        if (uri.host.isNullOrBlank()) return "URL sem host: $url"
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> null
            else -> "URL tem de começar por http:// ou https://: $url"
        }
    }

    fun isPublicHttp(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        return uri.scheme?.lowercase() == "http" &&
            classifyRemoteAddress(host) == RemoteAddressKind.PUBLIC
    }
}

/**
 * Presets configuráveis (sem credenciais): o utilizador só troca o host.
 * Devolvem [HttpDeviceConfig] normal — pode editar qualquer URL depois.
 */
object HttpPresets {

    private fun hostOnly(host: String): String {
        val clean = host.trim().trimEnd('/')
        require(clean.isNotBlank() && !clean.contains("://") && !clean.contains('/')) {
            "Host inválido (só host[:porta], sem esquema): $host"
        }
        return clean
    }

    /**
     * Tasmota (web server local, sem password por omissão; se tiver password,
     * acrescentar &user=admin&password=… via headers/URL editada — guardar no cofre).
     * [relay] 1..n para multi-relé (Power1, Power2…); 0 = Power único.
     * Brilho via Dimmer (luzes Tasmota).
     */
    fun tasmota(
        id: String,
        name: String,
        host: String,
        relay: Int = 0,
        kind: SmartHomeDeviceKind = SmartHomeDeviceKind.SWITCH,
    ): HttpDeviceConfig {
        val h = hostOnly(host)
        val power = if (relay <= 0) "Power" else "Power$relay"
        return HttpDeviceConfig(
            id = id,
            name = name,
            kind = kind,
            on = HttpRequestTemplate("http://$h/cm?cmnd=$power%20On"),
            off = HttpRequestTemplate("http://$h/cm?cmnd=$power%20Off"),
            status = HttpRequestTemplate("http://$h/cm?cmnd=$power"),
            statusRule = HttpStatusRule(jsonKey = power.uppercase(), jsonOnValue = "ON"),
            brightness = HttpRequestTemplate("http://$h/cm?cmnd=Dimmer%20{value}"),
        )
    }

    /** Shelly Gen1 (relay ou light). Estado: {"ison":true,…}. */
    fun shellyGen1(
        id: String,
        name: String,
        host: String,
        channel: Int = 0,
        kind: SmartHomeDeviceKind = SmartHomeDeviceKind.SWITCH,
    ): HttpDeviceConfig {
        val h = hostOnly(host)
        val endpoint = if (kind == SmartHomeDeviceKind.LIGHT) "light" else "relay"
        return HttpDeviceConfig(
            id = id,
            name = name,
            kind = kind,
            on = HttpRequestTemplate("http://$h/$endpoint/$channel?turn=on"),
            off = HttpRequestTemplate("http://$h/$endpoint/$channel?turn=off"),
            status = HttpRequestTemplate("http://$h/$endpoint/$channel"),
            statusRule = HttpStatusRule(jsonKey = "ison", jsonOnValue = "true"),
            brightness = if (kind == SmartHomeDeviceKind.LIGHT) {
                HttpRequestTemplate("http://$h/light/$channel?turn=on&brightness={value}")
            } else null,
        )
    }

    /** Shelly Gen2+ (RPC local). Estado: {"output":true,…}. */
    fun shellyGen2(
        id: String,
        name: String,
        host: String,
        channel: Int = 0,
        kind: SmartHomeDeviceKind = SmartHomeDeviceKind.SWITCH,
    ): HttpDeviceConfig {
        val h = hostOnly(host)
        return HttpDeviceConfig(
            id = id,
            name = name,
            kind = kind,
            on = HttpRequestTemplate("http://$h/rpc/Switch.Set?id=$channel&on=true"),
            off = HttpRequestTemplate("http://$h/rpc/Switch.Set?id=$channel&on=false"),
            status = HttpRequestTemplate("http://$h/rpc/Switch.GetStatus?id=$channel"),
            statusRule = HttpStatusRule(jsonKey = "output", jsonOnValue = "true"),
        )
    }

    /**
     * ESPHome com web_server: POST /switch/<object_id>/turn_on|turn_off.
     * O estado vem de GET /switch/<object_id> (JSON com "state":"ON"/"OFF"
     * nas versões recentes; se a sua não devolver, ajuste a regra).
     */
    fun espHomeSwitch(
        id: String,
        name: String,
        host: String,
        objectId: String,
    ): HttpDeviceConfig {
        val h = hostOnly(host)
        require(objectId.isNotBlank() && !objectId.contains('/')) { "object_id ESPHome inválido." }
        return HttpDeviceConfig(
            id = id,
            name = name,
            kind = SmartHomeDeviceKind.SWITCH,
            on = HttpRequestTemplate("http://$h/switch/$objectId/turn_on", method = "POST"),
            off = HttpRequestTemplate("http://$h/switch/$objectId/turn_off", method = "POST"),
            status = HttpRequestTemplate("http://$h/switch/$objectId"),
            statusRule = HttpStatusRule(jsonKey = "state", jsonOnValue = "ON"),
        )
    }
}

class HttpGenericProvider(
    override val providerId: String = "http-local",
    override val displayName: String = "HTTP local",
    devices: List<HttpDeviceConfig>,
    private val timeoutMs: Long = 10_000,
    private val http: OkHttpClient = defaultHttp(timeoutMs),
) : BaseSmartHomeProvider() {

    private val configs: Map<String, HttpDeviceConfig> = devices.associateBy { it.id }

    override val kind: SmartProviderKind get() = SmartProviderKind.HTTP_GENERIC

    init {
        require(devices.map { it.id }.distinct().size == devices.size) {
            "Ids de dispositivos HTTP repetidos."
        }
        devices.forEach { device ->
            listOfNotNull(
                device.on, device.off, device.status,
                device.brightness, device.lock, device.unlock,
            ).forEach { template ->
                HttpTemplates.validateUrl(template.url)?.let {
                    throw IllegalArgumentException("${device.id}: $it")
                }
                require(template.method.uppercase() in setOf("GET", "POST", "PUT", "PATCH")) {
                    "${device.id}: método HTTP não suportado: ${template.method}"
                }
            }
        }
    }

    override fun securityWarnings(): List<String> {
        val warnings = mutableListOf<String>()
        configs.values.forEach { device ->
            val templates = listOfNotNull(
                device.on, device.off, device.status,
                device.brightness, device.lock, device.unlock,
            )
            if (templates.any { HttpTemplates.isPublicHttp(it.url) }) {
                warnings += "${device.name}: URL HTTP para endereço público — comandos " +
                    "e credenciais em claro pela internet. Prefira rede local/tailnet ou HTTPS."
            }
            val hasAuthHeader = (device.headers.keys + templates.flatMap { it.headers.keys })
                .any { it.equals("Authorization", ignoreCase = true) }
            if (hasAuthHeader && templates.any { it.url.startsWith("http://") }) {
                warnings += "${device.name}: header Authorization sobre HTTP em claro " +
                    "(aceitável só dentro da rede local)."
            }
        }
        return warnings
    }

    override suspend fun listDevices(): List<SmartHomeDevice> =
        configs.values.map { it.toDevice() }

    override suspend fun readState(deviceId: String): SmartHomeState {
        val config = configs[deviceId] ?: throw SmartHomeException(
            "Dispositivo HTTP desconhecido: $deviceId", SmartHomeErrorKind.NOT_FOUND,
        )
        val status = config.status ?: return SmartHomeState(
            deviceId = deviceId,
            raw = "sem endpoint de estado configurado",
        )
        val body = request(config, status)
        return SmartHomeState(
            deviceId = deviceId,
            on = HttpTemplates.parseOnOff(body, config.statusRule),
            locked = when {
                config.kind == SmartHomeDeviceKind.LOCK ->
                    HttpTemplates.parseOnOff(body, config.statusRule)
                else -> null
            },
            raw = body.take(256),
        )
    }

    override suspend fun execute(
        deviceId: String,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
    ): SmartHomeOutcome {
        val config = configs[deviceId] ?: return unknownDevice(deviceId)
        confirmationGate(config.toDevice(), action, confirmation)?.let { return it }

        val template: HttpRequestTemplate? = when (action) {
            SmartHomeAction.TurnOn -> config.on
            SmartHomeAction.TurnOff -> config.off
            SmartHomeAction.Toggle -> {
                val current = try {
                    readState(deviceId).on
                } catch (e: SmartHomeException) {
                    return SmartHomeOutcome.Failed(
                        "Não deu para ler o estado antes de alternar: ${e.message}", e.kind,
                    )
                }
                when (current) {
                    true -> config.off
                    false -> config.on
                    null -> return SmartHomeOutcome.Invalid(
                        "Estado actual de ${config.name} desconhecido; alternar às cegas " +
                            "não é seguro. Use ligar/desligar explícito.",
                    )
                }
            }
            is SmartHomeAction.SetBrightness ->
                config.brightness?.let { HttpTemplates.render(it, action.percent) }
            SmartHomeAction.Lock -> config.lock
            SmartHomeAction.Unlock -> config.unlock
            else -> null
        }
        if (template == null) {
            return SmartHomeOutcome.Unsupported(
                "Acção ${action.describe(config.name)} sem URL configurada neste dispositivo HTTP.",
            )
        }
        return try {
            request(config, template)
            val state = if (config.status != null) {
                runCatching { readState(deviceId) }.getOrNull()
            } else null
            SmartHomeOutcome.Completed(state = state)
        } catch (e: SmartHomeException) {
            SmartHomeOutcome.Failed(e.message ?: "Falha HTTP.", e.kind)
        }
    }

    private suspend fun request(config: HttpDeviceConfig, template: HttpRequestTemplate): String =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(template.url)
            (config.headers + template.headers).forEach { (name, value) ->
                builder.header(name, value)
            }
            val method = template.method.uppercase()
            val body = template.body?.toRequestBody(
                (template.contentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull(),
            )
            when (method) {
                "GET" -> builder.get()
                // OkHttp exige body em POST/PUT/PATCH; vazio quando não há template.
                else -> builder.method(method, body ?: "".toRequestBody(null))
            }
            try {
                http.newCall(builder.build()).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful -> text
                        response.code == 401 || response.code == 403 -> throw SmartHomeException(
                            "${config.name} recusou as credenciais (HTTP ${response.code}).",
                            SmartHomeErrorKind.AUTH_FAILED,
                        )
                        else -> throw SmartHomeException(
                            "${config.name} respondeu HTTP ${response.code}.",
                            SmartHomeErrorKind.HTTP_ERROR,
                        )
                    }
                }
            } catch (e: SocketTimeoutException) {
                throw SmartHomeException(
                    "${config.name} não respondeu a tempo (${timeoutMs} ms).",
                    SmartHomeErrorKind.TIMEOUT, e,
                )
            } catch (e: IOException) {
                throw SmartHomeException(
                    "Não foi possível ligar a ${config.name}: ${e.message ?: e.javaClass.simpleName}",
                    SmartHomeErrorKind.UNREACHABLE, e,
                )
            }
        }

    private fun HttpDeviceConfig.toDevice(): SmartHomeDevice {
        val caps = mutableSetOf<SmartHomeCapability>()
        if (on != null && off != null) caps += SmartHomeCapability.ON_OFF
        if (brightness != null) caps += SmartHomeCapability.BRIGHTNESS
        if (lock != null && unlock != null) caps += SmartHomeCapability.LOCK
        return SmartHomeDevice(
            id = id,
            providerId = providerId,
            name = name,
            kind = kind,
            capabilities = caps,
        )
    }

    companion object {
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
