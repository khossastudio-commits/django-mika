package com.wangzan101.mika.core.model.oauth

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Base64

class CodexAuthTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) } }
    @After fun tearDown() { server.shutdown() }

    private val origin get() = "http://127.0.0.1:${server.port}"
    private fun auth() = CodexAuth(http, issuer = origin, issuerHosts = setOf("127.0.0.1"))

    private fun json(code: Int = 200, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun idToken(): String {
        fun part(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        val payload = """{"email":"a@b.test","https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"free"}}"""
        return "${part("{}")}.${part(payload)}.sig"
    }

    @Test fun deviceFlowSignsInFreeAccountAndKeepsSecretsOutOfUi() = runTest {
        var now = 0L
        server.enqueue(json(body = """{"device_auth_id":"dev-secret","user_code":"ABCD-1234","interval":"1"}"""))
        server.enqueue(json(403, """{"error":"authorization_pending"}"""))
        server.enqueue(json(body = """{"authorization_code":"auth-code","code_verifier":"verifier-1"}"""))
        server.enqueue(json(body = """{"access_token":"at-1","refresh_token":"rt-1","id_token":"${idToken()}","expires_in":3600,"scope":"openid profile"}"""))
        var shown: DeviceChallenge? = null
        var opened: String? = null
        val session = auth().signIn(
            openBrowser = { opened = it },
            onChallenge = { shown = it },
            sleep = { now += it },
            clock = { now },
        )
        assertEquals("ABCD-1234", shown?.userCode)
        assertEquals(CodexAuth.VERIFY_URL, opened)
        assertFalse(shown.toString(), shown.toString().contains("dev-secret"))
        assertEquals("codex", session.provider)
        assertEquals("acc-1", session.accountId)
        assertEquals("a@b.test", session.label)
        assertEquals(CodexAuth.API_BASE, session.apiBase)
        assertTrue(session.signedIn)
        // 请求顺序:usercode(JSON,带 client_id)→ 轮询 → 换令牌(表单,固定回调地址)
        val first = server.takeRequest()
        assertEquals("/api/accounts/deviceauth/usercode", first.path)
        assertTrue(first.body.readUtf8().contains(CodexAuth.CLIENT_ID))
        server.takeRequest()
        server.takeRequest()
        val exchange = server.takeRequest()
        assertEquals("/oauth/token", exchange.path)
        val form = exchange.body.readUtf8()
        assertTrue(form, form.contains("grant_type=authorization_code"))
        assertTrue(form, form.contains("code_verifier=verifier-1"))
    }

    @Test fun deniedAndExpiredAreReportedPlainly() = runTest {
        server.enqueue(json(body = """{"device_auth_id":"d","user_code":"U","interval":1}"""))
        server.enqueue(json(400, """{"error":"access_denied"}"""))
        val denied = runCatching {
            auth().signIn(openBrowser = {}, onChallenge = {}, sleep = {}, clock = { 0 })
        }.exceptionOrNull() as AccountSignInException
        assertEquals(AccountSignInFailure.Denied, denied.reason)

        server.enqueue(json(body = """{"device_auth_id":"d","user_code":"U","interval":1}"""))
        server.enqueue(json(400, """{"error":"expired_token"}"""))
        val expired = runCatching {
            auth().signIn(openBrowser = {}, onChallenge = {}, sleep = {}, clock = { 0 })
        }.exceptionOrNull() as AccountSignInException
        assertEquals(AccountSignInFailure.Expired, expired.reason)
    }

    @Test fun refreshUsesStoredTokenUrlAndTerminalErrorsClear() = runTest {
        val session = AccountSession(
            provider = "codex", accountId = "acc-1", accessToken = "old", refreshToken = "rt",
            issuer = origin, tokenUrl = "$origin/oauth/token", clientId = CodexAuth.CLIENT_ID,
        )
        server.enqueue(json(body = """{"access_token":"at-2","refresh_token":"rt-2","expires_in":3600}"""))
        val ok = auth().refresh(session) as OauthTokenResult.Ok
        assertEquals("at-2", ok.tokens.accessToken)
        assertEquals(CodexAuth.API_BASE, ok.tokens.apiBase)

        server.enqueue(json(400, """{"error":"invalid_grant"}"""))
        val rejected = auth().refresh(session) as OauthTokenResult.Rejected
        assertTrue(rejected.terminal)
    }

    @Test fun fallbackModelsIncludeLunaFirst() {
        assertEquals("gpt-6-luna", CodexAuth.FALLBACK_MODELS.first().id)
        assertTrue(CodexAuth.FALLBACK_MODELS.all { it.toolCalls == true })
    }
}
