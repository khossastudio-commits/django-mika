package com.wangzan101.mika.smarthome

/**
 * Deduplicação/fusão pura (sem Android): o mesmo aparelho visto por várias
 * fontes (mDNS + manual, Cast + Spotify Connect no mesmo host, guardado +
 * redescoberto) aparece UMA vez, com o melhor de cada vista.
 *
 * Identidade: duas vistas são o mesmo aparelho se partilharem uma chave forte
 * (ver [identityKeys]). Host sozinho NÃO chega — um PC anuncia _ssh, _smb e
 * _http e continua a ser um computador, mas uma impressora e um router podem
 * partilhar IP via NAT/port-forward e não são o mesmo aparelho; por isso
 * host só funde junto com nome normalizado igual ou mesmo tipo conhecido.
 */
object DeviceDeduplication {

    /** Chaves de identidade forte de uma vista do aparelho. */
    fun identityKeys(device: SmartDevice): Set<String> {
        val keys = mutableSetOf<String>()
        val a = device.address
        normalizeMacAddress(a.macAddress)?.let { keys += "mac:${it.lowercase()}" }
        normalizeMacAddress(a.bluetoothAddress)?.let { keys += "ble:${it.lowercase()}" }
        a.providerRef?.trim()?.takeIf { it.isNotEmpty() }?.let {
            keys += "provider:${device.source.name.lowercase()}:${it.lowercase()}"
        }
        val svcType = a.serviceType?.trim()?.lowercase()
        val svcName = a.serviceName?.trim()?.lowercase()
        if (!svcType.isNullOrEmpty() && !svcName.isNullOrEmpty()) {
            keys += "mdns:$svcType/$svcName"
        }
        val host = a.host?.trim()?.lowercase()
        if (!host.isNullOrEmpty()) {
            // Mesmo host + mesmo nome (Cast "Sala" + Spotify "Sala") = mesmo aparelho.
            keys += "host-name:$host|${normalizeName(device.discoveredName ?: device.name)}"
            // Mesmo host + mesma porta = mesmo serviço, mesmo com nomes diferentes.
            a.port?.let { keys += "host-port:$host:$it" }
        }
        keys += "id:${device.id}"
        return keys
    }

    fun normalizeName(name: String): String =
        name.trim().lowercase().replace(Regex("\\s+"), " ")

    fun isSameDevice(a: SmartDevice, b: SmartDevice): Boolean =
        identityKeys(a).intersect(identityKeys(b)).isNotEmpty()

    /**
     * Funde duas vistas do mesmo aparelho.
     * - Guardado/renomeado pelo utilizador ganha no nome, favorito e tipo
     *   escolhido à mão (tipo conhecido ganha a UNKNOWN de qualquer lado).
     * - Capacidades e fontes unem-se; estado e lastSeen vêm da vista mais fresca.
     * - Endereço completa-se campo a campo (o que uma fonte não sabe, a outra sabe).
     * - O id fica o do guardado, senão o mais "forte" (mac/ble/provider > mdns > host).
     */
    fun merge(a: SmartDevice, b: SmartDevice): SmartDevice {
        val saved = when {
            a.saved && !b.saved -> a
            b.saved && !a.saved -> b
            else -> null
        }
        val fresher = when {
            (a.lastSeenMs ?: Long.MIN_VALUE) >= (b.lastSeenMs ?: Long.MIN_VALUE) -> a
            else -> b
        }
        val other = if (fresher === a) b else a

        val name = saved?.name ?: fresher.name
        val discoveredName = listOfNotNull(a.discoveredName, b.discoveredName)
            .firstOrNull { it != name }
            ?: listOf(a.name, b.name).firstOrNull { it != name }

        val type = when {
            saved != null && saved.type != SmartDeviceType.UNKNOWN -> saved.type
            fresher.type != SmartDeviceType.UNKNOWN -> fresher.type
            else -> other.type
        }

        return SmartDevice(
            id = saved?.id ?: strongerId(a.id, b.id),
            name = name,
            type = type,
            // Fonte principal: a do guardado; senão a que sabe comandar
            // (provider) ganha a descoberta passiva (mDNS/BLE).
            source = saved?.source ?: preferredSource(a.source, b.source),
            sources = a.sources + b.sources,
            address = mergeAddress(fresher.address, other.address),
            capabilities = a.capabilities + b.capabilities,
            state = if (!fresher.state.isEmpty) fresher.state else other.state,
            lastSeenMs = listOfNotNull(a.lastSeenMs, b.lastSeenMs).maxOrNull(),
            rssi = fresher.rssi ?: other.rssi,
            bleServiceUuids = (a.bleServiceUuids + b.bleServiceUuids).distinct(),
            saved = a.saved || b.saved,
            favourite = a.favourite || b.favourite,
            discoveredName = discoveredName,
        )
    }

    private fun mergeAddress(primary: SmartDeviceAddress, fallback: SmartDeviceAddress) =
        SmartDeviceAddress(
            host = primary.host ?: fallback.host,
            port = primary.port ?: fallback.port,
            macAddress = normalizeMacAddress(primary.macAddress)
                ?: normalizeMacAddress(fallback.macAddress),
            bluetoothAddress = normalizeMacAddress(primary.bluetoothAddress)
                ?: normalizeMacAddress(fallback.bluetoothAddress),
            serviceType = primary.serviceType ?: fallback.serviceType,
            serviceName = primary.serviceName ?: fallback.serviceName,
            txtRecords = fallback.txtRecords + primary.txtRecords,
            url = primary.url ?: fallback.url,
            providerRef = primary.providerRef ?: fallback.providerRef,
        )

    private fun idStrength(id: String): Int = when {
        id.startsWith("mac:") -> 5
        id.startsWith("ble:") -> 4
        id.startsWith("home_assistant:") || id.startsWith("mqtt:") || id.startsWith("http:") -> 3
        id.startsWith("mdns:") -> 2
        id.startsWith("host:") -> 1
        else -> 0 // manual:<uuid> e afins — só ganha se for o guardado
    }

    private fun strongerId(a: String, b: String): String =
        if (idStrength(a) >= idStrength(b)) a else b

    private fun sourceRank(source: SmartDeviceSource): Int = when (source) {
        SmartDeviceSource.HOME_ASSISTANT, SmartDeviceSource.MQTT, SmartDeviceSource.HTTP -> 3
        SmartDeviceSource.MANUAL -> 2
        SmartDeviceSource.MDNS -> 1
        SmartDeviceSource.BLE -> 0
    }

    private fun preferredSource(a: SmartDeviceSource, b: SmartDeviceSource): SmartDeviceSource =
        if (sourceRank(a) >= sourceRank(b)) a else b

    /**
     * Funde uma lista inteira (guardados + descobertos, ou várias rondas de
     * descoberta) numa lista sem duplicados. Ordem estável: favoritos
     * primeiro, depois guardados, depois por nome — a UI não salta a cada scan.
     */
    fun deduplicate(devices: List<SmartDevice>): List<SmartDevice> {
        val merged = mutableListOf<SmartDevice>()
        for (device in devices) {
            val index = merged.indexOfFirst { isSameDevice(it, device) }
            if (index >= 0) merged[index] = merge(merged[index], device) else merged += device
        }
        return merged.sortedWith(
            compareByDescending<SmartDevice> { it.favourite }
                .thenByDescending { it.saved }
                .thenBy { it.name.lowercase() },
        )
    }
}
