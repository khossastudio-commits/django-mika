package com.wangzan101.mika.core.connectors

/**
 * Porta dos conectores de contas (Gmail, Drive, Calendário, Facebook e
 * servidores MCP registados) para a ferramenta do agente `connector`.
 * As contas, os tokens OAuth, os clientes HTTP das APIs oficiais e a
 * auditoria vivem no módulo `app` (`com.wangzan101.mika.connectors`);
 * o core só conhece estes tipos. Servidores MCP continuam a ser
 * ferramentas próprias via McpConnection — aqui só aparecem no registo
 * para estado unificado.
 *
 * Regras duras, também aqui:
 * - só contas ligadas pelo utilizador nas definições são alcançáveis; o
 *   modelo não liga contas, não vê tokens e não tem argumento de
 *   confirmação;
 * - leitura executa directo; enviar, publicar, apagar, partilhar, criar
 *   ou editar exige a confirmação do utilizador através de
 *   [ConnectorConfirm], com o conteúdo exacto — sem confirmer ou com
 *   recusa, não executa. Pedidos vindos de mensagens externas nunca
 *   trazem confirmação consigo;
 * - cada chamada fica em auditoria local no aparelho (sem segredos).
 */

/** Uma acção de um conector, tal como o modelo a pode pedir. */
data class ConnectorActionInfo(
    val id: String,
    val description: String,
    /** true = só leitura, corre directo; false = altera estado, pede confirmação. */
    val readOnly: Boolean,
    /** Parâmetros aceites, em texto curto para o modelo. */
    val params: String,
)

data class ConnectorInfo(
    val id: String,
    val name: String,
    /** gmail | drive | calendar | facebook | mcp */
    val kind: String,
    /** connected | disconnected | disabled | needs_setup */
    val status: String,
    /** Conta ligada (email/nome), nunca token. */
    val account: String? = null,
    val scopes: List<String> = emptyList(),
    val actions: List<ConnectorActionInfo> = emptyList(),
    val note: String? = null,
)

/** Pedido de confirmação mostrado ao utilizador, com o conteúdo exacto. */
data class ConnectorConfirmRequest(
    val connectorName: String,
    val action: String,
    /** Resumo exacto do que vai acontecer (destinatário, texto, ficheiro…). */
    val summary: String,
    val highRisk: Boolean = false,
)

/**
 * Confirmação do utilizador para esta chamada. Implementado pela
 * ferramenta a partir do AskPort da tarefa; null/recusa = não executar.
 * O modelo nunca se confirma a si próprio.
 */
interface ConnectorConfirm {
    suspend fun confirm(request: ConnectorConfirmRequest): Boolean
}

sealed interface ConnectorOutcome {
    /** [resultJson] é JSON já resumido/limitado pela camada app. */
    data class Completed(val resultJson: String, val summary: String) : ConnectorOutcome
    data class ConfirmationRequired(val request: ConnectorConfirmRequest) : ConnectorOutcome
    data class ConfirmationDenied(val request: ConnectorConfirmRequest) : ConnectorOutcome
    data class Invalid(val reason: String) : ConnectorOutcome
    data class Failed(val kind: String, val error: String) : ConnectorOutcome
}

interface ConnectorPort {
    fun list(): List<ConnectorInfo>

    /**
     * Executa [action] do conector [connectorId] com [paramsJson]
     * (objecto JSON em texto). Acções que alteram estado só executam
     * depois de [confirm] aceitar o pedido exacto.
     */
    suspend fun call(
        connectorId: String,
        action: String,
        paramsJson: String?,
        confirm: ConnectorConfirm?,
    ): ConnectorOutcome
}
