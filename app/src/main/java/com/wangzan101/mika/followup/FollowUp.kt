package com.wangzan101.mika.followup

import kotlinx.serialization.Serializable

/**
 * Follow-up: uma verificação futura de algo que ficou pendente — à espera de resposta,
 * de um prazo, ou de confirmar se uma acção anterior resultou.
 *
 * Regra dura (ver [FollowUpSafety]): quando um follow-up dispara, ele só verifica o
 * estado actual e reporta/pergunta. Nunca repete por si uma acção irreversível
 * (enviar, pagar, apagar sem volta, ligar, publicar); esse passo, se ainda for
 * preciso, exige confirmação nova do utilizador, com os detalhes exactos.
 */
@Serializable
enum class FollowUpKind {
    /** À espera que alguém responda (mensagem enviada, pedido feito, candidatura submetida). */
    AwaitingReply,

    /** Prazo a aproximar-se; disparar com antecedência suficiente para preparar o que falta. */
    Deadline,

    /** Verificar se algo já feito resultou mesmo (entrega, pagamento recebido, estado mudou). */
    Verification,
}

@Serializable
enum class FollowUpState {
    /** Agendado, ainda não disparou (ou volta a disparar, se tiver repetição). */
    Pending,

    /** Disparou e foi reportado/retomado; aguarda o utilizador ou o agente fechar o assunto. */
    Reported,

    /** Assunto resolvido; não volta a disparar. */
    Done,

    /** Cancelado pelo utilizador ou pelo agente a pedido dele; não volta a disparar. */
    Cancelled,
}

/** O que acontece quando o follow-up dispara. */
@Serializable
enum class FollowUpMode {
    /**
     * Retoma o agente na conversa de origem para verificar o estado real e reportar.
     * Exige [FollowUp.threadId]; sem conversa cai para [NotifyOnly].
     */
    ResumeAgent,

    /** Só notifica e deixa o relatório na conversa (se houver), sem correr o modelo. */
    NotifyOnly,
}

@Serializable
data class FollowUp(
    val id: String,
    /** Conversa onde o assunto nasceu; é lá que o relatório entra e o agente retoma. */
    val threadId: String? = null,
    /** Assunto curto, nas palavras do utilizador quando possível. */
    val title: String,
    /** Contexto necessário para verificar sem reler a conversa toda. */
    val detail: String = "",
    val kind: FollowUpKind = FollowUpKind.Verification,
    /** Quando disparar (epoch ms). Para prazos, agendar antes do prazo, não no prazo. */
    val dueAtMs: Long,
    /** O prazo real, quando [kind] é [FollowUpKind.Deadline] e o disparo é um aviso prévio. */
    val deadlineAtMs: Long? = null,
    val createdAtMs: Long,
    val state: FollowUpState = FollowUpState.Pending,
    /** Quantas vezes já disparou. */
    val attempts: Int = 0,
    /** Tecto de disparos quando há repetição; sem repetição dispara uma vez. */
    val maxAttempts: Int = 1,
    /** Repetir de quanto em quanto tempo enquanto continuar pendente; null = uma vez só. */
    val repeatIntervalMs: Long? = null,
    val lastFiredAtMs: Long? = null,
    /** Último relatório deixado ao utilizador (texto exacto que lhe foi mostrado). */
    val lastReport: String? = null,
    /** O que verificar concretamente quando disparar; vazio usa a verificação genérica do tipo. */
    val checkInstruction: String = "",
    /**
     * Passo irreversível que ficou por fazer (ex.: "enviar a proposta ao cliente X"),
     * registado só para ser perguntado ao utilizador. Nunca é executado pelo follow-up.
     */
    val irreversibleAction: String? = null,
    val mode: FollowUpMode = FollowUpMode.ResumeAgent,
    /**
     * Histórico de eventos (criado, disparou, reportado, reagendado, concluído,
     * cancelado, escalado), do mais antigo para o mais recente, com tecto de
     * [FollowUpLimits.MAX_HISTORY_EVENTS]. Campo novo com default: JSON antigo
     * sem ele continua a ler-se.
     */
    val history: List<FollowUpEvent> = emptyList(),
    /**
     * Quando as tentativas se esgotaram e o assunto foi escalado para decisão do
     * utilizador. Não-null = disparo final já feito; não volta a disparar sozinho.
     */
    val escalatedAtMs: Long? = null,
) {
    val isOpen: Boolean get() = state == FollowUpState.Pending || state == FollowUpState.Reported

    /** Ainda pode voltar a disparar depois desta tentativa (tecto duro incluído). */
    fun repeatsAfter(attempt: Int): Boolean =
        repeatIntervalMs != null &&
            attempt < FollowUpPolicy.effectiveMaxAttempts(maxAttempts, repeatIntervalMs)
}

/** Pedido de criação; o id, o estado e as tentativas são do motor, não de quem pede. */
data class FollowUpRequest(
    val title: String,
    val detail: String = "",
    val kind: FollowUpKind = FollowUpKind.Verification,
    val dueAtMs: Long,
    val deadlineAtMs: Long? = null,
    val threadId: String? = null,
    val checkInstruction: String = "",
    val irreversibleAction: String? = null,
    val repeatIntervalMs: Long? = null,
    val maxAttempts: Int = 1,
    val mode: FollowUpMode = FollowUpMode.ResumeAgent,
)

/** O que um follow-up pode fazer ao disparar. Enviar/pagar/apagar/ligar/publicar não estão aqui de propósito. */
enum class FollowUpFireAction {
    CheckCurrentState,
    ReportToUser,
    AskFreshConfirmation,
}

/**
 * A regra dura, em código: disparar um follow-up nunca autoriza repetir uma acção
 * irreversível. A aprovação antiga, a instrução que criou o follow-up e o próprio
 * disparo não contam como confirmação nova — só o utilizador, na conversa, depois
 * de ver os detalhes exactos do passo.
 */
object FollowUpSafety {
    val allowedOnFire: Set<FollowUpFireAction> = setOf(
        FollowUpFireAction.CheckCurrentState,
        FollowUpFireAction.ReportToUser,
        FollowUpFireAction.AskFreshConfirmation,
    )

    /** Sempre false, para qualquer follow-up, em qualquer estado. */
    fun mayRepeatIrreversibleAction(followUp: FollowUp): Boolean = false

    /** Há um passo irreversível registado que tem de ser perguntado, não executado. */
    fun needsFreshConfirmation(followUp: FollowUp): Boolean =
        !followUp.irreversibleAction.isNullOrBlank()
}
