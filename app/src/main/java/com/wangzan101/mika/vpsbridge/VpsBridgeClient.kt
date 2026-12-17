package com.wangzan101.mika.vpsbridge

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Dispositivo conhecido na ponte (presença). */
data class VpsDevice(
    val deviceId: String,
    val name: String,
    val kind: String,
    val online: Boolean,
    val lastSeenEpochSec: Long,
    /** Meta do heartbeat (ex.: capabilities/networks de um nó interop). */
    val meta: JsonObject = JsonObject(emptyMap()),
)

/** Tarefa transportada pela ponte. [payload] é JSON livre definido por quem cria. */
data class VpsTask(
    val taskId: String,
    val targetDevice: String,
    val createdBy: String,
    val kind: String,
    val payload: JsonObject,
    val requiresConfirmation: Boolean,
    val status: String,
    val result: JsonElement?,
    val createdAtEpochSec: Long,
    val idempotencyKey: String? = null,
    val expiresAtEpochSec: Long? = null,
)

class VpsBridgeException(message: String, val httpCode: Int = 0) : IOException(message)

/**
 * Cliente REST da ponte VPS (ver vps-bridge/README.md para a API).
 * OkHttp + kotlinx-json, os mesmos já usados no projecto. Todas as chamadas
 * são suspend e correm em Dispatchers.IO. O token vai só no cabeçalho
 * Authorization e nunca é registado em logs.
 */
class VpsBridgeClient(
    private val settings: VpsBridgeConfig.Settings,
    private val http: OkHttpClient = defaultHttp(),
) {
    init {
        require(settings.configured) { "Ponte VPS não configurada (URL/token em falta)." }
        VpsBridgeConfig.validateUrl(settings.baseUrl)?.let { throw IllegalArgumentException(it) }
    }

    val deviceId: String get() = settings.deviceId

    suspend fun heartbeat(
        name: String = "Mika",
        kind: String = "android",
        meta: JsonObject? = null,
    ): Unit =
        post("/v1/heartbeat", buildJsonObject {
            put("device_id", deviceId)
            put("name", name)
            put("kind", kind)
            if (meta != null) put("meta", meta)
        }).let { }

    suspend fun devices(): List<VpsDevice> =
        get("/v1/devices")["devices"]?.jsonArray.orEmpty().map { el ->
            val o = el.jsonObject
            VpsDevice(
                deviceId = o.str("device_id"),
                name = o.str("name"),
                kind = o.str("kind"),
                online = o["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                lastSeenEpochSec = o["last_seen"]?.jsonPrimitive?.longOrNull ?: 0L,
                meta = o["meta"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?: JsonObject(emptyMap()),
            )
        }

    /** Cria tarefa para outro dispositivo. Confirmação exigida por omissão. */
    suspend fun sendTask(
        targetDevice: String,
        kind: String,
        payload: JsonObject = JsonObject(emptyMap()),
        requiresConfirmation: Boolean = true,
        idempotencyKey: String? = null,
        ttlSeconds: Int? = null,
    ): String = post("/v1/tasks", buildJsonObject {
        put("target_device", targetDevice)
        put("created_by", deviceId)
        put("kind", kind)
        put("payload", payload)
        put("requires_confirmation", requiresConfirmation)
        // Repetir o envio com a mesma chave/pedido devolve a tarefa
        // existente (deduplicated) em vez de executar duas vezes.
        if (idempotencyKey != null) put("idempotency_key", idempotencyKey)
        if (ttlSeconds != null) put("ttl_seconds", ttlSeconds)
    }).str("task_id")

    suspend fun pendingTasks(claim: Boolean = false): List<VpsTask> =
        get("/v1/tasks/pending?device_id=$deviceId" + if (claim) "&claim=1" else "")
            ["tasks"]?.jsonArray.orEmpty()
            .map { parseTask(it.jsonObject) }

    suspend fun task(taskId: String): VpsTask = parseTask(get("/v1/tasks/$taskId"))

    suspend fun taskResult(taskId: String): VpsTask = task(taskId)

    suspend fun postResult(taskId: String, status: String, result: JsonElement? = null) {
        require(status in setOf("done", "failed", "rejected")) { "status inválido: $status" }
        post("/v1/tasks/$taskId/result", buildJsonObject {
            put("device_id", deviceId)
            put("status", status)
            if (result != null) put("result", result)
        })
    }

    // -- transporte ---------------------------------------------------------

    private suspend fun get(path: String): JsonObject = execute(
        Request.Builder().url(settings.baseUrl + path).get(),
    )

    private suspend fun post(path: String, body: JsonObject): JsonObject = execute(
        Request.Builder().url(settings.baseUrl + path)
            .post(body.toString().toRequestBody(JSON_MEDIA)),
    )

    private suspend fun execute(builder: Request.Builder): JsonObject =
        withContext(Dispatchers.IO) {
            val request = builder
                .header("Authorization", "Bearer ${settings.token}")
                .header("Accept", "application/json")
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }
                    .getOrNull()
                if (!response.isSuccessful) {
                    throw VpsBridgeException(
                        parsed?.str("error")?.ifEmpty { null }
                            ?: "Ponte respondeu HTTP ${response.code}",
                        response.code,
                    )
                }
                parsed ?: throw VpsBridgeException("Resposta da ponte não é JSON.")
            }
        }

    private fun parseTask(o: JsonObject): VpsTask = VpsTask(
        taskId = o.str("task_id"),
        targetDevice = o.str("target_device"),
        createdBy = o.str("created_by"),
        kind = o.str("kind"),
        payload = o["payload"]?.let { runCatching { it.jsonObject }.getOrNull() }
            ?: JsonObject(emptyMap()),
        requiresConfirmation = o["requires_confirmation"]?.jsonPrimitive?.booleanOrNull ?: true,
        status = o.str("status"),
        result = o["result"]?.takeUnless { it is kotlinx.serialization.json.JsonNull },
        createdAtEpochSec = o["created_at"]?.jsonPrimitive?.longOrNull ?: 0L,
        idempotencyKey = o.str("idempotency_key").ifEmpty { null },
        expiresAtEpochSec = o["expires_at"]?.jsonPrimitive?.longOrNull,
    )

    private fun JsonObject.str(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.content }.getOrNull() ?: ""

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        /** Cliente a partir da configuração guardada, ou null se não configurado. */
        fun fromConfig(config: VpsBridgeConfig): VpsBridgeClient? =
            config.load().takeIf { it.configured }?.let { VpsBridgeClient(it) }
    }
}
