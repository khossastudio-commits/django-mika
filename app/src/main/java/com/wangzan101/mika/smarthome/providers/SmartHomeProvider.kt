package com.wangzan101.mika.smarthome.providers

import java.util.UUID

/**
 * Providers de casa inteligente por protocolos abertos — contrato comum.
 *
 * Peça autónoma dentro de `smarthome/providers/`: não depende da descoberta/
 * registo em `smarthome/` (outro agente). A integração mapeia os tipos daqui
 * ([SmartHomeDevice], [SmartHomeState], [SmartHomeAction]) para os tipos do
 * registo; ver README.md deste pacote, secção «Integração».
 *
 * Regras de segurança (as mesmas de `remote/`):
 * - ler estado/listar é livre;
 * - TODA a acção que altera estado exige um [UserConfirmation] válido,
 *   ligado a provider+dispositivo+acção, com prazo curto e uso único.
 *   Sem token, com token de outro dispositivo/acção, expirado ou já usado,
 *   o provider recusa em código e devolve
 *   [SmartHomeOutcome.ConfirmationRequired] sem tocar na rede.
 *   Não existe flag "confirmed" que o agente possa pôr a true: o token só
 *   nasce na camada que pergunta ao utilizador (UI / AskPort), através de
 *   [executeConfirmed] ou de [UserConfirmation.grantedByUser].
 * - só protocolos abertos/locais (Home Assistant, MQTT, HTTP genérico,
 *   Wake-on-LAN). Nada de contas cloud de fabricantes.
 * - segredos (token HA, password MQTT) nunca em logs nem em mensagens de
 *   erro; guardados encriptados via [SmartHomeSecretStore].
 */

enum class SmartProviderKind { HOME_ASSISTANT, MQTT, HTTP_GENERIC, WAKE_ON_LAN }

enum class SmartHomeDeviceKind {
    LIGHT, SWITCH, CLIMATE, LOCK, COVER, MEDIA_PLAYER, SENSOR, COMPUTER, OTHER
}

enum class SmartHomeCapability {
    ON_OFF, BRIGHTNESS, COLOR_RGB, COLOR_TEMPERATURE, TARGET_TEMPERATURE,
    LOCK, COVER_POSITION, MEDIA_PLAY_PAUSE, MEDIA_VOLUME, WAKE,
}

/** Cor RGB, cada canal 0..255. */
data class RgbColor(val red: Int, val green: Int, val blue: Int) {
    init {
        require(red in 0..255 && green in 0..255 && blue in 0..255) {
            "Canais RGB fora de 0..255: $red,$green,$blue"
        }
    }
}

/**
 * Dispositivo tal como o provider o vê. [id] é o id DENTRO do provider
 * (ex.: entity_id do Home Assistant, id configurado no MQTT/HTTP/WoL);
 * o registo global deve qualificá-lo com [providerId].
 */
data class SmartHomeDevice(
    val id: String,
    val providerId: String,
    val name: String,
    val kind: SmartHomeDeviceKind,
    val capabilities: Set<SmartHomeCapability> = emptySet(),
    val room: String? = null,
    val available: Boolean = true,
)

/**
 * Estado lido. Campos null = o provider/dispositivo não sabe (nunca
 * inventar: ex. Wake-on-LAN não confirma se o PC ligou, [on] fica null).
 * [raw] é o estado bruto do protocolo, truncado, para diagnóstico.
 */
data class SmartHomeState(
    val deviceId: String,
    val on: Boolean? = null,
    val brightnessPercent: Int? = null,
    val color: RgbColor? = null,
    val colorTemperatureKelvin: Int? = null,
    val currentTemperatureCelsius: Double? = null,
    val targetTemperatureCelsius: Double? = null,
    val locked: Boolean? = null,
    val coverPositionPercent: Int? = null,
    /** Ex.: "playing"/"paused" (media), modo HVAC (climate). */
    val mode: String? = null,
    val volumePercent: Int? = null,
    /** Valor de sensor já formatado pelo protocolo (ex.: "21.5"). */
    val sensorValue: String? = null,
    val sensorUnit: String? = null,
    /** Detalhe legível extra (ex.: título da faixa em reprodução). */
    val detail: String? = null,
    val available: Boolean = true,
    val raw: String? = null,
    val readAtMs: Long = System.currentTimeMillis(),
)

/** Acções que alteram estado. Todas exigem confirmação (ver topo). */
sealed interface SmartHomeAction {
    /** Destrancar uma fechadura é o caso claro; a UI deve avisar com mais força. */
    val highRisk: Boolean get() = false

    /** Descrição curta em português para o pedido de confirmação. */
    fun describe(deviceName: String): String

    data object TurnOn : SmartHomeAction {
        override fun describe(deviceName: String) = "Ligar $deviceName"
    }

    data object TurnOff : SmartHomeAction {
        override fun describe(deviceName: String) = "Desligar $deviceName"
    }

    data object Toggle : SmartHomeAction {
        override fun describe(deviceName: String) = "Alternar $deviceName (ligar/desligar)"
    }

    data class SetBrightness(val percent: Int) : SmartHomeAction {
        init { require(percent in 0..100) { "Brilho fora de 0..100%: $percent" } }
        override fun describe(deviceName: String) = "Pôr o brilho de $deviceName a $percent%"
    }

    data class SetColor(val color: RgbColor) : SmartHomeAction {
        override fun describe(deviceName: String) =
            "Mudar a cor de $deviceName para RGB(${color.red}, ${color.green}, ${color.blue})"
    }

    data class SetColorTemperature(val kelvin: Int) : SmartHomeAction {
        init { require(kelvin in 1_000..12_000) { "Temperatura de cor fora de 1000..12000K: $kelvin" } }
        override fun describe(deviceName: String) =
            "Pôr a temperatura de cor de $deviceName a ${kelvin}K"
    }

    data class SetTargetTemperature(val celsius: Double) : SmartHomeAction {
        init { require(celsius in -20.0..60.0) { "Temperatura alvo implausível: $celsius°C" } }
        override fun describe(deviceName: String) =
            "Pôr a temperatura alvo de $deviceName a $celsius°C"
    }

    data object Lock : SmartHomeAction {
        override fun describe(deviceName: String) = "Trancar $deviceName"
    }

    data object Unlock : SmartHomeAction {
        override val highRisk: Boolean get() = true
        override fun describe(deviceName: String) = "Destrancar $deviceName"
    }

    data object OpenCover : SmartHomeAction {
        override fun describe(deviceName: String) = "Abrir $deviceName"
    }

    data object CloseCover : SmartHomeAction {
        override fun describe(deviceName: String) = "Fechar $deviceName"
    }

    data class SetCoverPosition(val percent: Int) : SmartHomeAction {
        init { require(percent in 0..100) { "Posição fora de 0..100%: $percent" } }
        override fun describe(deviceName: String) = "Pôr $deviceName a $percent% aberto"
    }

    data object MediaPlay : SmartHomeAction {
        override fun describe(deviceName: String) = "Reproduzir em $deviceName"
    }

    data object MediaPause : SmartHomeAction {
        override fun describe(deviceName: String) = "Pausar $deviceName"
    }

    data object MediaStop : SmartHomeAction {
        override fun describe(deviceName: String) = "Parar a reprodução em $deviceName"
    }

    data object MediaNext : SmartHomeAction {
        override fun describe(deviceName: String) = "Faixa seguinte em $deviceName"
    }

    data object MediaPrevious : SmartHomeAction {
        override fun describe(deviceName: String) = "Faixa anterior em $deviceName"
    }

    data class SetVolume(val percent: Int) : SmartHomeAction {
        init { require(percent in 0..100) { "Volume fora de 0..100%: $percent" } }
        override fun describe(deviceName: String) = "Pôr o volume de $deviceName a $percent%"
    }

    /** Wake-on-LAN: acordar um computador. Não há «desligar» por WoL. */
    data object Wake : SmartHomeAction {
        override fun describe(deviceName: String) = "Acordar $deviceName (Wake-on-LAN)"
    }
}

/**
 * Token de confirmação do utilizador, ligado a UMA acção num dispositivo.
 *
 * Só a camada que pergunta ao utilizador (diálogo na UI / AskPort do agente)
 * deve criar tokens, depois de ele aprovar o pedido exacto — idealmente via
 * [executeConfirmed], que faz pergunta→token→execução sem o agente tocar no
 * token. Limite honesto: é uma barreira arquitectural dentro do processo
 * (como o confirmer de `remote/`), não criptografia contra código já dentro
 * da app. Prazo curto + uso único limitam replay de um token vazado.
 */
class UserConfirmation internal constructor(
    val providerId: String,
    val deviceId: String,
    val action: SmartHomeAction,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val nonce: String,
) {
    fun matches(providerId: String, deviceId: String, action: SmartHomeAction, nowMs: Long): Boolean =
        this.providerId == providerId && this.deviceId == deviceId &&
            this.action == action && nowMs in issuedAtMs..expiresAtMs

    companion object {
        const val DEFAULT_TTL_MS = 120_000L

        /** Chamar SÓ depois de o utilizador aprovar este pedido exacto. */
        fun grantedByUser(
            providerId: String,
            deviceId: String,
            action: SmartHomeAction,
            nowMs: Long = System.currentTimeMillis(),
            ttlMs: Long = DEFAULT_TTL_MS,
        ): UserConfirmation = UserConfirmation(
            providerId = providerId,
            deviceId = deviceId,
            action = action,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs.coerceIn(1_000, 600_000),
            nonce = UUID.randomUUID().toString(),
        )
    }
}

/** Pedido exacto a mostrar ao utilizador antes de executar. */
data class SmartConfirmationRequest(
    val providerId: String,
    val device: SmartHomeDevice,
    val action: SmartHomeAction,
    val highRisk: Boolean,
) {
    val summary: String get() = action.describe(device.name)
}

/** Pergunta ao utilizador (diálogo na UI / AskPort). Null/recusa = não executar. */
fun interface SmartHomeConfirmer {
    suspend fun confirm(request: SmartConfirmationRequest): Boolean
}

sealed interface SmartHomeOutcome {
    /** Executou. [state] é o estado relido depois, quando o provider consegue reler. */
    data class Completed(
        val state: SmartHomeState? = null,
        val message: String? = null,
    ) : SmartHomeOutcome

    /** Sem confirmação válida: nada foi executado. Quem chama deve perguntar e repetir com token. */
    data class ConfirmationRequired(val request: SmartConfirmationRequest) : SmartHomeOutcome

    /** O utilizador recusou (só [executeConfirmed] produz isto). Nada foi executado. */
    data class ConfirmationDenied(val request: SmartConfirmationRequest) : SmartHomeOutcome

    data class Invalid(val reason: String) : SmartHomeOutcome

    /** O provider/dispositivo não sabe fazer esta acção (ex.: cor via MQTT v1). */
    data class Unsupported(val reason: String) : SmartHomeOutcome

    data class Failed(val error: String, val kind: SmartHomeErrorKind) : SmartHomeOutcome
}

enum class SmartHomeErrorKind {
    NOT_CONFIGURED, UNREACHABLE, TIMEOUT, AUTH_FAILED, HTTP_ERROR, PROTOCOL, NOT_FOUND,
}

class SmartHomeException(
    message: String,
    val kind: SmartHomeErrorKind,
    cause: Throwable? = null,
) : Exception(message, cause)

interface SmartHomeProvider {
    /** Id estável desta instância/configuração (ex.: "ha-casa", "mqtt-local"). */
    val providerId: String
    val displayName: String
    val kind: SmartProviderKind

    /** Avisos de segurança da configuração (ex.: HTTP em claro na LAN). Para a UI mostrar. */
    fun securityWarnings(): List<String> = emptyList()

    /** Lista dispositivos. Leitura livre. Lança [SmartHomeException] em falha de rede/auth. */
    suspend fun listDevices(): List<SmartHomeDevice>

    /** Lê o estado de um dispositivo. Leitura livre, sem confirmação. */
    suspend fun readState(deviceId: String): SmartHomeState

    /**
     * Executa uma acção que altera estado. [confirmation] tem de ser um token
     * válido para este provider+dispositivo+acção; caso contrário devolve
     * [SmartHomeOutcome.ConfirmationRequired] sem tocar na rede.
     */
    suspend fun execute(
        deviceId: String,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
    ): SmartHomeOutcome
}

/**
 * Caminho recomendado para UI/agente: pergunta ao utilizador através de
 * [confirmer], cunha o token e executa. Sem confirmer, devolve
 * [SmartHomeOutcome.ConfirmationRequired] — o agente nunca se confirma a
 * si próprio.
 */
suspend fun SmartHomeProvider.executeConfirmed(
    device: SmartHomeDevice,
    action: SmartHomeAction,
    confirmer: SmartHomeConfirmer?,
): SmartHomeOutcome {
    val request = SmartConfirmationRequest(providerId, device, action, action.highRisk)
    val active = confirmer ?: return SmartHomeOutcome.ConfirmationRequired(request)
    if (!active.confirm(request)) return SmartHomeOutcome.ConfirmationDenied(request)
    return execute(device.id, action, UserConfirmation.grantedByUser(providerId, device.id, action))
}

/**
 * Base dos providers: impõe a porta de confirmação num só sítio.
 * Cada `execute` concreto começa por [confirmationGate]; se devolver
 * non-null, é esse o resultado e nada mais acontece.
 */
abstract class BaseSmartHomeProvider : SmartHomeProvider {

    /** Nonces já gastos (uso único), com o prazo para poda. */
    private val consumedNonces = mutableMapOf<String, Long>()

    /**
     * Null = pode executar (token válido, nonce consumido agora).
     * Non-null = recusa pronta a devolver, sem tocar na rede.
     */
    protected fun confirmationGate(
        device: SmartHomeDevice,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
        nowMs: Long = System.currentTimeMillis(),
    ): SmartHomeOutcome? {
        val request = SmartConfirmationRequest(providerId, device, action, action.highRisk)
        if (confirmation == null ||
            !confirmation.matches(providerId, device.id, action, nowMs)
        ) {
            return SmartHomeOutcome.ConfirmationRequired(request)
        }
        synchronized(consumedNonces) {
            consumedNonces.entries.removeAll { it.value < nowMs }
            if (consumedNonces.put(confirmation.nonce, confirmation.expiresAtMs) != null) {
                return SmartHomeOutcome.ConfirmationRequired(request)
            }
        }
        return null
    }

    /** Dispositivo desconhecido neste provider → recusa honesta, sem rede. */
    protected fun unknownDevice(deviceId: String): SmartHomeOutcome =
        SmartHomeOutcome.Invalid("Dispositivo desconhecido neste provider: $deviceId")
}
