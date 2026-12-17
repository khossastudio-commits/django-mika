package com.wangzan101.mika.connectors

/**
 * Lógica pura do assistente de configuração dos conectores: validação de
 * formato do client ID Google / token Facebook, estado real visível por
 * conector e páginas oficiais a abrir no navegador. Sem Android nem rede
 * aqui dentro, para ser testável em JVM (ConnectorSetupTest).
 *
 * O que o código espera, sem prometer o que não dá:
 * - Google: client ID OAuth do tipo "Aplicação de computador" (Desktop
 *   app) criado pelo utilizador no Google Cloud dele — é esse tipo que
 *   aceita o redirect loopback http://127.0.0.1 usado por [GoogleOAuth]
 *   com PKCE. Um client ID Android/Web não serve para este fluxo.
 * - Facebook: token de acesso da Graph API gerado na app Meta do
 *   utilizador. Nunca password, nunca login automatizado.
 */

/** Estado visível de um conector no ecrã Definições → Conectores. */
enum class ConnectorUiStatus {
    /** Ligado e com os scopes mínimos concedidos. */
    CONNECTED,

    /** Falta configuração do utilizador (client ID / token). */
    NEEDS_SETUP,

    /** Client ID válido guardado; falta autorizar no navegador. */
    READY_TO_CONNECT,

    /** Desligado pelo interruptor do utilizador. */
    DISABLED,

    /** Algo falhou: formato inválido, scope em falta ou último teste/autorização com erro. */
    ERROR,
}

object ConnectorSetup {

    /** Scopes mínimos de leitura por conector Google; sem eles o conector não funciona. */
    val REQUIRED_SCOPES: Map<String, List<String>> = mapOf(
        "gmail" to listOf("https://www.googleapis.com/auth/gmail.readonly"),
        "drive" to listOf("https://www.googleapis.com/auth/drive.file"),
        "calendar" to listOf("https://www.googleapis.com/auth/calendar.events"),
    )

    /** Scopes de escrita; em falta não bloqueiam leitura, mas enviar/criar falha na API. */
    val WRITE_SCOPES: Map<String, List<String>> = mapOf(
        "gmail" to listOf(
            "https://www.googleapis.com/auth/gmail.compose",
            "https://www.googleapis.com/auth/gmail.send",
        ),
    )

    fun missingScopes(connectorId: String, granted: List<String>): List<String> =
        REQUIRED_SCOPES[connectorId].orEmpty().filter { it !in granted }

    fun missingWriteScopes(connectorId: String, granted: List<String>): List<String> =
        WRITE_SCOPES[connectorId].orEmpty().filter { it !in granted }

    /**
     * Estado real de um conector Google (gmail/drive/calendar) a partir do
     * registo persistido. Um erro guardado do último teste/autorização só
     * marca ERROR quando continua a ser o estado actual: se já ligou depois
     * disso, [ConnectorStore] limpa o erro ao guardar os tokens.
     */
    fun googleStatus(connectorId: String, state: ConnectorState): ConnectorUiStatus = when {
        connectorId in state.disabled -> ConnectorUiStatus.DISABLED
        state.googleConnected && missingScopes(connectorId, state.googleScopes).isNotEmpty() ->
            ConnectorUiStatus.ERROR
        state.googleConnected && state.googleLastError != null -> ConnectorUiStatus.ERROR
        state.googleConnected -> ConnectorUiStatus.CONNECTED
        state.googleClientId.isBlank() -> ConnectorUiStatus.NEEDS_SETUP
        validateGoogleClientId(state.googleClientId) !is ClientIdCheck.Valid ->
            ConnectorUiStatus.ERROR
        state.googleLastError != null -> ConnectorUiStatus.ERROR
        else -> ConnectorUiStatus.READY_TO_CONNECT
    }

    fun facebookStatus(state: ConnectorState): ConnectorUiStatus = when {
        "facebook" in state.disabled -> ConnectorUiStatus.DISABLED
        state.facebookConnected && state.facebookLastError != null -> ConnectorUiStatus.ERROR
        state.facebookConnected -> ConnectorUiStatus.CONNECTED
        state.facebookLastError != null -> ConnectorUiStatus.ERROR
        else -> ConnectorUiStatus.NEEDS_SETUP
    }

    // ---- validação de formato (não prova que a credencial funciona) ----

    sealed interface ClientIdCheck {
        data class Valid(val normalized: String) : ClientIdCheck
        data object Empty : ClientIdCheck

        /** Colou o client secret (GOCSPX-…) em vez do client ID. */
        data object LooksLikeSecret : ClientIdCheck

        /** Colou um email em vez do client ID. */
        data object LooksLikeEmail : ClientIdCheck

        data object InvalidFormat : ClientIdCheck
    }

    private val CLIENT_ID_REGEX =
        Regex("""^[0-9]+-[a-zA-Z0-9]+\.apps\.googleusercontent\.com$""")

    fun validateGoogleClientId(raw: String): ClientIdCheck {
        val value = raw.trim()
        return when {
            value.isEmpty() -> ClientIdCheck.Empty
            value.startsWith("GOCSPX-", ignoreCase = true) -> ClientIdCheck.LooksLikeSecret
            '@' in value -> ClientIdCheck.LooksLikeEmail
            CLIENT_ID_REGEX.matches(value) -> ClientIdCheck.Valid(value)
            else -> ClientIdCheck.InvalidFormat
        }
    }

    sealed interface FacebookTokenCheck {
        data class Plausible(val normalized: String) : FacebookTokenCheck
        data object Empty : FacebookTokenCheck
        data object InvalidFormat : FacebookTokenCheck
    }

    /**
     * Verificação leve: tokens Graph API são cadeias longas sem espaços.
     * Isto só apanha colagens erradas óbvias (password curta, texto com
     * espaços); quem valida a sério é a chamada a /me antes de guardar.
     */
    fun validateFacebookToken(raw: String): FacebookTokenCheck {
        val value = raw.trim()
        return when {
            value.isEmpty() -> FacebookTokenCheck.Empty
            value.any { it.isWhitespace() } || value.length < 20 ->
                FacebookTokenCheck.InvalidFormat
            else -> FacebookTokenCheck.Plausible(value)
        }
    }
}

/** Páginas oficiais abertas pelos botões do assistente. */
object ConnectorSetupLinks {
    // Google Cloud Console
    const val GOOGLE_CREATE_PROJECT = "https://console.cloud.google.com/projectcreate"
    const val GOOGLE_ENABLE_GMAIL_API =
        "https://console.cloud.google.com/apis/library/gmail.googleapis.com"
    const val GOOGLE_ENABLE_DRIVE_API =
        "https://console.cloud.google.com/apis/library/drive.googleapis.com"
    const val GOOGLE_ENABLE_CALENDAR_API =
        "https://console.cloud.google.com/apis/library/calendar-json.googleapis.com"
    const val GOOGLE_CONSENT_SCREEN =
        "https://console.cloud.google.com/apis/credentials/consent"
    const val GOOGLE_CREATE_OAUTH_CLIENT =
        "https://console.cloud.google.com/apis/credentials/oauthclient"

    // Meta for Developers
    const val FACEBOOK_APPS = "https://developers.facebook.com/apps/"
    const val FACEBOOK_GRAPH_EXPLORER = "https://developers.facebook.com/tools/explorer/"
    const val FACEBOOK_APP_REVIEW = "https://developers.facebook.com/docs/app-review/"
}
