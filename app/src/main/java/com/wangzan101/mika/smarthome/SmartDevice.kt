package com.wangzan101.mika.smarthome

/**
 * Modelo unificado de dispositivo próximo / casa inteligente.
 *
 * Uma só forma para tudo o que aparece por mDNS, Bluetooth LE, registo manual,
 * Home Assistant, MQTT ou HTTP — quem descobre preenche, quem controla
 * (providers) e quem decide a rota (routing) só lê este modelo.
 *
 * Regras:
 * - SEM segredos aqui. Tokens/passwords de providers vivem nos stores dos
 *   próprios providers (encriptados, padrão de `remote/`); aqui só vai a
 *   referência opaca [SmartDeviceAddress.providerRef] (entity_id, tópico…).
 * - [id] é estável entre descobertas (ver [stableSmartDeviceId]): o mesmo
 *   aparelho redescoberto amanhã tem o mesmo id, para favoritos/renomes e
 *   follow-ups não partirem.
 * - Estado conhecido é só o que foi realmente observado; campo null =
 *   desconhecido, nunca inventar (ex.: não assumir "desligado" por silêncio).
 */

enum class SmartDeviceType(val labelPt: String) {
    LIGHT("Luz"),
    OUTLET("Tomada"),
    THERMOSTAT("Termóstato"),
    LOCK("Fechadura"),
    CAMERA("Câmara"),
    SPEAKER("Coluna"),
    TV("TV"),
    COMPUTER("Computador"),
    PRINTER("Impressora"),
    SENSOR("Sensor"),
    UNKNOWN("Desconhecido"),
}

enum class SmartDeviceSource(val labelPt: String) {
    MDNS("Rede local (mDNS)"),
    BLE("Bluetooth LE"),
    MANUAL("Registo manual"),
    HOME_ASSISTANT("Home Assistant"),
    MQTT("MQTT"),
    HTTP("HTTP"),
}

enum class SmartCapability(val labelPt: String) {
    /** Ligar/desligar. */
    POWER("Ligar/desligar"),

    /** Brilho 0–100 %. */
    BRIGHTNESS("Brilho"),

    /** Cor (RGB e/ou temperatura de cor). */
    COLOR("Cor"),

    /** Temperatura alvo (termóstato / ar condicionado). */
    TEMPERATURE("Temperatura"),

    /** Trancar/destrancar. Destrancar exige sempre confirmação (ver interfaces). */
    LOCK("Trancar/destrancar"),

    /** Só leitura de estado (sensores, presença, bateria…). */
    STATE("Estado"),

    /** Reproduzir/pausar/volume (colunas, TV, Cast). */
    MEDIA("Media"),

    /** Wake-on-LAN (precisa de MAC; ver WakeOnLan). */
    WAKE("Acordar (Wake-on-LAN)"),
}

/** Estado conhecido. Null = desconhecido. [extra] guarda leituras específicas da fonte (texto já formatado). */
data class SmartDeviceState(
    val powerOn: Boolean? = null,
    val brightnessPercent: Int? = null,
    val colorTemperatureK: Int? = null,
    val temperatureC: Double? = null,
    val targetTemperatureC: Double? = null,
    val locked: Boolean? = null,
    val mediaPlaying: Boolean? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = powerOn == null && brightnessPercent == null && colorTemperatureK == null &&
            temperatureC == null && targetTemperatureC == null && locked == null &&
            mediaPlaying == null && extra.isEmpty()
}

/**
 * Onde o dispositivo está / como o provider o alcança. Todos os campos são
 * opcionais porque cada fonte sabe coisas diferentes (BLE sabe o endereço BT,
 * mDNS sabe host+porta+TXT, manual pode saber só o MAC para Wake-on-LAN).
 */
data class SmartDeviceAddress(
    /** IP ou hostname (LAN/.local/tailnet). Sem esquema nem caminho. */
    val host: String? = null,
    val port: Int? = null,

    /** MAC normalizado "AA:BB:CC:DD:EE:FF" (Wake-on-LAN / identidade). */
    val macAddress: String? = null,

    /** Endereço Bluetooth "AA:BB:CC:DD:EE:FF" (pode ser aleatório/rotativo em BLE — ver README). */
    val bluetoothAddress: String? = null,

    /** Tipo de serviço mDNS, ex.: "_googlecast._tcp". */
    val serviceType: String? = null,

    /** Nome da instância mDNS, ex.: "Sala de estar". */
    val serviceName: String? = null,

    /** Registos TXT do mDNS (chaves em minúsculas). Sem segredos — TXT é público na LAN. */
    val txtRecords: Map<String, String> = emptyMap(),

    /** URL base quando a fonte é HTTP (ex.: "http://192.168.1.50"). Sem credenciais embutidas. */
    val url: String? = null,

    /**
     * Referência opaca do provider: entity_id do Home Assistant
     * ("light.sala"), tópico base MQTT, id do aparelho na API HTTP…
     * Nunca um token.
     */
    val providerRef: String? = null,
)

data class SmartDevice(
    /** Estável entre descobertas — ver [stableSmartDeviceId]. */
    val id: String,

    /** Nome a mostrar. Se o utilizador renomeou, é o nome dele (ganha ao descoberto). */
    val name: String,

    val type: SmartDeviceType = SmartDeviceType.UNKNOWN,

    /** Fonte principal (a que o descobriu/registou primeiro ou a preferida). */
    val source: SmartDeviceSource,

    /** Todas as fontes que já viram este aparelho (deduplicação funde). */
    val sources: Set<SmartDeviceSource> = setOf(source),

    val address: SmartDeviceAddress = SmartDeviceAddress(),
    val capabilities: Set<SmartCapability> = emptySet(),
    val state: SmartDeviceState = SmartDeviceState(),

    /** Última vez visto (epoch ms). Null = nunca visto nesta sessão/registo manual sem contacto. */
    val lastSeenMs: Long? = null,

    /** RSSI BLE em dBm (negativo; mais perto de 0 = mais perto). Só BLE. */
    val rssi: Int? = null,

    /** UUIDs de serviços anunciados em BLE (16/32/128-bit, minúsculas). Só descoberta. */
    val bleServiceUuids: List<String> = emptyList(),

    /** Guardado pelo utilizador (persistente). Descobertos efémeros têm false. */
    val saved: Boolean = false,
    val favourite: Boolean = false,

    /** Nome original descoberto, quando [name] é renome do utilizador. */
    val discoveredName: String? = null,
) {
    val isWakeable: Boolean
        get() = SmartCapability.WAKE in capabilities && address.macAddress != null
}

/** Normaliza MAC em qualquer formato comum ("aa-bb-…", "aabb.ccdd.eeff", "AABBCCDDEEFF") ou null se inválido. */
fun normalizeMacAddress(raw: String?): String? {
    val hex = raw?.trim()?.replace(Regex("[^0-9A-Fa-f]"), "")?.uppercase() ?: return null
    if (hex.length != 12) return null
    return hex.chunked(2).joinToString(":")
}

private fun slug(raw: String): String =
    raw.trim().lowercase()
        .replace(Regex("[^a-z0-9._-]+"), "-")
        .trim('-', '.', '_')
        .ifEmpty { "sem-nome" }

/**
 * Id estável derivado da identidade mais forte disponível, por ordem:
 * MAC > endereço Bluetooth > providerRef (por fonte) > instância mDNS >
 * host:porta > nome. Quem regista manualmente sem MAC recebe um UUID do
 * store (persistido), porque não há identidade derivável.
 */
fun stableSmartDeviceId(
    source: SmartDeviceSource,
    address: SmartDeviceAddress,
    name: String,
): String {
    normalizeMacAddress(address.macAddress)?.let { return "mac:${it.lowercase()}" }
    normalizeMacAddress(address.bluetoothAddress)?.let { return "ble:${it.lowercase()}" }
    address.providerRef?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return "${source.name.lowercase()}:${slug(it)}"
    }
    val serviceType = address.serviceType?.trim()?.lowercase()
    val serviceName = address.serviceName?.trim()
    if (!serviceType.isNullOrEmpty() && !serviceName.isNullOrEmpty()) {
        return "mdns:$serviceType/${slug(serviceName)}"
    }
    address.host?.trim()?.takeIf { it.isNotEmpty() }?.let { host ->
        val portPart = address.port?.let { ":$it" } ?: ""
        return "host:${host.lowercase()}$portPart"
    }
    return "${source.name.lowercase()}:${slug(name)}"
}

/** Valida um registo manual. Devolve erros (vazio = válido). Não toca na rede. */
fun validateManualDevice(
    name: String,
    host: String?,
    port: Int?,
    macAddress: String?,
): List<String> {
    val errors = mutableListOf<String>()
    if (name.isBlank() || name.trim().length > 64) errors += "Nome obrigatório (máx. 64 caracteres)."
    val h = host?.trim().orEmpty()
    if (h.isNotEmpty()) {
        val hostOk = h.length <= 255 && !h.contains("://") && !h.contains('/') && !h.contains(' ') &&
            Regex("^[A-Za-z0-9._\\-:\\[\\]]+$").matches(h)
        if (!hostOk) errors += "Endereço inválido: use IP (ex. 192.168.1.50) ou hostname, sem esquema nem caminho."
    }
    if (port != null && port !in 1..65535) errors += "Porta inválida (1–65535)."
    if (!macAddress.isNullOrBlank() && normalizeMacAddress(macAddress) == null) {
        errors += "MAC inválido: use o formato AA:BB:CC:DD:EE:FF."
    }
    if (h.isEmpty() && macAddress.isNullOrBlank()) {
        errors += "Indique pelo menos um endereço (IP/hostname) ou um MAC (para Wake-on-LAN)."
    }
    return errors
}
