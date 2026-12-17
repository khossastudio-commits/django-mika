package com.wangzan101.mika.smarthome.providers

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher

/**
 * Segredos dos providers de casa inteligente (token do Home Assistant,
 * password MQTT, header de autenticação HTTP), encriptados AES-GCM com
 * chave no Android Keystore — o mesmo padrão de `vpsbridge/VpsBridgeConfig`
 * e `remote/RemoteDeviceStore`, alias próprio "mika-smarthome".
 *
 * Os providers recebem o segredo já desencriptado no construtor (config);
 * quem os constrói (registo/UI) lê daqui no momento de ligar. Assim os
 * providers ficam testáveis sem Android e o segredo nunca fica em claro
 * no disco, em logs ou em mensagens de erro.
 *
 * Chaves por convenção (ver [SmartHomeSecretKeys]):
 * "ha:<configId>:token", "mqtt:<configId>:password",
 * "http:<configId>:header:<nome>".
 *
 * Nota: desinstalar a app destrói a chave do Keystore e com ela os
 * segredos — o utilizador volta a colar o token/password. Se a chave for
 * invalidada (restauro), [secret] devolve null e pede-se outra vez.
 */
class SmartHomeSecretStore(
    context: Context,
    private val cipher: KeyCipher = KeystoreKeyCipher(KEY_ALIAS),
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun putSecret(key: String, value: String) {
        require(key.isNotBlank()) { "Chave de segredo vazia." }
        val encrypted = cipher.encrypt(value.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(key, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    /** Null = não guardado ou já não desencripta (pedir outra vez ao utilizador). */
    fun secret(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return runCatching {
            cipher.decrypt(Base64.decode(encoded, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    fun hasSecret(key: String): Boolean = prefs.contains(key)

    fun removeSecret(key: String) {
        prefs.edit().remove(key).apply()
    }

    /** Apaga todos os segredos de uma configuração (ex.: "ha:casa:"). */
    fun removeAllWithPrefix(prefix: String) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }

    companion object {
        private const val PREFS = "smarthome-secrets"
        private const val KEY_ALIAS = "mika-smarthome"
    }
}

object SmartHomeSecretKeys {
    fun homeAssistantToken(configId: String) = "ha:$configId:token"
    fun mqttPassword(configId: String) = "mqtt:$configId:password"
    fun httpHeader(configId: String, headerName: String) =
        "http:$configId:header:${headerName.lowercase()}"
}
