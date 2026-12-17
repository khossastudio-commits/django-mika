package com.wangzan101.mika.smarthome

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Permissões da descoberta, por versão do Android. Só se pede o que a fonte
 * precisa, e só quando o utilizador manda descobrir (nunca no arranque).
 *
 * - mDNS/NSD: nenhuma permissão runtime. Só CHANGE_WIFI_MULTICAST_STATE
 *   (normal, no manifest) para o MulticastLock em redes que filtram multicast.
 * - BLE API 26–30 (Android 8–11): ACCESS_FINE_LOCATION (runtime) +
 *   BLUETOOTH/BLUETOOTH_ADMIN (normais, maxSdkVersion=30 no manifest).
 *   E a localização do sistema tem de estar LIGADA, senão o scan devolve
 *   zero resultados sem erro — limitação do Android, ver README.
 * - BLE API 31+ (Android 12+): BLUETOOTH_SCAN (runtime, com
 *   neverForLocation no manifest — não derivamos localização dos scans).
 *   BLUETOOTH_CONNECT só para ler o nome do aparelho via BluetoothDevice;
 *   o nome anunciado no scan lê-se sem ele, por isso é opcional aqui e
 *   obrigatório só se um provider for ligar (com confirmação).
 */
object SmartHomePermissions {

    /** Permissões runtime para scan BLE neste SDK. Puro/testável. */
    fun bleScanRuntimePermissions(sdkInt: Int): List<String> = when {
        sdkInt >= Build.VERSION_CODES.S -> listOf(Manifest.permission.BLUETOOTH_SCAN)
        else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    /** Permissões runtime opcionais que melhoram o scan (nomes BLE no Android 12+). */
    fun bleOptionalRuntimePermissions(sdkInt: Int): List<String> = when {
        sdkInt >= Build.VERSION_CODES.S -> listOf(Manifest.permission.BLUETOOTH_CONNECT)
        else -> emptyList()
    }

    /** mDNS não precisa de permissão runtime em nenhuma versão suportada (minSdk 26). */
    fun mdnsRuntimePermissions(sdkInt: Int): List<String> = emptyList()

    fun missingPermissions(context: Context, permissions: List<String>): List<String> =
        permissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }

    fun hasBleScanPermission(context: Context): Boolean =
        missingPermissions(context, bleScanRuntimePermissions(Build.VERSION.SDK_INT)).isEmpty()

    fun hasBluetoothConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            missingPermissions(context, listOf(Manifest.permission.BLUETOOTH_CONNECT)).isEmpty()

    /**
     * Localização do sistema ligada? Só interessa para BLE em API 26–30
     * (Android 8–11): com localização desligada o scan BLE não devolve nada.
     * API 31+ com neverForLocation não depende disto.
     */
    fun isLocationEnabledForLegacyBle(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    /** Explicação em português para pedir a permissão (UI/agente mostram isto, não o nome técnico). */
    fun explanationPt(source: SmartDeviceSource, sdkInt: Int = Build.VERSION.SDK_INT): String =
        when (source) {
            SmartDeviceSource.BLE -> if (sdkInt >= Build.VERSION_CODES.S) {
                "Para procurar aparelhos Bluetooth próximos, o Mika precisa da permissão " +
                    "«Dispositivos próximos». É só descoberta: não emparelha nem liga a nada sem lhe perguntar."
            } else {
                "No Android 8–11, procurar aparelhos Bluetooth exige a permissão de localização " +
                    "e a localização do telemóvel ligada (regra do Android). O Mika não guarda " +
                    "a sua localização; é só para o scan funcionar."
            }
            SmartDeviceSource.MDNS ->
                "Procurar na rede Wi-Fi local não precisa de permissões."
            else -> "Sem permissões adicionais."
        }
}
