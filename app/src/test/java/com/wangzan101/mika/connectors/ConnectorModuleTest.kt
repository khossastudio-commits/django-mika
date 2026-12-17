package com.wangzan101.mika.connectors

import com.wangzan101.mika.core.connectors.ConnectorConfirm
import com.wangzan101.mika.core.connectors.ConnectorConfirmRequest
import com.wangzan101.mika.core.connectors.ConnectorOutcome
import com.wangzan101.mika.settings.AesGcmKeyCipher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

class ConnectorModuleTest {

    private fun service(): Pair<ConnectorService, ConnectorStore> {
        val dir = Files.createTempDirectory("connectors-test").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmKeyCipher { key }
        val store = ConnectorStore(File(dir, "store"), cipher)
        val audit = ConnectorAuditLog(File(dir, "audit"), cipher)
        return ConnectorService(store, audit) to store
    }

    private fun connectGoogle(store: ConnectorStore) {
        store.setGoogleClientId("test-client.apps.googleusercontent.com")
        store.saveGoogle(
            GoogleTokens(
                accessToken = "fake-access",
                refreshToken = "fake-refresh",
                expiresAtMs = System.currentTimeMillis() + 3600_000,
                scopes = GoogleOAuth.SCOPES,
                account = "dono@exemplo.com",
            ),
        )
    }

    @Test
    fun registryShowsSetupAndConnectedStates() {
        val (service, store) = service()
        var list = service.list()
        assertEquals("needs_setup", list.first { it.id == "gmail" }.status)
        assertEquals("disconnected", list.first { it.id == "facebook" }.status)
        connectGoogle(store)
        list = service.list()
        assertEquals("connected", list.first { it.id == "gmail" }.status)
        assertEquals("dono@exemplo.com", list.first { it.id == "drive" }.account)
        store.setEnabled("gmail", false)
        assertEquals("disabled", service.list().first { it.id == "gmail" }.status)
    }

    @Test
    fun writeWithoutConfirmerNeverExecutes() = runBlocking {
        val (service, store) = service()
        connectGoogle(store)
        val outcome = service.call(
            "gmail", "send",
            """{"to":"a@b.com","subject":"Oi","body":"texto"}""",
            confirm = null,
        )
        assertTrue(outcome is ConnectorOutcome.ConfirmationRequired)
        val request = (outcome as ConnectorOutcome.ConfirmationRequired).request
        assertTrue(request.summary.contains("a@b.com"))
        assertTrue(request.highRisk)
    }

    @Test
    fun writeDeniedNeverExecutes() = runBlocking {
        val (service, store) = service()
        connectGoogle(store)
        var asked: ConnectorConfirmRequest? = null
        val outcome = service.call(
            "facebook", "publish",
            """{"message":"texto exacto"}""",
            confirm = object : ConnectorConfirm {
                override suspend fun confirm(request: ConnectorConfirmRequest): Boolean {
                    asked = request
                    return false
                }
            },
        )
        // Facebook não ligado: inválido antes de pedir confirmação.
        assertTrue(outcome is ConnectorOutcome.Invalid)
        assertEquals(null, asked)

        store.saveFacebook("fake-token", "Dono")
        val denied = service.call(
            "facebook", "publish",
            """{"message":"texto exacto"}""",
            confirm = object : ConnectorConfirm {
                override suspend fun confirm(request: ConnectorConfirmRequest): Boolean {
                    asked = request
                    return false
                }
            },
        )
        assertTrue(denied is ConnectorOutcome.ConfirmationDenied)
        assertTrue(asked!!.summary.contains("texto exacto"))
    }

    @Test
    fun unknownAndDisabledAreInvalid() = runBlocking {
        val (service, store) = service()
        connectGoogle(store)
        assertTrue(service.call("nope", "search", "{}", null) is ConnectorOutcome.Invalid)
        assertTrue(service.call("gmail", "nope", "{}", null) is ConnectorOutcome.Invalid)
        store.setEnabled("drive", false)
        assertTrue(service.call("drive", "search", "{}", null) is ConnectorOutcome.Invalid)
    }

    @Test
    fun storeRoundTripNeverExposesTokensInState() {
        val dir = Files.createTempDirectory("connectors-store").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmKeyCipher { key }
        val store = ConnectorStore(dir, cipher)
        connectGoogle(store)
        store.saveFacebook("segredo-facebook", "Dono")
        val reopened = ConnectorStore(dir, cipher)
        assertTrue(reopened.state.value.googleConnected)
        assertTrue(reopened.state.value.facebookConnected)
        assertFalse(reopened.state.value.toString().contains("fake-access"))
        assertFalse(reopened.state.value.toString().contains("segredo-facebook"))
        assertEquals("segredo-facebook", reopened.facebookToken())
    }

    @Test
    fun lastTestErrorPersistsAndClearsOnSuccess() {
        val dir = Files.createTempDirectory("connectors-test-state").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmKeyCipher { key }
        val store = ConnectorStore(dir, cipher)
        connectGoogle(store)
        store.recordGoogleTest(ok = false, error = "gmail: HTTP 401 token expirado")
        store.recordFacebookTest(ok = false, error = "HTTP 190")
        val reopened = ConnectorStore(dir, cipher)
        assertEquals("gmail: HTTP 401 token expirado", reopened.state.value.googleLastError)
        assertTrue(reopened.state.value.googleLastTestAtMs > 0)
        assertEquals("HTTP 190", reopened.state.value.facebookLastError)
        // Teste que corre bem limpa o erro; desligar também.
        reopened.recordGoogleTest(ok = true, error = null)
        assertEquals(null, reopened.state.value.googleLastError)
        reopened.disconnectFacebook()
        assertEquals(null, reopened.state.value.facebookLastError)
        assertEquals(0L, reopened.state.value.facebookLastTestAtMs)
    }
}
