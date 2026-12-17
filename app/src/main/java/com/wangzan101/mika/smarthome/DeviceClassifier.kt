package com.wangzan101.mika.smarthome

/**
 * Classificação pura (sem Android): tipo + capacidades a partir do que a
 * descoberta sabe — tipo de serviço mDNS, registos TXT, UUIDs BLE e, em
 * último recurso, palavras óbvias no nome.
 *
 * Conservador por desenho: sem sinal claro fica UNKNOWN com STATE, em vez de
 * inventar uma luz/tomada que depois o routing tentaria comandar. Providers
 * (Home Assistant/MQTT/HTTP) classificam com dados reais e ganham a isto na
 * deduplicação (tipo conhecido ganha a UNKNOWN).
 */
object DeviceClassifier {

    data class Classification(
        val type: SmartDeviceType,
        val capabilities: Set<SmartCapability>,
    )

    private val UNKNOWN = Classification(SmartDeviceType.UNKNOWN, setOf(SmartCapability.STATE))

    /** Serviços mDNS que a descoberta procura (ver MdnsDiscovery). */
    val MDNS_SERVICE_TYPES: List<String> = listOf(
        "_http._tcp",
        "_hap._tcp", // HomeKit Accessory Protocol
        "_googlecast._tcp",
        "_spotify-connect._tcp",
        "_ipp._tcp",
        "_printer._tcp",
        "_airplay._tcp",
        "_matter._tcp",
        "_ssh._tcp",
        "_smb._tcp",
    )

    fun classifyMdns(
        serviceType: String?,
        serviceName: String?,
        txtRecords: Map<String, String> = emptyMap(),
    ): Classification {
        val svc = serviceType?.trim()?.lowercase().orEmpty()
        val txt = txtRecords.mapKeys { it.key.lowercase() }

        // TXT manda quando diz o que é (HomeKit "ci" = categoria, Matter, Cast "md" = modelo).
        classifyFromTxt(svc, txt)?.let { return it }

        return when (svc) {
            "_googlecast._tcp" -> {
                // Chromecast: TV; Google Home/Nest: coluna. O TXT "md" costuma dizer.
                val model = (txt["md"] ?: "").lowercase()
                if (model.contains("chromecast") || model.contains("tv")) {
                    Classification(SmartDeviceType.TV, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
                } else {
                    Classification(SmartDeviceType.SPEAKER, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
                }
            }
            "_spotify-connect._tcp" ->
                Classification(SmartDeviceType.SPEAKER, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
            "_airplay._tcp" -> {
                val model = (txt["model"] ?: "").lowercase()
                if (model.contains("appletv") || model.contains("tv")) {
                    Classification(SmartDeviceType.TV, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
                } else {
                    Classification(SmartDeviceType.SPEAKER, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
                }
            }
            "_ipp._tcp", "_printer._tcp", "_ipps._tcp" ->
                Classification(SmartDeviceType.PRINTER, setOf(SmartCapability.STATE))
            "_ssh._tcp", "_smb._tcp", "_afpovertcp._tcp", "_rdp._tcp", "_vnc._tcp" ->
                Classification(
                    SmartDeviceType.COMPUTER,
                    setOf(SmartCapability.STATE, SmartCapability.WAKE),
                )
            "_hap._tcp", "_matter._tcp", "_http._tcp" ->
                // Sem TXT conclusivo, o nome pode dar pista; senão UNKNOWN honesto.
                classifyFromName(serviceName) ?: UNKNOWN
            else -> classifyFromName(serviceName) ?: UNKNOWN
        }
    }

    private fun classifyFromTxt(serviceType: String, txt: Map<String, String>): Classification? {
        // HomeKit: "ci" = categoria do acessório (HAP spec).
        if (serviceType == "_hap._tcp") {
            when (txt["ci"]?.toIntOrNull()) {
                5 -> return Classification( // Lighting
                    SmartDeviceType.LIGHT,
                    setOf(SmartCapability.POWER, SmartCapability.BRIGHTNESS, SmartCapability.STATE),
                )
                7 -> return Classification( // Outlet
                    SmartDeviceType.OUTLET,
                    setOf(SmartCapability.POWER, SmartCapability.STATE),
                )
                9 -> return Classification( // Thermostat
                    SmartDeviceType.THERMOSTAT,
                    setOf(SmartCapability.TEMPERATURE, SmartCapability.STATE),
                )
                6 -> return Classification( // Door Lock
                    SmartDeviceType.LOCK,
                    setOf(SmartCapability.LOCK, SmartCapability.STATE),
                )
                17 -> return Classification( // IP Camera
                    SmartDeviceType.CAMERA,
                    setOf(SmartCapability.STATE),
                )
                10, 11, 13, 14 -> return Classification( // Sensor / Security / Window / Window Covering
                    SmartDeviceType.SENSOR,
                    setOf(SmartCapability.STATE),
                )
                2, 3, 4 -> return Classification( // Bridge / Fan / Garage Door Opener
                    SmartDeviceType.UNKNOWN,
                    setOf(SmartCapability.STATE),
                )
            }
        }
        // Alguns firmwares (Shelly/Tasmota/ESPHome) anunciam modelo/tipo no TXT do _http.
        val hint = listOfNotNull(txt["type"], txt["model"], txt["md"], txt["device"], txt["app"])
            .joinToString(" ").lowercase()
        if (hint.isNotEmpty()) classifyFromName(hint)?.let { return it }
        return null
    }

    /**
     * UUIDs BLE anunciados (16-bit expandidos ou curtos). Só serviços padrão
     * GATT com significado claro; o resto fica UNKNOWN (a maioria dos
     * aparelhos BLE anuncia UUIDs proprietários — não adivinhar).
     */
    fun classifyBle(serviceUuids: List<String>, deviceName: String?): Classification {
        val short = serviceUuids.map { shortUuid(it) }.toSet()
        return when {
            // 0x1809 Health Thermometer, 0x181A Environmental Sensing, 0x180D Heart Rate
            "1809" in short || "181a" in short || "180d" in short ->
                Classification(SmartDeviceType.SENSOR, setOf(SmartCapability.STATE))
            // 0x110B Audio Sink / 0x110E A/V Remote Control (clássico, raro em anúncio LE)
            "110b" in short || "110e" in short ->
                Classification(SmartDeviceType.SPEAKER, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
            else -> classifyFromName(deviceName) ?: UNKNOWN
        }
    }

    /** "0000180d-0000-1000-8000-00805f9b34fb" -> "180d"; "180D" -> "180d". */
    fun shortUuid(uuid: String): String {
        val u = uuid.trim().lowercase()
        val m = Regex("^0000([0-9a-f]{4})-0000-1000-8000-00805f9b34fb$").matchEntire(u)
        return m?.groupValues?.get(1) ?: u
    }

    /**
     * Pistas óbvias no nome/modelo (PT+EN). Só palavras inteiras/conhecidas;
     * na dúvida devolve null para ficar UNKNOWN.
     */
    fun classifyFromName(rawName: String?): Classification? {
        val name = rawName?.lowercase()?.trim().orEmpty()
        if (name.isEmpty()) return null
        fun has(vararg words: String) = words.any { name.contains(it) }
        return when {
            has("impressora", "printer", "laserjet", "deskjet", "ecotank") ->
                Classification(SmartDeviceType.PRINTER, setOf(SmartCapability.STATE))
            has("fechadura", "door lock", "smart lock", "deadbolt") ->
                Classification(SmartDeviceType.LOCK, setOf(SmartCapability.LOCK, SmartCapability.STATE))
            has("termostato", "thermostat") ->
                Classification(SmartDeviceType.THERMOSTAT, setOf(SmartCapability.TEMPERATURE, SmartCapability.STATE))
            has("câmara", "camara", "camera", "webcam", "ipcam") ->
                Classification(SmartDeviceType.CAMERA, setOf(SmartCapability.STATE))
            has("tomada", "plug", "outlet", "socket", "shelly plug") ->
                Classification(SmartDeviceType.OUTLET, setOf(SmartCapability.POWER, SmartCapability.STATE))
            has("lâmpada", "lampada", "bulb", "hue", "yeelight", "wiz light") ->
                Classification(
                    SmartDeviceType.LIGHT,
                    setOf(SmartCapability.POWER, SmartCapability.BRIGHTNESS, SmartCapability.COLOR, SmartCapability.STATE),
                )
            has("chromecast", "apple tv", "android tv", "smart tv", "fire tv") ->
                Classification(SmartDeviceType.TV, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
            has("google home", "nest mini", "nest audio", "echo", "homepod", "coluna", "speaker") ->
                Classification(SmartDeviceType.SPEAKER, setOf(SmartCapability.MEDIA, SmartCapability.STATE))
            has("sensor", "termómetro", "termometro", "thermometer", "hygrometer") ->
                Classification(SmartDeviceType.SENSOR, setOf(SmartCapability.STATE))
            else -> null
        }
    }

    /** Capacidades por omissão para um tipo escolhido à mão (registo manual). */
    fun defaultCapabilities(type: SmartDeviceType, hasMac: Boolean): Set<SmartCapability> {
        val base = when (type) {
            SmartDeviceType.LIGHT -> setOf(
                SmartCapability.POWER, SmartCapability.BRIGHTNESS,
                SmartCapability.COLOR, SmartCapability.STATE,
            )
            SmartDeviceType.OUTLET -> setOf(SmartCapability.POWER, SmartCapability.STATE)
            SmartDeviceType.THERMOSTAT -> setOf(
                SmartCapability.POWER, SmartCapability.TEMPERATURE, SmartCapability.STATE,
            )
            SmartDeviceType.LOCK -> setOf(SmartCapability.LOCK, SmartCapability.STATE)
            SmartDeviceType.CAMERA, SmartDeviceType.PRINTER, SmartDeviceType.SENSOR ->
                setOf(SmartCapability.STATE)
            SmartDeviceType.SPEAKER, SmartDeviceType.TV ->
                setOf(SmartCapability.POWER, SmartCapability.MEDIA, SmartCapability.STATE)
            SmartDeviceType.COMPUTER -> setOf(SmartCapability.STATE)
            SmartDeviceType.UNKNOWN -> setOf(SmartCapability.STATE)
        }
        return if (hasMac) base + SmartCapability.WAKE else base
    }
}
