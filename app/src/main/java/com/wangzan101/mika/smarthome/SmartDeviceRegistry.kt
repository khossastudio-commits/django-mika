package com.wangzan101.mika.smarthome

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Registo unificado: guardados (persistentes, encriptados) + descobertos
 * efémeros (só memória), deduplicados numa lista só.
 *
 * É o ponto de leitura para UI, agente e routing:
 * - [devices] — tudo, sem duplicados, favoritos/guardados primeiro.
 * - [find] — por id estável ou nome (exacto, sem distinguir maiúsculas).
 * - [ingestDiscovery] — fontes de descoberta/providers despejam aqui o que viram.
 * - [addManual] / [save] / [rename] / [setFavourite] / [removeSaved] — o que
 *   o utilizador decide guardar fica; o resto é efémero e some.
 *
 * Descobertos efémeros nunca são escritos em disco: uma lista de aparelhos
 * da casa só fica guardada se o utilizador a guardar.
 */
class SmartDeviceRegistry(
    private val store: SmartDeviceStore,
) {
    private val ephemeral = MutableStateFlow<List<SmartDevice>>(emptyList())

    /** Só os descobertos nesta sessão (ainda não guardados podem estar aqui). */
    val discovered: StateFlow<List<SmartDevice>> = ephemeral.asStateFlow()

    val saved: StateFlow<List<SmartDevice>> = store.savedDevices

    private val mutableAll = MutableStateFlow(combine())
    val devices: StateFlow<List<SmartDevice>> = mutableAll.asStateFlow()

    private fun combine(): List<SmartDevice> =
        DeviceDeduplication.deduplicate(store.savedDevices.value + ephemeral.value)

    @Synchronized
    private fun refresh() {
        mutableAll.value = combine()
    }

    fun find(idOrName: String): SmartDevice? {
        val all = mutableAll.value
        return all.firstOrNull { it.id == idOrName }
            ?: all.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
            ?: all.firstOrNull { it.discoveredName?.equals(idOrName, ignoreCase = true) == true }
    }

    /**
     * Recebe resultados de uma ronda de descoberta (mDNS/BLE/provider).
     * Funde com o que já havia em memória; não guarda nada em disco.
     * Devolve a lista unificada actualizada.
     */
    @Synchronized
    fun ingestDiscovery(found: List<SmartDevice>): List<SmartDevice> {
        if (found.isNotEmpty()) {
            ephemeral.value = DeviceDeduplication.deduplicate(ephemeral.value + found)
            refresh()
        }
        return mutableAll.value
    }

    /** Esquece os descobertos efémeros (guardados ficam). */
    @Synchronized
    fun clearDiscovered() {
        ephemeral.value = emptyList()
        refresh()
    }

    /**
     * Registo manual por IP/hostname e/ou MAC (alvo Wake-on-LAN).
     * Fica guardado de imediato — foi o utilizador que o escreveu.
     * Com MAC, o id deriva do MAC (funde com descobertas futuras do mesmo
     * aparelho); sem MAC, UUID persistido no store.
     */
    @Synchronized
    fun addManual(
        name: String,
        host: String? = null,
        port: Int? = null,
        macAddress: String? = null,
        type: SmartDeviceType = SmartDeviceType.UNKNOWN,
        favourite: Boolean = false,
    ): SmartDevice {
        val errors = validateManualDevice(name, host, port, macAddress)
        require(errors.isEmpty()) { errors.joinToString(" ") }
        val mac = normalizeMacAddress(macAddress)
        val address = SmartDeviceAddress(
            host = host?.trim()?.takeIf { it.isNotEmpty() },
            port = port,
            macAddress = mac,
        )
        val device = SmartDevice(
            id = mac?.let { "mac:${it.lowercase()}" }
                ?: address.host?.let { stableSmartDeviceId(SmartDeviceSource.MANUAL, address, name) }
                ?: "manual:${UUID.randomUUID()}",
            name = name.trim(),
            type = type,
            source = SmartDeviceSource.MANUAL,
            sources = setOf(SmartDeviceSource.MANUAL),
            address = address,
            capabilities = DeviceClassifier.defaultCapabilities(type, hasMac = mac != null),
            saved = true,
            favourite = favourite,
        )
        val stored = store.save(device)
        refresh()
        return find(stored.id) ?: stored
    }

    /** Guarda um descoberto (passa a persistente; nome/favorito sobrevivem a scans futuros). */
    @Synchronized
    fun save(device: SmartDevice): SmartDevice {
        val stored = store.save(device)
        refresh()
        return find(stored.id) ?: stored
    }

    @Synchronized
    fun rename(id: String, newName: String): SmartDevice? {
        // Renomear um efémero guarda-o primeiro: o nome do utilizador é uma
        // decisão dele e não pode sumir no próximo scan.
        val current = find(id) ?: return null
        val savedDevice = if (current.saved) current else store.save(current)
        val renamed = store.rename(savedDevice.id, newName) ?: return null
        refresh()
        return find(renamed.id) ?: renamed
    }

    @Synchronized
    fun setFavourite(id: String, favourite: Boolean): SmartDevice? {
        val current = find(id) ?: return null
        val savedDevice = if (current.saved) current else store.save(current)
        val updated = store.setFavourite(savedDevice.id, favourite) ?: return null
        refresh()
        return find(updated.id) ?: updated
    }

    /** Remove dos guardados. Se ainda estiver descoberto nesta sessão, continua visível como efémero. */
    @Synchronized
    fun removeSaved(id: String): Boolean {
        val removed = store.remove(id)
        if (removed) refresh()
        return removed
    }

    companion object {
        fun create(context: Context): SmartDeviceRegistry =
            SmartDeviceRegistry(SmartDeviceStore.create(context))
    }
}
