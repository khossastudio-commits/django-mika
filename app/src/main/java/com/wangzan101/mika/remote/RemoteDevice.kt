package com.wangzan101.mika.remote

/**
 * Dispositivos remotos (SSH) registados pelo utilizador — ex.: um PC na tailnet
 * Tailscale (100.x / nome .ts.net), um servidor na rede local ou uma VPS.
 *
 * Este ficheiro é só o modelo + validação + classificação do endereço.
 * Segredos (chave privada / password) NUNCA vivem aqui: ficam no
 * [RemoteDeviceStore], encriptados com a chave do AndroidKeyStore do projecto
 * ([com.wangzan101.mika.settings.KeystoreKeyCipher]), e nunca são devolvidos
 * à UI nem ao agente.
 */

enum class RemoteAuthMethod {
    /** Par de chaves gerado no telemóvel; a pública vai para ~/.ssh/authorized_keys do destino. Preferencial. */
    KEY,

    /** Password guardada encriptada. Só quando chave não é possível; a UI deve desencorajar. */
    PASSWORD,
}

enum class RemoteDeviceStatus {
    UNKNOWN, REACHABLE, UNREACHABLE, CONNECTED, AUTH_FAILED, HOST_KEY_MISMATCH,
}

/** Como o endereço se classifica — serve para avisar, nunca para bloquear à força. */
enum class RemoteAddressKind {
    /** 100.64.0.0/10 ou *.ts.net ou ULA Tailscale fd7a:115c:a1e0::/48. */
    TAILNET,

    /** RFC1918 / .local / nome simples (MagicDNS ou LAN). */
    PRIVATE_LAN,

    LOOPBACK,
    LINK_LOCAL,

    /** IP/hostname público: SSH exposto à internet. A UI/agente devem avisar. */
    PUBLIC,
}

data class RemoteDevice(
    val id: String,
    val name: String,
    /** IP tailnet/LAN, hostname MagicDNS (.ts.net), .local ou hostname público. Sem esquema, sem caminho. */
    val host: String,
    val port: Int = 22,
    val username: String,
    val authMethod: RemoteAuthMethod = RemoteAuthMethod.KEY,
    /** Linha authorized_keys (só a parte pública). Null em auth por password. */
    val publicKeyLine: String? = null,
    /** Fingerprint SHA256 da host key, fixado no primeiro uso (TOFU). Null = ainda não visto. */
    val hostKeyFingerprint: String? = null,
    val createdAtMs: Long = 0L,
    val lastConnectedAtMs: Long? = null,
    val lastStatus: RemoteDeviceStatus = RemoteDeviceStatus.UNKNOWN,
    val lastStatusAtMs: Long? = null,
) {
    val addressKind: RemoteAddressKind get() = classifyRemoteAddress(host)
    val isPublicAddress: Boolean get() = addressKind == RemoteAddressKind.PUBLIC

    /** Aviso para mostrar ao utilizador/agente, ou null se o endereço é privado/tailnet. */
    val publicAddressWarning: String?
        get() = if (isPublicAddress)
            "Endereço público ($host): o SSH fica exposto à internet. Prefira Tailscale (100.x / .ts.net) ou rede local."
        else null
}

private val HOST_REGEX = Regex("^[A-Za-z0-9._\\-:\\[\\]]+$")
private val USERNAME_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9._\\-]*$")

/** Valida um registo novo/editado. Devolve a lista de erros (vazia = válido). Não toca em segredos. */
fun validateRemoteDevice(name: String, host: String, port: Int, username: String): List<String> {
    val errors = mutableListOf<String>()
    if (name.isBlank() || name.length > 64) errors += "Nome obrigatório (máx. 64 caracteres)."
    val h = host.trim()
    if (h.isEmpty() || h.length > 255 || !HOST_REGEX.matches(h) || h.contains("://") || h.contains('/'))
        errors += "Endereço inválido: use IP (ex. 100.x.x.x), nome .ts.net ou hostname, sem esquema nem caminho."
    if (port !in 1..65535) errors += "Porta SSH inválida (1–65535)."
    if (!USERNAME_REGEX.matches(username.trim())) errors += "Utilizador SSH inválido."
    return errors
}

fun classifyRemoteAddress(rawHost: String): RemoteAddressKind {
    val host = rawHost.trim().trim('[', ']').lowercase()
    if (host == "localhost" || host == "::1") return RemoteAddressKind.LOOPBACK
    if (host.endsWith(".ts.net")) return RemoteAddressKind.TAILNET
    if (host.endsWith(".local")) return RemoteAddressKind.PRIVATE_LAN

    parseIpv4(host)?.let { (a, b, _, _) ->
        return when {
            a == 127 -> RemoteAddressKind.LOOPBACK
            a == 100 && b in 64..127 -> RemoteAddressKind.TAILNET // CGNAT 100.64.0.0/10 (Tailscale)
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> RemoteAddressKind.PRIVATE_LAN
            a == 169 && b == 254 -> RemoteAddressKind.LINK_LOCAL
            else -> RemoteAddressKind.PUBLIC
        }
    }
    if (host.contains(':')) { // IPv6 (verificação por prefixo; suficiente para o aviso)
        return when {
            host.startsWith("fd7a:115c:a1e0:") || host == "fd7a:115c:a1e0::" -> RemoteAddressKind.TAILNET
            host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb") ->
                RemoteAddressKind.LINK_LOCAL
            host.startsWith("fc") || host.startsWith("fd") -> RemoteAddressKind.PRIVATE_LAN
            else -> RemoteAddressKind.PUBLIC
        }
    }
    // Nome simples sem domínio: MagicDNS da tailnet ou nome na LAN.
    if (!host.contains('.')) return RemoteAddressKind.PRIVATE_LAN
    return RemoteAddressKind.PUBLIC
}

private fun parseIpv4(host: String): List<Int>? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = parts.map { part ->
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        part.toInt().takeIf { it in 0..255 } ?: return null
    }
    return octets
}
