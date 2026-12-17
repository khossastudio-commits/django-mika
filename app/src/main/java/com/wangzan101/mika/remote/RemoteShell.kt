package com.wangzan101.mika.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Transporte SSH para dispositivos remotos — interface limpa, implementação
 * substituível. A execução real é [JschRemoteShell] (mwiede/jsch); o probe
 * TCP continua a servir para testar alcance sem autenticar. Ver
 * SSH-REMOTO.md na raiz do projecto para a decisão completa.
 */

/** Resultado de testar alcance (sem autenticação, sem enviar segredo nenhum). */
data class RemoteProbeResult(
    val reachable: Boolean,
    /** Banner do servidor, ex. "SSH-2.0-OpenSSH_9.6". Null se não respondeu como SSH. */
    val sshBanner: String? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
)

data class RemoteExecResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val outputTruncated: Boolean = false,
    val durationMs: Long = 0L,
    /** Fingerprint da host key apresentada nesta ligação (para TOFU/registo). */
    val hostKeyFingerprint: String? = null,
)

/** Decisão sobre a host key apresentada, tomada ANTES de enviar qualquer credencial. */
enum class HostKeyDecision { ACCEPT, REJECT }

sealed class RemoteShellException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Transporte sem cliente SSH (só probe). Não é erro do utilizador. */
    class NotConfigured(message: String) : RemoteShellException(message)

    class Unreachable(message: String, cause: Throwable? = null) : RemoteShellException(message, cause)
    class AuthFailed(message: String) : RemoteShellException(message)

    /** A host key mudou desde o primeiro uso: possível MITM ou reinstalação. Nunca aceitar em silêncio. */
    class HostKeyMismatch(val pinned: String, val presented: String) :
        RemoteShellException("A host key mudou: esperada $pinned, apresentada $presented. Ligação recusada.")

    class HostKeyRejected(val presented: String) :
        RemoteShellException("Host key não aceite pelo utilizador ($presented). Ligação recusada antes da autenticação.")
}

/**
 * Política TOFU (trust on first use):
 * - sem fingerprint fixado → primeira vez: aceita só se [confirmFirstUse]
 *   aprovar (ou, sem callback, aceita e o chamador regista + avisa);
 * - fingerprint igual → aceita;
 * - fingerprint diferente → REJEITA sempre. Desfixar é acção explícita do
 *   utilizador nas definições, nunca automática.
 */
object TofuHostKeyPolicy {
    suspend fun decide(
        pinnedFingerprint: String?,
        presentedFingerprint: String,
        confirmFirstUse: (suspend (String) -> Boolean)? = null,
    ): HostKeyDecision = when {
        pinnedFingerprint == null ->
            if (confirmFirstUse?.invoke(presentedFingerprint) ?: true) HostKeyDecision.ACCEPT
            else HostKeyDecision.REJECT

        pinnedFingerprint == presentedFingerprint -> HostKeyDecision.ACCEPT
        else -> HostKeyDecision.REJECT
    }

    fun isMismatch(pinnedFingerprint: String?, presentedFingerprint: String): Boolean =
        pinnedFingerprint != null && pinnedFingerprint != presentedFingerprint
}

interface RemoteShell {
    /** Alcançável + a falar SSH? Não autentica, não envia segredos. */
    suspend fun probe(device: RemoteDevice, timeoutMs: Long = 5_000): RemoteProbeResult

    /**
     * Executa UM comando já classificado/confirmado pelo [RemoteDeviceService].
     *
     * Contrato obrigatório da implementação:
     * 1. verificar a host key via [hostKeyDecision] ANTES de autenticar;
     *    REJECT ⇒ abortar sem enviar credencial ([RemoteShellException.HostKeyRejected]
     *    ou [RemoteShellException.HostKeyMismatch]);
     * 2. respeitar [timeoutMs] (matar o canal/sessão) e [maxOutputBytes]
     *    (truncar e marcar [RemoteExecResult.outputTruncated]);
     * 3. nunca registar [secret] em log nem incluí-lo em mensagens de erro;
     * 4. ligar apenas a [RemoteDevice.host]:[RemoteDevice.port] registados.
     */
    suspend fun execute(
        device: RemoteDevice,
        secret: String?,
        command: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
        hostKeyDecision: suspend (presentedFingerprint: String) -> HostKeyDecision,
    ): RemoteExecResult
}

/**
 * Probe real sem dependências: liga TCP ao host:porta registado e lê o banner
 * SSH (o servidor fala primeiro no protocolo SSH). Prova alcance de rede
 * (ex.: tailnet activa) e que há um servidor SSH — não prova autenticação.
 */
class TcpBannerProbe : RemoteShell {
    override suspend fun probe(device: RemoteDevice, timeoutMs: Long): RemoteProbeResult =
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(device.host, device.port), timeoutMs.coerceIn(500, 30_000).toInt())
                    socket.soTimeout = timeoutMs.coerceIn(500, 30_000).toInt()
                    val buffer = ByteArray(255)
                    val read = socket.getInputStream().read(buffer)
                    val banner = if (read > 0) String(buffer, 0, read, Charsets.US_ASCII)
                        .lineSequence().firstOrNull()?.trim()?.take(128) else null
                    RemoteProbeResult(
                        reachable = true,
                        sshBanner = banner?.takeIf { it.startsWith("SSH-") },
                        latencyMs = System.currentTimeMillis() - started,
                        error = if (banner?.startsWith("SSH-") == true) null
                        else "Porta aberta mas sem banner SSH (resposta: ${banner ?: "vazia"}).",
                    )
                }
            } catch (e: IOException) {
                RemoteProbeResult(reachable = false, error = e.message ?: e.javaClass.simpleName)
            }
        }

    override suspend fun execute(
        device: RemoteDevice,
        secret: String?,
        command: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
        hostKeyDecision: suspend (String) -> HostKeyDecision,
    ): RemoteExecResult = throw RemoteShellException.NotConfigured(NOT_CONFIGURED_MESSAGE)

    companion object {
        const val NOT_CONFIGURED_MESSAGE =
            "Este transporte só faz probe de ligação; executar comandos usa o cliente SSH (JschRemoteShell)."
    }
}

/** Probe sem execução, para testes e diagnóstico de alcance. */
typealias UnavailableRemoteShell = TcpBannerProbe
