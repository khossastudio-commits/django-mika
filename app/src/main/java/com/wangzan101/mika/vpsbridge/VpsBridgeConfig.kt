package com.wangzan101.mika.vpsbridge

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher

/**
 * Configuração da ponte VPS: URL + device_id em SharedPreferences, token
 * encriptado com o mesmo padrão de segredos do projecto ([KeystoreKeyCipher],
 * AES/GCM com chave no Android Keystore — ver settings/KeyCipher.kt).
 * O token nunca fica em claro no disco nem no código.
 *
 * API 26+: Keystore AES/GCM e Base64 existem desde muito antes; sem guardas
 * de versão necessárias aqui.
 */
class VpsBridgeConfig(
    context: Context,
    private val cipher: KeyCipher = KeystoreKeyCipher(KEY_ALIAS),
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Settings(val baseUrl: String, val deviceId: String, val token: String?) {
        val configured: Boolean get() = baseUrl.isNotEmpty() && !token.isNullOrEmpty()
    }

    fun load(): Settings = Settings(
        baseUrl = prefs.getString(KEY_URL, "") ?: "",
        deviceId = prefs.getString(KEY_DEVICE, DEFAULT_DEVICE) ?: DEFAULT_DEVICE,
        token = prefs.getString(KEY_TOKEN_ENC, null)?.let { encoded ->
            runCatching {
                cipher.decrypt(Base64.decode(encoded, Base64.NO_WRAP))
                    .toString(Charsets.UTF_8)
            }.getOrNull() // chave invalidada (ex.: restauro) = pedir token outra vez
        },
    )

    /** Devolve erro legível ou null se guardou. Token null = manter o actual. */
    fun save(baseUrl: String, deviceId: String, token: String?): String? {
        val url = baseUrl.trim().trimEnd('/')
        validateUrl(url)?.let { return it }
        val device = deviceId.trim()
        if (!DEVICE_ID_RE.matches(device)) {
            return "device_id inválido: use letras, dígitos, '.', '_' ou '-' (ex.: telemovel)."
        }
        val editor = prefs.edit().putString(KEY_URL, url).putString(KEY_DEVICE, device)
        if (token != null) {
            if (token.trim().length < 32) return "Token demasiado curto (mínimo 32 caracteres)."
            val encrypted = cipher.encrypt(token.trim().toByteArray(Charsets.UTF_8))
            editor.putString(KEY_TOKEN_ENC, Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
        editor.apply()
        return null
    }

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN_ENC).apply()
    }

    companion object {
        const val DEFAULT_DEVICE = "telemovel"
        private const val PREFS = "vps-bridge"
        private const val KEY_URL = "base_url"
        private const val KEY_DEVICE = "device_id"
        private const val KEY_TOKEN_ENC = "token_enc"
        private const val KEY_ALIAS = "mika-vps-bridge"
        private val DEVICE_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

        /**
         * HTTPS obrigatório: o token não viaja em claro. HTTP só para
         * localhost/emulador em desenvolvimento.
         */
        fun validateUrl(url: String): String? = when {
            url.startsWith("https://") && url.length > "https://".length -> null
            url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost") ||
                url.startsWith("http://10.0.2.2") -> null
            else -> "A URL da ponte tem de ser https:// (ex.: https://ponte.exemplo.com)."
        }
    }
}
