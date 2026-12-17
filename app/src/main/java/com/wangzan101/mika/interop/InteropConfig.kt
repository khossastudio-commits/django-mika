package com.wangzan101.mika.interop

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher

/**
 * Configuração da interoperabilidade: device_id do django na bridge e a
 * chave de confirmação do dono, encriptada com o mesmo padrão de segredos
 * do projecto (AES/GCM, chave no Android Keystore — ver VpsBridgeConfig).
 *
 * A chave de confirmação é gerada pelo dono (ex.:
 * `python3 -c "import secrets; print(secrets.token_urlsafe(48))"`) e é a
 * MESMA no Mika, no django e nos nós PC que verificam acções. É separada
 * do token da bridge: quem tiver só o token da bridge pode enfileirar
 * pedidos, mas não consegue forjar uma confirmação do dono.
 *
 * API 26+: Keystore AES/GCM e Base64 sem guardas de versão.
 */
class InteropConfig(
    context: Context,
    private val cipher: KeyCipher = KeystoreKeyCipher(KEY_ALIAS),
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val djangoDeviceId: String
        get() = prefs.getString(KEY_DJANGO_DEVICE, DEFAULT_DJANGO_DEVICE)
            ?: DEFAULT_DJANGO_DEVICE

    /** Rede local deste telemóvel (ex.: "casa"), para routing; pode ser null. */
    val localNetworkId: String?
        get() = prefs.getString(KEY_LOCAL_NETWORK, null)?.ifEmpty { null }

    fun hasConfirmationKey(): Boolean = confirmationKey() != null

    /** Chave em claro só em memória, para assinar/verificar. Nunca registar. */
    fun confirmationKey(): String? {
        val encoded = prefs.getString(KEY_CONFIRMATION_ENC, null) ?: return null
        return runCatching {
            cipher.decrypt(Base64.decode(encoded, Base64.NO_WRAP))
                .toString(Charsets.UTF_8)
        }.getOrNull() // chave invalidada (ex.: restauro) = pedir outra vez
    }

    /** Devolve erro legível ou null se guardou. */
    fun save(
        djangoDeviceId: String,
        localNetworkId: String?,
        confirmationKey: String?,
    ): String? {
        val device = djangoDeviceId.trim()
        if (!DEVICE_ID_RE.matches(device)) {
            return "device_id do django inválido (ex.: django)."
        }
        val network = localNetworkId?.trim().orEmpty()
        if (network.isNotEmpty() && !DEVICE_ID_RE.matches(network)) {
            return "network_id inválido (ex.: casa)."
        }
        val editor = prefs.edit()
            .putString(KEY_DJANGO_DEVICE, device)
            .putString(KEY_LOCAL_NETWORK, network)
        if (confirmationKey != null) {
            if (confirmationKey.trim().length < 32) {
                return "Chave de confirmação demasiado curta (mínimo 32 caracteres)."
            }
            val encrypted = cipher.encrypt(
                confirmationKey.trim().toByteArray(Charsets.UTF_8))
            editor.putString(
                KEY_CONFIRMATION_ENC,
                Base64.encodeToString(encrypted, Base64.NO_WRAP),
            )
        }
        editor.apply()
        return null
    }

    fun clearConfirmationKey() {
        prefs.edit().remove(KEY_CONFIRMATION_ENC).apply()
    }

    companion object {
        const val DEFAULT_DJANGO_DEVICE = "django"
        private const val PREFS = "interop"
        private const val KEY_DJANGO_DEVICE = "django_device_id"
        private const val KEY_LOCAL_NETWORK = "local_network_id"
        private const val KEY_CONFIRMATION_ENC = "confirmation_key_enc"
        private const val KEY_ALIAS = "mika-interop-confirmation"
        private val DEVICE_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    }
}
