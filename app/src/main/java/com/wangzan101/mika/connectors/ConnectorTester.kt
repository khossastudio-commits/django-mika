package com.wangzan101.mika.connectors

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Teste de ligação real dos conectores, usado pelo botão "Testar ligação"
 * do ecrã Conectores: uma chamada só de leitura por conector (perfil
 * Gmail, utilizador Drive, calendário principal, /me + páginas do
 * Facebook). Nunca envia nem publica nada. O resultado (ok ou o erro real
 * da API) fica guardado no [ConnectorStore] para o estado visível
 * continuar honesto depois de fechar o ecrã.
 */
data class ConnectorProbeResult(
    val connectorId: String,
    val ok: Boolean,
    /** Conta/calendário confirmado pela API quando ok; erro real quando não. */
    val detail: String,
)

/** Access token Google válido, renovando com refresh token quando expirou. */
internal fun ConnectorStore.freshGoogleAccessToken(): String {
    val tokens = googleTokens()
        ?: throw ConnectorHttpException(401, "Conta Google não ligada.")
    if (System.currentTimeMillis() < tokens.expiresAtMs - 60_000) return tokens.accessToken
    val refreshed = GoogleOAuth.refresh(googleClientId(), tokens)
        ?: throw ConnectorHttpException(401, "Sessão Google expirada; voltar a ligar nas definições.")
    saveGoogle(refreshed, clearError = false)
    return refreshed.accessToken
}

object ConnectorTester {

    suspend fun testGoogle(store: ConnectorStore): List<ConnectorProbeResult> =
        withContext(Dispatchers.IO) {
            val results = runCatching { store.freshGoogleAccessToken() }.fold(
                onSuccess = { token ->
                    listOf(
                        probe("gmail") { GmailClient.probe(token).str("email").orEmpty() },
                        probe("drive") { DriveClient.probe(token).str("email").orEmpty() },
                        probe("calendar") {
                            val r = CalendarClient.probe(token)
                            listOfNotNull(r.str("summary"), r.str("calendarId"))
                                .firstOrNull { it.isNotBlank() }.orEmpty()
                        },
                    )
                },
                onFailure = { e ->
                    val detail = e.message ?: e.javaClass.simpleName
                    listOf("gmail", "drive", "calendar").map {
                        ConnectorProbeResult(it, ok = false, detail = detail)
                    }
                },
            )
            val firstError = results.firstOrNull { !it.ok }
            store.recordGoogleTest(
                ok = firstError == null,
                error = firstError?.let { "${it.connectorId}: ${it.detail}" },
            )
            results
        }

    suspend fun testFacebook(store: ConnectorStore): List<ConnectorProbeResult> =
        withContext(Dispatchers.IO) {
            val token = store.facebookToken()
            val results = if (token.isNullOrBlank()) {
                listOf(ConnectorProbeResult("facebook", ok = false, detail = "Facebook não ligado."))
            } else {
                listOf(
                    probe("facebook") {
                        val me = FacebookClient.me(token)
                        val pages = FacebookClient.pages(token).arr("pages")?.size ?: 0
                        val name = me.str("name") ?: me.str("id").orEmpty()
                        "$name · $pages página(s)"
                    },
                )
            }
            val firstError = results.firstOrNull { !it.ok }
            store.recordFacebookTest(ok = firstError == null, error = firstError?.detail)
            results
        }

    private inline fun probe(connectorId: String, call: () -> String): ConnectorProbeResult =
        runCatching { call() }.fold(
            onSuccess = { ConnectorProbeResult(connectorId, ok = true, detail = it) },
            onFailure = {
                ConnectorProbeResult(
                    connectorId, ok = false,
                    detail = it.message ?: it.javaClass.simpleName,
                )
            },
        )
}
