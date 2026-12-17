package com.wangzan101.mika.connectors

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Registo persistente dos conectores de contas (Google + Facebook).
 * Ficheiro único encriptado AES-GCM com chave AndroidKeyStore (alias
 * próprio "mika-connectors"), escrita atómica — o mesmo padrão do
 * RemoteDeviceStore. Tokens vivem só aqui dentro; o estado exposto à
 * UI/agente ([state]) nunca traz segredo nenhum.
 *
 * Nenhuma credencial vem no código: o client ID Google é criado pelo
 * utilizador no Google Cloud dele e colado nas definições; o token
 * Facebook é gerado por ele na app Meta dele. Desinstalar destrói a
 * chave do KeyStore e com ela este registo.
 */
data class ConnectorState(
    val googleClientId: String = "",
    val googleAccount: String? = null,
    val googleScopes: List<String> = emptyList(),
    val googleConnected: Boolean = false,
    val facebookAccount: String? = null,
    val facebookConnected: Boolean = false,
    /** Último erro real de autorização/teste Google; null se o último correu bem. */
    val googleLastError: String? = null,
    /** Quando foi o último teste de ligação Google (0 = nunca). */
    val googleLastTestAtMs: Long = 0L,
    val facebookLastError: String? = null,
    val facebookLastTestAtMs: Long = 0L,
    /** Conectores desligados pelo utilizador (ids: gmail, drive, calendar, facebook). */
    val disabled: Set<String> = emptySet(),
)

internal data class GoogleTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtMs: Long,
    val scopes: List<String>,
    val account: String?,
)

class ConnectorStore(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    private val file = File(dir, "connectors.bin")

    private data class Stored(
        val googleClientId: String = "",
        val google: GoogleTokens? = null,
        val facebookToken: String? = null,
        val facebookAccount: String? = null,
        val googleLastError: String? = null,
        val googleLastTestAtMs: Long = 0L,
        val facebookLastError: String? = null,
        val facebookLastTestAtMs: Long = 0L,
        val disabled: Set<String> = emptySet(),
    )

    private var stored: Stored = read()
    private val mutable = MutableStateFlow(toState(stored))
    val state: StateFlow<ConnectorState> = mutable.asStateFlow()

    private fun toState(s: Stored) = ConnectorState(
        googleClientId = s.googleClientId,
        googleAccount = s.google?.account,
        googleScopes = s.google?.scopes.orEmpty(),
        googleConnected = s.google != null,
        facebookAccount = s.facebookAccount,
        facebookConnected = !s.facebookToken.isNullOrBlank(),
        googleLastError = s.googleLastError,
        googleLastTestAtMs = s.googleLastTestAtMs,
        facebookLastError = s.facebookLastError,
        facebookLastTestAtMs = s.facebookLastTestAtMs,
        disabled = s.disabled,
    )

    @Synchronized
    private fun update(next: Stored) {
        stored = next
        write(next)
        mutable.value = toState(next)
    }

    @Synchronized
    fun setGoogleClientId(clientId: String) =
        update(stored.copy(googleClientId = clientId.trim()))

    @Synchronized
    fun saveGoogle(tokens: GoogleTokens, clearError: Boolean = true) = update(
        stored.copy(
            google = tokens,
            googleLastError = if (clearError) null else stored.googleLastError,
        ),
    )

    @Synchronized
    fun googleTokens(): GoogleTokens? = stored.google

    @Synchronized
    fun googleClientId(): String = stored.googleClientId

    @Synchronized
    fun disconnectGoogle() = update(
        stored.copy(google = null, googleLastError = null, googleLastTestAtMs = 0L),
    )

    /** Regista o resultado do teste/autorização Google para o estado visível. */
    @Synchronized
    fun recordGoogleTest(ok: Boolean, error: String?) = update(
        stored.copy(
            googleLastError = if (ok) null else error?.take(300),
            googleLastTestAtMs = System.currentTimeMillis(),
        ),
    )

    @Synchronized
    fun saveFacebook(token: String, account: String?) = update(
        stored.copy(
            facebookToken = token.trim(), facebookAccount = account,
            facebookLastError = null,
        ),
    )

    @Synchronized
    fun facebookToken(): String? = stored.facebookToken

    @Synchronized
    fun disconnectFacebook() = update(
        stored.copy(
            facebookToken = null, facebookAccount = null,
            facebookLastError = null, facebookLastTestAtMs = 0L,
        ),
    )

    @Synchronized
    fun recordFacebookTest(ok: Boolean, error: String?) = update(
        stored.copy(
            facebookLastError = if (ok) null else error?.take(300),
            facebookLastTestAtMs = System.currentTimeMillis(),
        ),
    )

    @Synchronized
    fun setEnabled(connectorId: String, enabled: Boolean) = update(
        stored.copy(disabled = if (enabled) stored.disabled - connectorId else stored.disabled + connectorId),
    )

    private fun read(): Stored {
        if (!file.exists()) return Stored()
        return runCatching {
            val root = Json.parseToJsonElement(
                String(cipher.decrypt(file.readBytes()), Charsets.UTF_8),
            ).jsonObject
            val g = root["google"] as? JsonObject
            Stored(
                googleClientId = root.str("googleClientId") ?: "",
                google = g?.let {
                    GoogleTokens(
                        accessToken = it.str("accessToken") ?: return@let null,
                        refreshToken = it.str("refreshToken"),
                        expiresAtMs = it["expiresAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                        scopes = (it["scopes"]?.jsonArray)?.mapNotNull { s -> s.jsonPrimitive.contentOrNull }.orEmpty(),
                        account = it.str("account"),
                    )
                },
                facebookToken = root.str("facebookToken"),
                facebookAccount = root.str("facebookAccount"),
                googleLastError = root.str("googleLastError"),
                googleLastTestAtMs = root["googleLastTestAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                facebookLastError = root.str("facebookLastError"),
                facebookLastTestAtMs = root["facebookLastTestAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                disabled = (root["disabled"]?.jsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
            )
        }.getOrDefault(Stored())
    }

    private fun write(s: Stored) {
        val root = buildJsonObject {
            put("googleClientId", s.googleClientId)
            s.google?.let { g ->
                put("google", buildJsonObject {
                    put("accessToken", g.accessToken)
                    g.refreshToken?.let { put("refreshToken", it) }
                    put("expiresAtMs", g.expiresAtMs)
                    put("scopes", buildJsonArray { g.scopes.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    g.account?.let { put("account", it) }
                })
            }
            s.facebookToken?.let { put("facebookToken", it) }
            s.facebookAccount?.let { put("facebookAccount", it) }
            s.googleLastError?.let { put("googleLastError", it) }
            put("googleLastTestAtMs", s.googleLastTestAtMs)
            s.facebookLastError?.let { put("facebookLastError", it) }
            put("facebookLastTestAtMs", s.facebookLastTestAtMs)
            put("disabled", buildJsonArray { s.disabled.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }
        dir.mkdirs()
        check(
            AtomicFiles.write(
                file,
                cipher.encrypt(root.toString().toByteArray(Charsets.UTF_8)),
                durable = true,
            ),
        ) { "Não foi possível guardar os conectores." }
    }

    private fun JsonObject.str(k: String): String? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    companion object {
        @Volatile private var instance: ConnectorStore? = null

        fun get(context: Context): ConnectorStore = instance ?: synchronized(this) {
            instance ?: ConnectorStore(
                File(context.filesDir, "connectors"),
                KeystoreKeyCipher("mika-connectors"),
            ).also { instance = it }
        }
    }
}
