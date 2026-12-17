package com.wangzan101.mika.settings.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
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
import com.wangzan101.mika.connectors.ConnectorProbeResult
import com.wangzan101.mika.connectors.ConnectorSetup
import com.wangzan101.mika.connectors.ConnectorSetupLinks
import com.wangzan101.mika.connectors.ConnectorState
import com.wangzan101.mika.connectors.ConnectorStore
import com.wangzan101.mika.connectors.ConnectorTester
import com.wangzan101.mika.connectors.ConnectorUiStatus
import com.wangzan101.mika.connectors.FacebookClient
import com.wangzan101.mika.connectors.GoogleOAuth
import com.wangzan101.mika.connectors.str
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Separador Conectores: estado real por conector (ligado / por configurar
 * / pronto / desligado / erro), assistente passo a passo em português
 * para Google (Gmail/Drive/Calendário, OAuth PKCE com client ID do
 * utilizador, tipo Desktop app) e Facebook (token Graph API da app Meta
 * do utilizador, validado em /me antes de guardar), teste de ligação só
 * de leitura com resultado por serviço, e estado dos servidores MCP.
 *
 * Tokens encriptados, nunca mostrados depois de guardados. Enviar/
 * publicar continua a pedir confirmação na ferramenta `connector` —
 * nada aqui muda isso. Sem login por password, sem scraping.
 */
@Composable
internal fun ConnectorsSection() {
    val context = LocalContext.current
    val store = remember { ConnectorStore.get(context) }
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()

    var clientId by remember(state.googleClientId) { mutableStateOf(state.googleClientId) }
    var facebookToken by remember { mutableStateOf("") }
    var googleBusy by remember { mutableStateOf(false) }
    var facebookBusy by remember { mutableStateOf(false) }
    var googleError by remember { mutableStateOf<String?>(null) }
    var googleMessage by remember { mutableStateOf<String?>(null) }
    var facebookError by remember { mutableStateOf<String?>(null) }
    var facebookMessage by remember { mutableStateOf<String?>(null) }
    var googleResults by remember { mutableStateOf<List<ConnectorProbeResult>>(emptyList()) }
    var facebookResults by remember { mutableStateOf<List<ConnectorProbeResult>>(emptyList()) }
    var showGoogleGuide by remember(state.googleConnected) { mutableStateOf(!state.googleConnected) }
    var showFacebookGuide by remember(state.facebookConnected) { mutableStateOf(!state.facebookConnected) }
    var confirmDisconnectGoogle by remember { mutableStateOf(false) }
    var confirmDisconnectFacebook by remember { mutableStateOf(false) }

    val names = mapOf(
        "gmail" to "Gmail",
        "drive" to "Google Drive",
        "calendar" to stringResource(R.string.connectors_calendar),
        "facebook" to "Facebook",
    )

    fun openBrowser(url: String, onError: (String) -> Unit) {
        val opened = runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!opened) onError(context.getString(R.string.connectors_browser_failed))
    }

    HubNote(stringResource(R.string.connectors_note))

    // ---------- estado real por conector + interruptores ----------
    HubSectionLabel(stringResource(R.string.connectors_status_title))
    GroupCard {
        Column {
            listOf("gmail", "drive", "calendar", "facebook").forEachIndexed { index, id ->
                val status = if (id == "facebook") {
                    ConnectorSetup.facebookStatus(state)
                } else {
                    ConnectorSetup.googleStatus(id, state)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ListRow(
                        icon = null,
                        title = names.getValue(id),
                        subtitle = statusText(status),
                        detail = statusDetail(id, status, state),
                        first = index == 0,
                        modifier = Modifier.weight(1f),
                    )
                    MikaSwitch(id !in state.disabled, { store.setEnabled(id, it) })
                }
            }
            HubNote(stringResource(R.string.connectors_status_mcp_note))
        }
    }

    // ---------- Google: guia + client ID + ligar + testar ----------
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
            HubSecondaryButton(
                stringResource(
                    if (showGoogleGuide) R.string.connectors_guide_hide
                    else R.string.connectors_guide_show,
                ),
            ) { showGoogleGuide = !showGoogleGuide }
            if (showGoogleGuide) {
                GuideStep(
                    R.string.connectors_google_step1_title,
                    R.string.connectors_google_step1_body,
                    listOf(R.string.connectors_open_browser to ConnectorSetupLinks.GOOGLE_CREATE_PROJECT),
                ) { openBrowser(it) { e -> googleError = e } }
                GuideStep(
                    R.string.connectors_google_step2_title,
                    R.string.connectors_google_step2_body,
                    listOf(
                        R.string.connectors_google_step2_gmail to ConnectorSetupLinks.GOOGLE_ENABLE_GMAIL_API,
                        R.string.connectors_google_step2_drive to ConnectorSetupLinks.GOOGLE_ENABLE_DRIVE_API,
                        R.string.connectors_google_step2_calendar to ConnectorSetupLinks.GOOGLE_ENABLE_CALENDAR_API,
                    ),
                ) { openBrowser(it) { e -> googleError = e } }
                GuideStep(
                    R.string.connectors_google_step3_title,
                    R.string.connectors_google_step3_body,
                    listOf(R.string.connectors_open_browser to ConnectorSetupLinks.GOOGLE_CONSENT_SCREEN),
                ) { openBrowser(it) { e -> googleError = e } }
                GuideStep(
                    R.string.connectors_google_step4_title,
                    R.string.connectors_google_step4_body,
                    listOf(R.string.connectors_open_browser to ConnectorSetupLinks.GOOGLE_CREATE_OAUTH_CLIENT),
                ) { openBrowser(it) { e -> googleError = e } }
                GuideStep(
                    R.string.connectors_google_step5_title,
                    R.string.connectors_google_step5_body,
                    emptyList(),
                ) { openBrowser(it) { e -> googleError = e } }
                GuideStep(
                    R.string.connectors_google_step6_title,
                    R.string.connectors_google_step6_body,
                    emptyList(),
                ) { openBrowser(it) { e -> googleError = e } }
            }

            val clientIdCheck = ConnectorSetup.validateGoogleClientId(clientId)
            HubField(
                stringResource(R.string.connectors_google_client_id), clientId, { clientId = it },
                placeholder = "…apps.googleusercontent.com",
                supporting = clientIdSupporting(clientIdCheck),
                isError = clientIdCheck !is ConnectorSetup.ClientIdCheck.Valid &&
                    clientIdCheck !is ConnectorSetup.ClientIdCheck.Empty,
            )
            HubError(googleError)
            HubOk(googleMessage)
            ProbeResults(googleResults, names)
            if (state.googleLastTestAtMs > 0) {
                HubNote(
                    stringResource(
                        R.string.connectors_last_test,
                        hubFormatDateTime(state.googleLastTestAtMs),
                    ),
                )
            }
            state.googleLastError?.let {
                HubError(stringResource(R.string.connectors_last_error, it))
            }
            HubPrimaryButton(
                stringResource(
                    if (state.googleConnected) R.string.connectors_reconnect
                    else R.string.connectors_connect_google,
                ),
                enabled = !googleBusy && clientIdCheck is ConnectorSetup.ClientIdCheck.Valid,
            ) {
                val normalized = (clientIdCheck as ConnectorSetup.ClientIdCheck.Valid).normalized
                googleBusy = true; googleError = null; googleMessage = null; googleResults = emptyList()
                scope.launch {
                    store.setGoogleClientId(normalized)
                    when (val result = GoogleOAuth.authorize(context, normalized)) {
                        is GoogleOAuth.Result.Ok -> {
                            store.saveGoogle(result.tokens)
                            googleMessage = "OK · ${result.tokens.account ?: ""}"
                            googleResults = ConnectorTester.testGoogle(store)
                        }
                        is GoogleOAuth.Result.Failed -> {
                            googleError = result.error
                            store.recordGoogleTest(ok = false, error = result.error)
                        }
                    }
                    googleBusy = false
                }
            }
            if (state.googleConnected) {
                HubSecondaryButton(
                    stringResource(if (googleBusy) R.string.connectors_testing else R.string.connectors_test),
                    enabled = !googleBusy,
                ) {
                    googleBusy = true; googleError = null; googleMessage = null
                    scope.launch {
                        googleResults = ConnectorTester.testGoogle(store)
                        googleBusy = false
                    }
                }
                HubSecondaryButton(stringResource(R.string.connectors_disconnect), enabled = !googleBusy) {
                    confirmDisconnectGoogle = true
                }
                if (state.googleScopes.isNotEmpty()) {
                    HubNote(
                        stringResource(R.string.connectors_scopes) + "\n" +
                            state.googleScopes.joinToString("\n"),
                    )
                }
            }
            HubNote(stringResource(R.string.connectors_google_limits_title))
            HubNote(stringResource(R.string.connectors_google_limits_body))
            Spacer(Modifier.height(8.dp))
        }
    }

    // ---------- Facebook: guia honesto + token + testar ----------
    HubSectionLabel(stringResource(R.string.connectors_facebook_title))
    GroupCard {
        Column {
            ListRow(
                icon = null,
                title = state.facebookAccount ?: stringResource(R.string.connectors_not_connected),
                subtitle = stringResource(R.string.connectors_facebook_hint),
                first = true,
            )
            HubSecondaryButton(
                stringResource(
                    if (showFacebookGuide) R.string.connectors_guide_hide
                    else R.string.connectors_guide_show,
                ),
            ) { showFacebookGuide = !showFacebookGuide }
            if (showFacebookGuide) {
                GuideStep(
                    R.string.connectors_facebook_step1_title,
                    R.string.connectors_facebook_step1_body,
                    listOf(R.string.connectors_facebook_open_apps to ConnectorSetupLinks.FACEBOOK_APPS),
                ) { openBrowser(it) { e -> facebookError = e } }
                GuideStep(
                    R.string.connectors_facebook_step2_title,
                    R.string.connectors_facebook_step2_body,
                    listOf(
                        R.string.connectors_facebook_open_explorer to
                            ConnectorSetupLinks.FACEBOOK_GRAPH_EXPLORER,
                    ),
                ) { openBrowser(it) { e -> facebookError = e } }
                GuideStep(
                    R.string.connectors_facebook_step3_title,
                    R.string.connectors_facebook_step3_body,
                    listOf(
                        R.string.connectors_facebook_open_review to
                            ConnectorSetupLinks.FACEBOOK_APP_REVIEW,
                    ),
                ) { openBrowser(it) { e -> facebookError = e } }
            }

            val tokenCheck = ConnectorSetup.validateFacebookToken(facebookToken)
            HubField(
                stringResource(R.string.connectors_facebook_token), facebookToken, { facebookToken = it },
                secret = true,
                supporting = when {
                    tokenCheck is ConnectorSetup.FacebookTokenCheck.InvalidFormat ->
                        stringResource(R.string.connectors_facebook_token_invalid)
                    state.facebookConnected -> stringResource(R.string.remote_hub_token_saved)
                    else -> stringResource(R.string.remote_hub_token_none)
                },
                isError = tokenCheck is ConnectorSetup.FacebookTokenCheck.InvalidFormat,
            )
            HubError(facebookError)
            HubOk(facebookMessage)
            ProbeResults(facebookResults, names)
            if (state.facebookLastTestAtMs > 0) {
                HubNote(
                    stringResource(
                        R.string.connectors_last_test,
                        hubFormatDateTime(state.facebookLastTestAtMs),
                    ),
                )
            }
            state.facebookLastError?.let {
                HubError(stringResource(R.string.connectors_last_error, it))
            }
            HubPrimaryButton(
                stringResource(R.string.connectors_connect_facebook),
                enabled = !facebookBusy &&
                    tokenCheck is ConnectorSetup.FacebookTokenCheck.Plausible,
            ) {
                val token = (tokenCheck as ConnectorSetup.FacebookTokenCheck.Plausible).normalized
                facebookBusy = true; facebookError = null; facebookMessage = null
                facebookResults = emptyList()
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { FacebookClient.me(token) }
                    }
                    result.onSuccess { me ->
                        store.saveFacebook(token, me.str("name") ?: me.str("id"))
                        facebookToken = ""
                        facebookMessage = "OK · ${me.str("name") ?: ""}"
                        facebookResults = ConnectorTester.testFacebook(store)
                    }.onFailure {
                        val error = it.message ?: it.javaClass.simpleName
                        facebookError = error
                        store.recordFacebookTest(ok = false, error = error)
                    }
                    facebookBusy = false
                }
            }
            if (state.facebookConnected) {
                HubSecondaryButton(
                    stringResource(if (facebookBusy) R.string.connectors_testing else R.string.connectors_test),
                    enabled = !facebookBusy,
                ) {
                    facebookBusy = true; facebookError = null; facebookMessage = null
                    scope.launch {
                        facebookResults = ConnectorTester.testFacebook(store)
                        facebookBusy = false
                    }
                }
                HubSecondaryButton(stringResource(R.string.connectors_disconnect), enabled = !facebookBusy) {
                    confirmDisconnectFacebook = true
                }
            }
            HubNote(stringResource(R.string.connectors_facebook_limits_title))
            HubNote(stringResource(R.string.connectors_facebook_limits_body))
            Spacer(Modifier.height(8.dp))
        }
    }

    // ---------- MCP (já existia; estado unificado) ----------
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
                googleResults = emptyList()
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
                facebookResults = emptyList()
                store.disconnectFacebook()
            },
        )
    }
}

@Composable
private fun statusText(status: ConnectorUiStatus): String = stringResource(
    when (status) {
        ConnectorUiStatus.CONNECTED -> R.string.connectors_status_connected
        ConnectorUiStatus.NEEDS_SETUP -> R.string.connectors_status_needs_setup
        ConnectorUiStatus.READY_TO_CONNECT -> R.string.connectors_status_ready
        ConnectorUiStatus.DISABLED -> R.string.connectors_status_disabled
        ConnectorUiStatus.ERROR -> R.string.connectors_status_error
    },
)

/** Linha de detalhe honesta: conta ligada, scope em falta ou último erro real. */
@Composable
private fun statusDetail(id: String, status: ConnectorUiStatus, state: ConnectorState): String? {
    if (id == "facebook") {
        return when (status) {
            ConnectorUiStatus.CONNECTED -> state.facebookAccount
            ConnectorUiStatus.ERROR -> state.facebookLastError
            else -> null
        }
    }
    val missing = if (state.googleConnected) {
        ConnectorSetup.missingScopes(id, state.googleScopes)
    } else {
        emptyList()
    }
    val missingWrite = if (state.googleConnected && missing.isEmpty()) {
        ConnectorSetup.missingWriteScopes(id, state.googleScopes)
    } else {
        emptyList()
    }
    return when {
        missing.isNotEmpty() -> stringResource(
            R.string.connectors_missing_scope, missing.joinToString(),
        )
        status == ConnectorUiStatus.ERROR -> state.googleLastError
            ?: stringResource(R.string.connectors_client_id_invalid)
        status == ConnectorUiStatus.CONNECTED && missingWrite.isNotEmpty() -> stringResource(
            R.string.connectors_missing_write_scope, missingWrite.joinToString(),
        )
        status == ConnectorUiStatus.CONNECTED -> state.googleAccount
        else -> null
    }
}

@Composable
private fun clientIdSupporting(check: ConnectorSetup.ClientIdCheck): String = stringResource(
    when (check) {
        is ConnectorSetup.ClientIdCheck.Valid -> R.string.connectors_client_id_ok
        ConnectorSetup.ClientIdCheck.Empty -> R.string.connectors_client_id_empty
        ConnectorSetup.ClientIdCheck.LooksLikeSecret -> R.string.connectors_client_id_secret
        ConnectorSetup.ClientIdCheck.LooksLikeEmail -> R.string.connectors_client_id_email
        ConnectorSetup.ClientIdCheck.InvalidFormat -> R.string.connectors_client_id_invalid
    },
)

@Composable
private fun GuideStep(
    titleRes: Int,
    bodyRes: Int,
    links: List<Pair<Int, String>>,
    openBrowser: (String) -> Unit,
) {
    Text(
        stringResource(titleRes),
        style = MikaType.Body,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
    )
    HubNote(stringResource(bodyRes))
    links.forEach { (labelRes, url) ->
        HubSecondaryButton(stringResource(labelRes)) { openBrowser(url) }
    }
}

@Composable
private fun ProbeResults(results: List<ConnectorProbeResult>, names: Map<String, String>) {
    results.forEach { result ->
        val name = names[result.connectorId] ?: result.connectorId
        if (result.ok) {
            HubOk(stringResource(R.string.connectors_test_ok, name, result.detail))
        } else {
            HubError(stringResource(R.string.connectors_test_failed, name, result.detail))
        }
    }
}
