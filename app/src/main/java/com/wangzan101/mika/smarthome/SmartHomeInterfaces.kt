package com.wangzan101.mika.smarthome

/**
 * Interfaces para os outros dois agentes ligarem sem tocar neste pacote:
 *
 * - **Providers** (Home Assistant / MQTT / HTTP / …) implementam
 *   [SmartHomeProvider]: descobrem aparelhos já no modelo unificado, lêem
 *   estado e executam comandos. Segredos (tokens) ficam no provider.
 * - **Routing** usa [SmartDeviceRegistry] para encontrar o aparelho e
 *   [SmartHomeRouter] (a implementar no routing) para escolher o provider;
 *   comandos sensíveis passam por [SmartHomeConfirmer] — sem confirmação do
 *   utilizador, não executam. O agente nunca se confirma a si próprio:
 *   não há flag "confirmed" em lado nenhum (mesmo padrão de `remote/`).
 */

// ---------------------------------------------------------------- comandos

enum class SmartMediaAction { PLAY, PAUSE, STOP, NEXT, PREVIOUS, VOLUME_UP, VOLUME_DOWN }

sealed interface SmartCommand {
    /** Capacidade que o aparelho tem de anunciar para aceitar este comando. */
    val requiredCapability: SmartCapability

    data object QueryState : SmartCommand {
        override val requiredCapability = SmartCapability.STATE
    }

    data class SetPower(val on: Boolean) : SmartCommand {
        override val requiredCapability = SmartCapability.POWER
    }

    data class SetBrightness(val percent: Int) : SmartCommand {
        override val requiredCapability = SmartCapability.BRIGHTNESS
        init { require(percent in 0..100) { "Brilho fora de 0–100%: $percent" } }
    }

    /** Cor por RGB (0–255) e/ou temperatura de cor em Kelvin; pelo menos um. */
    data class SetColor(
        val red: Int? = null,
        val green: Int? = null,
        val blue: Int? = null,
        val colorTemperatureK: Int? = null,
    ) : SmartCommand {
        override val requiredCapability = SmartCapability.COLOR
        init {
            require(listOfNotNull(red, green, blue).all { it in 0..255 }) { "RGB fora de 0–255." }
            require(colorTemperatureK == null || colorTemperatureK in 1000..12000) {
                "Temperatura de cor fora de 1000–12000 K."
            }
            require(red != null || colorTemperatureK != null) { "Indique RGB ou temperatura de cor." }
        }
    }

    data class SetTemperature(val celsius: Double) : SmartCommand {
        override val requiredCapability = SmartCapability.TEMPERATURE
        init { require(celsius in 5.0..35.0) { "Temperatura alvo fora de 5–35 °C: $celsius" } }
    }

    data class SetLocked(val locked: Boolean) : SmartCommand {
        override val requiredCapability = SmartCapability.LOCK
    }

    data class Media(val action: SmartMediaAction, val volumePercent: Int? = null) : SmartCommand {
        override val requiredCapability = SmartCapability.MEDIA
        init {
            require(volumePercent == null || volumePercent in 0..100) { "Volume fora de 0–100%." }
        }
    }

    /** Wake-on-LAN para o MAC do aparelho (ver WakeOnLan). */
    data object Wake : SmartCommand {
        override val requiredCapability = SmartCapability.WAKE
    }

    /** Descrição curta em português para a pergunta de confirmação / relatório. */
    fun describePt(deviceName: String): String = when (this) {
        is QueryState -> "Ver o estado de «$deviceName»"
        is SetPower -> if (on) "Ligar «$deviceName»" else "Desligar «$deviceName»"
        is SetBrightness -> "Pôr o brilho de «$deviceName» a $percent%"
        is SetColor -> "Mudar a cor de «$deviceName»"
        is SetTemperature -> "Pôr «$deviceName» a $celsius °C"
        is SetLocked -> if (locked) "Trancar «$deviceName»" else "Destrancar «$deviceName»"
        is Media -> "Media em «$deviceName»: ${action.name.lowercase()}"
        is Wake -> "Acordar «$deviceName» (Wake-on-LAN)"
    }
}

/**
 * Risco do comando — decide se precisa de confirmação nova do utilizador.
 * Regra (FOLLOWUPS-REMOTO-VPS.md): acção irreversível/sensível nunca sem
 * confirmação nova; follow-up/aprovação antiga não contam.
 */
enum class SmartCommandRisk {
    /** Leitura — executa directo. */
    READ_ONLY,

    /** Reversível e de baixo impacto (ligar luz, brilho, play) — directo. */
    REVERSIBLE,

    /** Destrancar, desligar câmara/fechadura, acordar PC… — confirmar sempre. */
    NEEDS_CONFIRMATION,
}

fun smartCommandRisk(device: SmartDevice, command: SmartCommand): SmartCommandRisk = when (command) {
    is SmartCommand.QueryState -> SmartCommandRisk.READ_ONLY
    // Destrancar abre a casa: confirmação sempre. Trancar é seguro.
    is SmartCommand.SetLocked -> if (command.locked) SmartCommandRisk.REVERSIBLE
        else SmartCommandRisk.NEEDS_CONFIRMATION
    // Desligar câmara/fechadura/termóstato pode deixar a casa desprotegida ou fria.
    is SmartCommand.SetPower -> if (!command.on && device.type in setOf(
            SmartDeviceType.CAMERA, SmartDeviceType.LOCK, SmartDeviceType.THERMOSTAT,
        )
    ) SmartCommandRisk.NEEDS_CONFIRMATION else SmartCommandRisk.REVERSIBLE
    // Acordar um computador expõe-no à rede: confirmar.
    is SmartCommand.Wake -> SmartCommandRisk.NEEDS_CONFIRMATION
    is SmartCommand.SetBrightness, is SmartCommand.SetColor,
    is SmartCommand.SetTemperature, is SmartCommand.Media -> SmartCommandRisk.REVERSIBLE
}

data class SmartHomeConfirmationRequest(
    val device: SmartDevice,
    val command: SmartCommand,
    val reason: String,
)

/** Pergunta ao utilizador (diálogo na UI / AskPort do agente). Recusa/ausência = não executar. */
fun interface SmartHomeConfirmer {
    suspend fun confirm(request: SmartHomeConfirmationRequest): Boolean
}

// ---------------------------------------------------------------- resultados

sealed interface SmartCommandResult {
    /** Executado; [state] é o estado observado depois, se o provider o leu. */
    data class Done(val state: SmartDeviceState? = null, val detail: String? = null) : SmartCommandResult

    /** Precisava de confirmação e não havia quem perguntar. */
    data class ConfirmationRequired(val request: SmartHomeConfirmationRequest) : SmartCommandResult

    data class ConfirmationDenied(val request: SmartHomeConfirmationRequest) : SmartCommandResult

    /** O aparelho não anuncia a capacidade, ou nenhum provider o sabe comandar. */
    data class Unsupported(val reason: String) : SmartCommandResult

    /** Provider ainda não configurado (ex.: sem token do Home Assistant). Honesto, nunca fingir sucesso. */
    data class NotConfigured(val reason: String) : SmartCommandResult

    data class Failed(val error: String) : SmartCommandResult
}

// ---------------------------------------------------------------- descoberta

sealed interface DiscoveryResult {
    data class Found(val devices: List<SmartDevice>) : DiscoveryResult

    /** Faltam permissões runtime; [permissions] são os nomes exactos a pedir. */
    data class PermissionMissing(val permissions: List<String>, val explanationPt: String) : DiscoveryResult

    /** Hardware/serviço desligado (Bluetooth off, Wi-Fi off, localização off no Android 8…). */
    data class Unavailable(val reasonPt: String) : DiscoveryResult

    data class Failed(val error: String) : DiscoveryResult
}

/** Uma fonte de descoberta passiva (mDNS, BLE). Só descobre; nunca liga nem emparelha. */
interface DeviceDiscoverySource {
    val source: SmartDeviceSource

    /** Procura durante [timeoutMs] e devolve o que viu (já deduplicado dentro da fonte). */
    suspend fun discover(timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS): DiscoveryResult

    companion object {
        const val DEFAULT_DISCOVERY_TIMEOUT_MS: Long = 8_000
    }
}

// ---------------------------------------------------------------- providers

/**
 * Um provider sabe falar com uma família de aparelhos (Home Assistant, MQTT,
 * HTTP directo, …). Implementado pelo agente de providers.
 *
 * Contrato:
 * - [discover] devolve aparelhos no modelo unificado, com
 *   [SmartDeviceAddress.providerRef] preenchido e id de [stableSmartDeviceId].
 * - [execute] só é chamado pelo routing DEPOIS da confirmação quando
 *   [smartCommandRisk] o exige; mesmo assim o provider deve recusar comandos
 *   fora das capacidades anunciadas.
 * - Sem configuração (token em falta), devolver [SmartCommandResult.NotConfigured]
 *   / lista vazia com [isConfigured] false — nunca fingir.
 * - Segredos nunca entram em [SmartDevice] nem em logs.
 */
interface SmartHomeProvider {
    val source: SmartDeviceSource
    val isConfigured: Boolean

    /** True se este provider sabe comandar este aparelho (fonte/providerRef/capacidades). */
    fun supports(device: SmartDevice): Boolean

    suspend fun discover(timeoutMs: Long = DeviceDiscoverySource.DEFAULT_DISCOVERY_TIMEOUT_MS): DiscoveryResult

    /** Estado actual observado, ou null se não deu para ler. */
    suspend fun refreshState(device: SmartDevice): SmartDeviceState?

    suspend fun execute(device: SmartDevice, command: SmartCommand): SmartCommandResult
}

/**
 * Routing (agente de routing implementa): encontra o aparelho no registo,
 * escolhe o provider que o suporta, aplica a regra de confirmação por risco
 * e só então executa. Wake-on-LAN pode ser servido localmente via [WakeOnLan]
 * sem provider.
 */
interface SmartHomeRouter {
    suspend fun execute(deviceIdOrName: String, command: SmartCommand): SmartCommandResult
}
