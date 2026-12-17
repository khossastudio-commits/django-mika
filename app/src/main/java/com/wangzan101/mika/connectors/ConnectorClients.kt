package com.wangzan101.mika.connectors

import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Clientes das APIs oficiais. Sem scraping, sem login automatizado:
 * Google via OAuth do utilizador, Facebook via Graph API com token do
 * utilizador. Cada método devolve JSON já resumido (tectos de tamanho)
 * ou lança [ConnectorHttpException] com o erro real da API.
 */
class ConnectorHttpException(val status: Int, message: String) : Exception(message)

internal object ConnectorHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun get(url: String, bearer: String? = null): JsonObject =
        execute(Request.Builder().url(url).apply {
            bearer?.let { header("Authorization", "Bearer $it") }
        }.build())

    fun send(method: String, url: String, bearer: String?, jsonBody: String?): JsonObject =
        execute(
            Request.Builder().url(url).apply {
                bearer?.let { header("Authorization", "Bearer $it") }
                val body = (jsonBody ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType())
                when (method) {
                    "POST" -> post(body)
                    "PATCH" -> patch(body)
                    "PUT" -> put(body)
                    "DELETE" -> delete(body)
                    else -> method(method, body)
                }
            }.build(),
        )

    fun execute(request: Request): JsonObject {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val message = json?.let { apiError(it) } ?: text.take(300)
                throw ConnectorHttpException(response.code, "HTTP ${response.code}: $message")
            }
            return json ?: JsonObject(emptyMap())
        }
    }

    private fun apiError(json: JsonObject): String? {
        val error = json["error"] as? JsonObject
        return error?.str("message") ?: (json["error"] as? JsonPrimitive)?.contentOrNull
    }

    fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}

internal fun JsonObject.str(k: String): String? =
    (this[k] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
internal fun JsonObject.arr(k: String): JsonArray? = this[k] as? JsonArray

object GmailClient {
    private const val BASE = "https://gmail.googleapis.com/gmail/v1/users/me"

    /** Teste de ligação só de leitura: perfil da conta (email). */
    fun probe(token: String): JsonObject {
        val profile = ConnectorHttp.get("$BASE/profile", token)
        return buildJsonObject {
            put("email", profile.str("emailAddress") ?: "")
        }
    }

    fun search(token: String, query: String, max: Int): JsonObject {
        val list = ConnectorHttp.get(
            "$BASE/messages?maxResults=${max.coerceIn(1, 20)}&q=${ConnectorHttp.enc(query)}", token,
        )
        val ids = list.arr("messages")?.mapNotNull { (it as? JsonObject)?.str("id") }.orEmpty()
        return buildJsonObject {
            put("count", ids.size)
            put("messages", buildJsonArray {
                ids.forEach { id ->
                    val msg = ConnectorHttp.get("$BASE/messages/$id?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date", token)
                    add(summarize(msg, body = false))
                }
            })
        }
    }

    fun read(token: String, id: String): JsonObject =
        summarize(ConnectorHttp.get("$BASE/messages/${ConnectorHttp.enc(id)}?format=full", token), body = true)

    fun draft(token: String, to: String, subject: String, body: String): JsonObject {
        val payload = buildJsonObject {
            put("message", buildJsonObject { put("raw", rawMessage(to, subject, body)) })
        }
        val created = ConnectorHttp.send("POST", "$BASE/drafts", token, payload.toString())
        return buildJsonObject {
            put("draftId", created.str("id") ?: "")
            put("to", to); put("subject", subject)
        }
    }

    fun send(token: String, to: String, subject: String, body: String): JsonObject {
        val payload = buildJsonObject { put("raw", rawMessage(to, subject, body)) }
        val sent = ConnectorHttp.send("POST", "$BASE/messages/send", token, payload.toString())
        return buildJsonObject {
            put("messageId", sent.str("id") ?: "")
            sent.str("threadId")?.let { put("threadId", it) }
            put("to", to); put("subject", subject)
        }
    }

    private fun rawMessage(to: String, subject: String, body: String): String {
        val mime = "To: $to\r\nSubject: =?UTF-8?B?" +
            Base64.encodeToString(subject.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) +
            "?=\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n$body"
        return Base64.encodeToString(
            mime.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    }

    private fun summarize(msg: JsonObject, body: Boolean): JsonObject = buildJsonObject {
        put("id", msg.str("id") ?: "")
        msg.str("threadId")?.let { put("threadId", it) }
        msg.str("snippet")?.let { put("snippet", it.take(300)) }
        val headers = msg.obj("payload")?.arr("headers")
            ?.mapNotNull { it as? JsonObject }
            ?.associate { (it.str("name") ?: "") to (it.str("value") ?: "") }
            .orEmpty()
        headers["From"]?.let { put("from", it) }
        headers["Subject"]?.let { put("subject", it) }
        headers["Date"]?.let { put("date", it) }
        if (body) extractBody(msg.obj("payload"))?.let { put("body", it.take(8000)) }
    }

    private fun extractBody(payload: JsonObject?): String? {
        if (payload == null) return null
        val mime = payload.str("mimeType") ?: ""
        val data = payload.obj("body")?.str("data")
        if (mime.startsWith("text/plain") && !data.isNullOrBlank()) {
            return runCatching {
                String(Base64.decode(data, Base64.URL_SAFE), Charsets.UTF_8)
            }.getOrNull()
        }
        return payload.arr("parts")?.firstNotNullOfOrNull { extractBody(it as? JsonObject) }
    }
}

object DriveClient {
    private const val BASE = "https://www.googleapis.com/drive/v3/files"
    private const val FIELDS = "files(id,name,mimeType,size,modifiedTime,webViewLink,owners(emailAddress))"

    /** Teste de ligação só de leitura: utilizador do Drive. */
    fun probe(token: String): JsonObject {
        val about = ConnectorHttp.get(
            "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)",
            token,
        )
        return buildJsonObject {
            put("email", about.obj("user")?.str("emailAddress") ?: "")
            about.obj("user")?.str("displayName")?.let { put("name", it) }
        }
    }

    fun search(token: String, query: String, max: Int): JsonObject {
        val q = if (query.isBlank()) "trashed=false"
        else "trashed=false and name contains '${query.replace("'", "\\'")}'"
        val result = ConnectorHttp.get(
            "$BASE?pageSize=${max.coerceIn(1, 30)}&fields=${ConnectorHttp.enc(FIELDS)}" +
                "&orderBy=modifiedTime desc&q=${ConnectorHttp.enc(q)}",
            token,
        )
        return buildJsonObject {
            put("files", result.arr("files") ?: JsonArray(emptyList()))
        }
    }

    /** Metadados + texto quando é ficheiro de texto/Google Doc exportável (tecto 8 KB). */
    fun read(token: String, fileId: String): JsonObject {
        val meta = ConnectorHttp.get(
            "$BASE/${ConnectorHttp.enc(fileId)}?fields=id,name,mimeType,size,modifiedTime,webViewLink",
            token,
        )
        val mime = meta.str("mimeType") ?: ""
        val text = when {
            mime == "application/vnd.google-apps.document" ->
                downloadText(token, "$BASE/${ConnectorHttp.enc(fileId)}/export?mimeType=text/plain")
            mime.startsWith("text/") ->
                downloadText(token, "$BASE/${ConnectorHttp.enc(fileId)}?alt=media")
            else -> null
        }
        return buildJsonObject {
            meta.forEach { (k, v) -> put(k, v) }
            text?.let { put("text", it.take(8000)) }
            if (text == null) put("note", "Conteúdo binário não lido; metadados apenas.")
        }
    }

    fun uploadText(token: String, name: String, content: String, mimeType: String): JsonObject {
        val boundary = "mika-${System.nanoTime()}"
        val metadata = buildJsonObject { put("name", name) }.toString()
        val multipart = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: $mimeType\r\n\r\n$content\r\n--$boundary--"
        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink")
            .header("Authorization", "Bearer $token")
            .post(multipart.toRequestBody("multipart/related; boundary=$boundary".toMediaType()))
            .build()
        val created = ConnectorHttp.execute(request)
        return buildJsonObject {
            put("fileId", created.str("id") ?: "")
            put("name", created.str("name") ?: name)
            created.str("webViewLink")?.let { put("webViewLink", it) }
        }
    }

    fun share(token: String, fileId: String, email: String, role: String): JsonObject {
        val payload = buildJsonObject {
            put("type", "user"); put("role", role); put("emailAddress", email)
        }
        val permission = ConnectorHttp.send(
            "POST",
            "$BASE/${ConnectorHttp.enc(fileId)}/permissions?sendNotificationEmail=false",
            token, payload.toString(),
        )
        return buildJsonObject {
            put("permissionId", permission.str("id") ?: "")
            put("fileId", fileId); put("email", email); put("role", role)
        }
    }

    private fun downloadText(token: String, url: String): String? = runCatching {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        ConnectorHttp.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()?.take(16000)
        }
    }.getOrNull()
}

object CalendarClient {
    private const val BASE = "https://www.googleapis.com/calendar/v3/calendars/primary/events"

    /** Teste de ligação só de leitura: calendário principal. */
    fun probe(token: String): JsonObject {
        val calendar = ConnectorHttp.get(
            "https://www.googleapis.com/calendar/v3/calendars/primary", token,
        )
        return buildJsonObject {
            put("calendarId", calendar.str("id") ?: "")
            calendar.str("summary")?.let { put("summary", it) }
            calendar.str("timeZone")?.let { put("timeZone", it) }
        }
    }

    fun list(token: String, timeMin: String, timeMax: String, max: Int): JsonObject {
        val result = ConnectorHttp.get(
            "$BASE?singleEvents=true&orderBy=startTime&maxResults=${max.coerceIn(1, 50)}" +
                "&timeMin=${ConnectorHttp.enc(timeMin)}&timeMax=${ConnectorHttp.enc(timeMax)}",
            token,
        )
        return buildJsonObject {
            put("events", buildJsonArray {
                result.arr("items")?.forEach { item ->
                    (item as? JsonObject)?.let { add(summarize(it)) }
                }
            })
        }
    }

    fun create(
        token: String, summary: String, start: String, end: String,
        description: String?, location: String?, attendees: List<String>,
    ): JsonObject {
        val created = ConnectorHttp.send(
            "POST", BASE, token,
            eventBody(summary, start, end, description, location, attendees).toString(),
        )
        return summarize(created)
    }

    fun update(
        token: String, eventId: String, summary: String?, start: String?, end: String?,
        description: String?, location: String?,
    ): JsonObject {
        val body = buildJsonObject {
            summary?.let { put("summary", it) }
            start?.let { put("start", buildJsonObject { put("dateTime", it) }) }
            end?.let { put("end", buildJsonObject { put("dateTime", it) }) }
            description?.let { put("description", it) }
            location?.let { put("location", it) }
        }
        val updated = ConnectorHttp.send(
            "PATCH", "$BASE/${ConnectorHttp.enc(eventId)}", token, body.toString(),
        )
        return summarize(updated)
    }

    fun delete(token: String, eventId: String): JsonObject {
        ConnectorHttp.send("DELETE", "$BASE/${ConnectorHttp.enc(eventId)}", token, null)
        return buildJsonObject { put("deletedEventId", eventId) }
    }

    private fun eventBody(
        summary: String, start: String, end: String,
        description: String?, location: String?, attendees: List<String>,
    ): JsonObject = buildJsonObject {
        put("summary", summary)
        put("start", buildJsonObject { put("dateTime", start) })
        put("end", buildJsonObject { put("dateTime", end) })
        description?.let { put("description", it) }
        location?.let { put("location", it) }
        if (attendees.isNotEmpty()) {
            put("attendees", buildJsonArray {
                attendees.forEach { add(buildJsonObject { put("email", it) }) }
            })
        }
    }

    private fun summarize(event: JsonObject): JsonObject = buildJsonObject {
        put("id", event.str("id") ?: "")
        event.str("summary")?.let { put("summary", it) }
        event.obj("start")?.let { s ->
            (s.str("dateTime") ?: s.str("date"))?.let { put("start", it) }
        }
        event.obj("end")?.let { e ->
            (e.str("dateTime") ?: e.str("date"))?.let { put("end", it) }
        }
        event.str("location")?.let { put("location", it) }
        event.str("htmlLink")?.let { put("htmlLink", it) }
        event.str("status")?.let { put("status", it) }
    }
}

object FacebookClient {
    private const val BASE = "https://graph.facebook.com/v21.0"

    /** Valida o token e devolve id/nome; lança com o erro real da Meta. */
    fun me(token: String): JsonObject =
        ConnectorHttp.get("$BASE/me?fields=id,name&access_token=${ConnectorHttp.enc(token)}")

    fun pages(token: String): JsonObject {
        val result = ConnectorHttp.get(
            "$BASE/me/accounts?fields=id,name,category&access_token=${ConnectorHttp.enc(token)}",
        )
        return buildJsonObject {
            put("pages", buildJsonArray {
                result.arr("data")?.forEach { page ->
                    (page as? JsonObject)?.let {
                        add(buildJsonObject {
                            put("id", it.str("id") ?: "")
                            it.str("name")?.let { n -> put("name", n) }
                            it.str("category")?.let { c -> put("category", c) }
                        })
                    }
                }
            })
        }
    }

    /**
     * Publica texto exacto. [targetId] "me" = perfil (exige permissão
     * aprovada pela Meta; sem ela a Graph API recusa e o erro é
     * reportado tal como é); id de página exige token de página.
     */
    fun publish(token: String, targetId: String, message: String, link: String?): JsonObject {
        val payload = buildJsonObject {
            put("message", message)
            link?.let { put("link", it) }
            put("access_token", token)
        }
        val created = ConnectorHttp.send(
            "POST", "$BASE/${ConnectorHttp.enc(targetId)}/feed", null, payload.toString(),
        )
        return buildJsonObject {
            put("postId", created.str("id") ?: "")
            put("targetId", targetId)
        }
    }
}
