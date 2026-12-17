package com.wangzan101.mika.remote

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * Registo de auditoria local das execuções remotas: o quê, onde, quando,
 * classificação, confirmação e resultado. Ficheiro único encriptado AES-GCM
 * com chave AndroidKeyStore (alias próprio), escrita atómica, tecto de
 * entradas — o mesmo padrão do [RemoteDeviceStore].
 *
 * Nunca guarda segredos nem output: o comando vai truncado e com valores
 * óbvios de segredo redigidos (password=…, token=…, Bearer …), acompanhado
 * do SHA-256 do comando completo para correlação sem o expor inteiro.
 * Falha a escrever auditoria nunca bloqueia nem finge a execução: o serviço
 * regista best-effort depois do resultado conhecido.
 */
data class RemoteAuditEntry(
    val atMs: Long,
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val username: String,
    /** Comando truncado/redigido, só para o dono reconhecer o que correu. */
    val commandPreview: String,
    val commandSha256: String,
    /** read_only | needs_confirmation | invalid */
    val classification: String,
    val highRisk: Boolean,
    /** not_needed | approved | denied | unavailable */
    val confirmation: String,
    /** completed | confirmation_required | confirmation_denied | invalid | failed */
    val outcome: String,
    val exitCode: Int? = null,
    val timedOut: Boolean = false,
    val durationMs: Long? = null,
    val hostKeyFingerprint: String? = null,
    val errorKind: String? = null,
)

class RemoteAuditLog(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    private val file = File(dir, "remote-audit.bin")

    @Synchronized
    fun record(entry: RemoteAuditEntry) {
        val next = (readAll() + entry).takeLast(MAX_ENTRIES)
        writeAll(next)
    }

    @Synchronized
    fun entries(): List<RemoteAuditEntry> = readAll()

    @Synchronized
    fun clear() {
        writeAll(emptyList())
    }

    private fun readAll(): List<RemoteAuditEntry> {
        if (!file.isFile) return emptyList()
        val plain = runCatching { cipher.decrypt(file.readBytes()) }.getOrNull() ?: return emptyList()
        return runCatching {
            val root = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject
            (root["entries"] as? JsonArray).orEmpty().map { element ->
                val o = element.jsonObject
                RemoteAuditEntry(
                    atMs = o["atMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    deviceId = o.str("deviceId") ?: "",
                    deviceName = o.str("deviceName") ?: "",
                    host = o.str("host") ?: "",
                    username = o.str("username") ?: "",
                    commandPreview = o.str("commandPreview") ?: "",
                    commandSha256 = o.str("commandSha256") ?: "",
                    classification = o.str("classification") ?: "",
                    highRisk = o.str("highRisk") == "true",
                    confirmation = o.str("confirmation") ?: "",
                    outcome = o.str("outcome") ?: "",
                    exitCode = o["exitCode"]?.jsonPrimitive?.intOrNull,
                    timedOut = o.str("timedOut") == "true",
                    durationMs = o["durationMs"]?.jsonPrimitive?.longOrNull,
                    hostKeyFingerprint = o.str("hostKeyFingerprint"),
                    errorKind = o.str("errorKind"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(entries: List<RemoteAuditEntry>) {
        dir.mkdirs()
        val root = buildJsonObject {
            put("version", 1)
            put("entries", buildJsonArray {
                entries.forEach { e ->
                    add(buildJsonObject {
                        put("atMs", e.atMs)
                        put("deviceId", e.deviceId)
                        put("deviceName", e.deviceName)
                        put("host", e.host)
                        put("username", e.username)
                        put("commandPreview", e.commandPreview)
                        put("commandSha256", e.commandSha256)
                        put("classification", e.classification)
                        put("highRisk", e.highRisk.toString())
                        put("confirmation", e.confirmation)
                        put("outcome", e.outcome)
                        e.exitCode?.let { put("exitCode", it) }
                        put("timedOut", e.timedOut.toString())
                        e.durationMs?.let { put("durationMs", it) }
                        e.hostKeyFingerprint?.let { put("hostKeyFingerprint", it) }
                        e.errorKind?.let { put("errorKind", it) }
                    })
                }
            })
        }
        val encrypted = cipher.encrypt(root.toString().toByteArray(Charsets.UTF_8))
        check(AtomicFiles.write(file, encrypted, durable = true)) {
            "Não foi possível guardar o registo de auditoria remoto."
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    companion object {
        const val KEY_ALIAS = "mika-remote-audit"
        const val MAX_ENTRIES = 500
        private const val PREVIEW_MAX = 240

        fun create(context: Context): RemoteAuditLog =
            RemoteAuditLog(File(context.filesDir, "remote"), KeystoreKeyCipher(KEY_ALIAS))

        /** SHA-256 hex do comando completo, para correlação sem guardar o comando inteiro. */
        fun commandHash(command: String): String =
            MessageDigest.getInstance("SHA-256").digest(command.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * Prévia segura do comando: redige valores óbvios de segredo e trunca.
         * Não é garantia absoluta — por isso o ficheiro inteiro é encriptado e
         * o output nunca entra aqui.
         */
        fun commandPreview(command: String): String {
            var preview = command.trim()
            preview = SECRET_ASSIGNMENT.replace(preview) { "${it.groupValues[1]}=•••" }
            preview = BEARER.replace(preview, "Bearer •••")
            preview = URL_CREDENTIALS.replace(preview) { "${it.groupValues[1]}•••@" }
            return if (preview.length <= PREVIEW_MAX) preview
            else preview.take(PREVIEW_MAX - 1) + "…"
        }

        private val SECRET_ASSIGNMENT = Regex(
            "(?i)\\b(password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key|private[_-]?key)\\s*=\\s*\\S+",
        )
        private val BEARER = Regex("(?i)\\bBearer\\s+\\S+")
        private val URL_CREDENTIALS = Regex("(?i)([a-z][a-z0-9+.-]*://)[^/@\\s]+@")
    }
}
