package com.wangzan101.mika.followup

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpPolicyTest {
    private val zone: ZoneId = ZoneId.of("Africa/Maputo")

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun followUp(
        id: String = "1",
        threadId: String? = "chat-a",
        title: String = "Resposta da ANJE",
        kind: FollowUpKind = FollowUpKind.AwaitingReply,
        dueAtMs: Long = at(17, 10),
        deadlineAtMs: Long? = null,
        state: FollowUpState = FollowUpState.Pending,
        attempts: Int = 0,
        maxAttempts: Int = 1,
        repeatIntervalMs: Long? = null,
    ) = FollowUp(
        id = id, threadId = threadId, title = title, kind = kind,
        dueAtMs = dueAtMs, deadlineAtMs = deadlineAtMs, createdAtMs = at(16, 10),
        state = state, attempts = attempts, maxAttempts = maxAttempts,
        repeatIntervalMs = repeatIntervalMs,
    )

    // Anti-duplicados: mesma conversa + título normalizado + tipo, ainda aberto.
    @Test fun duplicateMatchesNormalizedTitleSameThreadAndKind() {
        val existing = listOf(followUp(title = "Resposta da ANJE à candidatura!"))
        val found = FollowUpPolicy.findDuplicate(
            existing, "chat-a", "  resposta da anje a candidatura ", FollowUpKind.AwaitingReply,
        )
        assertEquals("1", found?.id)
    }

    @Test fun duplicateIgnoresOtherThreadKindAndClosed() {
        val existing = listOf(
            followUp(id = "other-thread", threadId = "chat-b"),
            followUp(id = "other-kind", kind = FollowUpKind.Verification),
            followUp(id = "closed", state = FollowUpState.Done),
            followUp(id = "cancelled", state = FollowUpState.Cancelled),
        )
        assertNull(
            FollowUpPolicy.findDuplicate(
                existing, "chat-a", "Resposta da ANJE", FollowUpKind.AwaitingReply,
            ),
        )
        // Reportado continua aberto: também é duplicado.
        val reported = listOf(followUp(state = FollowUpState.Reported))
        assertEquals(
            "1",
            FollowUpPolicy.findDuplicate(
                reported, "chat-a", "Resposta da ANJE", FollowUpKind.AwaitingReply,
            )?.id,
        )
        // Sem conversa só duplica com sem conversa.
        assertNull(
            FollowUpPolicy.findDuplicate(
                reported, null, "Resposta da ANJE", FollowUpKind.AwaitingReply,
            ),
        )
    }

    // Tecto duro: pedir mais não passa do tecto; sem repetição é disparo único.
    @Test fun attemptsAreClampedToHardCap() {
        assertEquals(
            FollowUpLimits.MAX_ATTEMPTS_HARD_CAP,
            FollowUpPolicy.effectiveMaxAttempts(10_000, repeatIntervalMs = 3_600_000L),
        )
        assertEquals(1, FollowUpPolicy.effectiveMaxAttempts(10_000, repeatIntervalMs = null))
        assertEquals(1, FollowUpPolicy.effectiveMaxAttempts(0, repeatIntervalMs = 3_600_000L))
        assertEquals(3, FollowUpPolicy.effectiveMaxAttempts(3, repeatIntervalMs = 3_600_000L))
    }

    // Escalação só quando a repetição se esgota; disparo único reporta sem escalar.
    @Test fun escalationOnlyWhenRepeatsAreExhausted() {
        val repeating = followUp(maxAttempts = 3, repeatIntervalMs = 3_600_000L)
        assertFalse(FollowUpPolicy.escalatesOnAttempt(repeating, attempt = 2))
        assertTrue(FollowUpPolicy.escalatesOnAttempt(repeating, attempt = 3))
        assertTrue(repeating.repeatsAfter(2))
        assertFalse(repeating.repeatsAfter(3))
        val single = followUp(maxAttempts = 1, repeatIntervalMs = null)
        assertFalse(FollowUpPolicy.escalatesOnAttempt(single, attempt = 1))
        // Dados antigos acima do tecto também escalam ao chegar ao tecto.
        val overCap = followUp(maxAttempts = 999, repeatIntervalMs = 3_600_000L)
        assertTrue(
            FollowUpPolicy.escalatesOnAttempt(
                overCap, attempt = FollowUpLimits.MAX_ATTEMPTS_HARD_CAP,
            ),
        )
        assertFalse(overCap.repeatsAfter(FollowUpLimits.MAX_ATTEMPTS_HARD_CAP))
    }

    // Horas de descanso 22:00–07:00: dentro da janela adia para as 07:00.
    @Test fun quietHoursDeferToWindowEnd() {
        val quiet = QuietHours()
        assertTrue(quiet.isQuietAt(at(16, 23), zone))
        assertTrue(quiet.isQuietAt(at(17, 3), zone))
        assertFalse(quiet.isQuietAt(at(17, 7), zone))
        assertFalse(quiet.isQuietAt(at(17, 21, 59), zone))
        val dueAtNight = followUp(dueAtMs = at(16, 23, 30))
        assertEquals(
            at(17, 7),
            FollowUpPolicy.effectiveFireAtMs(dueAtNight, quiet, zone, nowMs = at(16, 23, 30)),
        )
        // Vencido com o telemóvel desligado, acordado às 02:00: espera pelas 07:00.
        val overdue = followUp(dueAtMs = at(16, 18))
        assertEquals(
            at(17, 7),
            FollowUpPolicy.effectiveFireAtMs(overdue, quiet, zone, nowMs = at(17, 2)),
        )
        // Marcado para depois da janela dispara à hora marcada, mesmo avaliado à noite.
        val morning = followUp(dueAtMs = at(17, 9))
        assertEquals(
            at(17, 9),
            FollowUpPolicy.effectiveFireAtMs(morning, quiet, zone, nowMs = at(16, 23)),
        )
        // Janela desligada não adia nada.
        assertEquals(
            at(16, 23, 30),
            FollowUpPolicy.effectiveFireAtMs(
                dueAtNight, QuietHours(enabled = false), zone, nowMs = at(16, 23, 30),
            ),
        )
    }

    // Excepção: Deadline com prazo real dentro da janela (ou antes do fim) dispara a tempo.
    @Test fun deadlineInsideQuietWindowFiresOnTime() {
        val quiet = QuietHours()
        val deadlineInside = followUp(
            kind = FollowUpKind.Deadline, dueAtMs = at(16, 23), deadlineAtMs = at(17, 5),
        )
        assertEquals(
            at(16, 23),
            FollowUpPolicy.effectiveFireAtMs(deadlineInside, quiet, zone, nowMs = at(16, 23)),
        )
        // Prazo depois do fim da janela: o aviso pode esperar pelas 07:00.
        val deadlineAfter = followUp(
            kind = FollowUpKind.Deadline, dueAtMs = at(16, 23), deadlineAtMs = at(17, 12),
        )
        assertEquals(
            at(17, 7),
            FollowUpPolicy.effectiveFireAtMs(deadlineAfter, quiet, zone, nowMs = at(16, 23)),
        )
        // Deadline sem prazo real registado não tem excepção.
        val noDeadline = followUp(kind = FollowUpKind.Deadline, dueAtMs = at(16, 23))
        assertEquals(
            at(17, 7),
            FollowUpPolicy.effectiveFireAtMs(noDeadline, quiet, zone, nowMs = at(16, 23)),
        )
        // Outro tipo com deadlineAtMs preenchido também não tem excepção.
        val reply = followUp(dueAtMs = at(16, 23), deadlineAtMs = at(17, 5))
        assertEquals(
            at(17, 7),
            FollowUpPolicy.effectiveFireAtMs(reply, quiet, zone, nowMs = at(16, 23)),
        )
    }

    // Janela diurna configurável (início < fim) também funciona.
    @Test fun configurableDaytimeQuietWindow() {
        val quiet = QuietHours(startMinuteOfDay = 13 * 60, endMinuteOfDay = 14 * 60)
        assertTrue(quiet.isQuietAt(at(17, 13, 30), zone))
        assertEquals(at(17, 14), quiet.quietEndAfter(at(17, 13, 30), zone))
        assertFalse(QuietHours(startMinuteOfDay = 60, endMinuteOfDay = 60).isQuietAt(at(17, 1), zone))
    }

    // Histórico: ordem, nota cortada e tecto de entradas.
    @Test fun historyAppendsCapsAndTruncatesNotes() {
        var fu = followUp().withEvent(FollowUpEventType.Created, at(16, 10))
        fu = fu.withEvent(FollowUpEventType.Fired, at(17, 10), "tentativa 1")
        fu = fu.withEvent(FollowUpEventType.Reported, at(17, 10))
        assertEquals(
            listOf(
                FollowUpEventType.Created, FollowUpEventType.Fired, FollowUpEventType.Reported,
            ),
            fu.history.map { it.type },
        )
        val longNote = "x".repeat(500)
        val capped = (1..80).fold(fu) { acc, i ->
            acc.withEvent(FollowUpEventType.Rescheduled, at(17, 10) + i, longNote)
        }
        assertEquals(FollowUpLimits.MAX_HISTORY_EVENTS, capped.history.size)
        assertTrue(capped.history.all { it.note.length <= FollowUpLimits.MAX_HISTORY_NOTE })
        // Ficam os mais recentes.
        assertEquals(at(17, 10) + 80, capped.history.last().atMs)
    }

    // Instrução de retomada: contexto, estado anterior, três saídas e regra dura.
    @Test fun resumeContextCarriesTaskStateExitsAndHardRule() {
        val fu = followUp(
            attempts = 2, maxAttempts = 3, repeatIntervalMs = 3_600_000L,
            deadlineAtMs = at(20, 17),
        ).copy(detail = "Candidatura enviada a 11 Dez.", checkInstruction = "Ver caixa de entrada.")
        val text = FollowUpPolicy.resumeContext(fu, "Ainda sem resposta.", zone)
        assertTrue(text.contains("Resposta da ANJE"))
        assertTrue(text.contains("Candidatura enviada a 11 Dez."))
        assertTrue(text.contains("Ver caixa de entrada."))
        assertTrue(text.contains("Tentativa 2 de 3"))
        assertTrue(text.contains("Ainda sem resposta."))
        assertTrue(text.contains("op=complete"))
        assertTrue(text.contains("op=create"))
        assertTrue(text.contains("op=cancel"))
        assertTrue(text.contains("followUpId=1"))
        assertTrue(text.contains("Regra dura"))
        // Escalado: sem saída de reagendar, pede decisão.
        val escalated = FollowUpPolicy.resumeContext(
            fu.copy(attempts = 3, escalatedAtMs = at(18, 10)), null, zone,
        )
        assertTrue(escalated.contains("ESCALAÇÃO"))
        assertFalse(escalated.contains("op=create"))
        assertTrue(escalated.contains("op=complete"))
        assertTrue(escalated.contains("op=cancel"))
    }

    @Test fun defaultCheckIsSpecificPerKind() {
        val checks = FollowUpKind.entries.map { FollowUpPolicy.defaultCheck(it) }
        assertEquals(3, checks.toSet().size)
        assertTrue(checks.all { it.isNotBlank() })
    }
}
