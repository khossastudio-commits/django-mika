package com.wangzan101.mika.connectors

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * OAuth 2.0 Google no aparelho, sem segredo no código: PKCE (S256) +
 * redirect loopback http://127.0.0.1:<porta> servido por um socket
 * temporário só durante a autorização. O client ID é do utilizador
 * (Google Cloud dele, tipo "Desktop app" para o loopback ser aceite) e
 * é colado nas definições — ver CONECTORES-MCP.md.
 *
 * Scopes mínimos por conector; pede-se tudo de uma vez para um só login
 * servir Gmail + Drive + Calendário, e o utilizador vê a lista exacta
 * no ecrã de consentimento da Google antes de aceitar.
 */
object GoogleOAuth {
    val SCOPES = listOf(
        "openid",
        "email",
        "https://www.googleapis.com/auth/gmail.readonly",
        "https://www.googleapis.com/auth/gmail.compose",
        "https://www.googleapis.com/auth/gmail.send",
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/calendar.events",
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    sealed interface Result {
        data class Ok(val tokens: GoogleTokens) : Result
        data class Failed(val error: String) : Result
    }

    /**
     * Abre o navegador na página de consentimento e espera o código no
     * loopback (máx. 5 min). Nunca regista código nem tokens em log.
     */
    suspend fun authorize(context: Context, clientId: String): Result = withContext(Dispatchers.IO) {
        if (clientId.isBlank()) return@withContext Result.Failed("Falta o client ID Google nas definições.")
        val verifier = randomUrlSafe(64)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val state = randomUrlSafe(24)
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            val redirect = "http://127.0.0.1:${server.localPort}/oauth2redirect"
            val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
                .appendQueryParameter("client_id", clientId.trim())
                .appendQueryParameter("redirect_uri", redirect)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", SCOPES.joinToString(" "))
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .appendQueryParameter("access_type", "offline")
                .appendQueryParameter("prompt", "consent")
                .build()
            val opened = runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (!opened) return@withContext Result.Failed("Não foi possível abrir o navegador para autorizar.")
            val code = withTimeoutOrNull(5 * 60_000L) { awaitCode(server, state) }
                ?: return@withContext Result.Failed("Autorização não concluída a tempo (5 min). Tente outra vez.")
            exchange(clientId.trim(), code, verifier, redirect)
        } catch (e: Exception) {
            Result.Failed("Falha na autorização Google: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun awaitCode(server: ServerSocket, expectedState: String): String? {
        server.soTimeout = 5 * 60_000
        server.accept().use { socket ->
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return null
            val path = requestLine.split(" ").getOrNull(1) ?: return null
            val query = path.substringAfter('?', "")
            val params = query.split('&').mapNotNull {
                val parts = it.split('=', limit = 2)
                if (parts.size == 2) parts[0] to URLDecoder.decode(parts[1], "UTF-8") else null
            }.toMap()
            val ok = params["state"] == expectedState && !params["code"].isNullOrBlank()
            val body = if (ok) {
                "<html><body><h2>Django Mika ligado.</h2><p>Pode fechar esta página e voltar ao aplicativo.</p></body></html>"
            } else {
                "<html><body><h2>Autorização recusada ou inválida.</h2><p>Volte ao aplicativo e tente outra vez.</p></body></html>"
            }
            val response = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"
            socket.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            return if (ok) params["code"] else null
        }
    }

    private fun exchange(clientId: String, code: String, verifier: String, redirect: String): Result {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("code", code)
            .add("code_verifier", verifier)
            .add("grant_type", "authorization_code")
            .add("redirect_uri", redirect)
            .build()
        return tokenRequest(form, previousRefresh = null)
    }

    /** Renova o access token; devolve null se a Google recusar (relogin necessário). */
    fun refresh(clientId: String, tokens: GoogleTokens): GoogleTokens? {
        val refresh = tokens.refreshToken ?: return null
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", refresh)
            .add("grant_type", "refresh_token")
            .build()
        return (tokenRequest(form, previousRefresh = refresh) as? Result.Ok)?.tokens
            ?.copy(account = tokens.account)
    }

    private fun tokenRequest(form: FormBody, previousRefresh: String?): Result {
        val request = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(form)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!response.isSuccessful || json == null) {
                val error = json?.str("error_description") ?: json?.str("error")
                    ?: "HTTP ${response.code}"
                return Result.Failed("Google recusou o token: $error")
            }
            val access = json.str("access_token")
                ?: return Result.Failed("Resposta Google sem access_token.")
            val expiresIn = json["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
            val scopes = json.str("scope")?.split(" ")?.filter { it.isNotBlank() } ?: SCOPES
            val account = accountEmail(access)
            return Result.Ok(
                GoogleTokens(
                    accessToken = access,
                    refreshToken = json.str("refresh_token") ?: previousRefresh,
                    expiresAtMs = System.currentTimeMillis() + expiresIn * 1000,
                    scopes = scopes,
                    account = account,
                ),
            )
        }
    }

    private fun accountEmail(accessToken: String): String? = runCatching {
        val request = Request.Builder()
            .url("https://openidconnect.googleapis.com/v1/userinfo")
            .header("Authorization", "Bearer $accessToken")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject.str("email")
        }
    }.getOrNull()

    private fun randomUrlSafe(bytes: Int): String {
        val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(raw, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun JsonObject.str(k: String): String? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
}
