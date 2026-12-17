package com.wangzan101.mika.core.model.oauth

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64

/**
 * 用 Codex 登录(设备码),再直接调 Codex 的 Responses 接口(`https://chatgpt.com/backend-api/codex/responses`)。
 *
 * 这是 OpenAI 官方 Codex 命令行工具的公开登录入口(公开 client_id,不是 OpenAI 给 Mika 注册的应用),
 * 和 xAI 那家借用官方 CLI 入口是同一类做法:OpenAI 可能不支持这种用法,有账号被限制的风险;
 * 界面在登录前写明,不点就不发生。登录本身不按套餐拦人:免费、Go、Plus、Pro 账号都能走完设备码,
 * 之后能用哪些模型、多少额度,由服务端按账号的套餐决定(列模型和调用时说了算)。
 *
 * 流程(和 Codex CLI 的 `--device-auth` 一样):向 `deviceauth/usercode` 要用户码,用户在
 * `https://auth.openai.com/codex/device` 输入并确认(账号要先在 ChatGPT 安全设置里打开设备码登录),
 * Mika 轮询 `deviceauth/token` 拿到授权码和 PKCE 校验值,再向 `oauth/token` 换令牌。
 * 刷新走同一个令牌端点。所有地址的主机都核对过才发请求。
 */
class CodexAuth(
    private val http: OkHttpClient,
    private val issuer: String = ISSUER,
    private val clientId: String = CLIENT_ID,
    /** 令牌、设备码端点允许的主机。默认只有 auth.openai.com。测试里换成本机。 */
    private val issuerHosts: Set<String> = setOf(HOST),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val base = issuer.trimEnd('/')

    suspend fun signIn(
        openBrowser: (String) -> Unit,
        onChallenge: (DeviceChallenge) -> Unit,
        sleep: suspend (Long) -> Unit = ::oauthSleep,
        clock: () -> Long = now,
    ): AccountSession {
        val grant = requestUserCode()
        onChallenge(grant.challenge)
        openBrowser(grant.challenge.verificationUri)
        val code = awaitAuthorization(grant, clock, sleep)
        val tokens = exchange(code)
        val who = identity(tokens.idToken)
        return AccountSession(
            provider = PROVIDER,
            accountId = who.accountId,
            label = who.email,
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.orEmpty(),
            expiresAtMs = clock() + tokens.expiresInSec * 1000,
            scopes = tokens.scopes,
            apiBase = API_BASE,
            clientId = clientId,
            issuer = base,
            tokenUrl = "$base/oauth/token",
        )
    }

    /** 向服务端要一组设备码。用户码给人看,device_auth_id 只留给轮询,不进界面、不进日志。 */
    internal suspend fun requestUserCode(): CodexGrant {
        val url = OauthUrls.check("$base/api/accounts/deviceauth/usercode", issuerHosts)
        val body = buildJsonObject { put("client_id", clientId) }.toString()
        val raw = postJson(url.toString(), body)
        val root = jsonObject(raw.body)
        if (raw.status != 200 || root == null) {
            val code = root?.str("error") ?: "http_${raw.status}"
            throw AccountSignInException(
                if (raw.status in 500..599 || raw.status == 429) AccountSignInFailure.Network else AccountSignInFailure.Rejected,
                code,
            )
        }
        val deviceAuthId = root.str("device_auth_id")?.takeIf { it.isNotEmpty() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_device_auth_id")
        val userCode = root.str("user_code")?.takeIf { it.isNotEmpty() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_user_code")
        val interval = (root["interval"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
            ?.takeIf { it > 0 } ?: DEFAULT_INTERVAL_SEC
        return CodexGrant(
            DeviceChallenge(userCode, VERIFY_URL, null, DEFAULT_EXPIRES_SEC, interval),
            deviceAuthId,
        )
    }

    /** 轮询到用户确认、拒绝或超时。确认后服务端给出授权码和 PKCE 校验值。 */
    internal suspend fun awaitAuthorization(
        grant: CodexGrant,
        clock: () -> Long,
        sleep: suspend (Long) -> Unit,
    ): CodexAuthorization {
        val url = OauthUrls.check("$base/api/accounts/deviceauth/token", issuerHosts)
        val deadline = clock() + grant.challenge.expiresInSec * 1000
        var intervalMs = grant.challenge.intervalSec.coerceAtLeast(1) * 1000
        var failures = 0
        while (clock() < deadline) {
            val body = buildJsonObject {
                put("device_auth_id", grant.deviceAuthId)
                put("user_code", grant.challenge.userCode)
            }.toString()
            val raw = try {
                postJson(url.toString(), body)
            } catch (e: AccountSignInException) {
                if (++failures >= MAX_POLL_FAILURES) throw e
                sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                continue
            }
            val root = jsonObject(raw.body)
            if (raw.status == 200 && root != null) {
                val code = root.str("authorization_code")?.takeIf { it.isNotEmpty() }
                val verifier = root.str("code_verifier")?.takeIf { it.isNotEmpty() }
                if (code != null && verifier != null) return CodexAuthorization(code, verifier)
                throw AccountSignInException(AccountSignInFailure.Rejected, "no_authorization_code")
            }
            val err = root?.str("error")
            when {
                // 还没确认:服务端用 403/404 或 authorization_pending 说「再等」
                err == "authorization_pending" || raw.status == 403 || raw.status == 404 -> Unit
                err == "slow_down" || raw.status == 429 -> intervalMs += SLOW_DOWN_MS
                err == "access_denied" || err == "authorization_denied" ->
                    throw AccountSignInException(AccountSignInFailure.Denied, err)
                err == "expired_token" -> throw AccountSignInException(AccountSignInFailure.Expired, err)
                raw.status in 500..599 -> {
                    if (++failures >= MAX_POLL_FAILURES) {
                        throw AccountSignInException(AccountSignInFailure.Network, "http_${raw.status}")
                    }
                    sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                    continue
                }
                else -> throw AccountSignInException(AccountSignInFailure.Rejected, err ?: "http_${raw.status}")
            }
            failures = 0
            sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
        }
        throw AccountSignInException(AccountSignInFailure.TimedOut, "expired")
    }

    /** 用授权码换令牌。回调地址是设备码流程固定的那一个,和 Codex CLI 一样。 */
    internal suspend fun exchange(auth: CodexAuthorization): OauthTokens {
        val url = OauthUrls.check("$base/oauth/token", issuerHosts)
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("code", auth.code)
            .add("code_verifier", auth.verifier)
            .add("redirect_uri", DEVICE_REDIRECT_URI)
            .build()
        val raw = postForm(url.toString(), form)
        return tokensOf(raw.status, raw.body)
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, errorCodeOf(raw.status, raw.body))
    }

    /** 用刷新令牌换一组新的。地址按登录时记下的签发方,主机仍要在允许名单里。 */
    suspend fun refresh(session: AccountSession): OauthTokenResult {
        if (session.refreshToken.isEmpty()) return OauthTokenResult.Rejected("no_refresh_token", terminal = true)
        val issuer = session.issuer.ifBlank { base }.trimEnd('/')
        val tokenUrl = session.tokenUrl.ifBlank { "$issuer/oauth/token" }
        val url = try {
            OauthUrls.check(tokenUrl, issuerHosts)
        } catch (e: AccountSignInException) {
            return OauthTokenResult.Rejected(e.code ?: "host", terminal = true)
        }
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", session.refreshToken)
            .add("client_id", session.clientId.ifBlank { clientId })
            .build()
        val raw = try {
            HttpSupport.execute(http, Request.Builder().url(url).header("Accept", "application/json").post(form).build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            return OauthTokenResult.Failed(e)
        }
        if (raw.status in 500..599) return OauthTokenResult.Failed(ModelError.Server(raw.status))
        val tokens = tokensOf(raw.status, raw.body)
            ?: return OauthTokenResult.Rejected(errorCodeOf(raw.status, raw.body),
                terminal = errorCodeOf(raw.status, raw.body) in TERMINAL_REFRESH || raw.status == 401)
        return OauthTokenResult.Ok(tokens.copy(apiBase = API_BASE))
    }

    private fun tokensOf(status: Int, body: String): OauthTokens? {
        if (status != 200) return null
        val root = jsonObject(body) ?: return null
        val access = root.str("access_token") ?: return null
        return OauthTokens(
            accessToken = access,
            refreshToken = root.str("refresh_token"),
            idToken = root.str("id_token"),
            expiresInSec = (root["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: DEFAULT_EXPIRES_SEC,
            scopes = root.str("scope")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
        )
    }

    private fun errorCodeOf(status: Int, body: String): String =
        jsonObject(body)?.str("error") ?: "http_$status"

    private suspend fun postJson(url: String, body: String) = try {
        HttpSupport.execute(
            http,
            Request.Builder().url(url).header("Accept", "application/json")
                .post(body.toRequestBody(JSON_MEDIA)).build(),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: ModelError) {
        throw AccountSignInException(AccountSignInFailure.Network, e.message?.take(40), e)
    }

    private suspend fun postForm(url: String, form: FormBody) = try {
        HttpSupport.execute(http, Request.Builder().url(url).header("Accept", "application/json").post(form).build())
    } catch (e: CancellationException) {
        throw e
    } catch (e: ModelError) {
        throw AccountSignInException(AccountSignInFailure.Network, e.message?.take(40), e)
    }

    private fun jsonObject(body: String): JsonObject? =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    companion object {
        const val PROVIDER = "codex"
        const val HOST = "auth.openai.com"
        const val ISSUER = "https://auth.openai.com"
        /** OpenAI 官方 Codex 命令行工具的公开客户端。不是给 Mika 注册的,复用有风险,见界面上的说明。 */
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        /** 用户输入用户码的验证页。 */
        const val VERIFY_URL = "https://auth.openai.com/codex/device"
        /** 设备码流程换令牌时写的回调地址(固定值,和 Codex CLI 一样)。 */
        const val DEVICE_REDIRECT_URI = "https://auth.openai.com/deviceauth/callback"
        /** Codex 的接口根:列模型是 `GET {API_BASE}/models`,调用是 `POST {API_BASE}/responses`。 */
        const val API_BASE = "https://chatgpt.com/backend-api/codex"
        /** 列模型时带上的客户端版本;服务端按它决定给哪些模型。 */
        const val CLIENT_VERSION = "0.1.65"
        private const val DEFAULT_EXPIRES_SEC = 900L
        private const val DEFAULT_INTERVAL_SEC = 5L
        private const val SLOW_DOWN_MS = 5_000L
        private const val MAX_POLL_FAILURES = 3
        private val JSON_MEDIA = "application/json".toMediaType()

        /**
         * 列不出模型时(服务端没给列表、或账号套餐不给列)仍然让用户选的 Codex 模型:
         * 选了不等于能用,调用时服务端按套餐放行或拒绝。Luna 是低价档(Go 套餐的主力),
         * 其余是 Codex 常见的几档。顺序即界面上的顺序,默认主模型取第一个能调用工具的。
         */
        val FALLBACK_MODELS: List<ListedModel> = listOf(
            ListedModel("gpt-6-luna", displayName = "GPT-6 Luna", toolCalls = true, vision = true, chat = true),
            ListedModel("gpt-5-codex", displayName = "GPT-5 Codex", toolCalls = true, vision = true, chat = true),
            ListedModel("gpt-5.1-codex", displayName = "GPT-5.1 Codex", toolCalls = true, vision = true, chat = true),
            ListedModel("gpt-5.1-codex-mini", displayName = "GPT-5.1 Codex Mini", toolCalls = true, vision = true, chat = true),
        )

        /** 从 ID 令牌读身份:账号 id(调用时要带的 ChatGPT-Account-Id 头)和邮箱(只给人看)。不验签:令牌是刚从令牌端点换来的。 */
        fun identity(idToken: String?): CodexIdentity {
            val payload = idToken?.split('.')?.getOrNull(1) ?: return CodexIdentity("", "")
            val bytes = runCatching { Base64.getUrlDecoder().decode(payload.trimEnd('=')) }.getOrNull()
                ?: return CodexIdentity("", "")
            val obj = runCatching {
                Json { ignoreUnknownKeys = true }.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject
            }.getOrNull() ?: return CodexIdentity("", "")
            val auth = obj["https://api.openai.com/auth"] as? JsonObject
            val accountId = auth?.str("chatgpt_account_id") ?: obj.str("chatgpt_account_id") ?: ""
            val email = obj.str("email") ?: (obj["https://api.openai.com/profile"] as? JsonObject)?.str("email") ?: ""
            return CodexIdentity(accountId, email)
        }
    }
}

/** 一次 Codex 设备码授权。device_auth_id 只留给轮询,不提供给界面。 */
class CodexGrant internal constructor(
    val challenge: DeviceChallenge,
    internal val deviceAuthId: String,
)

/** 用户确认后服务端给的授权码和 PKCE 校验值,只用来换令牌。 */
internal data class CodexAuthorization(val code: String, val verifier: String)

/** ID 令牌里的身份:[accountId] 是调用 Codex 接口要带的账号 id,[email] 只用来给人看。 */
data class CodexIdentity(val accountId: String, val email: String)
