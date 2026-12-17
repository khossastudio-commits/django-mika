package com.wangzan101.mika.task

import android.content.Context
import com.wangzan101.mika.core.followup.FollowUpCreated
import com.wangzan101.mika.core.followup.FollowUpKind
import com.wangzan101.mika.core.followup.FollowUpPort
import com.wangzan101.mika.core.followup.FollowUpRecord
import com.wangzan101.mika.core.followup.FollowUpRequest
import com.wangzan101.mika.core.followup.FollowUpState
import com.wangzan101.mika.followup.FollowUps
import com.wangzan101.mika.followup.FollowUp as EngineFollowUp
import com.wangzan101.mika.followup.FollowUpKind as EngineKind
import com.wangzan101.mika.followup.FollowUpRequest as EngineRequest
import com.wangzan101.mika.followup.FollowUpState as EngineState
import java.text.Normalizer

/**
 * Adaptador da ferramenta `followup` para o motor do app ([FollowUps]), limitado à
 * conversa actual: listar só mostra os follow-ups dessa conversa e
 * cancelar/completar só mexe nos dela — o detalhe de um follow-up é contexto
 * privado da conversa onde nasceu, ao contrário dos planos agendados, que são
 * globais (ver LocalScheduleAdmin).
 *
 * Anti-duplicados vive aqui (o motor não o faz): criar com o mesmo título
 * normalizado e o mesmo tipo, havendo um aberto na conversa, devolve o existente
 * em vez de agendar outro. A verificação e a criação correm dentro de
 * `synchronized(FollowUps)` — o mesmo monitor dos métodos @Synchronized do motor —
 * para duas criações ao mesmo tempo não passarem as duas pela verificação.
 */
class LocalFollowUpPort(private val context: Context) : FollowUpPort {

    override fun create(threadId: String, request: FollowUpRequest): FollowUpCreated =
        synchronized(FollowUps) {
            val existing = FollowUps.list(context, threadId = threadId).firstOrNull {
                it.kind == request.kind.toEngine() &&
                    normalizeTitle(it.title) == normalizeTitle(request.title)
            }
            if (existing != null) {
                FollowUpCreated(existing.toRecord(), createdNew = false, exactAlarm = canScheduleExactly())
            } else {
                val saved = FollowUps.create(context, EngineRequest(
                    title = request.title,
                    detail = request.detail,
                    kind = request.kind.toEngine(),
                    dueAtMs = request.dueAtMs,
                    deadlineAtMs = request.deadlineAtMs,
                    threadId = threadId,
                    checkInstruction = request.checkInstruction,
                    irreversibleAction = request.irreversibleAction,
                    repeatIntervalMs = request.repeatIntervalMs,
                    maxAttempts = request.maxAttempts,
                ))
                FollowUpCreated(saved.toRecord(), createdNew = true, exactAlarm = canScheduleExactly())
            }
        }

    override fun list(threadId: String): List<FollowUpRecord> =
        FollowUps.list(context, threadId = threadId).map { it.toRecord() }

    override fun cancel(threadId: String, id: String): Boolean =
        synchronized(FollowUps) {
            if (!ownedBy(threadId, id)) false else FollowUps.cancel(context, id)
        }

    override fun complete(threadId: String, id: String): Boolean =
        synchronized(FollowUps) {
            if (!ownedBy(threadId, id)) false else FollowUps.complete(context, id)
        }

    override fun canScheduleExactly(): Boolean = FollowUps.canScheduleExactly(context)

    private fun ownedBy(threadId: String, id: String): Boolean =
        FollowUps.get(context, id)?.threadId == threadId

    private fun FollowUpKind.toEngine(): EngineKind = when (this) {
        FollowUpKind.AwaitingReply -> EngineKind.AwaitingReply
        FollowUpKind.Deadline -> EngineKind.Deadline
        FollowUpKind.Verification -> EngineKind.Verification
    }

    private fun EngineFollowUp.toRecord(): FollowUpRecord = FollowUpRecord(
        id = id,
        threadId = threadId,
        title = title,
        detail = detail,
        kind = when (kind) {
            EngineKind.AwaitingReply -> FollowUpKind.AwaitingReply
            EngineKind.Deadline -> FollowUpKind.Deadline
            EngineKind.Verification -> FollowUpKind.Verification
        },
        dueAtMs = dueAtMs,
        deadlineAtMs = deadlineAtMs,
        createdAtMs = createdAtMs,
        state = when (state) {
            EngineState.Pending -> FollowUpState.Pending
            EngineState.Reported -> FollowUpState.Reported
            EngineState.Done -> FollowUpState.Done
            EngineState.Cancelled -> FollowUpState.Cancelled
        },
        attempts = attempts,
        maxAttempts = maxAttempts,
        repeatIntervalMs = repeatIntervalMs,
        lastFiredAtMs = lastFiredAtMs,
        checkInstruction = checkInstruction,
        irreversibleAction = irreversibleAction,
    )

    companion object {
        /**
         * Título comparável para o anti-duplicados: sem acentos, minúsculas, só
         * letras/números separados por um espaço. "Resposta da ANJE!" e
         * "resposta  da anje" são o mesmo assunto.
         */
        internal fun normalizeTitle(title: String): String =
            Normalizer.normalize(title, Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .lowercase()
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
    }
}
