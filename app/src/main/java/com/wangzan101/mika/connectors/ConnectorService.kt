package com.wangzan101.mika.connectors

import com.wangzan101.mika.core.connectors.ConnectorActionInfo
import com.wangzan101.mika.core.connectors.ConnectorConfirm
import com.wangzan101.mika.core.connectors.ConnectorConfirmRequest
import com.wangzan101.mika.core.connectors.ConnectorInfo
import com.wangzan101.mika.core.connectors.ConnectorOutcome
import com.wangzan101.mika.core.connectors.ConnectorPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Registo comum de conectores + execução com regras de confirmação:
 * leitura livre; enviar/publicar/apagar/partilhar/criar/editar só com a
 * confirmação do utilizador nesta chamada, com o conteúdo exacto.
 * Servidores MCP já existiam (cliente streamable-HTTP/SSE/stdio, OAuth
 * 2.1, annotations readOnly/destructive → risco de aprovação) e entram
 * aqui só para estado unificado — chamam-se pelas ferramentas próprias.
 */
class ConnectorService(
    private val store: ConnectorStore,
    private val audit: ConnectorAuditLog,
    private val mcpServers: () -> List<ConnectorInfo> = { emptyList() },
) : ConnectorPort {

    override fun list(): List<ConnectorInfo> {
        val state = store.state.value
        fun status(id: String, connected: Boolean, needsSetup: Boolean): String = when {
            id in state.disabled -> "disabled"
            connected -> "connected"
            needsSetup -> "needs_setup"
            else -> "disconnected"
        }
        val googleSetup = state.googleClientId.isBlank()
        fun googleNote(id: String, base: String? = null): String? {
            val missing = if (state.googleConnected) {
                ConnectorSetup.missingScopes(id, state.googleScopes)
            } else {
                emptyList()
            }
            return when {
                missing.isNotEmpty() ->
                    "Scope em falta (${missing.joinToString()}): voltar a ligar a conta Google."
                state.googleLastError != null -> "Último teste/autorização falhou: ${state.googleLastError}"
                else -> base
            }
        }
        return listOf(
            ConnectorInfo(
                id = "gmail", name = "Gmail", kind = "gmail",
                status = status("gmail", state.googleConnected, googleSetup),
                account = state.googleAccount,
                scopes = state.googleScopes.filter { "gmail" in it },
                actions = GMAIL_ACTIONS,
                note = googleNote(
                    "gmail",
                    if (googleSetup) "Falta o client ID Google nas definições (guia passo a passo em Conectores)." else null,
                ),
            ),
            ConnectorInfo(
                id = "drive", name = "Google Drive", kind = "drive",
                status = status("drive", state.googleConnected, googleSetup),
                account = state.googleAccount,
                scopes = state.googleScopes.filter { "drive" in it },
                actions = DRIVE_ACTIONS,
                note = googleNote(
                    "drive",
                    "Scope drive.file: só ficheiros criados/abertos pelo Django Mika.",
                ),
            ),
            ConnectorInfo(
                id = "calendar", name = "Google Calendário", kind = "calendar",
                status = status("calendar", state.googleConnected, googleSetup),
                account = state.googleAccount,
                scopes = state.googleScopes.filter { "calendar" in it },
                actions = CALENDAR_ACTIONS,
                note = googleNote("calendar"),
            ),
            ConnectorInfo(
                id = "facebook", name = "Facebook", kind = "facebook",
                status = status("facebook", state.facebookConnected, false),
                account = state.facebookAccount,
                actions = FACEBOOK_ACTIONS,
                note = state.facebookLastError?.let { "Último teste falhou: $it" }
                    ?: "Graph API oficial; publicar exige permissão aprovada pela Meta (app review).",
            ),
        ) + mcpServers()
    }

    override suspend fun call(
        connectorId: String,
        action: String,
        paramsJson: String?,
        confirm: ConnectorConfirm?,
    ): ConnectorOutcome {
        val info = list().firstOrNull { it.id == connectorId }
            ?: return invalid(connectorId, action, "Conector desconhecido: $connectorId. Use list.")
        if (info.kind == "mcp") {
            return invalid(connectorId, action, "Servidores MCP chamam-se pelas ferramentas MCP próprias, não por aqui.")
        }
        val actionInfo = info.actions.firstOrNull { it.id == action }
            ?: return invalid(connectorId, action, "Acção desconhecida em $connectorId: $action. Use list.")
        if (info.status == "disabled") {
            return invalid(connectorId, action, "Conector $connectorId desligado nas definições.")
        }
        if (info.status != "connected") {
            return invalid(
                connectorId, action,
                "Conector $connectorId não ligado (${info.status}). Ligar em Definições → Computadores e casa → Conectores.",
            )
        }
        val params = paramsJson?.let {
            runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
        } ?: JsonObject(emptyMap())

        val summary = summarize(connectorId, action, params)
        if (!actionInfo.readOnly) {
            val request = ConnectorConfirmRequest(
                connectorName = info.name,
                action = action,
                summary = summary,
                highRisk = action in HIGH_RISK,
            )
            if (confirm == null) {
                audit.record(entry(connectorId, action, false, "unavailable", "confirmation_required", summary))
                return ConnectorOutcome.ConfirmationRequired(request)
            }
            if (!confirm.confirm(request)) {
                audit.record(entry(connectorId, action, false, "denied", "confirmation_denied", summary))
                return ConnectorOutcome.ConfirmationDenied(request)
            }
        }
        return try {
            val result = withContext(Dispatchers.IO) { execute(connectorId, action, params) }
            audit.record(
                entry(
                    connectorId, action, actionInfo.readOnly,
                    if (actionInfo.readOnly) "not_needed" else "approved",
                    "completed", summary,
                ),
            )
            ConnectorOutcome.Completed(result.toString(), summary)
        } catch (e: ConnectorHttpException) {
            val kind = when (e.status) {
                401, 403 -> "permission"
                404 -> "not_found"
                429 -> "rate_limit"
                else -> "http_${e.status}"
            }
            audit.record(entry(connectorId, action, actionInfo.readOnly, "approved", "failed", summary, kind))
            ConnectorOutcome.Failed(kind, e.message ?: "Erro HTTP ${e.status}")
        } catch (e: Exception) {
            audit.record(entry(connectorId, action, actionInfo.readOnly, "approved", "failed", summary, "error"))
            ConnectorOutcome.Failed("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun execute(connectorId: String, action: String, p: JsonObject): JsonObject =
        when (connectorId) {
            "gmail" -> {
                val token = googleAccessToken()
                when (action) {
                    "search" -> GmailClient.search(token, p.str("query") ?: "", p.int("max") ?: 10)
                    "read" -> GmailClient.read(token, requireParam(p, "id"))
                    "draft" -> GmailClient.draft(
                        token, requireParam(p, "to"), p.str("subject") ?: "", p.str("body") ?: "",
                    )
                    "send" -> GmailClient.send(
                        token, requireParam(p, "to"), p.str("subject") ?: "", p.str("body") ?: "",
                    )
                    else -> throw IllegalArgumentException("Acção Gmail desconhecida: $action")
                }
            }
            "drive" -> {
                val token = googleAccessToken()
                when (action) {
                    "search" -> DriveClient.search(token, p.str("query") ?: "", p.int("max") ?: 20)
                    "read" -> DriveClient.read(token, requireParam(p, "fileId"))
                    "upload" -> DriveClient.uploadText(
                        token, requireParam(p, "name"), p.str("content") ?: "",
                        p.str("mimeType") ?: "text/plain",
                    )
                    "share" -> DriveClient.share(
                        token, requireParam(p, "fileId"), requireParam(p, "email"),
                        p.str("role") ?: "reader",
                    )
                    else -> throw IllegalArgumentException("Acção Drive desconhecida: $action")
                }
            }
            "calendar" -> {
                val token = googleAccessToken()
                when (action) {
                    "list" -> CalendarClient.list(
                        token, requireParam(p, "timeMin"), requireParam(p, "timeMax"), p.int("max") ?: 20,
                    )
                    "create" -> CalendarClient.create(
                        token, requireParam(p, "summary"), requireParam(p, "start"),
                        requireParam(p, "end"), p.str("description"), p.str("location"),
                        p.strList("attendees"),
                    )
                    "update" -> CalendarClient.update(
                        token, requireParam(p, "eventId"), p.str("summary"), p.str("start"),
                        p.str("end"), p.str("description"), p.str("location"),
                    )
                    "delete" -> CalendarClient.delete(token, requireParam(p, "eventId"))
                    else -> throw IllegalArgumentException("Acção Calendário desconhecida: $action")
                }
            }
            "facebook" -> {
                val token = store.facebookToken()
                    ?: throw ConnectorHttpException(401, "Facebook não ligado.")
                when (action) {
                    "me" -> FacebookClient.me(token)
                    "pages" -> FacebookClient.pages(token)
                    "publish" -> FacebookClient.publish(
                        token, p.str("targetId") ?: "me", requireParam(p, "message"), p.str("link"),
                    )
                    else -> throw IllegalArgumentException("Acção Facebook desconhecida: $action")
                }
            }
            else -> throw IllegalArgumentException("Conector desconhecido: $connectorId")
        }

    private fun googleAccessToken(): String = store.freshGoogleAccessToken()

    private fun summarize(connectorId: String, action: String, p: JsonObject): String =
        when (connectorId to action) {
            "gmail" to "send" -> "Enviar email para ${p.str("to") ?: "?"} — assunto «${p.str("subject") ?: ""}»:\n${(p.str("body") ?: "").take(1000)}"
            "gmail" to "draft" -> "Criar rascunho para ${p.str("to") ?: "?"} — assunto «${p.str("subject") ?: ""}»"
            "drive" to "upload" -> "Enviar ficheiro «${p.str("name") ?: "?"}» para o Drive (${(p.str("content") ?: "").length} caracteres)"
            "drive" to "share" -> "Partilhar ficheiro ${p.str("fileId") ?: "?"} com ${p.str("email") ?: "?"} como ${p.str("role") ?: "reader"}"
            "calendar" to "create" -> "Criar evento «${p.str("summary") ?: "?"}» de ${p.str("start") ?: "?"} a ${p.str("end") ?: "?"}"
            "calendar" to "update" -> "Editar evento ${p.str("eventId") ?: "?"}"
            "calendar" to "delete" -> "Apagar evento ${p.str("eventId") ?: "?"} do calendário"
            "facebook" to "publish" -> "Publicar no Facebook (${p.str("targetId") ?: "me"}), texto exacto:\n${(p.str("message") ?: "").take(2000)}"
            else -> "$connectorId.$action"
        }

    private fun invalid(connectorId: String, action: String, reason: String): ConnectorOutcome {
        audit.record(entry(connectorId, action, true, "not_needed", "invalid", reason.take(200)))
        return ConnectorOutcome.Invalid(reason)
    }

    private fun entry(
        connectorId: String, action: String, readOnly: Boolean,
        confirmation: String, outcome: String, summary: String, errorKind: String? = null,
    ) = ConnectorAuditEntry(
        atMs = System.currentTimeMillis(),
        connectorId = connectorId, action = action, readOnly = readOnly,
        confirmation = confirmation, outcome = outcome,
        summary = summary.take(300), errorKind = errorKind,
    )

    private fun requireParam(p: JsonObject, name: String): String =
        p.str(name)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Falta o parâmetro obrigatório: $name")

    private fun JsonObject.int(k: String): Int? = this[k]?.jsonPrimitive?.intOrNull

    private fun JsonObject.strList(k: String): List<String> =
        (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    companion object {
        private val HIGH_RISK = setOf("send", "publish", "delete", "share")

        val GMAIL_ACTIONS = listOf(
            ConnectorActionInfo("search", "Pesquisar emails", true, "{query, max?}"),
            ConnectorActionInfo("read", "Ler um email completo", true, "{id}"),
            ConnectorActionInfo("draft", "Criar rascunho (não envia)", false, "{to, subject, body}"),
            ConnectorActionInfo("send", "Enviar email", false, "{to, subject, body}"),
        )
        val DRIVE_ACTIONS = listOf(
            ConnectorActionInfo("search", "Listar/pesquisar ficheiros", true, "{query?, max?}"),
            ConnectorActionInfo("read", "Metadados e texto do ficheiro", true, "{fileId}"),
            ConnectorActionInfo("upload", "Enviar ficheiro de texto", false, "{name, content, mimeType?}"),
            ConnectorActionInfo("share", "Partilhar com um email", false, "{fileId, email, role? reader|writer}"),
        )
        val CALENDAR_ACTIONS = listOf(
            ConnectorActionInfo("list", "Listar eventos num intervalo", true, "{timeMin, timeMax, max?} ISO 8601"),
            ConnectorActionInfo("create", "Criar evento", false, "{summary, start, end, description?, location?, attendees?[]}"),
            ConnectorActionInfo("update", "Editar evento", false, "{eventId, summary?, start?, end?, description?, location?}"),
            ConnectorActionInfo("delete", "Apagar evento", false, "{eventId}"),
        )
        val FACEBOOK_ACTIONS = listOf(
            ConnectorActionInfo("me", "Perfil da conta ligada", true, "{}"),
            ConnectorActionInfo("pages", "Páginas geridas", true, "{}"),
            ConnectorActionInfo("publish", "Publicar texto exacto aprovado", false, "{message, targetId? me|pageId, link?}"),
        )
    }
}
