package com.wangzan101.mika.smarthome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Wake-on-LAN: pacote mágico UDP (6×0xFF + MAC repetido 16×) para broadcast
 * da LAN, porta 9 (e 7 como reserva em alguns firmwares).
 *
 * Só envia o pacote — não confirma que o aparelho acordou (quem chama deve
 * verificar depois, ex.: ping/estado via provider, e reportar o que viu).
 * Acordar um computador é [SmartCommandRisk.NEEDS_CONFIRMATION]: o routing
 * pergunta ao utilizador antes de chamar isto.
 *
 * Requisitos no aparelho alvo (fora do nosso controlo): WoL activo na
 * BIOS/UEFI e na placa de rede, ligado por cabo na maioria dos casos
 * (Wi-Fi raramente acorda), e telemóvel na mesma rede local.
 */
object WakeOnLan {

    const val DEFAULT_PORT: Int = 9
    const val FALLBACK_PORT: Int = 7
    const val BROADCAST_ADDRESS: String = "255.255.255.255"

    /** Pacote mágico de 102 bytes, ou null se o MAC for inválido. Puro/testável. */
    fun magicPacket(macAddress: String): ByteArray? {
        val normalized = normalizeMacAddress(macAddress) ?: return null
        val mac = normalized.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (repeat in 0 until 16) {
            System.arraycopy(mac, 0, packet, 6 + repeat * 6, 6)
        }
        return packet
    }

    sealed interface Result {
        /** Pacotes enviados (não é prova de que acordou). */
        data class Sent(val macAddress: String, val ports: List<Int>) : Result
        data class InvalidMac(val macAddress: String) : Result
        data class Failed(val error: String) : Result
    }

    /**
     * Envia o pacote mágico para [broadcastAddress] (broadcast dirigido,
     * ex. "192.168.1.255", funciona melhor em algumas redes que 255.255.255.255).
     */
    suspend fun wake(
        macAddress: String,
        broadcastAddress: String = BROADCAST_ADDRESS,
        ports: List<Int> = listOf(DEFAULT_PORT, FALLBACK_PORT),
    ): Result {
        val normalized = normalizeMacAddress(macAddress) ?: return Result.InvalidMac(macAddress)
        val payload = magicPacket(normalized) ?: return Result.InvalidMac(macAddress)
        return withContext(Dispatchers.IO) {
            runCatching {
                val target = InetAddress.getByName(broadcastAddress)
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    // Três envios: UDP não tem entrega garantida e o alvo está a dormir.
                    repeat(3) {
                        ports.forEach { port ->
                            socket.send(DatagramPacket(payload, payload.size, target, port))
                        }
                    }
                }
                Result.Sent(normalized, ports)
            }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }
        }
    }

    /** Atalho para um aparelho do registo (precisa de MAC). */
    suspend fun wake(device: SmartDevice): Result {
        val mac = device.address.macAddress
            ?: return Result.Failed("«${device.name}» não tem MAC registado para Wake-on-LAN.")
        return wake(mac)
    }
}
