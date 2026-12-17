package com.wangzan101.mika.djangochannel

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.settings.KeystoreKeyCipher
import java.io.File
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canal django↔Mika (v72): a VM do django não aceita ligações de entrada, por
 * isso é o Mika que escuta (porta [DjangoChannelServer.PORT]) e o django que
 * liga, pela tailnet. Este store guarda o token de acesso e o registo de
 * mensagens/tarefas/respostas.
 *
 * Token: 48 caracteres aleatórios, guardado encriptado com AES/GCM e chave no
 * Android Keystore (mesmo mecanismo das chaves de fornecedores). Só é mostrado
 * no ecrã Definições › Computadores e casa › Canal django, para o Sr. Denzel o
 * entregar ao django por um canal seguro. Regenerar invalida o anterior na hora.
 */
object DjangoChannelStore {
    private const val TOKEN_FILE = "django-channel-token.bin"
    private const val RECORDS_FILE = "django-channel-records.json"
    private const val MAX_RECORDS = 500

    @Volatile private var cachedToken: String? = null

    @Synchronized
    fun token(context: Context): String {
        cachedToken?.let { return it }
        val file = File(context.filesDir, TOKEN_FILE)
        val existing = runCatching {
            if (file.exists()) String(KeystoreKeyCipher(ALIAS).decrypt(file.readBytes()), Charsets.UTF_8) else null
        }.onFailure { MikaLog.w(TAG, "token decrypt failed, generating new", it) }.getOrNull()
        val token = existing?.takeIf { it.length >= 32 } ?: generate().also { save(context, it) }
        cachedToken = token
        return token
    }

    @Synchronized
    fun regenerate(context: Context): String {
        val token = generate()
        save(context, token)
        cachedToken = token
        MikaLog.w(TAG, "token regenerated; previous token invalid")
        return token
    }

    private fun generate(): String {
        val bytes = ByteArray(36)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun save(context: Context, token: String) {
        runCatching {
            AtomicFiles.write(
                File(context.filesDir, TOKEN_FILE),
                KeystoreKeyCipher(ALIAS).encrypt(token.toByteArray(Charsets.UTF_8)),
                durable = true,
            )
        }.onFailure { MikaLog.w(TAG, "token save failed", it) }
    }

    /** Um registo do canal: mensagem recebida, tarefa pendente ou resposta. */
    data class Record(
        val id: Long,
        val tipo: String, // "mensagem" | "tarefa" | "resposta"
        val texto: String,
        val de: String,
        val estado: String, // "recebida" | "pendente" | "respondida"
        val ts: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("tipo", tipo).put("texto", texto)
            .put("de", de).put("estado", estado).put("ts", ts)
    }

    @Synchronized
    fun add(context: Context, tipo: String, texto: String, de: String, estado: String): Record {
        val records = load(context).toMutableList()
        val record = Record(
            id = (records.maxOfOrNull { it.id } ?: 0L) + 1L,
            tipo = tipo, texto = texto.take(8_000), de = de.take(80),
            estado = estado, ts = System.currentTimeMillis(),
        )
        records += record
        val kept = if (records.size > MAX_RECORDS) records.takeLast(MAX_RECORDS) else records
        runCatching {
            val array = JSONArray()
            kept.forEach { array.put(it.toJson()) }
            AtomicFiles.write(
                File(context.filesDir, RECORDS_FILE),
                array.toString().toByteArray(Charsets.UTF_8),
                durable = false,
            )
        }.onFailure { MikaLog.w(TAG, "records save failed", it) }
        return record
    }

    @Synchronized
    fun since(context: Context, desdeId: Long): List<Record> =
        load(context).filter { it.id > desdeId }

    @Synchronized
    fun recent(context: Context, limit: Int = 20): List<Record> =
        load(context).takeLast(limit).reversed()

    private fun load(context: Context): List<Record> {
        val file = File(context.filesDir, RECORDS_FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                Record(
                    id = o.optLong("id"), tipo = o.optString("tipo"),
                    texto = o.optString("texto"), de = o.optString("de"),
                    estado = o.optString("estado"), ts = o.optLong("ts"),
                )
            }
        }.onFailure { MikaLog.w(TAG, "records load failed", it) }.getOrDefault(emptyList())
    }

    private const val ALIAS = "mika-django-channel"
    private const val TAG = "DjangoChannel"
}
