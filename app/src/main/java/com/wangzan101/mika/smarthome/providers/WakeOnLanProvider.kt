package com.wangzan101.mika.smarthome.providers

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Wake-on-LAN: magic packet UDP broadcast para acordar computadores da
 * rede local. Sem contas, sem cloud — só funciona na mesma LAN (o router
 * não encaminha broadcast entre redes; por tailnet/VPN normalmente não
 * chega, a menos que algo na LAN faça de relé).
 *
 * Limites honestos: WoL não confirma que o PC ligou nem permite desligar.
 * [readState] devolve sempre estado desconhecido; [SmartHomeAction.TurnOff]
 * é Unsupported. Requer WoL activo na BIOS/UEFI e na placa de rede, e o PC
 * ligado à corrente (portátil fechado em bateria pode não acordar).
 */

object WakeOnLan {

    /**
     * MAC a partir de "AA:BB:CC:DD:EE:FF", "AA-BB-…" ou "AABBCCDDEEFF".
     * Null se inválido. Recusa broadcast/multicast e tudo-zero: acordar
     * «toda a gente» não é uma acção válida aqui.
     */
    fun parseMac(raw: String): ByteArray? {
        val hex = raw.trim().replace(":", "").replace("-", "").replace(".", "")
        if (hex.length != 12 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
            return null
        }
        val bytes = ByteArray(6) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        if (bytes.all { it == 0.toByte() }) return null
        if (bytes.all { it == 0xFF.toByte() }) return null
        if (bytes[0].toInt() and 0x01 != 0) return null // multicast
        return bytes
    }

    fun isValidMac(raw: String): Boolean = parseMac(raw) != null

    /** Password SecureOn: 6 bytes em hex, sem as regras de MAC (não é um endereço). */
    fun parseSecureOn(raw: String): ByteArray? {
        val hex = raw.trim().replace(":", "").replace("-", "")
        if (hex.length != 12 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
            return null
        }
        return ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * Magic packet: 6×0xFF + MAC repetido 16 vezes = 102 bytes.
     * Com SecureOn (password de 6 bytes em hex), acrescenta 6 bytes = 108.
     */
    fun magicPacket(mac: ByteArray, secureOnPasswordHex: String? = null): ByteArray {
        require(mac.size == 6) { "MAC tem de ter 6 bytes." }
        val password = secureOnPasswordHex?.let {
            parseSecureOn(it) ?: throw IllegalArgumentException(
                "Password SecureOn inválida (6 bytes em hex).",
            )
        }
        val packet = ByteArray(102 + (password?.size ?: 0))
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (repeat in 0 until 16) {
            mac.copyInto(packet, destinationOffset = 6 + repeat * 6)
        }
        password?.copyInto(packet, destinationOffset = 102)
        return packet
    }
}

data class WolDeviceConfig(
    val id: String,
    val name: String,
    /** MAC da placa de rede (Ethernet, normalmente; Wi-Fi raramente suporta). */
    val macAddress: String,
    /** Broadcast da LAN. 255.255.255.255 funciona na maioria; broadcast dirigido (ex.: 192.168.1.255) é mais fiável em algumas redes. */
    val broadcastAddress: String = "255.255.255.255",
    val port: Int = 9,
    /** Password SecureOn opcional (6 bytes hex). Guardar no cofre se for segredo. */
    val secureOnPasswordHex: String? = null,
)

class WakeOnLanProvider(
    override val providerId: String = "wol-local",
    override val displayName: String = "Wake-on-LAN",
    devices: List<WolDeviceConfig>,
) : BaseSmartHomeProvider() {

    private val configs: Map<String, WolDeviceConfig> = devices.associateBy { it.id }

    override val kind: SmartProviderKind get() = SmartProviderKind.WAKE_ON_LAN

    init {
        require(devices.map { it.id }.distinct().size == devices.size) {
            "Ids de dispositivos Wake-on-LAN repetidos."
        }
        devices.forEach { device ->
            require(WakeOnLan.isValidMac(device.macAddress)) {
                "${device.id}: MAC inválido: ${device.macAddress}"
            }
            require(device.port in 1..65_535) { "${device.id}: porta inválida: ${device.port}" }
            device.secureOnPasswordHex?.let {
                require(WakeOnLan.parseSecureOn(it) != null) {
                    "${device.id}: password SecureOn inválida."
                }
            }
        }
    }

    override suspend fun listDevices(): List<SmartHomeDevice> =
        configs.values.map { it.toDevice() }

    /** WoL não sabe o estado: devolve desconhecido, sem inventar. */
    override suspend fun readState(deviceId: String): SmartHomeState {
        if (deviceId !in configs) throw SmartHomeException(
            "Dispositivo Wake-on-LAN desconhecido: $deviceId", SmartHomeErrorKind.NOT_FOUND,
        )
        return SmartHomeState(
            deviceId = deviceId,
            on = null,
            raw = "Wake-on-LAN não confirma estado",
        )
    }

    override suspend fun execute(
        deviceId: String,
        action: SmartHomeAction,
        confirmation: UserConfirmation?,
    ): SmartHomeOutcome {
        val config = configs[deviceId] ?: return unknownDevice(deviceId)
        confirmationGate(config.toDevice(), action, confirmation)?.let { return it }
        if (action != SmartHomeAction.Wake && action != SmartHomeAction.TurnOn) {
            return SmartHomeOutcome.Unsupported(
                "Wake-on-LAN só acorda; não faz «${action.describe(config.name)}». " +
                    "Desligar é por outro caminho (ex.: dispositivo remoto/SSH).",
            )
        }
        val mac = WakeOnLan.parseMac(config.macAddress)
            ?: return SmartHomeOutcome.Invalid("MAC inválido: ${config.macAddress}")
        return try {
            withContext(Dispatchers.IO) {
                val packet = WakeOnLan.magicPacket(mac, config.secureOnPasswordHex)
                val address = InetAddress.getByName(config.broadcastAddress)
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    // Três envios espaçados: UDP broadcast perde pacotes e
                    // placas a acordar nem sempre apanham o primeiro.
                    repeat(3) { attempt ->
                        socket.send(DatagramPacket(packet, packet.size, address, config.port))
                        if (attempt < 2) delay(150)
                    }
                }
            }
            SmartHomeOutcome.Completed(
                state = null,
                message = "Magic packet enviado para ${config.name} " +
                    "(${config.broadcastAddress}:${config.port}). " +
                    "WoL não confirma se ligou — verifique daqui a pouco.",
            )
        } catch (e: IOException) {
            SmartHomeOutcome.Failed(
                "Não foi possível enviar o magic packet: ${e.message ?: e.javaClass.simpleName}",
                SmartHomeErrorKind.UNREACHABLE,
            )
        }
    }

    private fun WolDeviceConfig.toDevice(): SmartHomeDevice = SmartHomeDevice(
        id = id,
        providerId = providerId,
        name = name,
        kind = SmartHomeDeviceKind.COMPUTER,
        capabilities = setOf(SmartHomeCapability.WAKE, SmartHomeCapability.ON_OFF),
    )
}
