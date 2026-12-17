package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.connectors.ConnectorAuditLog
import com.wangzan101.mika.connectors.ConnectorStore
import com.wangzan101.mika.connectors.FacebookClient
import com.wangzan101.mika.connectors.GoogleOAuth
import com.wangzan101.mika.connectors.str
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Separador Conectores: Gmail/Drive/Calendário (OAuth Google com client
 * ID do utilizador), Facebook (token Graph API do utilizador, validado
 * em /me antes de guardar) e estado dos servidores MCP já registados.
 * Tokens encriptados, nunca mostrados depois de guardados; ligar/
 * desligar cada conector; scopes visíveis; auditoria recente.
 */
@Composable
internal fun ConnectorsSection() {
    val context = LocalContext.current
    val store = remember { ConnectorStore.get(context) }
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    var clientId by remember(state.googleClientId) { mutableStateOf(state.googleClientId) }
    var facebookToken by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmDisconnectGoogle by remember { mutableStateOf(false) }
    var confirmDisconnectFacebook by remember { mutableStateOf(false) }

    HubNote(stringResource(R.string.connectors_note))

    HubSectionLabel(stringResource(R.string.connectors_google_title))
    GroupCard {
        Column {
            ListRow(
                icon = null,
                title = state.googleAccount ?: stringResource(R.string.connectors_not_connected),
                subtitle = if (state.googleConnected) {
                    stringResource(R.string.connectors_google_connected)
                } else {
                    stringResource(R.string.connectors_google_hint)
                },
                first = true,
            )
            HubField(
                stringResource(R.string.connectors_google_client_id), clientId, { clientId = it },
                placeholder = "…apps.googleusercontent.com",
                supporting = stringResource(R.string.connectors_google_client_id_hint),
            )
            HubError(error)
            HubOk(message)
            HubPrimaryButton(
                stringResource(
                    if (state.googleConnected) R.string.connectors_reconnect else R.string.connectors_connect_google,
                ),
                enabled = !busy && clientId.isNotBlank(),
            ) {
                busy = true; error = null; message = null
                scope.launch {
                    store.setGoogleClientId(clientId)
                    when (val result = GoogleOAuth.authorize(context, clientId)) {
                        is GoogleOAuth.Result.Ok -> {
                            store.saveGoogle(result.tokens)
                            message = "OK · ${result.tokens.account ?: ""}"
                        }
                        is GoogleOAuth.Result.Failed -> error = result.error
                    }
                    busy = false
                }
            }
            if (state.googleConnected) {
                HubSecondaryButton(stringResource(R.string.connectors_disconnect), enabled = !busy) {
                    confirmDisconnectGoogle = true
                }
                if (state.googleScopes.isNotEmpty()) {
                    HubNote(
                        stringResource(R.string.connectors_scopes) + "\n" +
                            state.googleScopes.joinToString("\n"),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    HubSectionLabel(stringResource(R.string.connectors_facebook_title))
    GroupCard {
        Column {
            ListRow(
                icon = null,
                title = state.facebookAccount ?: stringResource(R.string.connectors_not_connected),
                subtitle = stringResource(R.string.connectors_facebook_hint),
                first = true,
            )
            HubField(
                stringResource(R.string.connectors_facebook_token), facebookToken, { facebookToken = it },
                secret = true,
                supporting = stringResource(
                    if (state.facebookConnected) R.string.remote_hub_token_saved
                    else R.string.remote_hub_token_none,
                ),
            )
            HubPrimaryButton(
                stringResource(R.string.connectors_connect_facebook),
                enabled = !busy && facebookToken.isNotBlank(),
            ) {
                busy = true; error = null; message = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { FacebookClient.me(facebookToken.trim()) }
                    }
                    busy = false
                    result.onSuccess { me ->
                        store.saveFacebook(facebookToken, me.str("name") ?: me.str("id"))
                        facebookToken = ""
                        message = "OK · ${me.str("name") ?: ""}"
                    }.onFailure { error = it.message ?: it.javaClass.simpleName }
                }
            }
            if (state.facebookConnected) {
                HubSecondaryButton(stringResource(R.string.connectors_disconnect), enabled = !busy) {
                    confirmDisconnectFacebook = true
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    HubSectionLabel(stringResource(R.string.connectors_enabled_title))
    GroupCard {
        Column {
            listOf(
                "gmail" to "Gmail",
                "drive" to "Google Drive",
                "calendar" to stringResource(R.string.connectors_calendar),
                "facebook" to "Facebook",
            ).forEachIndexed { index, (id, name) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ListRow(icon = null, title = name, first = index == 0, modifier = Modifier.weight(1f))
                    MikaSwitch(id !in state.disabled, { store.setEnabled(id, it) })
                }
            }
        }
    }

    val mcpServers = (context.applicationContext as? MikaApp)?.mcpServers?.servers?.collectAsState()?.value
        .orEmpty()
    HubSectionLabel(stringResource(R.string.connectors_mcp_title))
    GroupCard {
        Column {
            if (mcpServers.isEmpty()) {
                HubNote(stringResource(R.string.connectors_mcp_empty))
            } else {
                mcpServers.forEachIndexed { index, server ->
                    ListRow(
                        icon = null,
                        title = server.name,
                        subtitle = "${server.transport} · ${if (server.enabled) "on" else "off"}",
                        first = index == 0,
                    )
                }
                HubNote(stringResource(R.string.connectors_mcp_hint))
            }
        }
    }

    val audit = remember(state) {
        runCatching { ConnectorAuditLog.get(context).entries().takeLast(10).reversed() }
            .getOrDefault(emptyList())
    }
    if (audit.isNotEmpty()) {
        HubSectionLabel(stringResource(R.string.connectors_audit_title))
        GroupCard {
            Column {
                audit.forEachIndexed { index, entry ->
                    ListRow(
                        icon = null,
                        title = "${entry.connectorId}.${entry.action} · ${entry.outcome}",
                        subtitle = "${hubFormatDateTime(entry.atMs)} · ${entry.summary.take(120)}",
                        first = index == 0,
                    )
                }
            }
        }
    }

    if (confirmDisconnectGoogle) {
        HubConfirmDialog(
            title = stringResource(R.string.connectors_disconnect),
            body = stringResource(R.string.connectors_disconnect_google_body),
            confirmLabel = stringResource(R.string.connectors_disconnect),
            onDismiss = { confirmDisconnectGoogle = false },
            onConfirm = {
                confirmDisconnectGoogle = false
                store.disconnectGoogle()
            },
        )
    }
    if (confirmDisconnectFacebook) {
        HubConfirmDialog(
            title = stringResource(R.string.connectors_disconnect),
            body = stringResource(R.string.connectors_disconnect_facebook_body),
            confirmLabel = stringResource(R.string.connectors_disconnect),
            onDismiss = { confirmDisconnectFacebook = false },
            onConfirm = {
                confirmDisconnectFacebook = false
                store.disconnectFacebook()
            },
        )
    }
}
