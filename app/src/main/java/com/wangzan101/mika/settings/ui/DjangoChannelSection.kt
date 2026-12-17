package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.djangochannel.DjangoChannelServer
import com.wangzan101.mika.djangochannel.DjangoChannelStore
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Secção «Canal django» (v72) em Definições › Computadores e casa: estado do
 * servidor que o django usa para ligar ao telemóvel pela tailnet, token de
 * acesso (mostrado só aqui, para entregar ao django) e pedidos pendentes.
 * Tarefas do django nunca executam sozinhas — ficam pendentes para o
 * Sr. Denzel decidir.
 */
@Composable
internal fun DjangoChannelSection() {
    val context = LocalContext.current
    var token by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(DjangoChannelServer.listening) }
    var records by remember { mutableStateOf<List<DjangoChannelStore.Record>>(emptyList()) }
    var confirmRegen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            DjangoChannelServer.start(context)
            token = DjangoChannelStore.token(context)
            records = DjangoChannelStore.recent(context)
        }
        listening = DjangoChannelServer.listening
    }

    HubSectionLabel(stringResource(R.string.remote_hub_django_channel))
    HubCard {
        HubNote(
            if (listening) stringResource(R.string.remote_hub_django_listening, DjangoChannelServer.PORT)
            else stringResource(R.string.remote_hub_django_starting),
        )
        HubNote(stringResource(R.string.remote_hub_django_note))
        token?.let { current ->
            Text(
                current,
                style = MikaType.Caption,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            HubSecondaryButton(stringResource(R.string.remote_hub_django_copy_token)) {
                hubCopyText(
                    context, "django-channel-token", current,
                    context.getString(R.string.remote_hub_django_token_copied),
                )
            }
            HubSecondaryButton(stringResource(R.string.remote_hub_django_regen)) { confirmRegen = true }
        }
    }
    if (records.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        HubSectionLabel(stringResource(R.string.remote_hub_django_recent))
        HubCard {
            records.forEach { record ->
                HubNote("#${record.id} · ${record.tipo} · ${record.estado} · ${hubFormatDateTime(record.ts)}\n${record.texto}")
            }
        }
    }
    Spacer(Modifier.height(16.dp))

    if (confirmRegen) {
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_django_regen),
            body = stringResource(R.string.remote_hub_django_regen_body),
            confirmLabel = stringResource(R.string.remote_hub_django_regen),
            onDismiss = { confirmRegen = false },
            onConfirm = {
                confirmRegen = false
                token = DjangoChannelStore.regenerate(context)
            },
        )
    }
}
