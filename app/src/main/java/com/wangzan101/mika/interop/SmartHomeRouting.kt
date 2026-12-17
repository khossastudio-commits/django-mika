package com.wangzan101.mika.interop

import com.wangzan101.mika.interop.InteropProtocol.str
import com.wangzan101.mika.vpsbridge.VpsBridgeClient
import com.wangzan101.mika.vpsbridge.VpsDevice
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Routing de casa inteligente: local primeiro, nó remoto quando o
 * dispositivo não é alcançável daqui.
 *
 * - Se houver um [LocalSmartHomePort] (provedores locais, pacote
 *   smarthome/providers de outro agente) e ele alcançar a entidade, usa-o.
 * - Senão, escolhe um nó online na bridge que anuncie a capacidade
 *   (meta.capabilities) e, se a entidade tiver rede conhecida, essa rede
 *   (meta.networks) — ex.: o PC de casa via Tailscale/VPS bridge — e
 *   encaminha o pedido pela fila (smarthome.state livre;
 *   smarthome.action só depois de o dono confirmar e com a confirmação
 *   assinada registada no pedido).
 *
 * Regras duras:
 *  - Leitura (list/state) é livre; escrita exige [RoutedConfirmer]
 *    (diálogo do dono na UI). Não há argumento "confirmed" vindo do modelo.
 *  - Uma acção confirmada para um nó NUNCA é reencaminhada em silêncio
 *    para outro nó nem repetida após timeout: o scope da confirmação liga
 *    ao nó/entidade/acção/parâmetros/chave de idempotência. Timeout
 *    devolve o task_id para verificar depois (follow-up), não reenvia.
 *  - O resultado reportado é o estado real verificado pelo nó
 *    (state_after/verified), nunca "pedido aceite = feito".
 */

/** Entidade conhecida localmente ou num nó. */
data class SmartEntity(
    val entityId: String,
    val name: String?,
    val state: String?,
    /** Rede onde vive (ex.: "casa"); null = desconhecida/local. */
    val networkId: String? = null,
    /** Nó que a reportou; null = local. */
    val viaNode: String? = null,
)

/** O porto local não alcançou a entidade e a acção NÃO foi executada. */
class SmartHomeUnreachableException(message: String) : Exception(message)

/**
 * Fronteira para os provedores locais (descoberta/controlo na LAN).
 * Contrato: [action] só lança [SmartHomeUnreachableException] quando tem a
 * certeza de que nada foi executado — é isso que torna seguro cair para o
 * nó remoto. Qualquer outra falha propaga e não há fallback cego.
 */
interface LocalSmartHomePort {
    suspend fun listEntities(): List<SmartEntity>
    /** Null = entidade não alcançável daqui. */
    suspend fun state(entityId: String): SmartEntity?
    /** Executa e devolve o estado verificado depois da acção. */
    suspend fun action(entityId: String, action: String, params: JsonObject): SmartEntity
}

/** Pedido de confirmação mostrado ao dono, com os detalhes exactos. */
data class RoutedConfirmationRequest(
    val entityId: String,
    val action: String,
    val params: JsonObject,
    /** Nó remoto que vai executar; null = localmente neste telemóvel. */
    val viaNode: String?,
    val networkId: String?,
) {
    fun describe(): String =
        "Confirmar '$action' em '$entityId'" +
            (if (params.isNotEmpty()) " com ${InteropProtocol.canonical(params)}" else "") +
            (viaNode?.let { " através do nó '$it'" } ?: " localmente") + "?"
}

fun interface RoutedConfirmer {
    /** true = o dono aprovou este pedido exacto. */
    suspend fun confirm(request: RoutedConfirmationRequest): Boolean
}

sealed interface RoutedOutcome {
    /** Resultado estruturado (local ou do nó), já verificado na origem. */
    data class Completed(val result: JsonObject, val viaNode: String?) : RoutedOutcome
    data class ConfirmationDenied(val request: RoutedConfirmationRequest) : RoutedOutcome
    data class NoRoute(val reason: String) : RoutedOutcome
    /** Sem resposta a tempo. Não repetir a acção: verificar [taskId] depois. */
    data class TimedOut(val taskId: String, val viaNode: String) : RoutedOutcome
    data class Failed(val reason: String, val viaNode: String?) : RoutedOutcome
}

class SmartHomeRouter(
    private val local: LocalSmartHomePort?,
    private val bridge: () -> VpsBridgeClient?,
    private val confirmer: RoutedConfirmer?,
    private val confirmationKey: () -> String?,
    private val localNetworkId: String? = null,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    /** Entidades locais + nós remotos capazes (sem listar entidades remotas). */
    suspend fun list(): RoutedOutcome {
        val entities = mutableListOf<JsonObject>()
        var localError: String? = null
        try {
            local?.listEntities()?.forEach { entities += entityJson(it) }
        } catch (e: Exception) {
            localError = e.message
        }
        val nodes = runCatching { capableNodes(InteropProtocol.KIND_SMARTHOME_LIST, null) }
            .getOrDefault(emptyList())
        return RoutedOutcome.Completed(
            buildJsonObject {
                put("ok", true)
                put("local_entities", JsonArray(entities))
                if (localError != null) put("local_error", localError)
                put("remote_nodes", JsonArray(nodes.map { nodeJson(it) }))
                put(
                    "note",
                    "Entidades remotas: usa list_remote com o nó, ou state " +
                        "directamente — o routing escolhe o nó da rede certa.",
                )
            },
            viaNode = null,
        )
    }

    /** Lista entidades de um nó remoto (leitura livre). */
    suspend fun listRemote(nodeId: String?, networkId: String?): RoutedOutcome =
        remoteRead(InteropProtocol.KIND_SMARTHOME_LIST, buildJsonObject {
            if (networkId != null) put("network_id", networkId)
        }, nodeId, networkId)

    /** Estado de uma entidade: local se alcançável, senão nó da rede certa. */
    suspend fun state(
        entityId: String,
        networkId: String? = null,
        nodeId: String? = null,
    ): RoutedOutcome {
        if (!InteropProtocol.ENTITY_RE.matches(entityId)) {
            return RoutedOutcome.Failed("entity_id inválido: $entityId", null)
        }
        if (nodeId == null && (networkId == null || networkId == localNetworkId)) {
            val localEntity = try {
                local?.state(entityId)
            } catch (_: SmartHomeUnreachableException) {
                null
            } catch (e: Exception) {
                return RoutedOutcome.Failed(
                    "Leitura local falhou: ${e.message}", null)
            }
            if (localEntity != null) {
                return RoutedOutcome.Completed(
                    buildJsonObject {
                        put("ok", true)
                        put("entity", entityJson(localEntity))
                        put("read_at", nowEpochSec())
                    },
                    viaNode = null,
                )
            }
        }
        return remoteRead(InteropProtocol.KIND_SMARTHOME_STATE, buildJsonObject {
            put("entity_id", entityId)
            if (networkId != null) put("network_id", networkId)
        }, nodeId, networkId)
    }

    /**
     * Controla uma entidade. Confirmação do dono sempre, antes de qualquer
     * execução (local ou remota). No caminho remoto, a confirmação vai
     * assinada no pedido e o nó verifica-a outra vez.
     */
    suspend fun control(
        entityId: String,
        action: String,
        params: JsonObject = JsonObject(emptyMap()),
        networkId: String? = null,
        nodeId: String? = null,
    ): RoutedOutcome {
        if (!InteropProtocol.ENTITY_RE.matches(entityId)) {
            return RoutedOutcome.Failed("entity_id inválido: $entityId", null)
        }
        if (action !in InteropProtocol.ALLOWED_ACTIONS) {
            return RoutedOutcome.Failed("Acção não permitida: $action", null)
        }
        InteropProtocol.paramsError(params)?.let {
            return RoutedOutcome.Failed(it, null)
        }

        // Decidir a rota ANTES de pedir confirmação: o dono confirma o
        // pedido exacto, incluindo por onde vai executar.
        val localReachable = nodeId == null &&
            (networkId == null || networkId == localNetworkId) &&
            local != null &&
            runCatching { local.state(entityId) }.getOrNull() != null
        val node = if (localReachable) null else pickNode(
            InteropProtocol.KIND_SMARTHOME_ACTION, networkId, nodeId)
            ?: return RoutedOutcome.NoRoute(
                "Entidade '$entityId' não alcançável localmente e nenhum nó " +
                    "online na bridge anuncia smarthome.action" +
                    (networkId?.let { " para a rede '$it'" } ?: "") +
                    ". Verifica se o PC da casa está ligado (pc_client.py serve).")

        val request = RoutedConfirmationRequest(
            entityId, action, params, node?.deviceId, networkId)
        if (confirmer?.confirm(request) != true) {
            return RoutedOutcome.ConfirmationDenied(request)
        }

        if (node == null) {
            return try {
                val after = local!!.action(entityId, action, params)
                RoutedOutcome.Completed(
                    buildJsonObject {
                        put("ok", true)
                        put("executed", true)
                        put("entity_id", entityId)
                        put("action", action)
                        put("state_after", entityJson(after))
                    },
                    viaNode = null,
                )
            } catch (e: SmartHomeUnreachableException) {
                // Confirmado para execução local; não reencaminhar em
                // silêncio para um nó — o dono confirma outra vez.
                RoutedOutcome.Failed(
                    "Deixou de estar alcançável localmente e nada foi " +
                        "executado (${e.message}). Pede outra vez para " +
                        "encaminhar por um nó remoto.", null)
            } catch (e: Exception) {
                RoutedOutcome.Failed("Acção local falhou: ${e.message}", null)
            }
        }

        val key = confirmationKey()
        if (key.isNullOrEmpty() || key.length < 32) {
            return RoutedOutcome.Failed(
                "Sem chave de confirmação configurada: não é possível " +
                    "assinar a confirmação para o nó '${node.deviceId}'.", node.deviceId)
        }
        val client = bridge() ?: return RoutedOutcome.NoRoute(
            "Ponte VPS não configurada (URL/token em falta).")
        val idempotencyKey = UUID.randomUUID().toString()
        val now = nowEpochSec()
        val expiresAt = now + CONFIRMATION_TTL_SECONDS
        val scope = InteropProtocol.smarthomeScope(
            node.deviceId, entityId, action, params, idempotencyKey, expiresAt)
        val payload = buildJsonObject {
            put("entity_id", entityId)
            put("action", action)
            put("params", params)
            if (networkId != null) put("network_id", networkId)
            put(
                "confirmation",
                InteropProtocol.makeConfirmation(
                    scope, key, method = "mika-ui",
                    confirmationId = UUID.randomUUID().toString(),
                    nowEpochSec = now, ttlSeconds = CONFIRMATION_TTL_SECONDS,
                ),
            )
        }
        val taskId = try {
            client.sendTask(
                targetDevice = node.deviceId,
                kind = InteropProtocol.KIND_SMARTHOME_ACTION,
                payload = payload,
                requiresConfirmation = true,
                idempotencyKey = idempotencyKey,
                ttlSeconds = TASK_TTL_SECONDS,
            )
        } catch (e: Exception) {
            return RoutedOutcome.Failed(
                "Não foi possível enfileirar na ponte: ${e.message}", node.deviceId)
        }
        return awaitResult(client, taskId, node.deviceId, ACTION_TIMEOUT_MS)
    }

    /** Verifica depois o resultado de um pedido que deu timeout. Leitura. */
    suspend fun checkTask(taskId: String): RoutedOutcome {
        val client = bridge() ?: return RoutedOutcome.NoRoute(
            "Ponte VPS não configurada (URL/token em falta).")
        val task = try {
            client.task(taskId)
        } catch (e: Exception) {
            return RoutedOutcome.Failed("Leitura do resultado falhou: ${e.message}", null)
        }
        return outcomeOf(task.status, task.result as? JsonObject, task.targetDevice, taskId)
    }

    // -- internos -----------------------------------------------------------

    private suspend fun remoteRead(
        kind: String,
        payload: JsonObject,
        nodeId: String?,
        networkId: String?,
    ): RoutedOutcome {
        val client = bridge() ?: return RoutedOutcome.NoRoute(
            "Não alcançável localmente e a ponte VPS não está configurada.")
        // Leitura pode tentar outro nó se o primeiro não responder.
        val candidates = capableNodes(kind, networkId)
            .filter { nodeId == null || it.deviceId == nodeId }
        if (candidates.isEmpty()) {
            return RoutedOutcome.NoRoute(
                "Nenhum nó online na bridge anuncia $kind" +
                    (networkId?.let { " para a rede '$it'" } ?: "") + ".")
        }
        var last: RoutedOutcome? = null
        for (node in candidates) {
            val taskId = try {
                client.sendTask(
                    targetDevice = node.deviceId, kind = kind, payload = payload,
                    requiresConfirmation = false,
                    idempotencyKey = UUID.randomUUID().toString(),
                    ttlSeconds = TASK_TTL_SECONDS,
                )
            } catch (e: Exception) {
                last = RoutedOutcome.Failed(
                    "Não foi possível enfileirar na ponte: ${e.message}", node.deviceId)
                continue
            }
            val outcome = awaitResult(client, taskId, node.deviceId, READ_TIMEOUT_MS)
            if (outcome is RoutedOutcome.Completed) return outcome
            last = outcome
        }
        return last ?: RoutedOutcome.NoRoute("Sem nós disponíveis.")
    }

    private suspend fun awaitResult(
        client: VpsBridgeClient,
        taskId: String,
        nodeId: String,
        timeoutMs: Long,
    ): RoutedOutcome {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val task = try {
                client.task(taskId)
            } catch (_: Exception) {
                null // falha transitória de rede: continua a esperar
            }
            if (task != null && task.status in TERMINAL_STATUSES) {
                return outcomeOf(task.status, task.result as? JsonObject, nodeId, taskId)
            }
            delay(POLL_MS)
        }
        return RoutedOutcome.TimedOut(taskId, nodeId)
    }

    private fun outcomeOf(
        status: String,
        result: JsonObject?,
        nodeId: String,
        taskId: String,
    ): RoutedOutcome = when (status) {
        "done" -> RoutedOutcome.Completed(
            result ?: buildJsonObject { put("ok", true) }, nodeId)
        "rejected" -> RoutedOutcome.Failed(
            "O nó '$nodeId' recusou: ${result?.str("error") ?: "sem motivo"}", nodeId)
        "expired" -> RoutedOutcome.Failed(
            "O pedido expirou na fila antes de o nó o recolher; nada foi executado.",
            nodeId)
        "failed" -> RoutedOutcome.Failed(
            "O nó '$nodeId' falhou: ${result?.str("error") ?: "sem detalhe"}", nodeId)
        else -> RoutedOutcome.TimedOut(taskId, nodeId)
    }

    private suspend fun capableNodes(kind: String, networkId: String?): List<VpsDevice> {
        val client = bridge() ?: return emptyList()
        return client.devices()
            .filter { it.online && it.deviceId != client.deviceId }
            .filter { kind in it.meta.stringList("capabilities") }
            .filter {
                networkId == null || networkId in it.meta.stringList("networks")
            }
            .sortedByDescending { it.lastSeenEpochSec }
    }

    private suspend fun pickNode(
        kind: String,
        networkId: String?,
        nodeId: String?,
    ): VpsDevice? = runCatching { capableNodes(kind, networkId) }
        .getOrDefault(emptyList())
        .firstOrNull { nodeId == null || it.deviceId == nodeId }

    private fun JsonObject.stringList(key: String): List<String> =
        runCatching {
            this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrNull() ?: emptyList()

    private fun entityJson(entity: SmartEntity): JsonObject = buildJsonObject {
        put("entity_id", entity.entityId)
        entity.name?.let { put("name", it) }
        entity.state?.let { put("state", it) }
        entity.networkId?.let { put("network_id", it) }
        entity.viaNode?.let { put("via_node", it) }
    }

    private fun nodeJson(node: VpsDevice): JsonObject = buildJsonObject {
        put("device_id", node.deviceId)
        put("name", node.name)
        put("online", node.online)
        put("networks", JsonArray(node.meta.stringList("networks").map {
            kotlinx.serialization.json.JsonPrimitive(it)
        }))
        put("last_seen", node.lastSeenEpochSec)
    }

    companion object {
        private const val CONFIRMATION_TTL_SECONDS = 600L
        private const val TASK_TTL_SECONDS = 900
        private const val READ_TIMEOUT_MS = 25_000L
        private const val ACTION_TIMEOUT_MS = 60_000L
        private const val POLL_MS = 1_000L
        private val TERMINAL_STATUSES = setOf("done", "failed", "rejected", "expired")
    }
}
