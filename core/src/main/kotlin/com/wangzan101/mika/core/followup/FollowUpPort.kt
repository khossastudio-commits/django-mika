package com.wangzan101.mika.core.followup

/**
 * Porta dos follow-ups para a ferramenta do agente (ver docs/followup.md).
 *
 * O motor vive no módulo `app` (`com.wangzan101.mika.followup.FollowUps`); o core
 * não o conhece, por isso esta porta expõe tipos próprios e o adaptador no app
 * traduz entre os dois. Como o `ScheduleAdmin`, cada operação é limitada à
 * conversa indicada: listar/cancelar/completar só vê os follow-ups dessa conversa.
 *
 * Regra dura, também aqui: criar ou disparar um follow-up nunca executa o passo
 * irreversível registado em [FollowUpRequest.irreversibleAction]. Esse campo é só
 * para ser mostrado ao utilizador e pedir confirmação nova quando disparar.
 */

/** Tipo de assunto pendente que o follow-up vai verificar. */
enum class FollowUpKind {
    /** À espera que alguém responda (mensagem enviada, pedido feito, candidatura submetida). */
    AwaitingReply,

    /** Prazo a aproximar-se; o disparo é um aviso prévio, antes do prazo real. */
    Deadline,

    /** Verificar se algo já feito resultou mesmo (entrega, pagamento recebido, estado mudou). */
    Verification,
}

/** Estado de um follow-up. `Pending` e `Reported` são os estados abertos. */
enum class FollowUpState {
    /** Agendado, ainda não disparou (ou volta a disparar, se tiver repetição). */
    Pending,

    /** Disparou e foi reportado/retomado; aguarda o utilizador ou o agente fechar o assunto. */
    Reported,

    /** Assunto resolvido; não volta a disparar. */
    Done,

    /** Cancelado; não volta a disparar. */
    Cancelled,
}

/** Pedido de criação; o id, o estado e as tentativas são do motor, não de quem pede. */
data class FollowUpRequest(
    /** Assunto curto, nas palavras do utilizador quando possível. */
    val title: String,
    /** Contexto necessário para verificar sem reler a conversa toda. */
    val detail: String = "",
    val kind: FollowUpKind = FollowUpKind.Verification,
    /** Quando disparar (epoch ms). Para prazos, antes do prazo, não no prazo. */
    val dueAtMs: Long,
    /** O prazo real, quando [kind] é [FollowUpKind.Deadline] e o disparo é um aviso prévio. */
    val deadlineAtMs: Long? = null,
    /** O que verificar concretamente quando disparar; vazio usa a verificação genérica do tipo. */
    val checkInstruction: String = "",
    /**
     * Passo irreversível que ficou por fazer (ex.: "enviar a proposta ao cliente X"),
     * registado só para ser perguntado ao utilizador. Nunca é executado pelo follow-up.
     */
    val irreversibleAction: String? = null,
    /** Repetir de quanto em quanto tempo enquanto continuar pendente; null = uma vez só. */
    val repeatIntervalMs: Long? = null,
    /** Tecto de disparos quando há repetição; sem repetição dispara uma vez. */
    val maxAttempts: Int = 1,
)

/** Um follow-up guardado, tal como a ferramenta o mostra ao modelo. */
data class FollowUpRecord(
    val id: String,
    /** Conversa onde o assunto nasceu; é lá que o relatório entra e o agente retoma. */
    val threadId: String?,
    val title: String,
    val detail: String,
    val kind: FollowUpKind,
    /** Próximo disparo (epoch ms); depois de disparar sem repetição, o disparo que houve. */
    val dueAtMs: Long,
    val deadlineAtMs: Long?,
    val createdAtMs: Long,
    val state: FollowUpState,
    /** Quantas vezes já disparou. */
    val attempts: Int,
    val maxAttempts: Int,
    val repeatIntervalMs: Long?,
    val lastFiredAtMs: Long?,
    val checkInstruction: String,
    val irreversibleAction: String?,
) {
    val isOpen: Boolean get() = state == FollowUpState.Pending || state == FollowUpState.Reported
}

/**
 * Resultado de [FollowUpPort.create]. [createdNew] é false quando já havia um
 * follow-up aberto igual na conversa (anti-duplicados): nesse caso [record] é o
 * existente e nada novo foi agendado. [exactAlarm] diz se o alarme pode ser
 * exacto; false significa que o disparo pode atrasar e o utilizador deve saber.
 */
data class FollowUpCreated(
    val record: FollowUpRecord,
    val createdNew: Boolean,
    val exactAlarm: Boolean,
)

interface FollowUpPort {
    /**
     * Cria e agenda um follow-up na conversa [threadId]. Se já houver um aberto
     * com o mesmo título normalizado e o mesmo tipo nessa conversa, devolve esse
     * em vez de criar outro (ver [FollowUpCreated.createdNew]).
     *
     * @throws IllegalArgumentException título vazio, hora no passado, repetição
     * curta demais ou tentativas fora do intervalo.
     */
    fun create(threadId: String, request: FollowUpRequest): FollowUpCreated

    /** Follow-ups abertos da conversa, do disparo mais próximo para o mais distante. */
    fun list(threadId: String): List<FollowUpRecord>

    /** Cancela um follow-up aberto da conversa. False se não existir, for de outra conversa ou já estiver fechado. */
    fun cancel(threadId: String, id: String): Boolean

    /** Marca o assunto como resolvido. False nas mesmas condições de [cancel]. */
    fun complete(threadId: String, id: String): Boolean

    /** O sistema permite alarmes exactos agora? False = o disparo pode atrasar. */
    fun canScheduleExactly(): Boolean
}
