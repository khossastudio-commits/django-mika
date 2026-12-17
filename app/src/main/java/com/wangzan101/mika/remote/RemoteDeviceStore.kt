package com.wangzan101.mika.remote

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.UUID

/**
 * Registo persistente de dispositivos remotos.
 *
 * Padrão do projecto (ver DeviceAccessSettings/ProviderStore): um único
 * ficheiro em filesDir, todo ele encriptado AES-GCM com chave do
 * AndroidKeyStore via [KeystoreKeyCipher] — alias próprio
 * "mika-remote-devices". Dentro vão metadados E segredos (chave privada
 * PKCS#8 / password); fora, o [devices] exposto à UI/agente nunca traz
 * segredo nenhum. Escrita atómica via [AtomicFiles].
 *
 * Nota: desinstalar a app destrói a chave do KeyStore e com ela este registo
 * (as chaves SSH geradas perdem-se; é preciso gerar novas e voltar a colar a
 * pública no destino). Backup/exportação deve tratar este ficheiro como os
 * outros segredos (ver BackupEngine) — ainda não ligado, ver README do pacote.
 */
class RemoteDeviceStore(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    private val file = File(dir, "remote-devices.bin")

    /** Metadados apenas — sem segredos. Seguro para UI e para o agente. */
    private val mutable = MutableStateFlow(readAll().map { it.device })
    val devices: StateFlow<List<RemoteDevice>> = mutable.asStateFlow()

    private data class Stored(val device: RemoteDevice, val secret: String?)

    @Synchronized
    fun device(idOrName: String): RemoteDevice? =
        mutable.value.firstOrNull { it.id == idOrName }
            ?: mutable.value.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }

    /**
     * Regista um dispositivo. Com [RemoteAuthMethod.KEY] e sem [secret],
     * gera o par de chaves no aparelho e devolve o dispositivo com a linha
     * pública para o utilizador instalar no destino.
     * Com PASSWORD, [secret] é obrigatório. Nunca registar [secret] em log.
     */
    @Synchronized
    fun add(
        name: String,
        host: String,
        port: Int = 22,
        username: String,
        authMethod: RemoteAuthMethod = RemoteAuthMethod.KEY,
        secret: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): RemoteDevice {
        val errors = validateRemoteDevice(name, host, port, username)
        require(errors.isEmpty()) { errors.joinToString(" ") }
        require(mutable.value.none { it.name.equals(name.trim(), ignoreCase = true) }) {
            "Já existe um dispositivo chamado '${name.trim()}'."
        }
        val (publicKeyLine, storedSecret) = when (authMethod) {
            RemoteAuthMethod.KEY -> if (secret.isNullOrBlank()) {
                val generated = RemoteKeyPair.generate("mika@${name.trim()}")
                generated.publicKeyLine to generated.privateKeyPkcs8Base64
            } else {
                // Chave importada pelo utilizador: guarda-se encriptada tal como veio (PKCS#8/PEM);
                // a linha pública tem de ser fornecida à parte pela UI (aqui fica null).
                null to secret
            }
            RemoteAuthMethod.PASSWORD -> {
                require(!secret.isNullOrEmpty()) { "Password obrigatória para este método de autenticação." }
                null to secret
            }
        }
        val device = RemoteDevice(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            host = host.trim(),
            port = port,
            username = username.trim(),
            authMethod = authMethod,
            publicKeyLine = publicKeyLine,
            createdAtMs = nowMs,
        )
        writeAll(readAll() + Stored(device, storedSecret))
        return device
    }

    /**
     * Edita um registo a partir do ecrã de definições. Regras de segurança:
     * - mudar host/porta desfixa a host key (o destino pode ser outro) e
     *   limpa o estado da última ligação;
     * - trocar para PASSWORD exige password nova; trocar para KEY sem
     *   segredo gera par novo (a pública antiga deixa de servir);
     * - manter KEY sem segredo novo mantém o par actual;
     * - segredo novo em KEY é chave importada (pública fica null).
     * Nunca devolver [secret] à UI nem registá-lo em log.
     */
    @Synchronized
    fun edit(
        id: String,
        name: String,
        host: String,
        port: Int,
        username: String,
        authMethod: RemoteAuthMethod,
        secret: String? = null,
    ): RemoteDevice {
        val errors = validateRemoteDevice(name, host, port, username)
        require(errors.isEmpty()) { errors.joinToString(" ") }
        val all = readAll()
        val current = all.firstOrNull { it.device.id == id }
            ?: throw IllegalArgumentException("Dispositivo desconhecido: $id")
        require(all.none { it.device.id != id && it.device.name.equals(name.trim(), ignoreCase = true) }) {
            "Já existe um dispositivo chamado '${name.trim()}'."
        }
        val old = current.device
        val destinationChanged = old.host != host.trim() || old.port != port
        val (publicKeyLine, storedSecret) = when {
            authMethod == RemoteAuthMethod.PASSWORD -> {
                val password = secret?.takeIf { it.isNotEmpty() }
                    ?: current.secret.takeIf { old.authMethod == RemoteAuthMethod.PASSWORD }
                    ?: throw IllegalArgumentException("Password obrigatória para este método de autenticação.")
                null to password
            }
            old.authMethod == RemoteAuthMethod.KEY && secret.isNullOrBlank() ->
                old.publicKeyLine to current.secret
            secret.isNullOrBlank() -> {
                val generated = RemoteKeyPair.generate("mika@${name.trim()}")
                generated.publicKeyLine to generated.privateKeyPkcs8Base64
            }
            else -> null to secret
        }
        val updated = old.copy(
            name = name.trim(),
            host = host.trim(),
            port = port,
            username = username.trim(),
            authMethod = authMethod,
            publicKeyLine = publicKeyLine,
            hostKeyFingerprint = if (destinationChanged) null else old.hostKeyFingerprint,
            lastConnectedAtMs = if (destinationChanged) null else old.lastConnectedAtMs,
            lastStatus = if (destinationChanged) RemoteDeviceStatus.UNKNOWN else old.lastStatus,
            lastStatusAtMs = if (destinationChanged) null else old.lastStatusAtMs,
        )
        writeAll(all.map { if (it.device.id == id) Stored(updated, storedSecret) else it })
        return updated
    }

    /** Gera um par de chaves novo para o dispositivo (rotação explícita do utilizador). */
    @Synchronized
    fun regenerateKey(id: String): RemoteDevice {
        val all = readAll()
        val current = all.firstOrNull { it.device.id == id }
            ?: throw IllegalArgumentException("Dispositivo desconhecido: $id")
        val generated = RemoteKeyPair.generate("mika@${current.device.name}")
        val updated = current.device.copy(
            authMethod = RemoteAuthMethod.KEY,
            publicKeyLine = generated.publicKeyLine,
        )
        writeAll(all.map {
            if (it.device.id == id) Stored(updated, generated.privateKeyPkcs8Base64) else it
        })
        return updated
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val all = readAll()
        val next = all.filterNot { it.device.id == id }
        if (next.size == all.size) return false
        writeAll(next)
        return true
    }

    /** Actualiza estado/última ligação/fingerprint fixado. Não mexe no segredo. */
    @Synchronized
    fun update(device: RemoteDevice) {
        val all = readAll()
        require(all.any { it.device.id == device.id }) { "Dispositivo desconhecido: ${device.id}" }
        writeAll(all.map { if (it.device.id == device.id) it.copy(device = device) else it })
    }

    /**
     * Segredo para o adaptador SSH (chave privada PKCS#8 Base64 ou password).
     * Só o [RemoteDeviceService] deve chamar isto, no momento de ligar.
     * Nunca devolver à UI/agente, nunca registar em log.
     */
    @Synchronized
    internal fun secretFor(id: String): String? = readAll().firstOrNull { it.device.id == id }?.secret

    private fun readAll(): List<Stored> {
        if (!file.isFile) return emptyList()
        // Se não desencripta (chave do KeyStore perdida/corrompido), falha fechado:
        // lista vazia em vez de inventar dispositivos ou expor texto simples.
        val plain = runCatching { cipher.decrypt(file.readBytes()) }.getOrNull() ?: return emptyList()
        return runCatching {
            val root = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject
            (root["devices"] as? JsonArray).orEmpty().map { element ->
                val o = element.jsonObject
                Stored(
                    device = RemoteDevice(
                        id = o.str("id") ?: error("id em falta"),
                        name = o.str("name") ?: "",
                        host = o.str("host") ?: "",
                        port = o["port"]?.jsonPrimitive?.intOrNull ?: 22,
                        username = o.str("username") ?: "",
                        authMethod = runCatching { RemoteAuthMethod.valueOf(o.str("auth") ?: "KEY") }
                            .getOrDefault(RemoteAuthMethod.KEY),
                        publicKeyLine = o.str("publicKey"),
                        hostKeyFingerprint = o.str("hostKeyFingerprint"),
                        createdAtMs = o["createdAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                        lastConnectedAtMs = o["lastConnectedAtMs"]?.jsonPrimitive?.longOrNull,
                        lastStatus = runCatching { RemoteDeviceStatus.valueOf(o.str("lastStatus") ?: "UNKNOWN") }
                            .getOrDefault(RemoteDeviceStatus.UNKNOWN),
                        lastStatusAtMs = o["lastStatusAtMs"]?.jsonPrimitive?.longOrNull,
                    ),
                    secret = o.str("secret"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(all: List<Stored>) {
        dir.mkdirs()
        val root = buildJsonObject {
            put("version", 1)
            put("devices", buildJsonArray {
                all.forEach { stored ->
                    val d = stored.device
                    add(buildJsonObject {
                        put("id", d.id); put("name", d.name); put("host", d.host)
                        put("port", d.port); put("username", d.username)
                        put("auth", d.authMethod.name)
                        d.publicKeyLine?.let { put("publicKey", it) }
                        d.hostKeyFingerprint?.let { put("hostKeyFingerprint", it) }
                        put("createdAtMs", d.createdAtMs)
                        d.lastConnectedAtMs?.let { put("lastConnectedAtMs", it) }
                        put("lastStatus", d.lastStatus.name)
                        d.lastStatusAtMs?.let { put("lastStatusAtMs", it) }
                        // Só dentro do blob encriptado. Nunca fora dele.
                        stored.secret?.let { put("secret", it) }
                    })
                }
            })
        }
        val encrypted = cipher.encrypt(root.toString().toByteArray(Charsets.UTF_8))
        check(AtomicFiles.write(file, encrypted, durable = true)) { "Não foi possível guardar os dispositivos remotos." }
        mutable.value = all.map { it.device }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        const val KEY_ALIAS = "mika-remote-devices"

        fun create(context: Context): RemoteDeviceStore =
            RemoteDeviceStore(File(context.filesDir, "remote"), KeystoreKeyCipher(KEY_ALIAS))
    }
}
