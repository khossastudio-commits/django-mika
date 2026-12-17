package com.wangzan101.mika.followup

import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
private data class FollowUpSnapshot(
    val followUps: List<FollowUp> = emptyList(),
    /** Horas de descanso configuradas; campo novo com default, JSON antigo lê-se igual. */
    val quietHours: QuietHours = QuietHours(),
)

private val FOLLOW_UP_JSON = Json { ignoreUnknownKeys = true }

/**
 * Armazenamento persistente dos follow-ups: um ficheiro JSON substituído atomicamente,
 * como o FileTriggerStore faz com os planos agendados. Ficheiro corrompido é posto de
 * quarentena e começa-se do zero, em vez de rebentar o arranque.
 *
 * Não guarda segredos: título, contexto e instruções são texto do assunto, nunca
 * palavras-passe, códigos ou dados de pagamento (quem cria não os deve pôr aqui).
 */
class FollowUpStore(private val file: File) {
    private val loaded: FollowUpSnapshot = load()
    private var followUps: MutableList<FollowUp> = loaded.followUps.toMutableList()
    private var quietHours: QuietHours = loaded.quietHours

    @Synchronized fun quietHours(): QuietHours = quietHours

    @Synchronized fun setQuietHours(value: QuietHours) {
        quietHours = value.copy(
            startMinuteOfDay = value.startMinuteOfDay.mod(24 * 60),
            endMinuteOfDay = value.endMinuteOfDay.mod(24 * 60),
        )
        save()
    }

    @Synchronized fun all(): List<FollowUp> = followUps.toList()

    @Synchronized fun get(id: String): FollowUp? = followUps.firstOrNull { it.id == id }

    @Synchronized fun upsert(followUp: FollowUp) {
        val index = followUps.indexOfFirst { it.id == followUp.id }
        if (index >= 0) followUps[index] = followUp else followUps += followUp
        save()
    }

    @Synchronized fun remove(id: String): Boolean {
        val removed = followUps.removeAll { it.id == id }
        if (removed) save()
        return removed
    }

    /** Apaga fechados antigos para o ficheiro não crescer sem fim; abertos nunca são apagados aqui. */
    @Synchronized fun pruneFinished(keepFinished: Int = MAX_FINISHED_KEPT) {
        val finished = followUps.filter { !it.isOpen }
            .sortedByDescending { it.lastFiredAtMs ?: it.createdAtMs }
        if (finished.size <= keepFinished) return
        val drop = finished.drop(keepFinished).mapTo(mutableSetOf()) { it.id }
        followUps.removeAll { it.id in drop }
        save()
    }

    private fun load(): FollowUpSnapshot {
        if (!file.isFile) return FollowUpSnapshot()
        return try {
            FOLLOW_UP_JSON.decodeFromString<FollowUpSnapshot>(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            runCatching { AtomicFiles.quarantine(file, AtomicFiles.Quarantine.CopyCorrupt) }
            FollowUpSnapshot()
        }
    }

    private fun save() {
        file.parentFile?.mkdirs()
        val bytes = FOLLOW_UP_JSON.encodeToString(
            FollowUpSnapshot(followUps.toList(), quietHours),
        ).toByteArray(Charsets.UTF_8)
        AtomicFiles.write(file, bytes, durable = true, move = AtomicFiles.Move.Atomic)
    }

    companion object {
        const val MAX_FINISHED_KEPT = 100
    }
}
