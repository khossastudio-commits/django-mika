package com.wangzan101.mika.smarthome

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Descoberta Bluetooth LE: SÓ scan (nome anunciado, endereço, RSSI, serviços
 * anunciados). Nunca emparelha, nunca liga, nunca escreve características —
 * ligar a um aparelho BLE é decisão posterior, com confirmação do utilizador
 * e pelo provider certo.
 *
 * Permissões (ver [SmartHomePermissions]):
 * - API 26–30: ACCESS_FINE_LOCATION runtime + localização do sistema ligada
 *   (senão o Android devolve zero resultados em silêncio).
 * - API 31+: BLUETOOTH_SCAN runtime (neverForLocation no manifest);
 *   BLUETOOTH_CONNECT só melhora nomes — sem ele usa-se o nome anunciado.
 *
 * Limites do Android: scans frequentes são estrangulados (mais de ~5 arranques
 * em 30 s pode falhar com SCAN_FAILED_SCANNING_TOO_FREQUENTLY); endereços BLE
 * de muitos aparelhos rodam (privacidade), por isso um id "ble:…" pode mudar
 * entre dias — guardar por BLE só faz sentido para aparelhos com endereço fixo.
 */
class BleDiscovery(
    context: Context,
    /** Incluir anúncios sem nome e sem serviços (beacons anónimos). Por omissão fora: só fazem ruído. */
    private val includeAnonymous: Boolean = false,
) : DeviceDiscoverySource {

    override val source: SmartDeviceSource = SmartDeviceSource.BLE

    private val appContext = context.applicationContext

    @SuppressLint("MissingPermission") // permissões verificadas explicitamente antes do scan
    override suspend fun discover(timeoutMs: Long): DiscoveryResult {
        val missing = SmartHomePermissions.missingPermissions(
            appContext,
            SmartHomePermissions.bleScanRuntimePermissions(Build.VERSION.SDK_INT),
        )
        if (missing.isNotEmpty()) {
            return DiscoveryResult.PermissionMissing(
                permissions = missing,
                explanationPt = SmartHomePermissions.explanationPt(SmartDeviceSource.BLE),
            )
        }
        if (!SmartHomePermissions.isLocationEnabledForLegacyBle(appContext)) {
            return DiscoveryResult.Unavailable(
                "Neste Android (8–11), a procura Bluetooth só funciona com a localização " +
                    "do telemóvel ligada. Ligue a localização e tente outra vez — " +
                    "o Mika não guarda a sua localização.",
            )
        }

        val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return DiscoveryResult.Unavailable("Este aparelho não tem Bluetooth.")
        val adapter = bluetoothManager.adapter
            ?: return DiscoveryResult.Unavailable("Este aparelho não tem Bluetooth.")
        if (!adapter.isEnabled) {
            return DiscoveryResult.Unavailable("O Bluetooth está desligado. Ligue-o e tente outra vez.")
        }
        val scanner = adapter.bluetoothLeScanner
            ?: return DiscoveryResult.Unavailable("Bluetooth LE indisponível (Bluetooth a desligar/ligar?).")

        val found = ConcurrentHashMap<String, SmartDevice>()
        val scanError = AtomicReference<String?>(null)

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                toSmartDevice(result)?.let { device -> found[device.id] = device }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { result ->
                    toSmartDevice(result)?.let { device -> found[device.id] = device }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanError.set(when (errorCode) {
                    ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "Já há uma procura Bluetooth a correr."
                    ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "O Android recusou registar a procura Bluetooth."
                    ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "Este aparelho não suporta procura Bluetooth LE."
                    ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "Erro interno do Bluetooth ao procurar."
                    // 6 = SCAN_FAILED_SCANNING_TOO_FREQUENTLY (API 26+; constante nem sempre visível)
                    6 -> "Procuras Bluetooth demasiado frequentes — o Android estrangula scans " +
                        "repetidos. Espere cerca de 30 segundos e tente outra vez."
                    else -> "A procura Bluetooth falhou (erro $errorCode)."
                })
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                }
            }
            .build()

        return try {
            scanner.startScan(null, settings, callback)
            try {
                delay(timeoutMs.coerceIn(1_000, 30_000))
            } finally {
                runCatching { scanner.stopScan(callback) }
            }
            if (scanError.get() != null && found.isEmpty()) {
                DiscoveryResult.Unavailable(scanError.get()!!)
            } else {
                DiscoveryResult.Found(DeviceDeduplication.deduplicate(found.values.toList()))
            }
        } catch (e: Throwable) {
            if (e !is SecurityException) return DiscoveryResult.Unavailable(e.message ?: "Bluetooth indisponível")
            DiscoveryResult.PermissionMissing(
                permissions = SmartHomePermissions.bleScanRuntimePermissions(Build.VERSION.SDK_INT),
                explanationPt = SmartHomePermissions.explanationPt(SmartDeviceSource.BLE),
            )
        }
    }

    @SuppressLint("MissingPermission") // nome/endereço lidos com runCatching; sem CONNECT cai para o anunciado
    private fun toSmartDevice(result: ScanResult): SmartDevice? {
        val device = result.device ?: return null
        val address = runCatching { device.address }.getOrNull()?.let { normalizeMacAddress(it) }
            ?: return null
        val record = result.scanRecord
        val advertisedName = record?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
        val systemName = if (SmartHomePermissions.hasBluetoothConnectPermission(appContext)) {
            runCatching { device.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val serviceUuids = record?.serviceUuids
            ?.map { it.uuid.toString().lowercase() }
            ?.distinct()
            .orEmpty()

        val name = advertisedName ?: systemName
        if (name == null && serviceUuids.isEmpty() && !includeAnonymous) return null

        val classification = DeviceClassifier.classifyBle(serviceUuids, name)
        val smartAddress = SmartDeviceAddress(bluetoothAddress = address)
        val displayName = name ?: "Bluetooth ${address.takeLast(8)}"
        return SmartDevice(
            id = stableSmartDeviceId(SmartDeviceSource.BLE, smartAddress, displayName),
            name = displayName,
            type = classification.type,
            source = SmartDeviceSource.BLE,
            sources = setOf(SmartDeviceSource.BLE),
            address = smartAddress,
            capabilities = classification.capabilities,
            lastSeenMs = System.currentTimeMillis(),
            rssi = result.rssi,
            bleServiceUuids = serviceUuids,
        )
    }
}
