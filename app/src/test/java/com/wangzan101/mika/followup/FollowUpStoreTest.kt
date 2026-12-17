package com.wangzan101.mika.followup

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpStoreTest {
    private fun tempFile() =
        Files.createTempDirectory("followup-store").resolve("followups-v1.json").toFile()

    private fun followUp(id: String = "1") = FollowUp(
        id = id, threadId = "chat-a", title = "Resposta da ANJE",
        kind = FollowUpKind.AwaitingReply, dueAtMs = 2_000L, createdAtMs = 1_000L,
    )

    // Histórico, escalação e horas de descanso sobrevivem a gravar e reler.
    @Test fun historyEscalationAndQuietHoursPersist() {
        val file = tempFile()
        val store = FollowUpStore(file)
        val fu = followUp()
            .withEvent(FollowUpEventType.Created, 1_000L)
            .withEvent(FollowUpEventType.Fired, 2_000L, "tentativa 3")
            .withEvent(FollowUpEventType.Escalated, 2_000L, "tentativas esgotadas")
            .copy(attempts = 3, state = FollowUpState.Reported, escalatedAtMs = 2_000L)
        store.upsert(fu)
        store.setQuietHours(QuietHours(enabled = true, startMinuteOfDay = 23 * 60, endMinuteOfDay = 6 * 60))

        val reopened = FollowUpStore(file)
        assertEquals(fu, reopened.get("1"))
        assertEquals(QuietHours(true, 23 * 60, 6 * 60), reopened.quietHours())
    }

    // JSON antigo (sem history/escalatedAtMs/quietHours) continua a ler-se.
    @Test fun oldJsonWithoutNewFieldsStillLoads() {
        val file = tempFile()
        file.writeText(
            """{"followUps":[{"id":"old","threadId":"chat-a","title":"Assunto antigo",""" +
                """"kind":"Deadline","dueAtMs":2000,"createdAtMs":1000,"state":"Pending",""" +
                """"attempts":1,"maxAttempts":3,"repeatIntervalMs":3600000}]}""",
        )
        val store = FollowUpStore(file)
        val loaded = store.get("old")!!
        assertEquals("Assunto antigo", loaded.title)
        assertTrue(loaded.history.isEmpty())
        assertNull(loaded.escalatedAtMs)
        assertEquals(QuietHours(), store.quietHours())
        // E gravar por cima não perde o registo antigo.
        store.upsert(followUp("new"))
        assertEquals(2, FollowUpStore(file).all().size)
    }

    // Minutos fora do dia são normalizados ao configurar.
    @Test fun quietHoursMinutesAreNormalized() {
        val store = FollowUpStore(tempFile())
        store.setQuietHours(QuietHours(startMinuteOfDay = 25 * 60, endMinuteOfDay = -60))
        assertEquals(60, store.quietHours().startMinuteOfDay)
        assertEquals(23 * 60, store.quietHours().endMinuteOfDay)
    }
}
