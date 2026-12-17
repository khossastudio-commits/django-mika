package com.wangzan101.mika.vpsbridge

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Processamento de tarefas recebidas da ponte — nunca cego.
 *
 * Regras:
 *  - Tarefa com requires_confirmation=true, ou de tipo fora da lista de
 *    leitura [READ_ONLY_KINDS], só executa depois de [TaskConfirmer]
 *    aprovar (a UI mostra ao dono o que foi pedido e por quem).
 *  - Recusada pelo dono -> resultado "rejected" na ponte.
 *  - Tipo desconhecido -> o executor por omissão recusa; um executor real
 *    só deve tratar tipos que conhece explicitamente.
 *  - Erro na execução -> resultado "failed" com a mensagem (truncada).
 *
 * Nota de idempotência: as pendentes são lidas sem claim; se o processo
 * morrer entre executar e publicar o resultado, a tarefa pode reaparecer.
 * Executores com efeitos devem tolerar repetição (ou registar taskIds já
 * tratados).
 */
fun interface TaskConfirmer {
    /** true = o dono aprovou executar esta tarefa. */
    suspend fun confirm(task: VpsTask): Boolean
}

fun interface TaskExecutor {
    /** Executa e devolve o resultado JSON a publicar (ou null). */
    suspend fun execute(task: VpsTask): JsonElement?
}

object VpsBridgeTasks {
    /** Tipos inofensivos de leitura, dispensados de confirmação. */
    val READ_ONLY_KINDS = setOf(
        "ping", "echo", "presence", "status",
        // interop: leitura livre; entregar mensagem não executa nada
        // (a confirmação transportada é verificada por quem recebe).
        "smarthome.list", "smarthome.state", "django.message",
    )

    /** Executor mínimo seguro: só responde a ping/echo/presence. */
    val defaultExecutor = TaskExecutor { task ->
        when (task.kind) {
            "ping", "presence" -> buildJsonObject { put("pong", true) }
            "echo" -> task.payload
            else -> throw IllegalArgumentException(
                "Tipo de tarefa não suportado neste dispositivo: ${task.kind}")
        }
    }

    /** Confirmação que recusa tudo: omissão segura enquanto não há UI ligada. */
    val denyAllConfirmer = TaskConfirmer { false }

    data class Outcome(val taskId: String, val status: String)

    suspend fun processPending(
        client: VpsBridgeClient,
        confirmer: TaskConfirmer = denyAllConfirmer,
        executor: TaskExecutor = defaultExecutor,
    ): List<Outcome> {
        val outcomes = mutableListOf<Outcome>()
        for (task in client.pendingTasks()) {
            val needsConfirmation =
                task.requiresConfirmation || task.kind !in READ_ONLY_KINDS
            val status: String
            var result: JsonElement? = null
            if (needsConfirmation && !confirmer.confirm(task)) {
                status = "rejected"
                result = buildJsonObject {
                    put("reason", "Não confirmado pelo dono no telemóvel.")
                }
            } else {
                try {
                    result = executor.execute(task)
                    status = "done"
                } catch (e: Exception) {
                    status = "failed"
                    result = buildJsonObject {
                        put("error", (e.message ?: e.javaClass.simpleName).take(300))
                    }
                }
            }
            client.postResult(task.taskId, status, result)
            outcomes += Outcome(task.taskId, status)
        }
        return outcomes
    }
}
