package com.wangzan101.mika.interop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Camada de ferramentas do agente para interoperabilidade, pronta a
 * registar no core: `smart_home` (listar/ler livre, controlar com
 * confirmação do dono) e `django_channel` (presença, enviar mensagem
 * tipada, ler caixa de entrada).
 *
 * Porque não estão registadas já: o registo vive no módulo `core`
 * (AgentTool/ToolDef internos, Verb, prompts/tools/, goldens) e exige
 * compilar/testar — como followup/remote/vps_bridge ficaram. Passos
 * exactos em docs/interop-remoto-django.md. Esta classe é a fronteira
 * estável: um AgentTool fino no core delega para [handleSmartHome] /
 * [handleDjangoChannel].
 *
 * Segurança: os argumentos vêm do modelo, por isso NÃO existe argumento
 * "confirmed"/"force" — a confirmação é sempre do dono, via confirmer
 * injectado (diálogo UI/AskPort). Enviar mensagem ao django em nome do
 * dono também confirma primeiro ([confirmSend]); ler presença/caixa é
 * livre. Segredos nunca entram nem saem por aqui.
 */
class InteropToolApi(
    private val router: SmartHomeRouter,
    private val channel: DjangoChannel,
    private val confirmSend: (suspend (description: String) -> Boolean)? = null,
) {
    suspend fun handleSmartHome(args: JsonObject): JsonObject {
        return when (val action = args.str("action")) {
            "list" -> outcomeJson(router.list())
            "list_remote" -> outcomeJson(
                router.listRemote(args.str("node"), args.str("network_id")))
            "state" -> {
                val entity = args.str("entity_id")
                    ?: return error("Falta 'entity_id' (ex.: light.sala).")
                outcomeJson(router.state(entity, args.str("network_id"), args.str("node")))
            }
            "control" -> {
                val entity = args.str("entity_id")
                    ?: return error("Falta 'entity_id' (ex.: lock.porta).")
                val controlAction = args.str("control_action")
                    ?: return error(
                        "Falta 'control_action' (um de " +
                            "${InteropProtocol.ALLOWED_ACTIONS.sorted()}).")
                val params = args["params"]?.let {
                    runCatching { it.jsonObject }.getOrNull()
                } ?: JsonObject(emptyMap())
                outcomeJson(
                    router.control(
                        entity, controlAction, params,
                        args.str("network_id"), args.str("node"),
                    ),
                )
            }
            "check_task" -> {
                val taskId = args.str("task_id") ?: return error("Falta 'task_id'.")
                outcomeJson(router.checkTask(taskId))
            }
            else -> error(
                "Acção desconhecida: $action " +
                    "(list|list_remote|state|control|check_task).")
        }
    }

    suspend fun handleDjangoChannel(args: JsonObject): JsonObject {
        return try {
            when (val action = args.str("action")) {
                "presence" -> {
                    val presence = channel.djangoPresence()
                    buildJsonObject {
                        put("ok", true)
                        put("django_known", presence != null)
                        if (presence != null) {
                            put("device_id", presence.deviceId)
                            put("online", presence.online)
                            put("last_seen", presence.lastSeenEpochSec)
                        }
                    }
                }
                "send" -> {
                    val type = args.str("type") ?: return error("Falta 'type'.")
                    if (type == "confirmation") {
                        return error(
                            "Confirmações não se enviam por esta ferramenta: " +
                                "são decisão do dono na UI, nunca do agente.")
                    }
                    val subject = args.str("subject") ?: return error("Falta 'subject'.")
                    val body = args.str("body") ?: return error("Falta 'body'.")
                    val description =
                        "Enviar mensagem '$type' ao django: \"$subject\"?"
                    if (confirmSend?.invoke(description) != true) {
                        return buildJsonObject {
                            put("ok", false)
                            put("needs_confirmation", true)
                            put(
                                "error",
                                "Enviar em nome do dono exige confirmação dele " +
                                    "e não foi obtida. Mensagem NÃO enviada.",
                            )
                        }
                    }
                    val taskId = channel.send(type, subject, body, args.str("reply_to"))
                    buildJsonObject {
                        put("ok", true)
                        put("task_id", taskId)
                        put("note", "Enfileirada na ponte; entregue quando o django recolher.")
                    }
                }
                "inbox" -> buildJsonObject {
                    put("ok", true)
                    put("messages", buildJsonArray {
                        channel.inbox().forEach { message ->
                            add(buildJsonObject {
                                put("task_id", message.taskId)
                                put("message_id", message.messageId)
                                put("type", message.type)
                                put("subject", message.subject)
                                put("body", message.body)
                                message.replyTo?.let { put("reply_to", it) }
                                put("from", message.fromDevice)
                                if (message.type == "confirmation") {
                                    // Verificar antes de mostrar como decisão:
                                    // inválida é só texto, nunca aprovação.
                                    val err = channel.verifyConfirmation(message)
                                    put("confirmation_valid", err == null)
                                    if (err != null) put("confirmation_error", err)
                                    message.decision?.let { put("decision", it) }
                                    message.subjectId?.let { put("subject_id", it) }
                                }
                            })
                        }
                    })
                }
                "ack" -> {
                    val taskId = args.str("task_id") ?: return error("Falta 'task_id'.")
                    val message = channel.inbox().firstOrNull { it.taskId == taskId }
                        ?: return error("Mensagem não encontrada na caixa: $taskId")
                    channel.ack(message, args.str("note") ?: "")
                    buildJsonObject { put("ok", true); put("acked", taskId) }
                }
                else -> error(
                    "Acção desconhecida: $action (presence|send|inbox|ack).")
            }
        } catch (e: Exception) {
            error(e.message ?: "Canal django falhou.")
        }
    }

    private fun outcomeJson(outcome: RoutedOutcome): JsonObject = when (outcome) {
        is RoutedOutcome.Completed -> buildJsonObject {
            outcome.result.forEach { (k, v) -> put(k, v) }
            if ("ok" !in outcome.result) put("ok", true)
            outcome.viaNode?.let { put("via_node", it) }
        }
        is RoutedOutcome.ConfirmationDenied -> buildJsonObject {
            put("ok", false)
            put("needs_confirmation", true)
            put(
                "error",
                "O dono não confirmou: ${outcome.request.describe()} " +
                    "Nada foi executado.",
            )
        }
        is RoutedOutcome.NoRoute -> buildJsonObject {
            put("ok", false)
            put("no_route", true)
            put("error", outcome.reason)
        }
        is RoutedOutcome.TimedOut -> buildJsonObject {
            put("ok", false)
            put("timed_out", true)
            put("task_id", outcome.taskId)
            put("via_node", outcome.viaNode)
            put(
                "error",
                "Sem resposta do nó '${outcome.viaNode}' a tempo. NÃO repetir " +
                    "a acção: verificar depois com check_task ${outcome.taskId} " +
                    "(e agendar follow-up se ficar pendente).",
            )
        }
        is RoutedOutcome.Failed -> buildJsonObject {
            put("ok", false)
            put("error", outcome.reason)
            outcome.viaNode?.let { put("via_node", it) }
        }
    }

    private fun error(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.ifEmpty { null }
}
