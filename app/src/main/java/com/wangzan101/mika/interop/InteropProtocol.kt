package com.wangzan101.mika.interop

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Protocolo de interoperabilidade Mika <-> nós remotos <-> django, sobre a
 * fila da VPS bridge. Espelho exacto de vps-bridge/interop.py — os dois
 * lados têm de concordar byte a byte no scope e na forma canónica.
 *
 * Tipos de tarefa:
 *  - smarthome.list / smarthome.state: leitura livre, sem confirmação.
 *  - smarthome.action: escrita; só com confirmação do dono assinada
 *    (HMAC-SHA256) registada no pedido. Sem confirmação válida, o nó
 *    recusa sem tocar no dispositivo.
 *  - django.message: mensagem tipada (request/report/question/
 *    confirmation/followup). Uma "confirmation" só vale com assinatura
 *    válida e nunca é auto-aprovada por quem a recebe.
 *
 * A chave de confirmação é um segredo do dono, separado do token da
 * bridge: vive encriptada no Mika ([InteropConfig]), no ambiente do
 * django e no nó que verifica. Nunca atravessa a bridge, nunca vai no
 * código. A bridge não tem a chave — valida só forma e prazos.
 *
 * Parâmetros de acção: só escalares string/int/bool (sem floats), para a
 * forma canónica JSON ser idêntica em Kotlin e Python.
 */
object InteropProtocol {
    const val KIND_SMARTHOME_LIST = "smarthome.list"
    const val KIND_SMARTHOME_STATE = "smarthome.state"
    const val KIND_SMARTHOME_ACTION = "smarthome.action"
    const val KIND_DJANGO_MESSAGE = "django.message"

    val ALLOWED_ACTIONS = setOf(
        "turn_on", "turn_off", "toggle",
        "lock", "unlock",
        "open_cover", "close_cover", "stop_cover",
        "set_temperature", "set_percentage", "set_position",
    )

    val DJANGO_MESSAGE_TYPES =
        setOf("request", "report", "question", "confirmation", "followup")

    const val MAX_CONFIRMATION_TTL_SECONDS = 15 * 60L
    private const val CLOCK_SKEW_SECONDS = 300L

    val ENTITY_RE = Regex("^[a-z][a-z0-9_]*\\.[a-z0-9_]+$")
    val IDEMPOTENCY_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")

    /** JSON canónico: chaves ordenadas, sem espaços. Igual ao Python. */
    fun canonical(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:${canonical(v)}" }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
        is JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) quote(element.content) else element.content
    }

    private fun quote(value: String): String = buildString {
        append('"')
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    fun smarthomeScope(
        targetDevice: String,
        entityId: String,
        action: String,
        params: JsonObject,
        idempotencyKey: String,
        expiresAtEpochSec: Long,
    ): String = listOf(
        "v1", KIND_SMARTHOME_ACTION, targetDevice, entityId, action,
        canonical(params), idempotencyKey, expiresAtEpochSec.toString(),
    ).joinToString("|")

    fun djangoConfirmationScope(
        targetDevice: String,
        subjectId: String,
        decision: String,
        idempotencyKey: String,
        expiresAtEpochSec: Long,
    ): String = listOf(
        "v1", "django.confirmation", targetDevice, subjectId, decision,
        idempotencyKey, expiresAtEpochSec.toString(),
    ).joinToString("|")

    fun signScope(scope: String, confirmationKey: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(confirmationKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Assina uma confirmação. SÓ chamar depois de o dono confirmar de facto
     * (diálogo na UI do Mika / cartão de aprovação do django) — nunca por
     * iniciativa do agente, de um follow-up ou de outra mensagem.
     */
    fun makeConfirmation(
        scope: String,
        confirmationKey: String,
        method: String,
        confirmationId: String,
        nowEpochSec: Long,
        ttlSeconds: Long = 600,
    ): JsonObject {
        require(confirmationKey.length >= 32) {
            "Chave de confirmação demasiado curta (mín. 32 caracteres)."
        }
        val ttl = ttlSeconds.coerceIn(30, MAX_CONFIRMATION_TTL_SECONDS)
        return buildJsonObject {
            put("confirmation_id", confirmationId)
            put("confirmed_by", "owner")
            put("method", method)
            put("confirmed_at", nowEpochSec)
            put("expires_at", nowEpochSec + ttl)
            put("scope", scope)
            put("signature", signScope(scope, confirmationKey))
        }
    }

    /**
     * Verificação completa. Null = válida; senão o motivo da recusa.
     * Sem chave configurada, recusa sempre (fail-closed).
     */
    fun verifyConfirmation(
        confirmation: JsonObject?,
        expectedScope: String,
        confirmationKey: String?,
        nowEpochSec: Long,
    ): String? {
        if (confirmation == null) return "confirmation em falta"
        if (confirmation.str("confirmed_by") != "owner") {
            return "confirmation.confirmed_by deve ser 'owner'"
        }
        val confirmedAt = confirmation.long("confirmed_at")
            ?: return "confirmation.confirmed_at em falta"
        val expiresAt = confirmation.long("expires_at")
            ?: return "confirmation.expires_at em falta"
        if (expiresAt <= confirmedAt) return "confirmation já expirada ao ser emitida"
        if (expiresAt - confirmedAt > MAX_CONFIRMATION_TTL_SECONDS) {
            return "confirmation com validade superior a 15 minutos"
        }
        if (confirmationKey.isNullOrEmpty() || confirmationKey.length < 32) {
            return "sem chave de confirmação configurada: recusado"
        }
        if (confirmedAt > nowEpochSec + CLOCK_SKEW_SECONDS) {
            return "confirmation emitida no futuro"
        }
        if (expiresAt <= nowEpochSec) return "confirmation expirada"
        val scope = confirmation.str("scope") ?: return "confirmation.scope em falta"
        if (!constantTimeEquals(scope, expectedScope)) {
            return "confirmation não corresponde a este pedido (scope diferente)"
        }
        val signature = confirmation.str("signature")
            ?: return "confirmation.signature em falta"
        if (!constantTimeEquals(signature, signScope(expectedScope, confirmationKey))) {
            return "assinatura da confirmation inválida"
        }
        return null
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** Valida parâmetros de acção: só string/int/bool, chaves simples. */
    fun paramsError(params: JsonObject): String? {
        if (params.size > 8) return "params com demasiadas chaves"
        val keyRe = Regex("^[a-z][a-z0-9_]{0,31}$")
        for ((key, value) in params) {
            if (!keyRe.matches(key)) return "params: chave inválida '$key'"
            val primitive = value as? JsonPrimitive
                ?: return "params.$key: só string/int/bool"
            val ok = primitive.isString ||
                primitive.content == "true" || primitive.content == "false" ||
                primitive.content.matches(Regex("-?(0|[1-9][0-9]*)"))
            if (!ok) return "params.$key: só string/int/bool (sem floats)"
            if (primitive.isString && primitive.content.length > 64) {
                return "params.$key demasiado longo"
            }
        }
        return null
    }

    internal fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    internal fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
