package com.wangzan101.mika.connectors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorSetupTest {

    private val validId = "123456789012-abc123def456.apps.googleusercontent.com"

    @Test
    fun clientIdValidation() {
        assertEquals(
            ConnectorSetup.ClientIdCheck.Valid(validId),
            ConnectorSetup.validateGoogleClientId("  $validId  "),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.Empty,
            ConnectorSetup.validateGoogleClientId("   "),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.LooksLikeSecret,
            ConnectorSetup.validateGoogleClientId("GOCSPX-qualquercoisa"),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.LooksLikeEmail,
            ConnectorSetup.validateGoogleClientId("dono@exemplo.com"),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.InvalidFormat,
            ConnectorSetup.validateGoogleClientId("abc.apps.googleusercontent.com"),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.InvalidFormat,
            ConnectorSetup.validateGoogleClientId("$validId extra"),
        )
        assertEquals(
            ConnectorSetup.ClientIdCheck.InvalidFormat,
            ConnectorSetup.validateGoogleClientId("https://console.cloud.google.com"),
        )
    }

    @Test
    fun facebookTokenValidation() {
        assertTrue(
            ConnectorSetup.validateFacebookToken("EAAB1234567890abcdefghij")
                is ConnectorSetup.FacebookTokenCheck.Plausible,
        )
        assertEquals(
            ConnectorSetup.FacebookTokenCheck.Empty,
            ConnectorSetup.validateFacebookToken(" "),
        )
        // Password curta / texto com espaços nunca passa como token.
        assertEquals(
            ConnectorSetup.FacebookTokenCheck.InvalidFormat,
            ConnectorSetup.validateFacebookToken("minhapassword"),
        )
        assertEquals(
            ConnectorSetup.FacebookTokenCheck.InvalidFormat,
            ConnectorSetup.validateFacebookToken("token com espacos no meio disto"),
        )
    }

    @Test
    fun googleStatusFollowsRealState() {
        // Sem client ID: por configurar (estado actual no telemóvel).
        assertEquals(
            ConnectorUiStatus.NEEDS_SETUP,
            ConnectorSetup.googleStatus("gmail", ConnectorState()),
        )
        // Client ID válido guardado, ainda sem autorizar.
        assertEquals(
            ConnectorUiStatus.READY_TO_CONNECT,
            ConnectorSetup.googleStatus("gmail", ConnectorState(googleClientId = validId)),
        )
        // Client ID inválido guardado: erro, não "pronto".
        assertEquals(
            ConnectorUiStatus.ERROR,
            ConnectorSetup.googleStatus("gmail", ConnectorState(googleClientId = "lixo")),
        )
        // Ligado com todos os scopes.
        val connected = ConnectorState(
            googleClientId = validId,
            googleAccount = "dono@exemplo.com",
            googleScopes = GoogleOAuth.SCOPES,
            googleConnected = true,
        )
        assertEquals(ConnectorUiStatus.CONNECTED, ConnectorSetup.googleStatus("drive", connected))
        // Ligado mas sem o scope do Drive: erro só nesse conector.
        val noDrive = connected.copy(
            googleScopes = GoogleOAuth.SCOPES.filter { "drive" !in it },
        )
        assertEquals(ConnectorUiStatus.ERROR, ConnectorSetup.googleStatus("drive", noDrive))
        assertEquals(ConnectorUiStatus.CONNECTED, ConnectorSetup.googleStatus("gmail", noDrive))
        // Último teste falhou: erro visível mesmo ligado.
        val failed = connected.copy(googleLastError = "gmail: HTTP 401")
        assertEquals(ConnectorUiStatus.ERROR, ConnectorSetup.googleStatus("gmail", failed))
        // Interruptor desligado ganha a tudo.
        val disabled = connected.copy(disabled = setOf("calendar"))
        assertEquals(
            ConnectorUiStatus.DISABLED,
            ConnectorSetup.googleStatus("calendar", disabled),
        )
    }

    @Test
    fun facebookStatusFollowsRealState() {
        assertEquals(
            ConnectorUiStatus.NEEDS_SETUP,
            ConnectorSetup.facebookStatus(ConnectorState()),
        )
        assertEquals(
            ConnectorUiStatus.CONNECTED,
            ConnectorSetup.facebookStatus(
                ConnectorState(facebookAccount = "Dono", facebookConnected = true),
            ),
        )
        assertEquals(
            ConnectorUiStatus.ERROR,
            ConnectorSetup.facebookStatus(
                ConnectorState(
                    facebookAccount = "Dono", facebookConnected = true,
                    facebookLastError = "HTTP 190: token expirado",
                ),
            ),
        )
        assertEquals(
            ConnectorUiStatus.DISABLED,
            ConnectorSetup.facebookStatus(
                ConnectorState(facebookConnected = true, disabled = setOf("facebook")),
            ),
        )
    }

    @Test
    fun missingWriteScopesDoNotBlockReading() {
        val readOnly = listOf("https://www.googleapis.com/auth/gmail.readonly")
        assertTrue(ConnectorSetup.missingScopes("gmail", readOnly).isEmpty())
        assertEquals(2, ConnectorSetup.missingWriteScopes("gmail", readOnly).size)
    }

    @Test
    fun setupLinksAreOfficialHttpsPages() {
        val links = listOf(
            ConnectorSetupLinks.GOOGLE_CREATE_PROJECT,
            ConnectorSetupLinks.GOOGLE_ENABLE_GMAIL_API,
            ConnectorSetupLinks.GOOGLE_ENABLE_DRIVE_API,
            ConnectorSetupLinks.GOOGLE_ENABLE_CALENDAR_API,
            ConnectorSetupLinks.GOOGLE_CONSENT_SCREEN,
            ConnectorSetupLinks.GOOGLE_CREATE_OAUTH_CLIENT,
            ConnectorSetupLinks.FACEBOOK_APPS,
            ConnectorSetupLinks.FACEBOOK_GRAPH_EXPLORER,
            ConnectorSetupLinks.FACEBOOK_APP_REVIEW,
        )
        links.forEach { url ->
            assertTrue(url, url.startsWith("https://console.cloud.google.com/") ||
                url.startsWith("https://developers.facebook.com/"))
        }
    }
}
