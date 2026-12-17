package com.wangzan101.mika.settings.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.text.DateFormat
import java.util.Date

/**
 * Definições › Computadores e casa: o ecrã que faltava para registar e gerir
 * tudo o que as fases anteriores construíram — computadores SSH (Tailscale/
 * LAN), ponte VPS, casa inteligente (descoberta, Home Assistant, MQTT) e
 * follow-ups e conectores de contas. Cinco separadores, um só ecrã, estilo visual existente.
 *
 * Regras em todas as secções: segredos guardados encriptados e nunca
 * mostrados depois de guardados; acções que alteram estado pedem
 * confirmação; erros mostrados tal como são, sem inventar sucesso.
 */
@Composable
fun RemoteHubScreen(onBack: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(0) }
    PageScaffold(stringResource(R.string.remote_hub_title), onBack) {
        SegmentedControl(
            options = listOf(
                stringResource(R.string.remote_hub_tab_computers),
                stringResource(R.string.remote_hub_tab_vps),
                stringResource(R.string.remote_hub_tab_home),
                stringResource(R.string.remote_hub_tab_followups),
                stringResource(R.string.remote_hub_tab_connectors),
            ),
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            tags = listOf("remote-hub-tab-computers", "remote-hub-tab-vps", "remote-hub-tab-home", "remote-hub-tab-followups", "remote-hub-tab-connectors"),
        )
        when (tab) {
            0 -> {
                DjangoChannelSection()
                RemoteDevicesSection()
            }
            1 -> VpsBridgeSection()
            2 -> SmartHomeSection()
            3 -> FollowUpsSection()
            else -> ConnectorsSection()
        }
        Spacer(Modifier.height(24.dp))
    }
}

// ---------- peças comuns das secções ----------

@Composable
internal fun HubField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String? = null,
    secret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    supporting: String? = null,
    isError: Boolean = false,
) {
    MikaTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        supportingText = supporting?.let { { Text(it) } },
        isError = isError,
        secret = secret,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false),
    )
}

@Composable
internal fun HubNote(text: String) {
    Text(
        text,
        style = MikaType.Caption,
        color = MikaTheme.colors.ink3,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
internal fun HubError(text: String?) {
    if (!text.isNullOrBlank()) {
        Text(
            text,
            style = MikaType.Caption,
            color = MikaTheme.colors.bad,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
}

@Composable
internal fun HubOk(text: String?) {
    if (!text.isNullOrBlank()) {
        Text(
            text,
            style = MikaType.Caption,
            color = MikaTheme.colors.ok,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
}

@Composable
internal fun HubPrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    MikaButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
internal fun HubSecondaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    MikaButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        kind = ButtonKind.Tonal,
        size = ButtonSize.Medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/** Confirmação genérica para acções que alteram estado. */
@Composable
internal fun HubConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    MikaDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.remote_hub_cancel)) }
        },
    )
}

internal fun hubFormatDateTime(ms: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

internal fun hubCopyText(context: Context, label: String, text: String, toast: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
}

internal fun hubShareText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, title)
        .putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, title))
}

@Composable
internal fun HubSectionLabel(text: String) = GroupLabel(text)

@Composable
internal fun HubCard(content: @Composable () -> Unit) {
    GroupCard { Column { content() } }
}

@Composable
internal fun HubActionRow(title: String, subtitle: String? = null, first: Boolean = false, onClick: () -> Unit) {
    ListRow(null, title, subtitle, first = first, onClick = onClick)
}

@Composable
internal fun rememberHubContext(): Context = LocalContext.current
