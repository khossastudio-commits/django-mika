package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.action.ActionRisk
import com.wangzan101.mika.core.action.Risk as ApprovalRisk
import com.wangzan101.mika.core.connectors.ConnectorConfirm
import com.wangzan101.mika.core.connectors.ConnectorConfirmRequest
import com.wangzan101.mika.core.connectors.ConnectorOutcome
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Ferramenta `connector`: contas ligadas pelo utilizador (Gmail, Drive,
 * Calendário, Facebook; servidores MCP aparecem no registo mas chamam-se
 * pelas ferramentas próprias). Leitura corre directo; enviar, publicar,
 * apagar, partilhar, criar ou editar só corre com a confirmação do
 * utilizador nesta chamada, pedida pelo AskPort com o conteúdo exacto —
 * não existe argumento "confirmed" e o modelo nunca se confirma a si
 * próprio. Ver CONECTORES-MCP.md.
 */
internal object ConnectorTool : AgentTool {
    override val verb = Verb.Connector
    override val risk = Risk.External
    override val approvalRisk = ApprovalRisk(ActionRisk.External)
    override val offScreen = true
    override val logged = true
    override val def = ToolDef("connector", Prompts.tool("connector"), mapOf(
        "action" to str(
            "list (connectors, status and their actions) or call (run one connector action).",
            listOf("list", "call"),
        ),
        "connector" to str("call: connector id from list (gmail, drive, calendar, facebook). Only accounts the user connected in settings can be reached; you cannot connect accounts or see tokens."),
        "connectorAction" to str("call: the action id listed for that connector (for example search, read, draft, send, upload, create_event, publish)."),
        "params" to str("call: JSON object string with the action parameters, exactly as listed for the action. Write actions need the user's own confirmation in this call and are refused without it."),
    ), listOf("action"))

    override fun available(ctx: ToolContext) = ctx.config.connectors != null

    override fun readOnly(args: JsonObject): Boolean =
        (args["action"] as? JsonPrimitive)?.content == "list"

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val port = ctx.config.connectors
            ?: return ToolExecution(okObj { put("ok", false); put("reason", "unavailable") })
        return when (val action = a.str("action") ?: "list") {
            "list" -> ToolExecution(okObj {
                put("connectors", buildJsonArray {
                    port.list().forEach { c ->
                        add(buildJsonObject {
                            put("id", c.id)
                            put("name", c.name)
                            put("kind", c.kind)
                            put("status", c.status)
                            c.account?.let { put("account", it) }
                            put("scopes", buildJsonArray { c.scopes.forEach { add(JsonPrimitive(it)) } })
                            c.note?.let { put("note", it) }
                            put("actions", buildJsonArray {
                                c.actions.forEach { act ->
                                    add(buildJsonObject {
                                        put("id", act.id)
                                        put("description", act.description)
                                        put("readOnly", act.readOnly)
                                        put("params", act.params)
                                    })
                                }
                            })
                        })
                    }
                })
            })

            "call" -> call(a, ctx, port)
            else -> refused("invalid_action", "action must be list or call.")
        }
    }

    private suspend fun call(
        a: Args,
        ctx: ToolContext,
        port: com.wangzan101.mika.core.connectors.ConnectorPort,
    ): ToolExecution {
        val connector = a.str("connector", max = 100)
            ?: return refused("missing_connector", "connector id is required for call; use action=list first.")
        val connectorAction = a.str("connectorAction", max = 100)
            ?: return refused("missing_connector_action", "connectorAction is required for call; use action=list first.")
        val params = a.str("params", max = 20000)
        if (params != null) {
            val parsed = runCatching { Json.parseToJsonElement(params) }.getOrNull()
            if (parsed !is JsonObject) {
                return refused("invalid_params", "params must be a JSON object string.")
            }
        }
        val confirm = ctx.ask?.let { ask ->
            object : ConnectorConfirm {
                override suspend fun confirm(request: ConnectorConfirmRequest): Boolean {
                    val prompt = buildString {
                        append("Confirmar acção no conector ${request.connectorName}?\n")
                        append(request.summary)
                        if (request.highRisk) append("\n⚠️ Acção pública ou irreversível.")
                    }
                    return ask.awaitAnswer(prompt, listOf("Confirmar", "Não fazer")) == "Confirmar"
                }
            }
        }
        return when (val outcome = port.call(connector, connectorAction, params, confirm)) {
            is ConnectorOutcome.Completed -> ToolExecution(committed = true, content = okObj {
                put("ok", true)
                put("summary", outcome.summary)
                put("result", runCatching { Json.parseToJsonElement(outcome.resultJson) }
                    .getOrElse { JsonPrimitive(outcome.resultJson) })
            })

            is ConnectorOutcome.ConfirmationRequired -> ToolExecution(okObj {
                put("ok", false)
                put("needsConfirmation", true)
                put("error", "Action needs the user's confirmation and no user is available in this task. " +
                    "NOT executed: ${outcome.request.summary}")
            })

            is ConnectorOutcome.ConfirmationDenied -> ToolExecution(okObj {
                put("ok", false)
                put("confirmationDenied", true)
                put("error", "User refused the action. NOT executed: ${outcome.request.summary}")
            })

            is ConnectorOutcome.Invalid -> refused("invalid", outcome.reason)
            is ConnectorOutcome.Failed -> ToolExecution(okObj {
                put("ok", false)
                put("errorKind", outcome.kind)
                put("error", outcome.error)
            })
        }
    }

    private fun refused(reason: String, message: String) = ToolExecution(okObj {
        put("ok", false)
        put("reason", reason)
        put("error", message)
    })
}
