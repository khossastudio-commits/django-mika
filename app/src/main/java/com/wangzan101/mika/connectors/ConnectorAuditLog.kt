package com.wangzan101.mika.connectors

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * Auditoria local das chamadas a conectores: conector, acção, quando,
 * confirmação e resultado. Ficheiro encriptado AES-GCM (alias próprio),
 * tecto de entradas, mesmo padrão do RemoteAuditLog. Nunca guarda
 * tokens nem conteúdo completo — só um resumo curto já redigido pelo
 * serviço (destinatário/assunto/nome), para o dono reconhecer o que foi
 * feito em seu nome.
 */
data class ConnectorAuditEntry(
    val atMs: Long,
    val connectorId: String,
    val action: String,
    val readOnly: Boolean,
    /** not_needed | approved | denied | unavailable */
    val confirmation: String,
    /** completed | confirmation_required | confirmation_denied | invalid | failed */
    val outcome: String,
    val summary: String,
    val errorKind: String? = null,
)

class ConnectorAuditLog(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    private val file = File(dir, "connector-audit.bin")

    @Synchronized
    fun record(entry: ConnectorAuditEntry) {
        runCatching {
            val next = (readAll() + entry).takeLast(MAX_ENTRIES)
            dir.mkdirs()
            AtomicFiles.write(file, cipher.encrypt(encode(next).toByteArray(Charsets.UTF_8)), durable = true)
        }
    }

    @Synchronized
    fun entries(): List<ConnectorAuditEntry> = readAll()

    private fun readAll(): List<ConnectorAuditEntry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val root = Json.parseToJsonElement(
                String(cipher.decrypt(file.readBytes()), Charsets.UTF_8),
            ).jsonObject
            root["entries"]?.jsonArray?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                ConnectorAuditEntry(
                    atMs = o["atMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    connectorId = o.str("connectorId") ?: return@mapNotNull null,
                    action = o.str("action") ?: return@mapNotNull null,
                    readOnly = o.str("readOnly") == "true",
                    confirmation = o.str("confirmation") ?: "not_needed",
                    outcome = o.str("outcome") ?: "failed",
                    summary = o.str("summary") ?: "",
                    errorKind = o.str("errorKind"),
                )
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun encode(entries: List<ConnectorAuditEntry>): String = buildJsonObject {
        put("entries", buildJsonArray {
            entries.forEach { e ->
                add(buildJsonObject {
                    put("atMs", e.atMs)
                    put("connectorId", e.connectorId)
                    put("action", e.action)
                    put("readOnly", e.readOnly.toString())
                    put("confirmation", e.confirmation)
                    put("outcome", e.outcome)
                    put("summary", e.summary.take(300))
                    e.errorKind?.let { put("errorKind", it) }
                })
            }
        })
    }.toString()

    companion object {
        private const val MAX_ENTRIES = 300

        @Volatile private var instance: ConnectorAuditLog? = null

        fun get(context: Context): ConnectorAuditLog = instance ?: synchronized(this) {
            instance ?: ConnectorAuditLog(
                File(context.filesDir, "connectors"),
                KeystoreKeyCipher("mika-connector-audit"),
            ).also { instance = it }
        }
    }
}
