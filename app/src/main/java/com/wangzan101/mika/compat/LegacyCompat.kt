package com.wangzan101.mika.compat

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import java.io.File

/**
 * Mika Legacy Bridge — router de capacidades por versão do Android.
 *
 * Um só cérebro e um só código: em Android moderno (12+) tudo continua como
 * estava; em Android 8–11 (API 26–30) as funções que dependem de APIs novas
 * desligam com elegância (indisponível, sem crash) e as alternativas Legacy
 * (acessibilidade no ecrã principal, VoiceInteractionService, MediaProjection
 * com consentimento, ADB TCP/IP/root opcional) entram como providers.
 *
 * Regra: nunca chamar uma API acima do SDK do aparelho sem passar por aqui
 * ou por uma guarda SDK_INT equivalente no local da chamada.
 */
object LegacyCompat {
    val sdk: Int get() = Build.VERSION.SDK_INT

    /** Android 8/8.1 (API 26/27) — o alvo do Mika Legacy. */
    val isLegacy: Boolean get() = sdk < Build.VERSION_CODES.Q // < 29

    /** Papel de assistente moderno (RoleManager, API 29+). */
    val assistantRole: Boolean get() = sdk >= Build.VERSION_CODES.Q

    /** Depuração sem fio com emparelhamento (API 30+); o ajudante shell exige 31+. */
    val wirelessDebugging: Boolean get() = sdk >= Build.VERSION_CODES.R

    /** Ecrã virtual de fundo a sério: janelas/gestos noutro display (API 30+). */
    val backgroundDisplay: Boolean get() = sdk >= Build.VERSION_CODES.R

    /** Captura de ecrã por acessibilidade (API 30+); Legacy usa MediaProjection. */
    val accessibilityScreenshot: Boolean get() = sdk >= Build.VERSION_CODES.R

    /** Chamadas autónomas completas (telecom/permissões Android 12+). */
    val autonomousCalls: Boolean get() = sdk >= Build.VERSION_CODES.S

    /** Permissão de notificações em runtime (API 33+); antes é tradicional. */
    val notificationPermission: Boolean get() = sdk >= Build.VERSION_CODES.TIRAMISU

    /** Armazenamento clássico livre (Android 8): READ/WRITE_EXTERNAL_STORAGE. */
    val classicStorage: Boolean get() = sdk < Build.VERSION_CODES.Q

    /**
     * Colecção MediaStore de downloads. `MediaStore.Downloads` só existe na
     * API 29+ — tocar em EXTERNAL_CONTENT_URI na API 26-28 é NoSuchFieldError.
     * Antes da 29 usa-se a colecção Files clássica.
     */
    fun downloadsCollection(): Uri =
        if (sdk >= Build.VERSION_CODES.Q) MediaStore.Downloads.EXTERNAL_CONTENT_URI
        else MediaStore.Files.getContentUri("external")

    /**
     * Caminho DATA clássico para inserts na API 26-28 (sem RELATIVE_PATH,
     * o MediaProvider precisa do caminho absoluto). Null na API 29+.
     * Cria a pasta se a permissão clássica o permitir; se não, o insert
     * falha com excepção tratável em vez de crash.
     */
    fun legacyDownloadData(relativeDir: String, name: String): String? {
        if (sdk >= Build.VERSION_CODES.Q) return null
        @Suppress("DEPRECATION")
        val file = File(Environment.getExternalStorageDirectory(), "$relativeDir/$name")
        runCatching { file.parentFile?.mkdirs() }
        return file.absolutePath
    }

    /**
     * Acesso de ouvinte de notificações concedido?
     * `NotificationManager.isNotificationListenerAccessGranted` é API 27+;
     * na API 26 lê-se a lista clássica `enabled_notification_listeners`
     * (componentes separados por ':'). Sem isto, a API 26 dizia sempre
     * «sem acesso» mesmo com acesso dado.
     */
    fun notificationListenerGranted(context: Context, component: ComponentName): Boolean = runCatching {
        if (sdk >= Build.VERSION_CODES.O_MR1) {
            context.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(component)
        } else {
            val flat = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners",
            ).orEmpty()
            flat.split(':').any { entry ->
                ComponentName.unflattenFromString(entry)?.let {
                    it.packageName == component.packageName && it.className == component.className
                } == true
            }
        }
    }.getOrDefault(false)

    /** Flags para ler certificados de assinatura em qualquer API suportada. */
    @Suppress("DEPRECATION")
    fun signingFlags(): Int =
        if (sdk >= Build.VERSION_CODES.P) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES or
                android.content.pm.PackageManager.GET_SIGNATURES
        } else {
            android.content.pm.PackageManager.GET_SIGNATURES
        }

    /**
     * Bytes dos certificados de assinatura de um PackageInfo.
     * `signingInfo`/`SigningInfo` são API 28+; antes usa-se `signatures`.
     * O PackageInfo tem de ter sido obtido com [signingFlags].
     */
    @Suppress("DEPRECATION")
    fun signerCertBytes(info: android.content.pm.PackageInfo): List<ByteArray>? =
        if (sdk >= Build.VERSION_CODES.P) {
            (info.signingInfo?.apkContentsSigners ?: info.signatures)?.map { it.toByteArray() }
        } else {
            info.signatures?.map { it.toByteArray() }
        }

    /**
     * ActivityManager.isBackgroundRestricted é API 28+; antes devolve false
     * (não mascara leituras de bateria com NoSuchMethodError apanhado).
     */
    fun isBackgroundRestricted(context: Context): Boolean =
        sdk >= Build.VERSION_CODES.P &&
            context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted == true

    /**
     * OsConstants.O_CLOEXEC é API 27+ e não é constante compile-time.
     * 524288 = 0o2000000, valor Linux em arm/arm64/x86/x86_64.
     */
    val oCloexecFlag: Int
        get() = if (sdk >= Build.VERSION_CODES.O_MR1) android.system.OsConstants.O_CLOEXEC else 524288

    /** Texto curto para a UI explicar uma função indisponível no Legacy. */
    fun unavailablePt(feature: String): String =
        "$feature indisponível no Android ${Build.VERSION.RELEASE} (Mika Legacy). " +
            "O resto do Mika — chat, Codex, voz, web, ficheiros e acessibilidade no ecrã principal — continua a funcionar."
}
