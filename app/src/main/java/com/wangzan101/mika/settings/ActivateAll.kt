package com.wangzan101.mika.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.wangzan101.mika.a11y.MikaAccessibilityService
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.compat.LegacyCompat

/**
 * Ecrã «Activar tudo»: uma lista única do que o Django Mika precisa neste telemóvel,
 * cada item com o estado REAL lido do sistema neste momento — nunca assumido nem
 * guardado de uma leitura anterior.
 *
 * Nada é activado às escondidas: este ficheiro só lê estados e abre a página certa
 * das definições do sistema (ou pede a permissão runtime, que o sistema mostra).
 * Quem concede é sempre o utilizador.
 *
 * Honestidade EMUI/Honor: o arranque automático (Gestão de arranque) não tem API
 * pública para ler nem para ligar — o item aparece como [ActivateState.Unknown],
 * não entra na contagem «X de Y» e o botão tenta abrir a actividade Huawei/Honor
 * conhecida, com fallback para as definições da app e o caminho manual escrito.
 */
enum class ActivateItem {
    Accessibility, Notifications, Capsule, Battery, EmuiAutostart, Location, Microphone,
    /** Instalar pacotes (actualizações do próprio Mika): «fontes desconhecidas» por app. */
    InstallPackages,
}

/** [Unknown] = o Android não deixa verificar (arranque EMUI); não conta para o resumo. */
enum class ActivateState { On, Partly, Off, Unknown }

enum class LocationGrant { None, Coarse, Fine }

/** Leitura crua, verificada no sistema. A UI traduz isto; a lógica pura decide os estados. */
data class ActivateStatus(
    val sdkInt: Int,
    val accessibility: AccessibilityState,
    /** NotificationManagerCompat.areNotificationsEnabled() — o interruptor real da app. */
    val notificationsEnabled: Boolean,
    /** POST_NOTIFICATIONS concedida; em API 26–32 não existe permissão runtime, fica true. */
    val postNotificationsGranted: Boolean,
    /** Cápsula ligada nas definições do Mika (modo != Off). */
    val capsuleModeOn: Boolean,
    /**
     * Settings.canDrawOverlays(): lido e mostrado, mas NÃO é o que a cápsula usa.
     * A cápsula desenha via TYPE_ACCESSIBILITY_OVERLAY (OverlayHost), por isso o
     * estado do item depende da acessibilidade, não desta permissão — pedir
     * «desenhar sobre outras apps» seria pedir uma permissão que nada usa.
     */
    val canDrawOverlays: Boolean,
    val batteryIgnoringOptimizations: Boolean,
    /** Background restringido pelo sistema (API 28+; antes, false). */
    val batteryRestricted: Boolean,
    /** Huawei/Honor (EMUI/Magic UI): mostra o item de arranque manual. */
    val emui: Boolean,
    val locationGrant: LocationGrant,
    /** GPS/localização do telemóvel ligados (não é a permissão da app). */
    val locationServicesOn: Boolean,
    val microphoneGranted: Boolean,
    /**
     * PackageManager.canRequestPackageInstalls() — o interruptor real
     * «instalar apps desconhecidas» desta app (API 26+; minSdk é 26).
     * Sem ele, uma actualização descarregada não pode ser instalada.
     */
    val canInstallPackages: Boolean,
)

data class ActivateRow(val item: ActivateItem, val state: ActivateState) {
    /** Itens verificáveis entram no «X de Y activos»; o arranque EMUI não. */
    val countable: Boolean get() = state != ActivateState.Unknown
}

/** O que dizer do shell/helper do telefone, conforme a versão do Android. */
enum class ShellKind {
    /** API < 30: a Depuração sem fio nem existe no sistema (chegou no Android 11). */
    LegacyNoWirelessDebugging,
    /** API 30: existe Depuração sem fio, mas o helper/tela virtual do Mika pede Android 12+. */
    LegacyWirelessUnused,
    /** API 31+: helper ligado. */
    ModernRunning,
    /** API 31+: helper não ligado (emparelhamento em Controlo do celular). */
    ModernNotRunning,
}

object ActivateAll {

    // ---------- lógica pura (testável sem Android) ----------

    fun rows(s: ActivateStatus): List<ActivateRow> = buildList {
        add(ActivateRow(ActivateItem.Accessibility, when (s.accessibility) {
            AccessibilityState.On -> ActivateState.On
            // Ligado nas definições mas o serviço não está a correr: não é «activo».
            AccessibilityState.EnabledNotRunning -> ActivateState.Partly
            AccessibilityState.Off -> ActivateState.Off
        }))
        add(ActivateRow(ActivateItem.Notifications,
            if (s.notificationsEnabled && s.postNotificationsGranted) ActivateState.On else ActivateState.Off))
        add(ActivateRow(ActivateItem.Capsule, when {
            s.accessibility != AccessibilityState.On -> ActivateState.Off
            !s.capsuleModeOn -> ActivateState.Partly
            else -> ActivateState.On
        }))
        add(ActivateRow(ActivateItem.Battery, when {
            s.batteryRestricted -> ActivateState.Off
            s.batteryIgnoringOptimizations -> ActivateState.On
            // Optimizado: trabalha, mas o sistema pode adiar/matar em segundo plano.
            else -> ActivateState.Partly
        }))
        if (s.emui) add(ActivateRow(ActivateItem.EmuiAutostart, ActivateState.Unknown))
        add(ActivateRow(ActivateItem.Location, when {
            s.locationGrant == LocationGrant.None -> ActivateState.Off
            s.locationGrant == LocationGrant.Fine && s.locationServicesOn -> ActivateState.On
            // Só aproximada, ou permissão dada mas GPS desligado.
            else -> ActivateState.Partly
        }))
        add(ActivateRow(ActivateItem.Microphone,
            if (s.microphoneGranted) ActivateState.On else ActivateState.Off))
        // Verificável a sério (canRequestPackageInstalls), por isso conta no «X de Y».
        add(ActivateRow(ActivateItem.InstallPackages,
            if (s.canInstallPackages) ActivateState.On else ActivateState.Off))
    }

    /** «X de Y activos»: X = itens On, Y = itens verificáveis (Unknown fora). */
    fun summary(rows: List<ActivateRow>): Pair<Int, Int> =
        rows.count { it.state == ActivateState.On } to rows.count { it.countable }

    /** Essencial em falta = sem acessibilidade a correr ou sem notificações. */
    fun essentialMissing(s: ActivateStatus): Boolean =
        s.accessibility != AccessibilityState.On ||
            !(s.notificationsEnabled && s.postNotificationsGranted)

    fun isEmui(manufacturer: String?, brand: String?): Boolean =
        listOfNotNull(manufacturer, brand).any {
            it.contains("huawei", ignoreCase = true) || it.contains("honor", ignoreCase = true)
        }

    fun shellKind(sdkInt: Int, shellRunning: Boolean): ShellKind = when {
        sdkInt < 30 -> ShellKind.LegacyNoWirelessDebugging
        sdkInt < Prerequisites.MIN_SDK -> ShellKind.LegacyWirelessUnused
        shellRunning -> ShellKind.ModernRunning
        else -> ShellKind.ModernNotRunning
    }

    // ---------- leitura real do sistema ----------

    fun read(context: Context): ActivateStatus {
        val app = context.applicationContext
        val sdk = Build.VERSION.SDK_INT
        fun granted(permission: String) =
            app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        return ActivateStatus(
            sdkInt = sdk,
            accessibility = accessibilityState(app),
            notificationsEnabled = runCatching {
                NotificationManagerCompat.from(app).areNotificationsEnabled()
            }.getOrDefault(false),
            // API 26–32: notificações não têm permissão runtime; só o interruptor conta.
            postNotificationsGranted = sdk < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
            capsuleModeOn = runCatching {
                FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off
            }.getOrDefault(true),
            canDrawOverlays = runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false),
            batteryIgnoringOptimizations = runCatching {
                app.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(app.packageName) == true
            }.getOrDefault(false),
            batteryRestricted = runCatching { LegacyCompat.isBackgroundRestricted(app) }
                .getOrDefault(false),
            emui = isEmui(Build.MANUFACTURER, Build.BRAND),
            locationGrant = when {
                granted(Manifest.permission.ACCESS_FINE_LOCATION) -> LocationGrant.Fine
                granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> LocationGrant.Coarse
                else -> LocationGrant.None
            },
            locationServicesOn = locationServicesOn(app, sdk),
            microphoneGranted = granted(Manifest.permission.RECORD_AUDIO),
            // API 26+ (minSdk 26): sem guarda de versão. Leitura real do sistema.
            canInstallPackages = runCatching {
                app.packageManager.canRequestPackageInstalls()
            }.getOrDefault(false),
        )
    }

    /**
     * A correr = serviço ligado neste processo. Ligado mas não a correr lê-se da
     * lista real em Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES (a mesma
     * leitura do SystemStatusMonitor, aqui para o ecrã ser auto-suficiente ao retomar).
     */
    private fun accessibilityState(app: Context): AccessibilityState {
        if (ScreenAccessibility.instance.value != null) return AccessibilityState.On
        val enabled = runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').mapNotNull { ComponentName.unflattenFromString(it.trim()) }
        }.getOrDefault(emptyList())
        val me = ComponentName(app, MikaAccessibilityService::class.java)
        return if (me in enabled) AccessibilityState.EnabledNotRunning else AccessibilityState.Off
    }

    private fun locationServicesOn(app: Context, sdk: Int): Boolean = runCatching {
        val lm = app.getSystemService(LocationManager::class.java) ?: return false
        if (sdk >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }.getOrDefault(false)

    // ---------- abrir a definição certa (quem concede é o utilizador) ----------

    fun accessibilitySettings() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun appNotificationSettings(context: Context) =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    fun appDetails(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null))

    /** Diálogo directo «ignorar optimização» (precisa da permissão declarada no manifesto). */
    fun requestIgnoreBatteryOptimizations(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.fromParts("package", context.packageName, null))

    fun batteryOptimizationList() = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun locationSettings() = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)

    /**
     * Página «instalar apps desconhecidas» desta app (API 26+), com o
     * package uri — a mesma que o fluxo de actualização já abre. Quem
     * concede é o utilizador; o Android confirma cada instalação depois.
     */
    fun installPackagesSettings(context: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.fromParts("package", context.packageName, null))

    /**
     * Actividades conhecidas de Gestão de arranque Huawei/Honor (EMUI/Magic UI).
     * Variam por versão e nem sempre são exportadas — por isso best-effort:
     * só abre a que resolver neste telemóvel; se nenhuma resolver, devolve false
     * e a UI cai para as definições da app + caminho manual escrito.
     */
    val EMUI_AUTOSTART_COMPONENTS: List<Pair<String, String>> = listOf(
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity",
    )

    fun openEmuiAutostart(context: Context): Boolean {
        for ((pkg, cls) in EMUI_AUTOSTART_COMPONENTS) {
            val intent = Intent().setComponent(ComponentName(pkg, cls))
            // QUERY_ALL_PACKAGES está declarado, por isso resolveActivity vê o systemmanager.
            if (intent.resolveActivity(context.packageManager) == null) continue
            if (openFirst(context, intent)) return true
        }
        return false
    }

    /** Tenta cada intent por ordem; true se algum abriu. */
    fun openFirst(context: Context, vararg intents: Intent): Boolean {
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        return false
    }
}
