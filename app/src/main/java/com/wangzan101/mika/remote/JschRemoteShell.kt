package com.wangzan101.mika.remote

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * Execução SSH real via mwiede/jsch (fork mantido do JSch, Java 8, jar único,
 * sem dependências transitivas — ver SSH-REMOTO.md para a avaliação completa).
 *
 * Segurança, por construção:
 * - Host key verificada ANTES de qualquer credencial sair do telemóvel, em
 *   duas fases: a primeira ligação só captura o fingerprint e aborta no
 *   repositório (sem autenticação); a decisão TOFU do serviço corre fora do
 *   protocolo; só com ACCEPT abre a segunda ligação, cujo repositório só
 *   aceita exactamente aquele fingerprint. Mudança entre fases ⇒ recusa.
 * - Algoritmos restringidos ao que o Android 8 (API 26) consegue fazer sem
 *   BouncyCastle: ECDH NIST + DH grupo14+, host keys ECDSA/RSA-SHA2, AES-GCM/
 *   CTR, HMAC-SHA2. Nada de Ed25519/curve25519 (exigem Java 11/15 ou BC),
 *   nada de algoritmos fracos (3DES/RC4/MD5/SHA1) nem compressão.
 * - Chave privada só em memória, convertida para formato OpenSSH quando é a
 *   ECDSA P-256 gerada no telemóvel; nunca escrita em disco nem em log.
 *   Password idem (método secundário; preferir chave).
 * - Sem UserInfo interactivo: keyboard-interactive desligado, nenhum prompt
 *   escondido pode pedir/aceitar o que quer que seja.
 * - Timeout total, output com tecto por stream (excesso é drenado e marcado
 *   truncado, para o canal não bloquear), disconnect sempre, cancelamento da
 *   coroutine fecha canal e sessão.
 */
class JschRemoteShell(
    private val probeDelegate: RemoteShell = TcpBannerProbe(),
) : RemoteShell {

    override suspend fun probe(device: RemoteDevice, timeoutMs: Long): RemoteProbeResult =
        probeDelegate.probe(device, timeoutMs)

    override suspend fun execute(
        device: RemoteDevice,
        secret: String?,
        command: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
        hostKeyDecision: suspend (presentedFingerprint: String) -> HostKeyDecision,
    ): RemoteExecResult = withContext(Dispatchers.IO) {
        val startedMs = System.currentTimeMillis()
        val deadlineMs = startedMs + timeoutMs.coerceAtLeast(1_000)

        // Fase 1: capturar a host key sem enviar credencial nenhuma.
        val presented = captureHostKey(device, remainingMs(deadlineMs))
            ?: throw RemoteShellException.Unreachable(
                "Não foi possível obter a host key de ${device.name} (${device.host}:${device.port}). " +
                    "Verifique se o computador está ligado, o sshd a correr e a rede/Tailscale activa.",
            )
        val fingerprint = RemoteKeyPair.sha256Fingerprint(presented)
        if (hostKeyDecision(fingerprint) == HostKeyDecision.REJECT) {
            throw RemoteShellException.HostKeyRejected(fingerprint)
        }
        currentCoroutineContext().ensureActive()

        // Fase 2: ligar a sério, aceitando só o fingerprint aprovado.
        runCommand(device, secret, command, deadlineMs, maxOutputBytes, fingerprint, startedMs)
    }

    /**
     * Liga só até à troca de chaves: o repositório regista o blob da host key
     * e responde NOT_INCLUDED, por isso o JSch aborta antes da autenticação.
     * Devolve o blob, ou null se nem lá chegou (inalcançável/sem SSH).
     */
    private fun captureHostKey(device: RemoteDevice, timeoutMs: Long): ByteArray? {
        val captured = AtomicReference<ByteArray?>()
        val jsch = JSch()
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                captured.set(key.copyOf())
                return HostKeyRepository.NOT_INCLUDED
            }

            override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
            override fun remove(host: String, type: String) = Unit
            override fun remove(host: String, type: String, key: ByteArray) = Unit
            override fun getKnownHostsRepositoryID(): String = "mika-tofu-capture"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String, type: String): Array<HostKey> = emptyArray()
        }
        var session: Session? = null
        return try {
            session = newSession(jsch, device)
            session.connect(connectTimeoutMs(timeoutMs))
            captured.get()
        } catch (e: JSchException) {
            // Esperado: "UnknownHostKey" depois de capturar. Sem captura = falha real.
            captured.get()
        } catch (e: Exception) {
            captured.get()
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    private suspend fun runCommand(
        device: RemoteDevice,
        secret: String?,
        command: String,
        deadlineMs: Long,
        maxOutputBytes: Int,
        approvedFingerprint: String,
        startedMs: Long,
    ): RemoteExecResult {
        val jsch = JSch()
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String, key: ByteArray): Int =
                if (RemoteKeyPair.sha256Fingerprint(key) == approvedFingerprint)
                    HostKeyRepository.OK else HostKeyRepository.CHANGED

            override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
            override fun remove(host: String, type: String) = Unit
            override fun remove(host: String, type: String, key: ByteArray) = Unit
            override fun getKnownHostsRepositoryID(): String = "mika-tofu-pinned"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String, type: String): Array<HostKey> = emptyArray()
        }

        var session: Session? = null
        var channel: ChannelExec? = null
        try {
            when (device.authMethod) {
                RemoteAuthMethod.KEY -> {
                    val keyBytes = privateKeyBytes(device, secret)
                        ?: throw RemoteShellException.AuthFailed(
                            "Sem chave privada guardada para ${device.name}. Registe o dispositivo outra vez.",
                        )
                    try {
                        jsch.addIdentity("mika-${device.id}", keyBytes, publicKeyBytes(device), null)
                    } finally {
                        keyBytes.fill(0)
                    }
                }
                RemoteAuthMethod.PASSWORD -> Unit // password vai na sessão, abaixo
            }

            session = newSession(jsch, device)
            if (device.authMethod == RemoteAuthMethod.PASSWORD) {
                if (secret.isNullOrEmpty()) throw RemoteShellException.AuthFailed(
                    "Sem password guardada para ${device.name}.",
                )
                session.setPassword(secret)
            }
            session.connect(connectTimeoutMs(remainingMs(deadlineMs)))

            val exec = (session.openChannel("exec") as ChannelExec).also { channel = it }
            val stdout = BoundedOutput(maxOutputBytes)
            val stderr = BoundedOutput(maxOutputBytes)
            exec.setCommand(command)
            exec.setInputStream(null)
            exec.setOutputStream(stdout)
            exec.setErrStream(stderr)
            exec.connect(connectTimeoutMs(remainingMs(deadlineMs)))

            var timedOut = false
            while (!exec.isClosed) {
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() >= deadlineMs) {
                    timedOut = true
                    break
                }
                Thread.sleep(POLL_MS)
            }
            val exitCode = exec.exitStatus.takeIf { it >= 0 && !timedOut }
            return RemoteExecResult(
                exitCode = exitCode,
                stdout = stdout.text(),
                stderr = stderr.text(),
                timedOut = timedOut,
                outputTruncated = stdout.truncated || stderr.truncated,
                durationMs = System.currentTimeMillis() - startedMs,
                hostKeyFingerprint = approvedFingerprint,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteShellException) {
            throw e
        } catch (e: JSchException) {
            throw mapJschFailure(device, e, approvedFingerprint)
        } catch (e: IOException) {
            throw RemoteShellException.Unreachable(
                "Falha de rede a falar com ${device.name}: ${e.message ?: e.javaClass.simpleName}", e,
            )
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session?.disconnect() }
        }
    }

    private fun newSession(jsch: JSch, device: RemoteDevice): Session =
        jsch.getSession(device.username, device.host, device.port).apply {
            setConfig("StrictHostKeyChecking", "yes")
            // Só algoritmos que o Android 8 faz sem BouncyCastle, e fortes.
            setConfig("kex", KEX_ALGORITHMS)
            setConfig("server_host_key", HOST_KEY_ALGORITHMS)
            setConfig("cipher.s2c", CIPHER_ALGORITHMS)
            setConfig("cipher.c2s", CIPHER_ALGORITHMS)
            setConfig("mac.s2c", MAC_ALGORITHMS)
            setConfig("mac.c2s", MAC_ALGORITHMS)
            setConfig("compression.s2c", "none")
            setConfig("compression.c2s", "none")
            setConfig(
                "PreferredAuthentications",
                if (device.authMethod == RemoteAuthMethod.KEY) "publickey" else "password",
            )
            // Sem prompts: nada de keyboard-interactive nem UserInfo.
            setConfig("MaxAuthTries", "1")
            timeout = CONNECT_TIMEOUT_MS
            serverAliveInterval = SERVER_ALIVE_MS
            serverAliveCountMax = 2
        }

    private fun mapJschFailure(
        device: RemoteDevice,
        e: JSchException,
        approvedFingerprint: String,
    ): RemoteShellException {
        val message = e.message.orEmpty()
        return when {
            message.contains("HostKey has been changed", ignoreCase = true) ||
                message.contains("REMOTE HOST IDENTIFICATION HAS CHANGED", ignoreCase = true) ->
                RemoteShellException.HostKeyRejected(approvedFingerprint)

            message.contains("Auth fail", ignoreCase = true) ||
                message.contains("auth cancel", ignoreCase = true) ||
                message.contains("Permission denied", ignoreCase = true) ->
                RemoteShellException.AuthFailed(
                    "Autenticação recusada em ${device.name} para o utilizador ${device.username}. " +
                        if (device.authMethod == RemoteAuthMethod.KEY)
                            "Confirme que a chave pública do Mika está em ~/.ssh/authorized_keys desse utilizador (permissões 700 em ~/.ssh, 600 no ficheiro)."
                        else "Confirme a password guardada; prefira autenticação por chave.",
                )

            message.contains("invalid privatekey", ignoreCase = true) ->
                RemoteShellException.AuthFailed(
                    "A chave privada guardada para ${device.name} não foi aceite pelo cliente SSH. " +
                        "Gere um par novo no Mika e instale a pública outra vez.",
                )

            else -> RemoteShellException.Unreachable(
                "Não foi possível ligar a ${device.name} (${device.host}:${device.port}): " +
                    message.ifBlank { e.javaClass.simpleName } +
                    ". Verifique rede/Tailscale, sshd e porta.",
                e,
            )
        }
    }

    private fun remainingMs(deadlineMs: Long): Long =
        (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1_000)

    private fun connectTimeoutMs(remainingMs: Long): Int =
        remainingMs.coerceIn(1_000, CONNECT_TIMEOUT_MS.toLong()).toInt()

    /** Output com tecto: guarda até [limit] bytes e drena o resto para o canal não bloquear. */
    private class BoundedOutput(private val limit: Int) : OutputStream() {
        private val buffer = ByteArrayOutputStream()
        var truncated: Boolean = false
            private set

        @Synchronized
        override fun write(b: Int) {
            if (buffer.size() < limit) buffer.write(b) else truncated = true
        }

        @Synchronized
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val room = limit - buffer.size()
            when {
                room <= 0 -> truncated = true
                length <= room -> buffer.write(bytes, offset, length)
                else -> {
                    buffer.write(bytes, offset, room)
                    truncated = true
                }
            }
        }

        @Synchronized
        fun text(): String = buffer.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val SERVER_ALIVE_MS = 10_000
        private const val POLL_MS = 50L

        // ECDH NIST e DH grupo14+ são o que o JCA do Android 8 oferece;
        // curve25519/Ed25519 exigiriam Java 11/15 ou BouncyCastle.
        private const val KEX_ALGORITHMS =
            "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
                "diffie-hellman-group14-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512"
        private const val HOST_KEY_ALGORITHMS =
            "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256"
        private const val CIPHER_ALGORITHMS =
            "aes256-gcm@openssh.com,aes128-gcm@openssh.com,aes256-ctr,aes192-ctr,aes128-ctr"
        private const val MAC_ALGORITHMS =
            "hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com,hmac-sha2-256,hmac-sha2-512"

        /**
         * Bytes da chave privada para o JSch. A chave gerada no telemóvel está
         * guardada em PKCS#8 Base64; converte-se para o formato OpenSSH
         * (ecdsa-sha2-nistp256) que o JSch lê sem ambiguidade, usando o ponto
         * público da linha authorized_keys registada. Chaves importadas em PEM/
         * OpenSSH passam tal como estão. Null = sem chave utilizável.
         */
        internal fun privateKeyBytes(device: RemoteDevice, secret: String?): ByteArray? {
            val raw = secret?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (raw.contains("-----BEGIN")) return raw.toByteArray(Charsets.US_ASCII)
            val der = runCatching { Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
            val openSsh = openSshEcdsaPrivateKey(der, device.publicKeyLine)
            if (openSsh != null) return openSsh
            return pemEncode("PRIVATE KEY", der).toByteArray(Charsets.US_ASCII)
        }

        internal fun publicKeyBytes(device: RemoteDevice): ByteArray? =
            device.publicKeyLine?.split(' ')?.getOrNull(1)
                ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }

        /**
         * PKCS#8 EC P-256 + linha pública → PEM "OPENSSH PRIVATE KEY" sem
         * encriptação (a protecção é o ficheiro encriptado do store; isto só
         * existe em memória durante a ligação). Null se não for P-256 ou a
         * linha pública não corresponder.
         */
        internal fun openSshEcdsaPrivateKey(pkcs8Der: ByteArray, publicKeyLine: String?): ByteArray? {
            val publicBlob = publicKeyLine?.split(' ')?.getOrNull(1)
                ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() } ?: return null
            val privateKey = runCatching {
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der)) as ECPrivateKey
            }.getOrNull() ?: return null
            // Ponto público (0x04||X||Y) é o último campo do blob OpenSSH.
            val point = readSshString(publicBlob, readSshStringEnd(publicBlob, readSshStringEnd(publicBlob, 0) ?: return null) ?: return null)
                ?: return null
            if (point.size != 65 || point[0].toInt() != 0x04) return null

            val check = 0x4d494b41 // "MIKA"; os dois checkints têm de ser iguais
            val privateSection = ByteArrayOutputStream().apply {
                writeInt(check); writeInt(check)
                writeSshString("ecdsa-sha2-nistp256")
                writeSshString("nistp256")
                writeSshString(point)
                writeMpint(privateKey.s.toByteArray())
                writeSshString("mika")
                var pad = 1
                while (size() % 8 != 0) write(pad++)
            }.toByteArray()

            val body = ByteArrayOutputStream().apply {
                write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
                writeSshString("none") // cipher
                writeSshString("none") // kdf
                writeSshString(ByteArray(0)) // kdfoptions
                writeInt(1) // nkeys
                writeSshString(publicBlob)
                writeSshString(privateSection)
            }.toByteArray()
            return pemEncode("OPENSSH PRIVATE KEY", body).toByteArray(Charsets.US_ASCII)
        }

        private fun readSshStringEnd(blob: ByteArray, offset: Int): Int? {
            if (offset + 4 > blob.size) return null
            val length = ((blob[offset].toInt() and 0xff) shl 24) or
                ((blob[offset + 1].toInt() and 0xff) shl 16) or
                ((blob[offset + 2].toInt() and 0xff) shl 8) or
                (blob[offset + 3].toInt() and 0xff)
            val end = offset + 4 + length
            return if (length >= 0 && end <= blob.size) end else null
        }

        private fun readSshString(blob: ByteArray, offset: Int): ByteArray? {
            val end = readSshStringEnd(blob, offset) ?: return null
            return blob.copyOfRange(offset + 4, end)
        }

        private fun ByteArrayOutputStream.writeInt(value: Int) {
            write(value ushr 24); write(value ushr 16); write(value ushr 8); write(value)
        }

        private fun ByteArrayOutputStream.writeSshString(value: String) =
            writeSshString(value.toByteArray(Charsets.US_ASCII))

        private fun ByteArrayOutputStream.writeSshString(value: ByteArray) {
            writeInt(value.size); write(value)
        }

        private fun ByteArrayOutputStream.writeMpint(value: ByteArray) {
            var bytes = value
            while (bytes.size > 1 && bytes[0].toInt() == 0 && (bytes[1].toInt() and 0x80) == 0) {
                bytes = bytes.copyOfRange(1, bytes.size)
            }
            if (bytes.isNotEmpty() && (bytes[0].toInt() and 0x80) != 0) bytes = byteArrayOf(0) + bytes
            writeSshString(bytes)
        }
    }
}
