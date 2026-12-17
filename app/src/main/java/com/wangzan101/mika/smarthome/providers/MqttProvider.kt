package com.wangzan101.mika.smarthome.providers

import com.wangzan101.mika.remote.RemoteAddressKind
import com.wangzan101.mika.remote.classifyRemoteAddress
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Casa inteligente via MQTT (broker do utilizador: Mosquitto, o do Home
 * Assistant, zigbee2mqtt, Tasmota em modo MQTT…).
 *
 * Modelo v1, deliberadamente simples e honesto:
 * - dispositivos são CONFIGURADOS pelo utilizador (tópicos de comando/estado
 *   e payloads); não há descoberta automática MQTT na v1;
 * - cada operação abre uma ligação curta (CONNECT → PUBLISH/SUBSCRIBE →
 *   DISCONNECT). Sem sessão persistente nem subscrição permanente: ler
 *   estado subscreve o tópico de estado e espera a primeira mensagem —
 *   na prática exige estado *retained* no broker (Tasmota/zigbee2mqtt
 *   publicam assim por omissão; se não houver, a leitura falha com
 *   timeout e diz porquê, em vez de inventar estado);
 * - QoS 0/1 (QoS 1 espera PUBACK); TLS opcional com verificação de
 *   hostname e trust do sistema (CA própria: instalar a CA no Android;
 *   certificado auto-assinado sem CA instalada é recusado, sem bypass);
 * - credenciais vêm de [SmartHomeSecretStore] (Keystore AES-GCM);
 * - acções suportadas: ligar/desligar/alternar, brilho (tópico/template),
 *   trancar/destrancar (payloads próprios). Cor/temperatura/media via
 *   MQTT ficam fora da v1 → [SmartHomeOutcome.Unsupported] (o Home
 *   Assistant cobre esses casos).
 */

data class MqttBrokerConfig(
    /** Id da configuração/provider (ex.: "mqtt-casa"). */
    val id: String,
    val displayName: String = "MQTT",
    val host: String,
    val port: Int = 1883,
    val useTls: Boolean = false,
    val username: String? = null,
    /** Password desencriptada de [SmartHomeSecretStore]; null = sem auth. */
    val password: String? = null,
    val clientId: String = "mika-smarthome",
    val keepAliveSeconds: Int = 60,
    val timeoutMs: Long = 10_000,
) {
    fun warnings(): List<String> {
        val warnings = mutableListOf<String>()
        val kind = classifyRemoteAddress(host)
        if (!useTls && kind == RemoteAddressKind.PUBLIC) {
            warnings += "Broker MQTT público sem TLS ($host:$port): comandos e estado " +
                "viajam em claro pela internet. Use TLS (8883) ou rede local/tailnet."
        }
        if (!useTls && !password.isNullOrEmpty()) {
            warnings += "Password MQTT enviada sem TLS: quem estiver na rede pode lê-la. " +
                "Prefira TLS ou broker só na rede local."
        }
        return warnings
    }
}

data class MqttDeviceConfig(
    val id: String,
    val name: String,
    val kind: SmartHomeDeviceKind = SmartHomeDeviceKind.SWITCH,
    /** Tópico onde se publicam comandos (ex.: "cmnd/tomada/POWER", "zigbee2mqtt/lamp/set"). */
    val commandTopic: String,
    /** Tópico de estado (retained). Null = só comando, estado desconhecido. */
    val stateTopic: String? = null,
    /** Payload de ligar. Pode ser JSON (ex.: {"state":"ON"} para zigbee2mqtt). */
    val onPayload: String = "ON",
    val offPayload: String = "OFF",
    /** Payloads de fechadura; null = acção não suportada neste dispositivo. */
    val lockPayload: String? = null,
    val unlockPayload: String? = null,
    /** Tópico de brilho; null = usar [commandTopic] com o template. */
    val brightnessCommandTopic: String? = null,
    /** Template do payload de brilho; {value} = valor já escalado. */
    val brightnessPayloadTemplate: String = "{value}",
    /** Valor máximo de brilho do dispositivo (100 = percentagem; zigbee2mqtt = 254). */
    val brightnessMax: Int = 100,
    val qos: Int = 1,
    val retainCommand: Boolean = false,
)

/** Parsing/construção puros de payloads MQTT (testável sem rede). */
object MqttPayloads {

    /** Comando (tópico, payload) para uma acção, ou null se não suportada. */
    fun commandFor(config: MqttDeviceConfig, action: SmartHomeAction): Pair<String, String>? =
        when (action) {
            SmartHomeAction.TurnOn -> config.commandTopic to config.onPayload
            SmartHomeAction.TurnOff -> config.commandTopic to config.offPayload
            is SmartHomeAction.SetBrightness -> {
                val scaled = (action.percent * config.brightnessMax / 100.0)
                    .roundToInt().coerceIn(0, config.brightnessMax)
                (config.brightnessCommandTopic ?: config.commandTopic) to
                    config.brightnessPayloadTemplate.replace("{value}", scaled.toString())
            }
            SmartHomeAction.Lock -> config.lockPayload?.let { config.commandTopic to it }
            SmartHomeAction.Unlock -> config.unlockPayload?.let { config.commandTopic to it }
            // Toggle resolve-se no provider (precisa de ler o estado primeiro).
            else -> null
        }

    /**
     * Estado a partir de um payload: texto simples igual aos payloads
     * configurados (ON/OFF/LOCK…), ou JSON estilo zigbee2mqtt/Tasmota
     * ({"state":"ON","brightness":200,"color":{"r":..,"g":..,"b":..},
     * "color_temp":370} — color_temp em mireds, convertido para Kelvin).
     */
    fun parseState(config: MqttDeviceConfig, payload: String): SmartHomeState {
        val text = payload.trim()
        val base = SmartHomeState(deviceId = config.id, raw = text.take(256))
        if (text.startsWith("{")) {
            val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return base
            val stateWord = listOf("state", "POWER", "power")
                .firstNotNullOfOrNull { obj.str(it) }
            val brightness = obj["brightness"]?.let { (it as? JsonPrimitive)?.intOrNull }
            val colorObj = obj["color"] as? JsonObject
            val mireds = obj["color_temp"]?.let { (it as? JsonPrimitive)?.intOrNull }
            return base.copy(
                on = stateWord?.let { matchesOnOff(config, it) },
                brightnessPercent = brightness?.let {
                    (it * 100.0 / config.brightnessMax).roundToInt().coerceIn(0, 100)
                },
                color = colorObj?.let {
                    val r = it.int("r"); val g = it.int("g"); val b = it.int("b")
                    if (r != null && g != null && b != null &&
                        r in 0..255 && g in 0..255 && b in 0..255
                    ) RgbColor(r, g, b) else null
                },
                colorTemperatureKelvin = mireds?.takeIf { it > 0 }?.let { 1_000_000 / it },
                locked = stateWord?.let { matchesLock(config, it) },
            )
        }
        return base.copy(
            on = matchesOnOff(config, text),
            locked = matchesLock(config, text),
        )
    }

    private fun matchesOnOff(config: MqttDeviceConfig, word: String): Boolean? = when {
        word.equals(config.onPayload.trim(), ignoreCase = true) -> true
        word.equals(config.offPayload.trim(), ignoreCase = true) -> false
        word.equals("ON", ignoreCase = true) -> true
        word.equals("OFF", ignoreCase = true) -> false
        else -> null
    }

    private fun matchesLock(config: MqttDeviceConfig, word: String): Boolean? = when {
        config.lockPayload != null && word.equals(config.lockPayload.trim(), ignoreCase = true) -> true
        config.unlockPayload != null && word.equals(config.unlockPayload.trim(), ignoreCase = true) -> false
        word.equals("LOCKED", ignoreCase = true) -> true
        word.equals("UNLOCKED", ignoreCase = true) -> false
        else -> null
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
            ?: (this[key] as? JsonPrimitive)?.doubleOrNull?.roundToInt()
}

/**
 * Cliente MQTT de ligação curta. Uma instância = uma ligação; fechar sempre.
 * Blocking IO — chamar em Dispatchers.IO.
 */
internal class MqttConnection(private val broker: MqttBrokerConfig) : java.io.Closeable {
    private var socket: Socket? = null
    private var nextPacketId = 1

    private val timeoutMs: Int get() = broker.timeoutMs.coerceIn(1_000, 60_000).toInt()

    fun connect() {
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(broker.host, broker.port), timeoutMs)
            plain.soTimeout = timeoutMs
            val connected: Socket = if (broker.useTls) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val tls = factory.createSocket(plain, broker.host, broker.port, true) as SSLSocket
                tls.sslParameters = SSLParameters().apply {
                    endpointIdentificationAlgorithm = "HTTPS" // verificar hostname
                }
                tls.soTimeout = timeoutMs
                tls.startHandshake()
                tls
            } else plain
            socket = connected
            send(
                MqttWire.encodeConnect(
                    clientId = broker.clientId,
                    username = broker.username,
                    password = broker.password,
                    keepAliveSeconds = broker.keepAliveSeconds,
                ),
            )
            when (val packet = awaitPacket(deadline()) { it is MqttPacket.ConnAck }) {
                is MqttPacket.ConnAck -> if (packet.returnCode != 0) {
                    throw SmartHomeException(
                        MqttWire.connAckError(packet.returnCode),
                        if (packet.returnCode == 4 || packet.returnCode == 5) {
                            SmartHomeErrorKind.AUTH_FAILED
                        } else SmartHomeErrorKind.PROTOCOL,
                    )
                }
                else -> throw SmartHomeException(
                    "Broker respondeu algo inesperado ao CONNECT.",
                    SmartHomeErrorKind.PROTOCOL,
                )
            }
        } catch (e: SmartHomeException) {
            closeQuietly()
            throw e
        } catch (e: SocketTimeoutException) {
            closeQuietly()
            throw SmartHomeException(
                "Broker MQTT ${broker.host}:${broker.port} não respondeu a tempo.",
                SmartHomeErrorKind.TIMEOUT, e,
            )
        } catch (e: IOException) {
            closeQuietly()
            throw SmartHomeException(
                "Não foi possível ligar ao broker MQTT ${broker.host}:${broker.port}: " +
                    (e.message ?: e.javaClass.simpleName),
                SmartHomeErrorKind.UNREACHABLE, e,
            )
        }
    }

    /** Publica; QoS 1 espera o PUBACK correspondente. */
    fun publish(topic: String, payload: String, qos: Int, retain: Boolean) {
        val packetId = if (qos > 0) allocatePacketId() else null
        send(MqttWire.encodePublish(topic, payload.toByteArray(Charsets.UTF_8), qos, packetId, retain))
        if (qos == 1 && packetId != null) {
            awaitPacket(deadline()) { it is MqttPacket.PubAck && it.packetId == packetId }
                ?: throw SmartHomeException(
                    "Broker não confirmou a publicação (PUBACK) em $topic.",
                    SmartHomeErrorKind.TIMEOUT,
                )
        }
    }

    /** Subscreve e espera a primeira mensagem do tópico (idealmente retained). */
    fun subscribeAndAwait(topic: String, qos: Int): String? {
        val packetId = allocatePacketId()
        send(MqttWire.encodeSubscribe(packetId, listOf(topic to qos)))
        val subAck = awaitPacket(deadline()) { it is MqttPacket.SubAck && it.packetId == packetId }
            as? MqttPacket.SubAck
            ?: throw SmartHomeException(
                "Broker não confirmou a subscrição de $topic (SUBACK).",
                SmartHomeErrorKind.TIMEOUT,
            )
        if (subAck.grantedQos.any { it == 0x80 }) {
            throw SmartHomeException(
                "Broker recusou a subscrição de $topic (sem permissão?).",
                SmartHomeErrorKind.AUTH_FAILED,
            )
        }
        val publish = awaitPacket(deadline()) {
            it is MqttPacket.Publish && it.topic == topic
        } as? MqttPacket.Publish
        return publish?.payload?.toString(Charsets.UTF_8)
    }

    override fun close() {
        runCatching { send(MqttWire.encodeDisconnect()) }
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun deadline(): Long = System.currentTimeMillis() + timeoutMs

    private fun allocatePacketId(): Int {
        val id = nextPacketId
        nextPacketId = if (nextPacketId >= 65_535) 1 else nextPacketId + 1
        return id
    }

    private fun send(bytes: ByteArray) {
        val out = socket?.getOutputStream()
            ?: throw SmartHomeException("Ligação MQTT não aberta.", SmartHomeErrorKind.PROTOCOL)
        out.write(bytes)
        out.flush()
    }

    /**
     * Espera um pacote que satisfaça [match] até [deadlineMs]; confirma
     * PUBLISH QoS1 recebidos entretanto e faz PINGREQ se a espera passar
     * metade do keep-alive. Null = prazo esgotado.
     */
    private fun awaitPacket(deadlineMs: Long, match: (MqttPacket) -> Boolean): MqttPacket? {
        val input = socket?.getInputStream()
            ?: throw SmartHomeException("Ligação MQTT não aberta.", SmartHomeErrorKind.PROTOCOL)
        var lastSentMs = System.currentTimeMillis()
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) return null
            socket?.soTimeout = remaining.coerceIn(100, timeoutMs.toLong()).toInt()
            val packet = try {
                MqttWire.readPacket(input)
            } catch (e: SocketTimeoutException) {
                if (System.currentTimeMillis() >= deadlineMs) return null
                continue
            } catch (e: IOException) {
                throw SmartHomeException(
                    "Ligação MQTT caiu a meio: ${e.message ?: e.javaClass.simpleName}",
                    SmartHomeErrorKind.UNREACHABLE, e,
                )
            }
            if (packet is MqttPacket.Publish && packet.qos == 1 && packet.packetId != null) {
                runCatching { send(MqttWire.encodePubAck(packet.packetId)) }
                lastSentMs = System.currentTimeMillis()
            }
            if (match(packet)) return packet
            val idleMs = System.currentTimeMillis() - lastSentMs
            if (broker.keepAliveSeconds > 0 && idleMs > broker.keepAliveSeconds * 500L) {
                runCatching { send(MqttWire.encodePingReq()) }
                lastSentMs = System.currentTimeMillis()
            }
        }
    }
}

class MqttProvider(
    private val broker: MqttBrokerConfig,
    devices: List<MqttDeviceConfig>,
) : BaseSmartHomeProvider() {

    private val configs: Map<String, MqttDeviceConfig> = devices.associateBy { it.id }

    override val providerId: String get() = broker.id
    override val displayName: String get() = broker.displayName
    override val kind: SmartProviderKind get() = SmartProviderKind.MQTT

    init {
        require(broker.host.isNotBlank()) { "Host do broker MQTT em falta." }
        require(broker.port in 1..65_535) { "Porta MQTT inválida: ${broker.port}" }
        require(devices.map { it.id }.distinct().size == devices.size) {
            "Ids de dispositivos MQTT repetidos."
        }
        devices.forEach { device ->
            MqttWire.validatePublishTopic(device.commandTopic)
            require(device.qos in 0..1) { "QoS MQTT suportado: 0 ou 1 (${device.id})." }
            require(device.brightnessMax > 0) { "brightnessMax tem de ser positivo (${device.id})." }
        }
    }

    override fun securityWarnings(): List<String> = broker.warnings()

    override suspend fun listDevices(): List<SmartHomeDevice> =
        configs.values.map { it.toDevice() }

    override suspend fun readState(deviceId: String): SmartHomeState {
        val config = configs[deviceId] ?: throw SmartHomeException(
            "Dispositivo MQTT desconhecido: $deviceId", SmartHomeErrorKind.NOT_FOUND,
        )
        val stateTopic = config.stateTopic ?: return SmartHomeState(
            deviceId = deviceId,
            raw = "sem tópico de estado configurado",
        )
        val payload = withContext(Dispatchers.IO) {
            MqttConnection(broker).use { connection ->
                connection.connect()
                connection.subscribeAndAwait(stateTopic, config.qos)
            }
        } ?: throw SmartHomeException(
            "Sem mensagem de estado em $stateTopic dentro do prazo. " +
                "O dispositivo publica estado retained? Sem isso, a leitura MQTT v1 não consegue confirmar.",
            SmartHomeErrorKind.TIMEOUT,
        )
        return MqttPayloads.parseState(config, payload)
    }

    override suspend fun execute(
        deviceId: String,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
    ): SmartHomeOutcome {
        val config = configs[deviceId] ?: return unknownDevice(deviceId)
        confirmationGate(config.toDevice(), action, confirmation)?.let { return it }

        val effectiveAction = if (action == SmartHomeAction.Toggle) {
            val current = try {
                readState(deviceId).on
            } catch (e: SmartHomeException) {
                return SmartHomeOutcome.Failed(
                    "Não deu para ler o estado antes de alternar: ${e.message}", e.kind,
                )
            }
            when (current) {
                true -> SmartHomeAction.TurnOff
                false -> SmartHomeAction.TurnOn
                null -> return SmartHomeOutcome.Invalid(
                    "Estado actual de ${config.name} desconhecido; alternar às cegas não é seguro. " +
                        "Use ligar/desligar explícito.",
                )
            }
        } else action

        val (topic, payload) = MqttPayloads.commandFor(config, effectiveAction)
            ?: return SmartHomeOutcome.Unsupported(
                "Acção ${action.describe(config.name)} não suportada via MQTT v1 neste dispositivo.",
            )
        return try {
            withContext(Dispatchers.IO) {
                MqttConnection(broker).use { connection ->
                    connection.connect()
                    connection.publish(topic, payload, config.qos, config.retainCommand)
                }
            }
            val state = if (config.stateTopic != null) {
                runCatching { readState(deviceId) }.getOrNull()
            } else null
            SmartHomeOutcome.Completed(state = state)
        } catch (e: SmartHomeException) {
            SmartHomeOutcome.Failed(e.message ?: "Falha MQTT.", e.kind)
        }
    }

    private fun MqttDeviceConfig.toDevice(): SmartHomeDevice {
        val caps = mutableSetOf(SmartHomeCapability.ON_OFF)
        if (kind == SmartHomeDeviceKind.LIGHT) caps += SmartHomeCapability.BRIGHTNESS
        if (lockPayload != null && unlockPayload != null) caps += SmartHomeCapability.LOCK
        return SmartHomeDevice(
            id = id,
            providerId = providerId,
            name = name,
            kind = kind,
            capabilities = caps,
        )
    }
}
