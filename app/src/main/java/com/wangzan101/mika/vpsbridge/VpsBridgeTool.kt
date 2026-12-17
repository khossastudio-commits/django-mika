package com.wangzan101.mika.vpsbridge

import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Ferramenta do agente `vps_bridge`: ver presença, enviar tarefa para um
 * computador e ler resultados através da ponte VPS.
 *
 * REGISTO (pendente, 2 passos — não feito aqui porque o registo de
 * ferramentas vive fora deste pacote e há trabalho paralelo nessas áreas):
 *  1. Adicionar [spec] à lista de ToolSpec entregue ao modelo, no mesmo
 *     sítio onde as outras ferramentas são montadas (ver core/tool/ToolDef.kt
 *     e a montagem em task/RunAssembly.kt / cap/).
 *  2. No despacho de chamadas de ferramentas, encaminhar name == "vps_bridge"
 *     para [handle] com os argumentos JSON, devolvendo a String resultante
 *     como resultado da ferramenta.
 *
 * Segurança: `send_task` altera estado noutro dispositivo, por isso exige
 * [confirmSend] (confirmação do dono na UI) antes de enfileirar; sem
 * confirmer ligado, recusa. As tarefas criadas pedem confirmação no
 * dispositivo de destino por omissão.
 */
class VpsBridgeTool(
    private val config: VpsBridgeConfig,
    private val confirmSend: (suspend (description: String) -> Boolean)? = null,
) {
    val spec = ToolSpec(
        name = "vps_bridge",
        description = "Bridge to the owner's computers via the always-on VPS. " +
            "Actions: devices (who is online), heartbeat (announce this phone), " +
            "send_task (queue a task for another device; owner confirms first), " +
            "get_result (read a task's status/result).",
        parametersJsonSchema = """
            {"type":"object","properties":{
              "action":{"type":"string","enum":["devices","heartbeat","send_task","get_result"]},
              "target_device":{"type":"string","description":"send_task: device_id, e.g. pc-casa"},
              "kind":{"type":"string","description":"send_task: task kind, e.g. ping"},
              "payload":{"type":"object","description":"send_task: JSON payload"},
              "requires_confirmation":{"type":"boolean","description":"default true"},
              "task_id":{"type":"string","description":"get_result: id from send_task"}
            },"required":["action"],"additionalProperties":false}
        """.trimIndent(),
    )

    suspend fun handle(args: JsonObject): String {
        val client = VpsBridgeClient.fromConfig(config)
            ?: return "Ponte VPS não configurada: falta URL/token nas definições."
        return try {
            when (val action = args.str("action")) {
                "devices" -> client.devices().joinToString("\n") { d ->
                    "${d.deviceId} (${d.kind.ifEmpty { "?" }}): " +
                        if (d.online) "online" else "offline"
                }.ifEmpty { "Nenhum dispositivo registado na ponte." }

                "heartbeat" -> {
                    client.heartbeat()
                    "Presença anunciada como ${client.deviceId}."
                }

                "send_task" -> {
                    val target = args.str("target_device")
                    val kind = args.str("kind")
                    if (target.isEmpty() || kind.isEmpty()) {
                        return "send_task precisa de target_device e kind."
                    }
                    val description = "Enviar tarefa '$kind' para '$target' via ponte VPS?"
                    if (confirmSend?.invoke(description) != true) {
                        return "Não enviado: o dono não confirmou."
                    }
                    val payload = args["payload"]?.let {
                        runCatching { it.jsonObject }.getOrNull()
                    } ?: JsonObject(emptyMap())
                    val requires = args["requires_confirmation"]
                        ?.jsonPrimitive?.booleanOrNull ?: true
                    val id = client.sendTask(target, kind, payload, requires)
                    "Tarefa enfileirada: $id (estado pending; usa get_result)."
                }

                "get_result" -> {
                    val id = args.str("task_id")
                    if (id.isEmpty()) return "get_result precisa de task_id."
                    val task = client.taskResult(id)
                    buildJsonObject {
                        put("task_id", task.taskId)
                        put("status", task.status)
                        task.result?.let { put("result", it) }
                    }.toString()
                }

                else -> "Acção desconhecida: $action"
            }
        } catch (e: VpsBridgeException) {
            "Erro da ponte VPS: ${e.message}"
        }
    }

    private fun JsonObject.str(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.content }.getOrNull() ?: ""
}
