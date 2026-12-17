package com.wangzan101.mika.remote

import kotlinx.coroutines.withTimeoutOrNull

/**
 * Orquestra registo + classificador + transporte, com as regras de segurança
 * num só sítio (UI e agente passam por aqui, nunca directo ao [RemoteShell]):
 *
 * - leitura (allowlist) executa directo;
 * - escrita/administração/desconhecido exige confirmação do utilizador
 *   através de [RemoteConfirmer] — sem confirmer, ou com recusa, NÃO executa;
 *   o modelo/agente nunca se confirma a si próprio (não há flag "confirmed");
 * - timeout e limite de output impostos aqui e no transporte;
 * - host key TOFU: primeira vez fixa o fingerprint e assinala-o no resultado;
 *   mudança ⇒ recusa e estado HOST_KEY_MISMATCH, sem actualizar o pin;
 * - só liga a endereços registados pelo utilizador; endereço público gera aviso.
 */

data class RemoteConfirmationRequest(
    val device: RemoteDevice,
    val command: String,
    val reason: String,
    val highRisk: Boolean,
)

/** Pergunta ao utilizador (diálogo na UI / AskPort do agente). Null/recusa = não executar. */
fun interface RemoteConfirmer {
    suspend fun confirm(request: RemoteConfirmationRequest): Boolean
}

sealed interface RemoteExecOutcome {
    data class Completed(
        val result: RemoteExecResult,
        val classification: CommandClassification,
        /** True se o fingerprint foi fixado agora (primeiro uso) — avisar o utilizador para o verificar. */
        val hostKeyPinnedNow: Boolean = false,
        val warning: String? = null,
    ) : RemoteExecOutcome

    /** Precisa de confirmação e não havia quem perguntar (ex.: tarefa sem utilizador presente). */
    data class ConfirmationRequired(val request: RemoteConfirmationRequest) : RemoteExecOutcome

    data class ConfirmationDenied(val request: RemoteConfirmationRequest) : RemoteExecOutcome
    data class Invalid(val reason: String) : RemoteExecOutcome
    data class Failed(val error: String, val kind: String) : RemoteExecOutcome
}

class RemoteDeviceService(
    private val store: RemoteDeviceStore,
    private val shell: RemoteShell = JschRemoteShell(),
    private val confirmer: RemoteConfirmer? = null,
    /** Confirmar fingerprint na primeira ligação. Null = TOFU clássico (aceita, fixa e avisa depois). */
    private val confirmFirstHostKey: (suspend (device: RemoteDevice, fingerprint: String) -> Boolean)? = null,
    /** Auditoria local encriptada (o quê/onde/quando/resultado). Null só em testes. */
    private val audit: RemoteAuditLog? = null,
) {
    fun list(): List<RemoteDevice> = store.devices.value

    fun add(
        name: String, host: String, port: Int = 22, username: String,
        authMethod: RemoteAuthMethod = RemoteAuthMethod.KEY, secret: String? = null,
    ): RemoteDevice = store.add(name, host, port, username, authMethod, secret)

    fun remove(id: String): Boolean = store.remove(id)

    /** Edição a partir do ecrã de definições (ver regras em [RemoteDeviceStore.edit]). */
    fun edit(
        id: String, name: String, host: String, port: Int, username: String,
        authMethod: RemoteAuthMethod, secret: String? = null,
    ): RemoteDevice = store.edit(id, name, host, port, username, authMethod, secret)

    /** Rotação explícita da chave do telemóvel para este dispositivo. */
    fun regenerateKey(id: String): RemoteDevice = store.regenerateKey(id)

    /** Auditoria local para o ecrã de definições (sem segredos nem output). */
    fun auditEntries(limit: Int = 50): List<RemoteAuditEntry> =
        audit?.entries()?.takeLast(limit)?.reversed().orEmpty()

    /** Desfixa a host key (acção explícita do utilizador, ex. após reinstalar o servidor). */
    fun forgetHostKey(id: String) {
        store.device(id)?.let { store.update(it.copy(hostKeyFingerprint = null)) }
    }

    /** Teste de ligação: alcance + banner SSH. Actualiza estado/última verificação. */
    suspend fun testConnection(idOrName: String): RemoteProbeResult {
        val device = store.device(idOrName)
            ?: return RemoteProbeResult(reachable = false, error = "Dispositivo não registado: $idOrName")
        val probe = shell.probe(device)
        val now = System.currentTimeMillis()
        store.update(
            device.copy(
                lastStatus = if (probe.reachable && probe.sshBanner != null)
                    RemoteDeviceStatus.REACHABLE else RemoteDeviceStatus.UNREACHABLE,
                lastStatusAtMs = now,
                lastConnectedAtMs = if (probe.reachable) now else device.lastConnectedAtMs,
            ),
        )
        return probe
    }

    suspend fun execute(
        idOrName: String,
        command: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        /** Confirmer desta chamada (ex.: AskPort da tarefa do agente); sobrepõe o da construção. */
        confirmerOverride: RemoteConfirmer? = null,
        /** Confirmação de host key na primeira ligação, desta chamada. */
        confirmFirstHostKeyOverride: (suspend (device: RemoteDevice, fingerprint: String) -> Boolean)? = null,
    ): RemoteExecOutcome {
        val device = store.device(idOrName)
            ?: return RemoteExecOutcome.Invalid("Dispositivo não registado: $idOrName. Registe-o primeiro nas definições.")
        val classification = CommandClassifier.classify(command)
        var confirmation = "not_needed"
        when (classification) {
            is CommandClassification.Invalid -> {
                audit(device, command, classification, "not_needed",
                    RemoteExecOutcome.Invalid(classification.reason))
                return RemoteExecOutcome.Invalid(classification.reason)
            }
            is CommandClassification.NeedsConfirmation -> {
                val request = RemoteConfirmationRequest(
                    device = device, command = command,
                    reason = classification.reason, highRisk = classification.highRisk,
                )
                val activeConfirmer = confirmerOverride ?: confirmer
                if (activeConfirmer == null) {
                    val outcome = RemoteExecOutcome.ConfirmationRequired(request)
                    audit(device, command, classification, "unavailable", outcome)
                    return outcome
                }
                if (!activeConfirmer.confirm(request)) {
                    val outcome = RemoteExecOutcome.ConfirmationDenied(request)
                    audit(device, command, classification, "denied", outcome)
                    return outcome
                }
                confirmation = "approved"
            }
            CommandClassification.ReadOnly -> Unit
        }

        val boundedTimeout = timeoutMs.coerceIn(1_000, MAX_TIMEOUT_MS)
        val boundedOutput = maxOutputBytes.coerceIn(1_024, MAX_OUTPUT_BYTES)
        var presentedFingerprint: String? = null
        return try {
            val result = withTimeoutOrNull(boundedTimeout + TRANSPORT_GRACE_MS) {
                shell.execute(
                    device = device,
                    secret = store.secretFor(device.id),
                    command = command,
                    timeoutMs = boundedTimeout,
                    maxOutputBytes = boundedOutput,
                ) { fingerprint ->
                    presentedFingerprint = fingerprint
                    if (TofuHostKeyPolicy.isMismatch(device.hostKeyFingerprint, fingerprint))
                        HostKeyDecision.REJECT
                    else TofuHostKeyPolicy.decide(device.hostKeyFingerprint, fingerprint) { fp ->
                        (confirmFirstHostKeyOverride ?: confirmFirstHostKey)?.invoke(device, fp) ?: true
                    }
                }
            } ?: run {
                val outcome = RemoteExecOutcome.Failed(
                    "Tempo limite excedido (${boundedTimeout / 1000}s) a executar em ${device.name}. " +
                        "O comando pode ter continuado no computador; verifique antes de repetir.",
                    "timeout",
                )
                audit(device, command, classification, confirmation, outcome,
                    hostKeyFingerprint = presentedFingerprint)
                return outcome
            }

            val fingerprint = result.hostKeyFingerprint ?: presentedFingerprint
            val pinnedNow = device.hostKeyFingerprint == null && fingerprint != null
            val now = System.currentTimeMillis()
            store.update(
                device.copy(
                    hostKeyFingerprint = device.hostKeyFingerprint ?: fingerprint,
                    lastConnectedAtMs = now,
                    lastStatus = RemoteDeviceStatus.CONNECTED,
                    lastStatusAtMs = now,
                ),
            )
            val completed = RemoteExecOutcome.Completed(
                result = truncate(result, boundedOutput),
                classification = classification,
                hostKeyPinnedNow = pinnedNow,
                warning = listOfNotNull(
                    device.publicAddressWarning,
                    if (pinnedNow) "Primeira ligação a ${device.name}: host key fixada ($fingerprint). " +
                        "Verifique-a no computador de destino (ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub)." else null,
                ).joinToString("\n").ifBlank { null },
            )
            audit(device, command, classification, confirmation, completed,
                hostKeyFingerprint = fingerprint)
            completed
        } catch (e: RemoteShellException.HostKeyMismatch) {
            markStatus(device, RemoteDeviceStatus.HOST_KEY_MISMATCH)
            RemoteExecOutcome.Failed(e.message ?: "Host key mudou.", "host_key_mismatch")
                .also { audit(device, command, classification, confirmation, it, e.presented) }
        } catch (e: RemoteShellException.HostKeyRejected) {
            // Rejeição por fingerprint diferente do fixado = mismatch, mesmo que o
            // adaptador só saiba dizer "rejeitado". Nunca actualizar o pin aqui.
            val mismatch = TofuHostKeyPolicy.isMismatch(device.hostKeyFingerprint, e.presented)
            if (mismatch) markStatus(device, RemoteDeviceStatus.HOST_KEY_MISMATCH)
            RemoteExecOutcome.Failed(
                if (mismatch) "A host key de ${device.name} mudou: esperada ${device.hostKeyFingerprint}, " +
                    "apresentada ${e.presented}. Ligação recusada; se reinstalou o servidor, desfixe a host key nas definições."
                else e.message ?: "Host key não aceite.",
                if (mismatch) "host_key_mismatch" else "host_key_rejected",
            ).also { audit(device, command, classification, confirmation, it, e.presented) }
        } catch (e: RemoteShellException.AuthFailed) {
            markStatus(device, RemoteDeviceStatus.AUTH_FAILED)
            RemoteExecOutcome.Failed(e.message ?: "Autenticação falhou.", "auth_failed")
                .also { audit(device, command, classification, confirmation, it, presentedFingerprint) }
        } catch (e: RemoteShellException.NotConfigured) {
            RemoteExecOutcome.Failed(e.message ?: "Cliente SSH não configurado.", "not_configured")
                .also { audit(device, command, classification, confirmation, it, presentedFingerprint) }
        } catch (e: RemoteShellException) {
            markStatus(device, RemoteDeviceStatus.UNREACHABLE)
            RemoteExecOutcome.Failed(e.message ?: "Falha de ligação.", "unreachable")
                .also { audit(device, command, classification, confirmation, it, presentedFingerprint) }
        }
    }

    /** Auditoria best-effort: falhar a registar nunca muda o resultado da execução. */
    private fun audit(
        device: RemoteDevice,
        command: String,
        classification: CommandClassification,
        confirmation: String,
        outcome: RemoteExecOutcome,
        hostKeyFingerprint: String? = null,
    ) {
        val log = audit ?: return
        runCatching {
            val completed = outcome as? RemoteExecOutcome.Completed
            val failed = outcome as? RemoteExecOutcome.Failed
            log.record(
                RemoteAuditEntry(
                    atMs = System.currentTimeMillis(),
                    deviceId = device.id,
                    deviceName = device.name,
                    host = device.host,
                    username = device.username,
                    commandPreview = RemoteAuditLog.commandPreview(command),
                    commandSha256 = RemoteAuditLog.commandHash(command),
                    classification = when (classification) {
                        CommandClassification.ReadOnly -> "read_only"
                        is CommandClassification.NeedsConfirmation -> "needs_confirmation"
                        is CommandClassification.Invalid -> "invalid"
                    },
                    highRisk = (classification as? CommandClassification.NeedsConfirmation)?.highRisk == true,
                    confirmation = confirmation,
                    outcome = when (outcome) {
                        is RemoteExecOutcome.Completed -> "completed"
                        is RemoteExecOutcome.ConfirmationRequired -> "confirmation_required"
                        is RemoteExecOutcome.ConfirmationDenied -> "confirmation_denied"
                        is RemoteExecOutcome.Invalid -> "invalid"
                        is RemoteExecOutcome.Failed -> "failed"
                    },
                    exitCode = completed?.result?.exitCode,
                    timedOut = completed?.result?.timedOut == true || failed?.kind == "timeout",
                    durationMs = completed?.result?.durationMs,
                    hostKeyFingerprint = hostKeyFingerprint ?: completed?.result?.hostKeyFingerprint,
                    errorKind = failed?.kind,
                ),
            )
        }
    }

    private fun markStatus(device: RemoteDevice, status: RemoteDeviceStatus) {
        runCatching {
            store.update(device.copy(lastStatus = status, lastStatusAtMs = System.currentTimeMillis()))
        }
    }

    /** Segunda linha de defesa: mesmo que o transporte ignore o limite, o agente não recebe output infinito. */
    private fun truncate(result: RemoteExecResult, maxBytes: Int): RemoteExecResult {
        fun clip(text: String): Pair<String, Boolean> {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return text to false
            return String(bytes, 0, maxBytes, Charsets.UTF_8) +
                "\n…[output truncado em $maxBytes bytes]" to true
        }
        val (stdout, stdoutCut) = clip(result.stdout)
        val (stderr, stderrCut) = clip(result.stderr)
        return result.copy(
            stdout = stdout, stderr = stderr,
            outputTruncated = result.outputTruncated || stdoutCut || stderrCut,
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val MAX_TIMEOUT_MS = 120_000L
        const val DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024
        const val MAX_OUTPUT_BYTES = 256 * 1024
        private const val TRANSPORT_GRACE_MS = 5_000L
    }
}
