package com.wangzan101.mika.followup

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/**
 * Protecções do motor de follow-ups, em lógica pura (sem Android) para serem
 * testáveis em unidade: anti-duplicados, tecto duro de tentativas com escalação,
 * horas de descanso, histórico por follow-up e a instrução de retomada com
 * contexto completo. O motor ([FollowUps]) aplica; aqui só se decide.
 */

object FollowUpLimits {
    /**
     * Tecto duro de disparos por follow-up. Pedidos acima disto são cortados
     * para este valor (não recusados): quem pede 100 verificações recebe 20 e,
     * ao esgotá-las, uma escalação a pedir decisão — nunca um ciclo sem fim.
     */
    const val MAX_ATTEMPTS_HARD_CAP = 20

    /** Tecto de eventos guardados no histórico de cada follow-up (os mais recentes). */
    const val MAX_HISTORY_EVENTS = 50

    /** Nota de histórico é curta de propósito: contexto, não um segundo relatório. */
    const val MAX_HISTORY_NOTE = 200
}

/** Tipos de evento do histórico. Nomes estáveis: ficam gravados no JSON. */
@Serializable
enum class FollowUpEventType {
    Created,
    Fired,
    Reported,
    Rescheduled,
    Completed,
    Cancelled,
    Escalated,
}

@Serializable
data class FollowUpEvent(
    val type: FollowUpEventType,
    val atMs: Long,
    val note: String = "",
)

/** Acrescenta um evento ao histórico, cortando a nota e mantendo só os mais recentes. */
fun FollowUp.withEvent(type: FollowUpEventType, atMs: Long, note: String = ""): FollowUp =
    copy(
        history = (history + FollowUpEvent(type, atMs, note.trim().take(FollowUpLimits.MAX_HISTORY_NOTE)))
            .takeLast(FollowUpLimits.MAX_HISTORY_EVENTS),
    )

/**
 * Janela de silêncio diária (hora local). Por omissão 22:00–07:00.
 * [startMinuteOfDay] == [endMinuteOfDay] ou [enabled] falso = sem silêncio.
 * Janela que atravessa a meia-noite (início > fim) é o caso normal.
 */
@Serializable
data class QuietHours(
    val enabled: Boolean = true,
    val startMinuteOfDay: Int = 22 * 60,
    val endMinuteOfDay: Int = 7 * 60,
) {
    val isActive: Boolean get() = enabled && startMinuteOfDay != endMinuteOfDay

    fun isQuietAt(epochMs: Long, zone: ZoneId): Boolean {
        if (!isActive) return false
        val minute = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone)
            .let { it.hour * 60 + it.minute }
        return if (startMinuteOfDay < endMinuteOfDay) {
            minute in startMinuteOfDay until endMinuteOfDay
        } else {
            minute >= startMinuteOfDay || minute < endMinuteOfDay
        }
    }

    /** Fim da janela que contém [epochMs] (o próprio instante, se não estiver em silêncio). */
    fun quietEndAfter(epochMs: Long, zone: ZoneId): Long {
        if (!isQuietAt(epochMs, zone)) return epochMs
        val local = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone)
        val endToday = local.toLocalDate().atTime(endMinuteOfDay / 60, endMinuteOfDay % 60)
        // Janela nocturna depois da meia-noite termina hoje; antes, termina amanhã.
        // Janela diurna (início < fim) termina sempre hoje.
        val end = if (endToday.isAfter(local)) endToday else endToday.plusDays(1)
        return end.atZone(zone).toInstant().toEpochMilli()
    }
}

object FollowUpPolicy {

    /** Título comparável: minúsculas, sem acentos, pontuação vira espaço, espaços colapsados. */
    fun normalizeTitle(title: String): String {
        val stripped = Normalizer.normalize(title, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return stripped.lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    /**
     * Anti-duplicados: um follow-up aberto (Pending ou Reported) na mesma conversa,
     * com o mesmo tipo e o mesmo título normalizado, é o mesmo assunto. Devolve-o
     * para o motor o reutilizar em vez de criar outro (e outro alarme).
     * Conversa null só duplica com conversa null.
     */
    fun findDuplicate(
        existing: List<FollowUp>,
        threadId: String?,
        title: String,
        kind: FollowUpKind,
    ): FollowUp? {
        val wanted = normalizeTitle(title)
        if (wanted.isEmpty()) return null
        return existing.firstOrNull {
            it.isOpen && it.threadId == threadId && it.kind == kind &&
                normalizeTitle(it.title) == wanted
        }
    }

    /** Tentativas efectivas: o pedido cortado pelo tecto duro, nunca abaixo de 1. */
    fun effectiveMaxAttempts(requested: Int, repeatIntervalMs: Long?): Int =
        if (repeatIntervalMs == null) 1
        else requested.coerceIn(1, FollowUpLimits.MAX_ATTEMPTS_HARD_CAP)

    /**
     * Este disparo esgota as repetições e deve escalar? Só quando havia repetição
     * configurada: um follow-up de disparo único reporta normalmente, sem escalação.
     */
    fun escalatesOnAttempt(followUp: FollowUp, attempt: Int): Boolean =
        followUp.repeatIntervalMs != null &&
            attempt >= effectiveMaxAttempts(followUp.maxAttempts, followUp.repeatIntervalMs)

    /**
     * Quando este follow-up pode realmente disparar, respeitando as horas de descanso.
     *
     * Regra: disparo que caia dentro da janela de silêncio adia para o fim da
     * janela — excepto [FollowUpKind.Deadline] cujo prazo real ([FollowUp.deadlineAtMs])
     * cai dentro da janela ou antes do fim dela: aí adiar seria chegar depois do
     * prazo, por isso dispara a tempo. Deadline sem prazo real registado não tem
     * excepção (quem cria deve registar o prazo). O instante avaliado é o mais
     * tardio entre a hora marcada e agora: vencido durante o silêncio espera pelo
     * fim; marcado para depois da janela dispara à hora marcada.
     */
    fun effectiveFireAtMs(
        followUp: FollowUp,
        quiet: QuietHours,
        zone: ZoneId,
        nowMs: Long,
    ): Long {
        val candidate = maxOf(followUp.dueAtMs, nowMs)
        if (!quiet.isQuietAt(candidate, zone)) return followUp.dueAtMs
        val end = quiet.quietEndAfter(candidate, zone)
        val deadline = followUp.deadlineAtMs
        if (followUp.kind == FollowUpKind.Deadline && deadline != null && deadline <= end) {
            return followUp.dueAtMs
        }
        return end
    }

    /** Verificação genérica por tipo, quando não há instrução concreta registada. */
    fun defaultCheck(kind: FollowUpKind): String = when (kind) {
        FollowUpKind.AwaitingReply ->
            "Verificar se já houve resposta (caixa de entrada, conversa ou canal onde o pedido foi feito) e resumir o que a resposta diz; se ainda não houver, dizer desde quando se espera."
        FollowUpKind.Deadline ->
            "Verificar quanto tempo falta para o prazo real, o que já está pronto e o que ainda falta preparar ou entregar."
        FollowUpKind.Verification ->
            "Confirmar na fonte se o que foi feito resultou mesmo (estado actual, comprovativo ou resposta do sistema), sem assumir pelo que foi tentado."
    }

    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun stamp(epochMs: Long, zone: ZoneId): String =
        STAMP.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone))

    /**
     * Bloco de contexto que acompanha a instrução de retomada: tarefa original,
     * o que verificar, estado anterior e as três saídas possíveis. Escrito para a
     * ferramenta `followup` (ops complete/cancel/create) quando estiver registada;
     * se não estiver disponível nesta execução, manda dizer isso no relatório em
     * vez de fingir que fechou ou reagendou.
     */
    fun resumeContext(
        followUp: FollowUp,
        previousReport: String?,
        zone: ZoneId,
    ): String {
        val max = effectiveMaxAttempts(followUp.maxAttempts, followUp.repeatIntervalMs)
        val escalated = followUp.escalatedAtMs != null
        return buildString {
            appendLine()
            appendLine("Contexto completo deste follow-up (id: ${followUp.id}):")
            appendLine("- Tarefa original: ${followUp.title}")
            if (followUp.detail.isNotBlank()) appendLine("- Detalhe registado: ${followUp.detail}")
            appendLine(
                "- O que verificar: " +
                    followUp.checkInstruction.ifBlank { defaultCheck(followUp.kind) },
            )
            appendLine("- Tentativa ${followUp.attempts} de $max (criado a ${stamp(followUp.createdAtMs, zone)}).")
            followUp.deadlineAtMs?.let {
                appendLine("- Prazo real: ${stamp(it, zone)}.")
            }
            if (!previousReport.isNullOrBlank()) {
                appendLine("- Último relatório anterior: $previousReport")
            }
            if (escalated) {
                appendLine(
                    "- ESCALAÇÃO: as tentativas esgotaram-se. Este é o disparo final; " +
                        "não reagende outra verificação por sua iniciativa. Reporte o estado " +
                        "e peça ao utilizador uma decisão clara (continuar a verificar, " +
                        "fechar o assunto, ou agir de outra forma).",
                )
            }
            appendLine("Ao terminar a verificação, escolha exactamente uma saída:")
            appendLine(
                "1. Resolvido: feche com a ferramenta followup (op=complete, " +
                    "followUpId=${followUp.id}) e reporte o resultado ao utilizador.",
            )
            if (!escalated) {
                appendLine(
                    "2. Ainda pendente: reagende com a ferramenta followup (op=create) usando " +
                        "o MESMO título e tipo — o motor reconhece o duplicado e só antecipa/" +
                        "ajusta a hora, sem criar um segundo follow-up — e diga ao utilizador " +
                        "quando volta a verificar.",
                )
            }
            appendLine(
                "${if (escalated) 2 else 3}. Precisa de decisão do utilizador: reporte o que " +
                    "encontrou, apresente as opções e aguarde; se ele mandar abandonar o " +
                    "assunto, feche com followup (op=cancel, followUpId=${followUp.id}).",
            )
            appendLine(
                "Se a ferramenta followup não estiver disponível nesta execução, diga isso " +
                    "no relatório e indique a saída que teria escolhido e a próxima hora de " +
                    "verificação; não afirme que fechou nem que reagendou.",
            )
            append(
                "Regra dura, sem excepção: nunca repita uma acção irreversível (enviar, " +
                    "pagar, apagar sem volta, ligar, publicar) por causa deste follow-up. " +
                    "Aprovações antigas não contam; esse passo exige confirmação nova do " +
                    "utilizador, com os detalhes exactos, nesta conversa.",
            )
        }
    }

    /**
     * Relatório final de escalação, para quando não há retomada do agente:
     * diz que as tentativas acabaram e pede decisão, sem prometer nova verificação.
     */
    fun escalationReport(followUp: FollowUp, zone: ZoneId): String = buildString {
        appendLine(
            "Verifiquei «${followUp.title}» ${followUp.attempts} vez(es) e o assunto " +
                "continua por resolver. Não vou continuar a verificar sozinho.",
        )
        followUp.deadlineAtMs?.let { appendLine("Prazo real: ${stamp(it, zone)}.") }
        append(
            "Diga-me o que prefere: continuo a verificar (e de quanto em quanto tempo), " +
                "fechamos o assunto, ou tratamos disto de outra forma?",
        )
    }
}
