package com.wangzan101.mika.settings.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.ActivateAll
import com.wangzan101.mika.settings.ActivateItem
import com.wangzan101.mika.settings.ActivateRow
import com.wangzan101.mika.settings.ActivateState
import com.wangzan101.mika.settings.ActivateStatus
import com.wangzan101.mika.settings.LocationGrant
import com.wangzan101.mika.settings.ShellKind
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.ValueTone
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * Definições › Activar tudo: um só ecrã com o estado REAL de cada coisa que o
 * Django Mika precisa (ver [ActivateAll.read]), para quê serve, e um botão que
 * abre a definição certa do sistema. Nada é activado às escondidas — quem
 * concede é o utilizador, nas definições do sistema ou no diálogo do sistema.
 *
 * Ao retomar o ecrã (voltar das definições) todos os estados são lidos outra
 * vez e o resumo «X de Y activos» actualiza. O arranque EMUI não dá para
 * verificar: aparece como «verificar à mão» e fica fora da contagem.
 */
@Composable
internal fun ActivateAllScreen(
    status: SystemStatus,
    onBack: () -> Unit,
    /** Cápsula desligada nas definições do Mika: o botão leva a essa página. */
    onOpenCapsule: () -> Unit = {},
    scrollState: ScrollState? = null,
) {
    val context = LocalContext.current
    var reads by remember { mutableIntStateOf(0) }
    // Voltar das definições do sistema = verificar tudo outra vez.
    LifecycleResumeEffect(Unit) { reads++; onPauseOrDispose {} }
    val s = remember(reads, status) { ActivateAll.read(context) }
    val rows = remember(s) { ActivateAll.rows(s) }
    val (on, total) = ActivateAll.summary(rows)
    val essential = ActivateAll.essentialMissing(s)

    // Permissão recusada e o sistema já não mostra o diálogo: abrir as
    // definições da app, onde o utilizador ainda pode conceder à mão.
    fun denied(permissions: List<String>) {
        reads++
        val activity = context.findActivity() ?: return
        val canAskAgain = permissions.any {
            ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
        }
        if (!canAskAgain) ActivateAll.openFirst(context, ActivateAll.appDetails(context))
    }
    val requestLocation = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        reads++
        if (result.values.none { it }) {
            denied(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }
    val requestMic = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) reads++ else denied(listOf(Manifest.permission.RECORD_AUDIO)) }
    val requestNotifications = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) reads++
        else if (Build.VERSION.SDK_INT >= 33) denied(listOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    fun action(row: ActivateRow) {
        when (row.item) {
            ActivateItem.Accessibility -> ActivateAll.openFirst(
                context, ActivateAll.accessibilitySettings(), ActivateAll.appDetails(context),
            )
            ActivateItem.Notifications ->
                // API 26–32 não há permissão runtime de notificações: directo ao interruptor.
                if (s.sdkInt >= 33 && !s.postNotificationsGranted) {
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ActivateAll.openFirst(
                        context, ActivateAll.appNotificationSettings(context), ActivateAll.appDetails(context),
                    )
                }
            ActivateItem.Capsule ->
                if (row.state == ActivateState.Partly && !s.capsuleModeOn) onOpenCapsule()
                else ActivateAll.openFirst(
                    context, ActivateAll.accessibilitySettings(), ActivateAll.appDetails(context),
                )
            ActivateItem.Battery ->
                if (s.batteryRestricted) ActivateAll.openFirst(context, ActivateAll.appDetails(context))
                else ActivateAll.openFirst(
                    context,
                    ActivateAll.requestIgnoreBatteryOptimizations(context),
                    ActivateAll.batteryOptimizationList(),
                    ActivateAll.appDetails(context),
                )
            ActivateItem.EmuiAutostart ->
                if (!ActivateAll.openEmuiAutostart(context)) {
                    Toast.makeText(context, R.string.activate_emui_fallback, Toast.LENGTH_LONG).show()
                    ActivateAll.openFirst(context, ActivateAll.appDetails(context))
                }
            ActivateItem.Location -> when {
                row.state == ActivateState.On ->
                    ActivateAll.openFirst(context, ActivateAll.appDetails(context))
                s.locationGrant != LocationGrant.None && !s.locationServicesOn ->
                    ActivateAll.openFirst(
                        context, ActivateAll.locationSettings(), ActivateAll.appDetails(context),
                    )
                else -> requestLocation.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                )
            }
            ActivateItem.Microphone ->
                if (s.microphoneGranted) ActivateAll.openFirst(context, ActivateAll.appDetails(context))
                else requestMic.launch(Manifest.permission.RECORD_AUDIO)
            ActivateItem.InstallPackages -> ActivateAll.openFirst(
                context, ActivateAll.installPackagesSettings(context), ActivateAll.appDetails(context),
            )
        }
    }

    PageScaffold(stringResource(R.string.activate_all_title), onBack, scrollState = scrollState) {
        FooterNote(stringResource(R.string.activate_intro))
        StateCard(
            if (on == total) MikaIcons.Check else MikaIcons.Exclaim,
            stringResource(R.string.activate_summary, on, total),
            stringResource(
                when {
                    on == total -> R.string.activate_summary_ok
                    essential -> R.string.activate_summary_essential
                    else -> R.string.activate_summary_some
                },
            ),
            when {
                on == total -> TileTone.Ok
                essential -> TileTone.Warn
                else -> TileTone.Neutral
            },
            Modifier.testTag("activate-summary"),
        )
        rows.forEach { row ->
            ActivateItemCard(row, s) { action(row) }
        }
        ShellCard(s, status.builtinShell == BuiltinShellStatus.Running)
    }
}

@Composable
private fun ActivateItemCard(row: ActivateRow, s: ActivateStatus, onAction: () -> Unit) {
    GroupCard {
        ListRow(
            row.item.icon(), stringResource(row.item.title()),
            subtitle = stringResource(row.item.purpose()),
            detail = row.detail(s),
            first = true, onClick = onAction,
            modifier = Modifier.testTag("activate-" + row.item.name.lowercase()),
        ) {
            RowValue(
                stringResource(
                    when (row.state) {
                        ActivateState.On -> R.string.state_on
                        ActivateState.Partly -> R.string.activate_state_partly
                        ActivateState.Off -> R.string.state_off
                        ActivateState.Unknown -> R.string.activate_state_unknown
                    },
                ),
                when (row.state) {
                    ActivateState.On -> ValueTone.Ok
                    ActivateState.Partly, ActivateState.Unknown -> ValueTone.Warn
                    ActivateState.Off -> ValueTone.Bad
                },
            )
            RowChevron()
        }
        Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            MikaButton(
                stringResource(row.buttonLabel(s)), onAction,
                modifier = Modifier.fillMaxWidth(),
                kind = if (row.state == ActivateState.On) ButtonKind.Tonal else ButtonKind.Primary,
                size = ButtonSize.Medium,
            )
        }
    }
}

/** Estado honesto do shell/helper: no Android 8 não existe, e diz-se isso. */
@Composable
private fun ShellCard(s: ActivateStatus, shellRunning: Boolean) {
    val kind = ActivateAll.shellKind(s.sdkInt, shellRunning)
    val legacyReady = s.accessibility == AccessibilityState.On
    val body = when (kind) {
        ShellKind.LegacyNoWirelessDebugging -> stringResource(R.string.activate_shell_body_no_wireless)
        ShellKind.LegacyWirelessUnused -> stringResource(R.string.activate_shell_body_wireless_unused)
        ShellKind.ModernRunning -> stringResource(R.string.activate_shell_body_modern_running)
        ShellKind.ModernNotRunning -> stringResource(R.string.activate_shell_body_modern_not_running)
    }
    val legacyLine = when (kind) {
        ShellKind.LegacyNoWirelessDebugging, ShellKind.LegacyWirelessUnused -> stringResource(
            if (legacyReady) R.string.activate_shell_legacy_ready
            else R.string.activate_shell_legacy_needs_a11y,
        )
        else -> null
    }
    StateCard(
        MikaIcons.Terminal, stringResource(R.string.activate_shell_title),
        listOfNotNull(body, legacyLine).joinToString("\n"),
        when {
            kind == ShellKind.ModernRunning || (legacyLine != null && legacyReady) -> TileTone.Ok
            kind == ShellKind.ModernNotRunning || legacyLine != null -> TileTone.Warn
            else -> TileTone.Neutral
        },
        Modifier.testTag("activate-shell"),
    )
}

/** Linha «Activar tudo» nas Definições: «X de Y activos», com aviso se faltar o essencial. */
@Composable
internal fun activateAllSummary(): Pair<String, ValueTone> {
    val context = LocalContext.current
    var reads by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { reads++; onPauseOrDispose {} }
    val s = remember(reads) { ActivateAll.read(context) }
    val (on, total) = ActivateAll.summary(ActivateAll.rows(s))
    val tone = when {
        ActivateAll.essentialMissing(s) -> ValueTone.Warn
        on == total -> ValueTone.Ok
        else -> ValueTone.Plain
    }
    return stringResource(R.string.activate_summary, on, total) to tone
}

private fun ActivateItem.icon(): ImageVector = when (this) {
    ActivateItem.Accessibility -> MikaIcons.Eye
    ActivateItem.Notifications -> MikaIcons.Bell
    ActivateItem.Capsule -> MikaIcons.Ring
    ActivateItem.Battery -> MikaIcons.Leaf
    ActivateItem.EmuiAutostart -> MikaIcons.Clock
    ActivateItem.Location -> MikaIcons.Pin
    ActivateItem.Microphone -> MikaIcons.Mic
    ActivateItem.InstallPackages -> MikaIcons.Download
}

private fun ActivateItem.title(): Int = when (this) {
    ActivateItem.Accessibility -> R.string.settings_a11y
    ActivateItem.Notifications -> R.string.perm_notifications
    ActivateItem.Capsule -> R.string.activate_capsule_title
    ActivateItem.Battery -> R.string.perm_battery
    ActivateItem.EmuiAutostart -> R.string.activate_emui_title
    ActivateItem.Location -> R.string.activate_location_title
    ActivateItem.Microphone -> R.string.activate_mic_title
    ActivateItem.InstallPackages -> R.string.activate_install_title
}

private fun ActivateItem.purpose(): Int = when (this) {
    ActivateItem.Accessibility -> R.string.activate_a11y_purpose
    ActivateItem.Notifications -> R.string.activate_notif_purpose
    ActivateItem.Capsule -> R.string.activate_capsule_purpose
    ActivateItem.Battery -> R.string.activate_battery_purpose
    ActivateItem.EmuiAutostart -> R.string.activate_emui_purpose
    ActivateItem.Location -> R.string.activate_location_purpose
    ActivateItem.Microphone -> R.string.activate_mic_purpose
    ActivateItem.InstallPackages -> R.string.activate_install_purpose
}

@Composable
private fun ActivateRow.detail(s: ActivateStatus): String? = when (item) {
    ActivateItem.Accessibility -> when (s.accessibility) {
        AccessibilityState.EnabledNotRunning -> stringResource(R.string.activate_a11y_not_running)
        AccessibilityState.Off -> stringResource(R.string.activate_a11y_steps)
        AccessibilityState.On -> null
    }
    ActivateItem.Notifications ->
        if (state == ActivateState.Off) stringResource(R.string.activate_notif_detail) else null
    ActivateItem.Capsule ->
        if (state == ActivateState.Partly && !s.capsuleModeOn) {
            stringResource(R.string.activate_capsule_mode_off)
        } else {
            stringResource(
                if (s.canDrawOverlays) R.string.activate_capsule_detail_overlay_on
                else R.string.activate_capsule_detail_overlay_off,
            )
        }
    ActivateItem.Battery -> listOfNotNull(
        when {
            s.batteryRestricted -> stringResource(R.string.activate_battery_detail_restricted)
            !s.batteryIgnoringOptimizations -> stringResource(R.string.activate_battery_detail_partly)
            else -> null
        },
        if (s.emui) stringResource(R.string.activate_battery_emui_note) else null,
    ).joinToString("\n").ifEmpty { null }
    ActivateItem.EmuiAutostart -> stringResource(R.string.activate_emui_detail)
    ActivateItem.Location -> when {
        state == ActivateState.On -> null
        s.locationGrant == LocationGrant.None -> stringResource(R.string.activate_location_detail_none)
        !s.locationServicesOn -> stringResource(R.string.activate_location_detail_gps_off)
        else -> stringResource(R.string.activate_location_detail_coarse)
    }
    ActivateItem.Microphone -> null
    ActivateItem.InstallPackages ->
        if (state == ActivateState.Off) stringResource(R.string.activate_install_detail) else null
}

private fun ActivateRow.buttonLabel(s: ActivateStatus): Int = when {
    item == ActivateItem.EmuiAutostart -> R.string.activate_emui_button
    item == ActivateItem.Capsule && state == ActivateState.Partly && !s.capsuleModeOn ->
        R.string.activate_capsule_open_settings
    item == ActivateItem.Location && state == ActivateState.Partly &&
        s.locationGrant != LocationGrant.None && !s.locationServicesOn ->
        R.string.activate_location_open_gps
    state == ActivateState.On -> R.string.activate_view_settings
    item == ActivateItem.Microphone || item == ActivateItem.Location -> R.string.allow
    item == ActivateItem.Notifications && s.sdkInt >= 33 && !s.postNotificationsGranted -> R.string.allow
    item == ActivateItem.Battery -> R.string.perm_go
    else -> R.string.activate_open_settings
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
