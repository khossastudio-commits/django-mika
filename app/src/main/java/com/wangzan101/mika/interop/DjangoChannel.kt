package com.wangzan101.mika.interop

import com.wangzan101.mika.interop.InteropProtocol.long
import com.wangzan101.mika.interop.InteropProtocol.str
import com.wangzan101.mika.vpsbridge.VpsBridgeClient
import com.wangzan101.mika.vpsbridge.VpsDevice
import com.wangzan101.mika.vpsbridge.VpsTask
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Canal Mika <-> django sobre a VPS bridge (ou, com o mesmo protocolo,
 * qualquer nó alcançável por Tailscale que fale com a bridge).
 *
 * Cada lado anuncia presença (heartbeat com meta.capabilities =
 * ["django.message"]), deixa mensagens tipadas na fila do outro e recolhe
 * as suas. Tipos: request, report, question, confirmation, followup.
 *
 * Regras duras:
 *  - Uma mensagem "confirmation" transporta a decisão do dono assinada
 *    (HMAC, scope ligado a alvo/subject/decisão/id/prazo). Quem recebe
 *    verifica com [verifyConfirmation] antes de a tratar como decisão;
 *    inválida = só texto. Receber uma confirmação nunca executa nem
 *    aprova nada por si — quem a usa volta a verificar o âmbito exacto.
 *  - Emitir uma confirmação ([sendConfirmation]) só depois de o dono
 *    decidir de facto na UI. Nunca por iniciativa do agente/follow-up.
 *  - Mensagens são idempotentes pelo message_id (= idempotency_key na
 *    fila): reenviar não duplica. A caixa de entrada lê sem claim e só
 *    sai da fila com [ack] — um crash não perde mensagens.
 */
data class DjangoMessage(
    val taskId: String,
    val messageId: String,
    val type: String,
    val subject: String,
    val body: String,
    val replyTo: String?,
    val fromDevice: String,
    /** Só para type=confirmation. */
    val decision: String?,
    val subjectId: String?,
    val rawPayload: JsonObject,
)

class DjangoChannel(
    private val bridge: () -> VpsBridgeClient?,
    private val djangoDeviceId: String = InteropConfig.DEFAULT_DJANGO_DEVICE,
    private val confirmationKey: () -> String?,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private fun client(): VpsBridgeClient = bridge()
        ?: throw IllegalStateException(
            "Ponte VPS não configurada (URL/token em falta): canal django indisponível.")

    /** Anuncia presença do Mika neste canal. */
    suspend fun heartbeat() {
        client().heartbeat(
            name = "Mika", kind = "android",
            meta = buildJsonObject {
                put(
                    "capabilities",
                    kotlinx.serialization.json.JsonArray(
                        listOf(
                            kotlinx.serialization.json.JsonPrimitive(
                                InteropProtocol.KIND_DJANGO_MESSAGE),
                            kotlinx.serialization.json.JsonPrimitive(
                                InteropProtocol.KIND_SMARTHOME_STATE),
                        ),
                    ),
                )
                put("channel", "mika-django/1")
            },
        )
    }

    /** Presença do django na bridge, ou null se nunca apareceu. */
    suspend fun djangoPresence(): VpsDevice? =
        client().devices().firstOrNull { it.deviceId == djangoDeviceId }

    suspend fun send(
        type: String,
        subject: String,
        body: String,
        replyTo: String? = null,
        ttlSeconds: Int? = null,
    ): String {
        require(type in InteropProtocol.DJANGO_MESSAGE_TYPES) {
            "type deve ser um de ${InteropProtocol.DJANGO_MESSAGE_TYPES}"
        }
        require(type != "confirmation") {
            "Confirmações emitem-se com sendConfirmation(), depois de o dono decidir."
        }
        val messageId = UUID.randomUUID().toString()
        return enqueue(messageId, type, subject, body, replyTo, ttlSeconds, null)
    }

    /**
     * Emite a decisão do dono assinada para o django. SÓ chamar depois de o
     * dono aprovar/recusar de facto na UI do Mika.
     */
    suspend fun sendConfirmation(
        subjectId: String,
        decision: String,
        subject: String,
        body: String,
    ): String {
        require(decision in setOf("approved", "denied")) {
            "decision deve ser approved ou denied"
        }
        val key = confirmationKey()
        require(!key.isNullOrEmpty() && key.length >= 32) {
            "Sem chave de confirmação configurada: não é possível assinar."
        }
        val messageId = UUID.randomUUID().toString()
        val now = nowEpochSec()
        val expiresAt = now + CONFIRMATION_TTL_SECONDS
        val scope = InteropProtocol.djangoConfirmationScope(
            djangoDeviceId, subjectId, decision, messageId, expiresAt)
        val extra = buildJsonObject {
            put("decision", decision)
            put("subject_id", subjectId)
            put(
                "confirmation",
                InteropProtocol.makeConfirmation(
                    scope, key, method = "mika-ui",
                    confirmationId = UUID.randomUUID().toString(),
                    nowEpochSec = now, ttlSeconds = CONFIRMATION_TTL_SECONDS,
                ),
            )
        }
        return enqueue(messageId, "confirmation", subject, body, null, 3600, extra)
    }

    private suspend fun enqueue(
        messageId: String,
        type: String,
        subject: String,
        body: String,
        replyTo: String?,
        ttlSeconds: Int?,
        extra: JsonObject?,
    ): String {
        val payload = buildJsonObject {
            put("type", type)
            put("message_id", messageId)
            put("subject", subject.take(200))
            put("body", body.take(8000))
            if (replyTo != null) put("reply_to", replyTo)
            extra?.forEach { (k, v) -> put(k, v) }
        }
        return client().sendTask(
            targetDevice = djangoDeviceId,
            kind = InteropProtocol.KIND_DJANGO_MESSAGE,
            payload = payload,
            requiresConfirmation = false,
            idempotencyKey = messageId,
            ttlSeconds = ttlSeconds,
        )
    }

    /** Mensagens pendentes para o Mika (sem claim; confirmar com [ack]). */
    suspend fun inbox(): List<DjangoMessage> =
        client().pendingTasks()
            .filter { it.kind == InteropProtocol.KIND_DJANGO_MESSAGE }
            .map { it.toMessage() }

    /** Confirma leitura/tratamento: a mensagem sai da fila. */
    suspend fun ack(message: DjangoMessage, note: String = "") {
        client().postResult(
            message.taskId, "done",
            buildJsonObject {
                put("ack", true)
                put("note", note.take(300))
                put("at", nowEpochSec())
            },
        )
    }

    /**
     * Null = confirmação válida do dono dirigida a este Mika; senão o
     * motivo. Mesmo válida, não executa nada: quem a usa tem de confirmar
     * que o subject_id/decision correspondem ao pedido pendente exacto.
     */
    fun verifyConfirmation(message: DjangoMessage): String? {
        if (message.type != "confirmation") {
            return "não é uma mensagem de confirmação"
        }
        val confirmation = message.rawPayload["confirmation"] as? JsonObject
            ?: return "confirmation em falta"
        val expiresAt = confirmation.long("expires_at") ?: 0L
        val myDeviceId = bridge()?.deviceId ?: return "ponte não configurada"
        val scope = InteropProtocol.djangoConfirmationScope(
            myDeviceId, message.subjectId ?: "", message.decision ?: "",
            message.messageId, expiresAt,
        )
        return InteropProtocol.verifyConfirmation(
            confirmation, scope, confirmationKey(), nowEpochSec())
    }

    private fun VpsTask.toMessage(): DjangoMessage = DjangoMessage(
        taskId = taskId,
        messageId = payload.str("message_id") ?: "",
        type = payload.str("type") ?: "",
        subject = payload.str("subject") ?: "",
        body = payload.str("body") ?: "",
        replyTo = payload.str("reply_to"),
        fromDevice = createdBy,
        decision = payload.str("decision"),
        subjectId = payload.str("subject_id"),
        rawPayload = payload,
    )

    companion object {
        private const val CONFIRMATION_TTL_SECONDS = 600L
    }
}
