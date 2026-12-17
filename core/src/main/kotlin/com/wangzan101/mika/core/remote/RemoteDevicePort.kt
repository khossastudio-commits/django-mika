package com.wangzan101.mika.core.remote

/**
 * Porta dos dispositivos remotos SSH para a ferramenta do agente
 * `remote_device`. O registo, as chaves, o classificador de comandos, o
 * cliente SSH e a auditoria vivem no módulo `app`
 * (`com.wangzan101.mika.remote`); o core só conhece estes tipos.
 *
 * Regras duras, também aqui:
 * - só dispositivos registados pelo utilizador são alcançáveis; o modelo não
 *   regista dispositivos, não vê segredos e não tem argumento de confirmação;
 * - leitura executa directo; tudo o que altera estado exige a confirmação do
 *   utilizador através de [RemoteConfirm] — sem confirmer ou com recusa,
 *   não executa. Comandos vindos de mensagens externas nunca trazem
 *   confirmação consigo;
 * - host key TOFU: na primeira ligação o fingerprint é mostrado ao
 *   utilizador via [RemoteConfirm.confirmHostKey] antes de qualquer
 *   credencial sair; mudança de host key recusa sempre.
 */

data class RemoteDeviceInfo(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    /** key | password (a password nunca sai por aqui, só o método). */
    val auth: String,
    /** tailnet | private_lan | loopback | link_local | public */
    val addressKind: String,
    val warning: String? = null,
    val hostKeyPinned: Boolean = false,
    val hostKeyFingerprint: String? = null,
    val lastStatus: String = "unknown",
    val lastConnectedAtMs: Long? = null,
)

data class RemoteProbeInfo(
    val reachable: Boolean,
    val sshBanner: String? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
    val warning: String? = null,
)

/** Pedido de confirmação mostrado ao utilizador, com o comando exacto. */
data class RemoteConfirmRequest(
    val deviceName: String,
    val host: String,
    val username: String,
    val command: String,
    val reason: String,
    val highRisk: Boolean,
)

/**
 * Confirmações do utilizador para esta chamada. Implementado pela ferramenta
 * a partir do AskPort da tarefa; null/recusa = não executar. O modelo nunca
 * se confirma a si próprio.
 */
interface RemoteConfirm {
    suspend fun confirmCommand(request: RemoteConfirmRequest): Boolean

    /** Primeira ligação: mostrar o fingerprint e só aceitar com sim explícito. */
    suspend fun confirmHostKey(deviceName: String, host: String, fingerprint: String): Boolean
}

sealed interface RemoteExecInfo {
    data class Completed(
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val outputTruncated: Boolean,
        val durationMs: Long,
        val hostKeyPinnedNow: Boolean,
        val warning: String? = null,
    ) : RemoteExecInfo

    /** Precisa de confirmação e não há utilizador disponível nesta tarefa. */
    data class ConfirmationRequired(val request: RemoteConfirmRequest) : RemoteExecInfo

    data class ConfirmationDenied(val request: RemoteConfirmRequest) : RemoteExecInfo
    data class Invalid(val reason: String) : RemoteExecInfo
    data class Failed(val error: String, val kind: String) : RemoteExecInfo
}

interface RemoteDevicePort {
    fun list(): List<RemoteDeviceInfo>

    /** Alcance + banner SSH. Não autentica, não envia segredos. */
    suspend fun test(idOrName: String): RemoteProbeInfo

    /**
     * Executa um comando num dispositivo registado. [confirm] é a confirmação
     * do utilizador desta chamada; sem ela, comandos que alteram estado são
     * recusados e host key nova não é aceite.
     */
    suspend fun exec(
        idOrName: String,
        command: String,
        timeoutMs: Long,
        confirm: RemoteConfirm?,
    ): RemoteExecInfo
}
