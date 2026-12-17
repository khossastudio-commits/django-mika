package com.wangzan101.mika.smarthome

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Descoberta mDNS/DNS-SD na rede local via [NsdManager] (existe desde API 16;
 * aqui minSdk 26). Só descobre e resolve — não liga a nenhum aparelho.
 *
 * Serviços procurados: HTTP genérico, HomeKit (_hap), Chromecast/Google Home
 * (_googlecast), Spotify Connect, impressoras (_ipp/_printer), AirPlay,
 * Matter, SSH/SMB (computadores). Ver [DeviceClassifier.MDNS_SERVICE_TYPES].
 *
 * Guardas de API:
 * - API 34+ (Android 14): `resolveService` foi descontinuado; usa-se
 *   `registerServiceInfoCallback` e `hostAddresses`.
 * - API 26–33: `resolveService` clássico, serializado com mutex (o NSD antigo
 *   só aceita uma resolução de cada vez — FAILURE_ALREADY_ACTIVE) e `host`.
 *
 * MulticastLock: algumas redes/routers filtram multicast e o Wi-Fi do
 * telemóvel poupa energia ignorando-o; o lock (permissão normal
 * CHANGE_WIFI_MULTICAST_STATE) mantém a recepção durante o scan e é
 * libertado no fim, aconteça o que acontecer.
 */
class MdnsDiscovery(
    context: Context,
    private val serviceTypes: List<String> = DeviceClassifier.MDNS_SERVICE_TYPES,
) : DeviceDiscoverySource {

    override val source: SmartDeviceSource = SmartDeviceSource.MDNS

    private val appContext = context.applicationContext

    override suspend fun discover(timeoutMs: Long): DiscoveryResult {
        val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return DiscoveryResult.Unavailable("Serviço de descoberta de rede (NSD) indisponível neste aparelho.")

        val multicastLock = acquireMulticastLock()
        val found = ConcurrentHashMap<String, SmartDevice>()
        val resolving = ConcurrentHashMap.newKeySet<String>()
        val resolveMutex = Mutex()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()
        val startedAny = AtomicBoolean(false)
        val lastStartError = AtomicReference<String?>(null)

        try {
            for (serviceType in serviceTypes) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String) {
                        startedAny.set(true)
                    }

                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        val key = "${normalizeServiceType(serviceInfo.serviceType)}/${serviceInfo.serviceName}"
                        if (!resolving.add(key)) return // já resolvido/a resolver nesta ronda
                        scope.launch {
                            val resolved = resolveMutex.withLock {
                                withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(nsd, serviceInfo) }
                            }
                            if (resolved != null) {
                                toSmartDevice(resolved)?.let { device -> found[device.id] = device }
                            }
                        }
                    }

                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                        // Efémero: quem já foi visto nesta ronda fica na lista com o
                        // lastSeen dele; rondas futuras deixam de o ver. Não apagar
                        // aqui evita a lista piscar com anúncios intermitentes.
                    }

                    override fun onDiscoveryStopped(serviceType: String) = Unit

                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        lastStartError.set("NSD recusou procurar $serviceType (erro $errorCode).")
                        runCatching { nsd.stopServiceDiscovery(this) }
                    }

                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                }
                listeners += listener
                runCatching {
                    nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                }.onFailure { lastStartError.set(it.message ?: it.javaClass.simpleName) }
            }

            if (listeners.isEmpty()) {
                return DiscoveryResult.Failed(lastStartError.get() ?: "Não foi possível iniciar a descoberta mDNS.")
            }

            delay(timeoutMs.coerceIn(1_000, 60_000))
            // Pequena margem para resoluções em curso terminarem.
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                while (scope.coroutineContext[Job]?.children?.any { it.isActive } == true) delay(100)
            }
        } finally {
            listeners.forEach { listener -> runCatching { nsd.stopServiceDiscovery(listener) } }
            scope.cancel()
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
        }

        if (!startedAny.get() && found.isEmpty() && lastStartError.get() != null) {
            return DiscoveryResult.Unavailable(
                "A descoberta na rede local não arrancou (${lastStartError.get()}). " +
                    "Confirme que o Wi-Fi está ligado e ligado à rede de casa.",
            )
        }
        return DiscoveryResult.Found(DeviceDeduplication.deduplicate(found.values.toList()))
    }

    /** Resolve uma instância para host/porta/TXT, com a guarda API 34. */
    private suspend fun resolve(nsd: NsdManager, serviceInfo: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { continuation ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+: registerServiceInfoCallback substitui resolveService.
                lateinit var callback: NsdManager.ServiceInfoCallback
                callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onServiceUpdated(updated: NsdServiceInfo) {
                        runCatching { nsd.unregisterServiceInfoCallback(callback) }
                        if (continuation.isActive) continuation.resume(updated)
                    }

                    override fun onServiceLost() {
                        runCatching { nsd.unregisterServiceInfoCallback(callback) }
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                continuation.invokeOnCancellation {
                    runCatching { nsd.unregisterServiceInfoCallback(callback) }
                }
                runCatching {
                    nsd.registerServiceInfoCallback(serviceInfo, appContext.mainExecutor, callback)
                }.onFailure { if (continuation.isActive) continuation.resume(null) }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) {
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        if (continuation.isActive) continuation.resume(resolved)
                    }
                })
                }.onFailure { if (continuation.isActive) continuation.resume(null) }
            }
        }

    private fun toSmartDevice(info: NsdServiceInfo): SmartDevice? {
        val serviceType = normalizeServiceType(info.serviceType)
        val serviceName = info.serviceName?.trim().orEmpty()
        if (serviceName.isEmpty()) return null

        val host: String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.firstOrNull()?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        }
        val txt = runCatching {
            info.attributes.mapKeys { it.key.lowercase() }
                .mapValues { (_, value) -> value?.toString(Charsets.UTF_8) ?: "" }
        }.getOrDefault(emptyMap())

        val classification = DeviceClassifier.classifyMdns(serviceType, serviceName, txt)
        val address = SmartDeviceAddress(
            host = host,
            port = info.port.takeIf { it in 1..65535 },
            // Alguns firmwares põem o MAC no TXT ("mac"/"macaddress"); só aceitar se for MAC válido.
            macAddress = normalizeMacAddress(txt["mac"] ?: txt["macaddress"] ?: txt["mac_address"]),
            serviceType = serviceType,
            serviceName = serviceName,
            txtRecords = txt,
            url = if (serviceType == "_http._tcp" && host != null) {
                "http://$host${info.port.takeIf { it in 1..65535 && it != 80 }?.let { ":$it" } ?: ""}"
            } else {
                null
            },
        )
        return SmartDevice(
            id = stableSmartDeviceId(SmartDeviceSource.MDNS, address, serviceName),
            name = serviceName,
            type = classification.type,
            source = SmartDeviceSource.MDNS,
            sources = setOf(SmartDeviceSource.MDNS),
            address = address,
            capabilities = classification.capabilities,
            lastSeenMs = System.currentTimeMillis(),
        )
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? = runCatching {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        wifi.createMulticastLock(MULTICAST_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    companion object {
        private const val MULTICAST_LOCK_TAG = "mika-smarthome-mdns"
        private const val RESOLVE_TIMEOUT_MS: Long = 3_000

        /** "_googlecast._tcp." / "_googlecast._tcp.local." -> "_googlecast._tcp". */
        fun normalizeServiceType(raw: String?): String =
            raw?.trim()?.lowercase()
                ?.removeSuffix(".local.")
                ?.removeSuffix(".local")
                ?.trimEnd('.')
                .orEmpty()
    }
}
