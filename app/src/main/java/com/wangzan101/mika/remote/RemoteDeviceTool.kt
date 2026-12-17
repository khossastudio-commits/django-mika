package com.wangzan101.mika.remote

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * API JSON `remote_device` (list/test/exec) sobre o serviço, para UI/testes.
 * A ferramenta do agente vive no core (`RemoteDeviceTool`, porta
 * `RemoteDevicePort`, adaptador `LocalRemoteDevicePort`) com confirmação via
 * AskPort; esta API partilha as mesmas regras do serviço.
 *
 * Segurança: os argumentos vêm do modelo, por isso NÃO existe argumento
 * "confirmed"/"force" — a confirmação é sempre do utilizador, via
 * [RemoteConfirmer] injectado na construção. Segredos nunca entram nem saem
 * por aqui (listar não mostra chave/password; executar não as recebe).
 */
class RemoteDeviceToolApi(private val service: RemoteDeviceService) {

    suspend fun handle(args: JsonObject): JsonObject {
        val action = args.str("action") ?: return error("Falta 'action' (list|test|exec).")
        return when (action) {
            "list" -> buildJsonObject {
                put("ok", true)
                put("devices", buildJsonArray {
                    service.list().forEach { device -> add(deviceJson(device)) }
                })
            }

            "test" -> {
                val target = args.str("device") ?: return error("Falta 'device' (nome ou id registado).")
                val probe = service.testConnection(target)
                buildJsonObject {
                    put("ok", probe.reachable && probe.sshBanner != null)
                    put("reachable", probe.reachable)
                    probe.sshBanner?.let { put("ssh_banner", it) }
                    probe.latencyMs?.let { put("latency_ms", it) }
                    probe.error?.let { put("error", it) }
                    service.list().firstOrNull { it.id == target || it.name.equals(target, true) }
                        ?.publicAddressWarning?.let { put("warning", it) }
                }
            }

            "exec" -> {
                val target = args.str("device") ?: return error("Falta 'device' (nome ou id registado).")
                val command = args.str("command") ?: return error("Falta 'command'.")
                val timeoutSeconds = (args["timeout_seconds"] as? JsonPrimitive)?.intOrNull
                when (val outcome = service.execute(
                    idOrName = target,
                    command = command,
                    timeoutMs = timeoutSeconds?.times(1000L) ?: RemoteDeviceService.DEFAULT_TIMEOUT_MS,
                )) {
                    is RemoteExecOutcome.Completed -> buildJsonObject {
                        put("ok", outcome.result.exitCode == 0)
                        outcome.result.exitCode?.let { put("exit_code", it) }
                        put("stdout", outcome.result.stdout)
                        put("stderr", outcome.result.stderr)
                        put("timed_out", outcome.result.timedOut)
                        put("output_truncated", outcome.result.outputTruncated)
                        put("duration_ms", outcome.result.durationMs)
                        put("host_key_pinned_now", outcome.hostKeyPinnedNow)
                        outcome.warning?.let { put("warning", it) }
                    }

                    is RemoteExecOutcome.ConfirmationRequired -> buildJsonObject {
                        put("ok", false)
                        put("needs_confirmation", true)
                        put("error", "Comando precisa de confirmação do utilizador e não há utilizador disponível: " +
                            "${outcome.request.reason} Comando NÃO executado.")
                    }

                    is RemoteExecOutcome.ConfirmationDenied -> buildJsonObject {
                        put("ok", false)
                        put("confirmation_denied", true)
                        put("error", "Utilizador recusou o comando. NÃO executado: ${outcome.request.command}")
                    }

                    is RemoteExecOutcome.Invalid -> error(outcome.reason)
                    is RemoteExecOutcome.Failed -> buildJsonObject {
                        put("ok", false)
                        put("error_kind", outcome.kind)
                        put("error", outcome.error)
                    }
                }
            }

            else -> error("Acção desconhecida: $action (use list|test|exec).")
        }
    }

    private fun deviceJson(device: RemoteDevice): JsonObject = buildJsonObject {
        put("id", device.id)
        put("name", device.name)
        put("host", device.host)
        put("port", device.port)
        put("username", device.username)
        put("auth", device.authMethod.name.lowercase())
        put("address_kind", device.addressKind.name.lowercase())
        device.publicAddressWarning?.let { put("warning", it) }
        put("host_key_pinned", device.hostKeyFingerprint != null)
        device.hostKeyFingerprint?.let { put("host_key_fingerprint", it) }
        put("last_status", device.lastStatus.name.lowercase())
        device.lastConnectedAtMs?.let { put("last_connected_at_ms", it) }
        // Sem publicKeyLine aqui: o agente não precisa dela; a UI lê do store.
    }

    private fun error(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    companion object {
        const val TOOL_NAME = "remote_device"

        /** Descrição + schema para o registo em core (ToolDef). Sem campo de confirmação, de propósito. */
        const val DESCRIPTION =
            "Work on the user's own registered remote computers over SSH (e.g. via Tailscale). " +
                "action=list shows registered devices; action=test checks reachability/SSH banner; " +
                "action=exec runs one command. Read-only commands run directly; anything that changes " +
                "state requires the user's own confirmation and is refused without it. " +
                "Only devices the user registered can be reached."

        val PARAMETERS_JSON_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["list", "test", "exec"]},
                "device": {"type": "string", "description": "Registered device name or id (test/exec)."},
                "command": {"type": "string", "description": "Single shell command to run on the device (exec)."},
                "timeout_seconds": {"type": "integer", "minimum": 1, "maximum": 120}
              },
              "required": ["action"],
              "additionalProperties": false
            }
        """.trimIndent()
    }
}
