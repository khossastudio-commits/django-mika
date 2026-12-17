package com.wangzan101.mika.task

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.connectors.ConnectorAuditLog
import com.wangzan101.mika.connectors.ConnectorService
import com.wangzan101.mika.connectors.ConnectorStore
import com.wangzan101.mika.core.connectors.ConnectorInfo
import com.wangzan101.mika.core.connectors.ConnectorPort

/**
 * Porta local dos conectores para a ferramenta `connector`: registo
 * encriptado + serviço com confirmações + auditoria, e estado dos
 * servidores MCP já registados (chamam-se pelas ferramentas MCP
 * próprias; aqui só para o agente ver o registo completo).
 */
class LocalConnectorPort(context: Context) : ConnectorPort {
    private val app = context.applicationContext as? MikaApp
    private val service = ConnectorService(
        store = ConnectorStore.get(context),
        audit = ConnectorAuditLog.get(context),
        mcpServers = {
            app?.mcpServers?.servers?.value.orEmpty().map { server ->
                ConnectorInfo(
                    id = "mcp:${server.id}",
                    name = server.name,
                    kind = "mcp",
                    status = if (server.enabled) "connected" else "disabled",
                    account = server.transport,
                    note = "Servidor MCP — usar as ferramentas MCP próprias deste servidor.",
                )
            }
        },
    )

    override fun list() = service.list()

    override suspend fun call(
        connectorId: String,
        action: String,
        paramsJson: String?,
        confirm: com.wangzan101.mika.core.connectors.ConnectorConfirm?,
    ) = service.call(connectorId, action, paramsJson, confirm)
}
