package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.action.ActionRisk
import com.wangzan101.mika.core.action.Risk as ApprovalRisk
import com.wangzan101.mika.core.followup.FollowUpKind
import com.wangzan101.mika.core.followup.FollowUpRequest
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.remote.RemoteConfirm
import com.wangzan101.mika.core.remote.RemoteConfirmRequest
import com.wangzan101.mika.core.remote.RemoteExecInfo
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Ferramenta `remote_device`: trabalhar nos computadores registados do
 * utilizador por SSH (ex.: via Tailscale). Leitura corre directo; o que
 * altera estado só corre com a confirmação do utilizador nesta chamada,
 * pedida pelo AskPort com o comando exacto — não existe argumento
 * "confirmed" e o modelo nunca se confirma a si próprio. Host key nova
 * também é mostrada e confirmada antes de qualquer credencial sair.
 *
 * Trabalho remoto longo/pendente liga-se aos follow-ups: timeout ou
 * confirmação em falta cria verificação futura nesta conversa (sem repetir
 * o comando às cegas), e o resultado diz o followUpId.
 */
internal object RemoteDeviceTool : AgentTool {
    override val verb = Verb.RemoteDevice
    override val risk = Risk.External
    override val approvalRisk = ApprovalRisk(ActionRisk.External)
    override val offScreen = true
    override val logged = true
    override val def = ToolDef("remote_device", Prompts.tool("remote_device"), mapOf(
        "action" to str("list (registered devices), test (reachability/SSH banner), or exec (run one command).",
            listOf("list", "test", "exec")),
        "device" to str("Registered device name or id, for test/exec. Only devices the user registered can be reached; you cannot add devices or hosts."),
        "command" to str("exec: the single shell command to run on that computer. Read-only commands run directly; anything that changes state needs the user's own confirmation in this call and is refused without it."),
        "timeoutSeconds" to int("exec: maximum seconds to wait, 1-120 (default 30). A timeout does not prove the command stopped on the computer.", 1, 120),
    ), listOf("action"))

    override fun available(ctx: ToolContext) = ctx.config.remoteDevices != null

    override fun readOnly(args: JsonObject): Boolean =
        (args["action"] as? kotlinx.serialization.json.JsonPrimitive)?.content in setOf("list", "test")

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val port = ctx.config.remoteDevices
            ?: return ToolExecution(okObj { put("ok", false); put("reason", "unavailable") })
        return when (val action = a.str("action") ?: "list") {
            "list" -> ToolExecution(okObj {
                put("devices", buildJsonArray {
                    port.list().forEach { device ->
                        add(buildJsonObject {
                            put("id", device.id)
                            put("name", device.name)
                            put("host", device.host)
                            put("port", device.port)
                            put("username", device.username)
                            put("auth", device.auth)
                            put("addressKind", device.addressKind)
                            device.warning?.let { put("warning", it) }
                            put("hostKeyPinned", device.hostKeyPinned)
                            device.hostKeyFingerprint?.let { put("hostKeyFingerprint", it) }
                            put("lastStatus", device.lastStatus)
                            device.lastConnectedAtMs?.let { put("lastConnectedAtMs", it) }
                        })
                    }
                })
                put("count", port.list().size)
            })

            "test" -> {
                val target = a.str("device", max = 200)
                    ?: return refused("missing_device", "device (registered name or id) is required for test.")
                val probe = port.test(target)
                ToolExecution(okObj {
                    put("ok", probe.reachable && probe.sshBanner != null)
                    put("reachable", probe.reachable)
                    probe.sshBanner?.let { put("sshBanner", it) }
                    probe.latencyMs?.let { put("latencyMs", it) }
                    probe.error?.let { put("error", it) }
                    probe.warning?.let { put("warning", it) }
                })
            }

            "exec" -> exec(a, ctx, port)
            else -> refused("invalid_action", "action must be list, test or exec.")
        }
    }

    private suspend fun exec(
        a: Args,
        ctx: ToolContext,
        port: com.wangzan101.mika.core.remote.RemoteDevicePort,
    ): ToolExecution {
        val target = a.str("device", max = 200)
            ?: return refused("missing_device", "device (registered name or id) is required for exec.")
        val command = a.str("command", max = 4096)
            ?: return refused("missing_command", "command is required for exec.")
        val timeoutMs = (a.int("timeoutSeconds", 1, 120) ?: DEFAULT_TIMEOUT_SECONDS) * 1000L
        val confirm = ctx.ask?.let { ask ->
            object : RemoteConfirm {
                override suspend fun confirmCommand(request: RemoteConfirmRequest): Boolean {
                    val prompt = buildString {
                        append("Executar neste computador?\n")
                        append("${request.username}@${request.host} (${request.deviceName})\n")
                        append("Comando: ${request.command}\n")
                        append("Motivo: ${request.reason}")
                        if (request.highRisk) append("\n⚠️ Comando destrutivo ou de administração.")
                    }
                    return ask.awaitAnswer(prompt, listOf("Executar", "Não executar")) == "Executar"
                }

                override suspend fun confirmHostKey(
                    deviceName: String,
                    host: String,
                    fingerprint: String,
                ): Boolean {
                    val prompt = "Primeira ligação SSH a $deviceName ($host).\n" +
                        "Fingerprint da host key:\n$fingerprint\n" +
                        "Confirme que é mesmo o seu computador (compare com ssh-keygen -lf no destino) antes de aceitar."
                    return ask.awaitAnswer(prompt, listOf("Aceitar host key", "Recusar")) == "Aceitar host key"
                }
            }
        }

        return when (val outcome = port.exec(target, command, timeoutMs, confirm)) {
            is RemoteExecInfo.Completed -> {
                val followUpId = if (outcome.timedOut) {
                    schedulePendingCheck(
                        ctx,
                        title = "Trabalho remoto pendente em $target",
                        detail = "Comando SSH em $target excedeu o tempo limite e pode ter continuado no computador. " +
                            "Comando: $command",
                        check = "Verificar no computador (remote_device test e leitura de estado, ex. ps) se o trabalho terminou; " +
                            "não repetir o comando sem confirmar o estado e, se alterar estado, sem confirmação nova do utilizador.",
                        irreversibleAction = null,
                        delayMinutes = TIMEOUT_CHECK_MINUTES,
                    )
                } else null
                ToolExecution(committed = outcome.exitCode == 0, content = okObj {
                    put("ok", outcome.exitCode == 0)
                    outcome.exitCode?.let { put("exitCode", it) }
                    put("stdout", outcome.stdout)
                    put("stderr", outcome.stderr)
                    put("timedOut", outcome.timedOut)
                    put("outputTruncated", outcome.outputTruncated)
                    put("durationMs", outcome.durationMs)
                    put("hostKeyPinnedNow", outcome.hostKeyPinnedNow)
                    outcome.warning?.let { put("warning", it) }
                    followUpId?.let {
                        put("followUpId", it)
                        put("message", "Timed out; the command may still be running on the computer. " +
                            "A follow-up check is scheduled — do not rerun it blindly.")
                    }
                })
            }

            is RemoteExecInfo.ConfirmationRequired -> {
                val followUpId = schedulePendingCheck(
                    ctx,
                    title = "Confirmação pendente: comando remoto em ${outcome.request.deviceName}",
                    detail = "Comando SSH não executado por falta de confirmação do utilizador. " +
                        "Destino: ${outcome.request.username}@${outcome.request.host}. Comando: ${outcome.request.command}. " +
                        "Motivo: ${outcome.request.reason}",
                    check = "Perguntar ao utilizador se quer executar este comando exacto; só executar com confirmação nova nesta conversa.",
                    irreversibleAction = "Executar comando remoto: ${outcome.request.command}",
                    delayMinutes = CONFIRMATION_CHECK_MINUTES,
                )
                ToolExecution(okObj {
                    put("ok", false)
                    put("needsConfirmation", true)
                    put("error", "Command needs the user's confirmation and no user is available in this task: " +
                        "${outcome.request.reason} Command NOT executed.")
                    followUpId?.let { put("followUpId", it) }
                })
            }

            is RemoteExecInfo.ConfirmationDenied -> ToolExecution(okObj {
                put("ok", false)
                put("confirmationDenied", true)
                put("error", "User refused the command. NOT executed: ${outcome.request.command}")
            })

            is RemoteExecInfo.Invalid -> refused("invalid", outcome.reason)
            is RemoteExecInfo.Failed -> ToolExecution(okObj {
                put("ok", false)
                put("errorKind", outcome.kind)
                put("error", outcome.error)
            })
        }
    }

    /**
     * Liga trabalho remoto pendente aos follow-ups desta conversa. Best-effort:
     * sem porta de follow-ups ou sem conversa, devolve null e o resultado da
     * ferramenta continua honesto sem prometer verificação.
     */
    private fun schedulePendingCheck(
        ctx: ToolContext,
        title: String,
        detail: String,
        check: String,
        irreversibleAction: String?,
        delayMinutes: Long,
    ): String? {
        val thread = ctx.config.conversationId ?: return null
        val followUps = ctx.config.followUps ?: return null
        return runCatching {
            followUps.create(
                thread,
                FollowUpRequest(
                    title = title.take(200),
                    detail = detail.take(4000),
                    kind = FollowUpKind.Verification,
                    dueAtMs = System.currentTimeMillis() + delayMinutes * 60_000,
                    checkInstruction = check.take(2000),
                    irreversibleAction = irreversibleAction?.take(500),
                    repeatIntervalMs = delayMinutes * 60_000,
                    maxAttempts = 3,
                ),
            ).record.id
        }.getOrNull()
    }

    private fun refused(reason: String, message: String) = ToolExecution(okObj {
        put("ok", false)
        put("reason", reason)
        put("error", message)
    })

    private const val DEFAULT_TIMEOUT_SECONDS = 30
    private const val TIMEOUT_CHECK_MINUTES = 15L
    private const val CONFIRMATION_CHECK_MINUTES = 60L
}
