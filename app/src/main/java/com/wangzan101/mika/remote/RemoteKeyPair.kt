package com.wangzan101.mika.remote

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Par de chaves SSH gerado NO telemóvel (ECDSA P-256, disponível desde API 26
 * sem bibliotecas extra — ao contrário de Ed25519, que no Android 8 exigiria
 * BouncyCastle). A chave privada só existe em memória e dentro do ficheiro
 * encriptado do [RemoteDeviceStore]; a pública é mostrada ao utilizador para
 * colar em ~/.ssh/authorized_keys do computador de destino.
 *
 * Nunca registar (log) [privateKeyPkcs8Base64] nem passá-la ao agente/modelo.
 */
class GeneratedRemoteKeyPair(
    /** PKCS#8 DER em Base64. Guardar apenas encriptado. */
    val privateKeyPkcs8Base64: String,
    /** Linha completa para authorized_keys: "ecdsa-sha2-nistp256 AAAA... mika@nome". */
    val publicKeyLine: String,
    /** "SHA256:..." da chave pública, no formato do OpenSSH. */
    val fingerprint: String,
) {
    /** PEM PKCS#8, para adaptadores SSH que pedem PEM (ex. sshj loadKeys). Não registar em log. */
    fun privateKeyPem(): String = pemEncode("PRIVATE KEY", Base64.getDecoder().decode(privateKeyPkcs8Base64))

    // Sem toString gerado: evita vazar a chave privada num log acidental.
    override fun toString(): String = "GeneratedRemoteKeyPair(fingerprint=$fingerprint)"
}

object RemoteKeyPair {
    private const val ALGORITHM = "ecdsa-sha2-nistp256"
    private const val CURVE = "nistp256"

    fun generate(comment: String): GeneratedRemoteKeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val publicKey = pair.public as ECPublicKey
        val blob = openSshPublicBlob(publicKey)
        val safeComment = comment.replace(Regex("[^A-Za-z0-9@._\\-]"), "-").take(64).ifBlank { "mika" }
        return GeneratedRemoteKeyPair(
            privateKeyPkcs8Base64 = Base64.getEncoder().encodeToString(pair.private.encoded),
            publicKeyLine = "$ALGORITHM ${Base64.getEncoder().encodeToString(blob)} $safeComment",
            fingerprint = sha256Fingerprint(blob),
        )
    }

    /** Blob OpenSSH: string(algoritmo) + string(curva) + string(0x04||X||Y). */
    internal fun openSshPublicBlob(publicKey: ECPublicKey): ByteArray {
        val x = fixed32(publicKey.w.affineX)
        val y = fixed32(publicKey.w.affineY)
        val point = byteArrayOf(0x04) + x + y
        return sshString(ALGORITHM.toByteArray(Charsets.US_ASCII)) +
            sshString(CURVE.toByteArray(Charsets.US_ASCII)) +
            sshString(point)
    }

    /** Fingerprint no formato OpenSSH: "SHA256:" + base64(sha256(blob)) sem padding. */
    fun sha256Fingerprint(publicKeyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun sshString(bytes: ByteArray): ByteArray {
        val length = bytes.size
        return byteArrayOf(
            (length ushr 24).toByte(), (length ushr 16).toByte(),
            (length ushr 8).toByte(), length.toByte(),
        ) + bytes
    }

    private fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        require(unsigned.size <= 32) { "Coordenada EC maior que 32 bytes" }
        return ByteArray(32 - unsigned.size) + unsigned
    }
}

internal fun pemEncode(label: String, der: ByteArray): String {
    val body = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(der)
    return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
}
