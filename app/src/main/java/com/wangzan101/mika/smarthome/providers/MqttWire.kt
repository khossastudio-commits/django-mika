package com.wangzan101.mika.smarthome.providers

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * MQTT 3.1.1 mínimo, escrito à mão sobre socket — sem biblioteca nova.
 *
 * Delimitado de propósito (v1): CONNECT (clean session, username/password
 * opcionais), CONNACK, PUBLISH QoS 0/1, PUBACK, SUBSCRIBE QoS 0/1, SUBACK,
 * PINGREQ/PINGRESP, DISCONNECT. Sem QoS 2, sem sessão persistente, sem
 * last-will, sem MQTT 5. Chega para tomadas/luzes DIY e zigbee2mqtt/
 * Tasmota via broker local (Mosquitto etc.).
 *
 * Tudo puro excepto [readPacket] (lê de um InputStream): construção e
 * parsing de pacotes são testáveis sem rede.
 */

sealed interface MqttPacket {
    data class ConnAck(val sessionPresent: Boolean, val returnCode: Int) : MqttPacket
    data class Publish(
        val topic: String,
        val payload: ByteArray,
        val qos: Int,
        val packetId: Int?,
        val retain: Boolean,
    ) : MqttPacket {
        // ByteArray em data class: equals/hashCode por conteúdo.
        override fun equals(other: Any?): Boolean =
            other is Publish && topic == other.topic && payload.contentEquals(other.payload) &&
                qos == other.qos && packetId == other.packetId && retain == other.retain

        override fun hashCode(): Int {
            var result = topic.hashCode()
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + qos
            result = 31 * result + (packetId ?: 0)
            result = 31 * result + retain.hashCode()
            return result
        }
    }

    data class PubAck(val packetId: Int) : MqttPacket
    data class SubAck(val packetId: Int, val grantedQos: List<Int>) : MqttPacket
    data object PingResp : MqttPacket

    /** Tipo não tratado na v1 (ex.: PUBREC de QoS2) — quem lê decide. */
    data class Unknown(val type: Int) : MqttPacket
}

object MqttWire {

    const val MAX_PACKET_BYTES = 256 * 1024

    // -- construção ---------------------------------------------------------

    fun encodeConnect(
        clientId: String,
        username: String? = null,
        password: String? = null,
        keepAliveSeconds: Int = 60,
        cleanSession: Boolean = true,
    ): ByteArray {
        require(clientId.isNotEmpty() && clientId.length <= 128) { "clientId MQTT inválido." }
        require(keepAliveSeconds in 0..65_535) { "keepAlive fora de 0..65535." }
        val body = ByteArrayOutputStream()
        body.writeUtf8("MQTT")
        body.write(4) // protocol level 3.1.1
        var flags = 0
        if (cleanSession) flags = flags or 0x02
        if (!username.isNullOrEmpty()) flags = flags or 0x80
        if (!password.isNullOrEmpty()) flags = flags or 0x40
        body.write(flags)
        body.writeU16(keepAliveSeconds)
        body.writeUtf8(clientId)
        if (!username.isNullOrEmpty()) body.writeUtf8(username)
        if (!password.isNullOrEmpty()) body.writeUtf8(password)
        return packet(0x10, body.toByteArray())
    }

    fun encodePublish(
        topic: String,
        payload: ByteArray,
        qos: Int = 0,
        packetId: Int? = null,
        retain: Boolean = false,
    ): ByteArray {
        validatePublishTopic(topic)
        require(qos in 0..1) { "QoS suportado na v1: 0 ou 1 (pedido $qos)." }
        if (qos > 0) require(packetId != null && packetId in 1..65_535) {
            "PUBLISH QoS$qos precisa de packetId 1..65535."
        }
        val body = ByteArrayOutputStream()
        body.writeUtf8(topic)
        if (qos > 0) body.writeU16(packetId!!)
        body.write(payload)
        var header = 0x30 or (qos shl 1)
        if (retain) header = header or 0x01
        return packet(header, body.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topics: List<Pair<String, Int>>): ByteArray {
        require(packetId in 1..65_535) { "packetId fora de 1..65535." }
        require(topics.isNotEmpty()) { "SUBSCRIBE sem tópicos." }
        val body = ByteArrayOutputStream()
        body.writeU16(packetId)
        topics.forEach { (topic, qos) ->
            require(topic.isNotBlank()) { "Tópico de subscrição vazio." }
            require(qos in 0..1) { "QoS suportado na v1: 0 ou 1 (pedido $qos)." }
            body.writeUtf8(topic)
            body.write(qos)
        }
        return packet(0x82, body.toByteArray()) // SUBSCRIBE exige flags 0010
    }

    fun encodePubAck(packetId: Int): ByteArray {
        require(packetId in 1..65_535) { "packetId fora de 1..65535." }
        val body = ByteArrayOutputStream()
        body.writeU16(packetId)
        return packet(0x40, body.toByteArray())
    }

    fun encodePingReq(): ByteArray = packet(0xC0, ByteArray(0))

    fun encodeDisconnect(): ByteArray = packet(0xE0, ByteArray(0))

    /** Remaining Length variável (1–4 bytes, 7 bits por byte, LSB primeiro). */
    fun encodeRemainingLength(length: Int): ByteArray {
        require(length in 0..268_435_455) { "Remaining length fora do protocolo: $length" }
        val out = ByteArrayOutputStream()
        var remaining = length
        do {
            var byte = remaining % 128
            remaining /= 128
            if (remaining > 0) byte = byte or 0x80
            out.write(byte)
        } while (remaining > 0)
        return out.toByteArray()
    }

    fun validatePublishTopic(topic: String) {
        require(topic.isNotBlank()) { "Tópico MQTT vazio." }
        require(!topic.contains('+') && !topic.contains('#')) {
            "Tópico de publicação não pode ter wildcards (+/#): $topic"
        }
        require(topic.toByteArray(Charsets.UTF_8).size <= 65_535) { "Tópico demasiado longo." }
    }

    // -- leitura ------------------------------------------------------------

    /**
     * Lê UM pacote completo. Bloqueia conforme o timeout do socket.
     * Lança [IOException] em EOF/malformado/pacote gigante.
     */
    fun readPacket(input: InputStream): MqttPacket {
        val first = input.read()
        if (first < 0) throw EOFException("Broker fechou a ligação.")
        val type = first ushr 4
        val flags = first and 0x0F
        val remaining = readRemainingLength(input)
        if (remaining > MAX_PACKET_BYTES) {
            throw IOException("Pacote MQTT demasiado grande ($remaining bytes).")
        }
        val body = ByteArray(remaining)
        var offset = 0
        while (offset < remaining) {
            val read = input.read(body, offset, remaining - offset)
            if (read < 0) throw EOFException("Broker fechou a meio de um pacote MQTT.")
            offset += read
        }
        return decode(type, flags, body)
    }

    fun decode(type: Int, flags: Int, body: ByteArray): MqttPacket = when (type) {
        2 -> { // CONNACK
            if (body.size != 2) throw IOException("CONNACK malformado (${body.size} bytes).")
            MqttPacket.ConnAck(sessionPresent = body[0].toInt() and 0x01 != 0, returnCode = body[1].toInt() and 0xFF)
        }
        3 -> { // PUBLISH
            val qos = (flags ushr 1) and 0x03
            if (qos == 3) throw IOException("PUBLISH com QoS reservado (3).")
            val reader = BodyReader(body)
            val topic = reader.utf8()
            val packetId = if (qos > 0) reader.u16() else null
            MqttPacket.Publish(
                topic = topic,
                payload = reader.rest(),
                qos = qos,
                packetId = packetId,
                retain = flags and 0x01 != 0,
            )
        }
        4 -> MqttPacket.PubAck(BodyReader(body).u16()) // PUBACK
        9 -> { // SUBACK
            val reader = BodyReader(body)
            val packetId = reader.u16()
            val granted = reader.rest().map { it.toInt() and 0xFF }
            MqttPacket.SubAck(packetId, granted)
        }
        13 -> MqttPacket.PingResp
        else -> MqttPacket.Unknown(type)
    }

    /** Mensagem honesta para o código de retorno do CONNACK. */
    fun connAckError(returnCode: Int): String = when (returnCode) {
        1 -> "Broker recusou: versão de protocolo inaceitável."
        2 -> "Broker recusou: clientId rejeitado."
        3 -> "Broker indisponível (servidor a arrancar ou sobrecarregado)."
        4 -> "Broker recusou: utilizador/password errados."
        5 -> "Broker recusou: não autorizado para este utilizador."
        else -> "Broker recusou a ligação (código CONNACK $returnCode)."
    }

    private fun readRemainingLength(input: InputStream): Int {
        var multiplier = 1
        var value = 0
        repeat(4) {
            val byte = input.read()
            if (byte < 0) throw EOFException("Broker fechou a meio do cabeçalho MQTT.")
            value += (byte and 0x7F) * multiplier
            if (byte and 0x80 == 0) return value
            multiplier *= 128
        }
        throw IOException("Remaining length MQTT malformado (>4 bytes).")
    }

    private fun packet(header: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header)
        out.write(encodeRemainingLength(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU16(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUtf8(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 65_535) { "Campo MQTT demasiado longo." }
        writeU16(bytes.size)
        write(bytes)
    }

    private class BodyReader(private val body: ByteArray) {
        private var pos = 0

        fun u16(): Int {
            if (pos + 2 > body.size) throw IOException("Pacote MQTT truncado.")
            val value = ((body[pos].toInt() and 0xFF) shl 8) or (body[pos + 1].toInt() and 0xFF)
            pos += 2
            return value
        }

        fun utf8(): String {
            val length = u16()
            if (pos + length > body.size) throw IOException("Pacote MQTT truncado (string).")
            val value = String(body, pos, length, Charsets.UTF_8)
            pos += length
            return value
        }

        fun rest(): ByteArray = body.copyOfRange(pos, body.size)
    }
}
