package com.wangzan101.mika.followup

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.ui.MainActivity
import java.io.File
import java.time.ZoneId
import java.util.UUID

/**
 * Motor de follow-ups: cria, lista, cancela e dispara verificações futuras de assuntos
 * pendentes, à maneira de um assistente que não deixa cair o que ficou por resolver.
 *
 * Como funciona:
 * - Estado persistente em `followups-v1.json` (ver [FollowUpStore]); sobrevive a
 *   reinícios do processo e do telemóvel.
 * - Um único alarme do AlarmManager para o próximo follow-up pendente, exacto quando
 *   a permissão o permite (API 31+: SCHEDULE_EXACT_ALARM; antes disso, exacto sempre),
 *   com recuo para alarme inexacto em vez de falhar. O alarme é rearmado no arranque
 *   (BootRestoreReceiver chama [rearm]), em mudanças de hora/fuso e quando a permissão
 *   de alarmes exactos muda — os mesmos pontos onde o TriggerRuntime rearma.
 * - Ao disparar ([fireDue], via [FollowUpAlarmReceiver]): grava primeiro a tentativa
 *   (para um crash não disparar duas vezes), depois retoma o agente na conversa de
 *   origem para verificar o estado real e reportar — ou, sem conversa/modelo, deixa
 *   o relatório na conversa e notifica. Também empurra para o canal do dono, se houver,
 *   como os lembretes agendados fazem.
 *
 * Regra dura: este motor nunca executa a acção pendente. Não envia, não paga, não
 * apaga, não liga, não publica — ver [FollowUpSafety]. O texto com que o agente é
 * retomado diz-lhe o mesmo e manda-o pedir confirmação nova antes de qualquer passo
 * irreversível.
 *
 * API pública para o agente/UI: [create], [list], [get], [cancel], [complete].
 * A ligação como ferramenta do agente está descrita em docs/followup.md.
 */
object FollowUps {
    private const val TAG = "MikaFollowUp"
    private const val FILE_NAME = "followup-checks-v1.json"
    internal const val ACTION = "com.wangzan101.mika.followup.ALARM"

    private const val MAX_TITLE = 200
    private const val MAX_DETAIL = 4_000
    private const val MAX_CHECK = 2_000
    private const val MAX_IRREVERSIBLE = 500
    private const val MIN_REPEAT_MS = 5 * 60_000L

    /**
     * Cria e agenda um follow-up. Devolve o registo guardado (com id) — só depois disto
     * é que se pode dizer ao utilizador que ficou agendado.
     *
     * Anti-duplicados: se já houver um follow-up aberto na mesma conversa, com o
     * mesmo tipo e título normalizado igual, não cria outro nem outro alarme —
     * devolve o existente. Se o novo pedido for para mais cedo, antecipa a hora
     * do existente (e reactiva-o se já estava reportado, salvo se as tentativas
     * já se esgotaram/escalou: aí fica como está, à espera de decisão). Campos
     * de contexto em branco no existente são preenchidos com os do pedido.
     *
     * Tentativas acima do tecto duro ([FollowUpLimits.MAX_ATTEMPTS_HARD_CAP]) são
     * cortadas para o tecto, não recusadas.
     *
     * @throws IllegalArgumentException título vazio, hora no passado ou repetição
     * curta demais.
     */
    @Synchronized
    fun create(context: Context, request: FollowUpRequest, nowMs: Long = System.currentTimeMillis()): FollowUp {
        val title = request.title.trim()
        require(title.isNotEmpty()) { "follow-up title is blank" }
        require(request.dueAtMs > nowMs) { "follow-up due time must be in the future" }
        request.repeatIntervalMs?.let {
            require(it >= MIN_REPEAT_MS) { "follow-up repeat interval is too short" }
        }
        val store = store(context)
        val threadId = request.threadId?.takeIf { it.isNotBlank() }
        FollowUpPolicy.findDuplicate(store.all(), threadId, title, request.kind)?.let { existing ->
            return mergeDuplicate(context, store, existing, request, nowMs)
        }
        val followUp = FollowUp(
            id = UUID.randomUUID().toString(),
            threadId = threadId,
            title = title.take(MAX_TITLE),
            detail = request.detail.trim().take(MAX_DETAIL),
            kind = request.kind,
            dueAtMs = request.dueAtMs,
            deadlineAtMs = request.deadlineAtMs,
            createdAtMs = nowMs,
            maxAttempts = FollowUpPolicy.effectiveMaxAttempts(
                request.maxAttempts, request.repeatIntervalMs,
            ),
            repeatIntervalMs = request.repeatIntervalMs,
            checkInstruction = request.checkInstruction.trim().take(MAX_CHECK),
            irreversibleAction = request.irreversibleAction?.trim()?.take(MAX_IRREVERSIBLE)
                ?.takeIf { it.isNotEmpty() },
            mode = request.mode,
        ).withEvent(FollowUpEventType.Created, nowMs)
        store.upsert(followUp)
        store.pruneFinished()
        arm(context, store)
        return followUp
    }

    /** Reutiliza o follow-up aberto equivalente; ver regra em [create]. */
    private fun mergeDuplicate(
        context: Context,
        store: FollowUpStore,
        existing: FollowUp,
        request: FollowUpRequest,
        nowMs: Long,
    ): FollowUp {
        val exhausted = existing.escalatedAtMs != null ||
            (existing.repeatIntervalMs != null && !existing.repeatsAfter(existing.attempts) &&
                existing.attempts > 0)
        val earlier = request.dueAtMs < existing.dueAtMs ||
            (existing.state == FollowUpState.Reported && !exhausted)
        var merged = existing.copy(
            detail = existing.detail.ifBlank { request.detail.trim().take(MAX_DETAIL) },
            checkInstruction = existing.checkInstruction.ifBlank {
                request.checkInstruction.trim().take(MAX_CHECK)
            },
            irreversibleAction = existing.irreversibleAction
                ?: request.irreversibleAction?.trim()?.take(MAX_IRREVERSIBLE)
                    ?.takeIf { it.isNotEmpty() },
            deadlineAtMs = existing.deadlineAtMs ?: request.deadlineAtMs,
        )
        if (earlier && !exhausted) {
            merged = merged.copy(
                state = FollowUpState.Pending,
                dueAtMs = minOf(existing.dueAtMs, request.dueAtMs)
                    .takeIf { existing.state == FollowUpState.Pending } ?: request.dueAtMs,
            ).withEvent(
                FollowUpEventType.Rescheduled, nowMs,
                "pedido duplicado reutilizou este follow-up",
            )
        }
        if (merged == existing) return existing
        store.upsert(merged)
        arm(context, store)
        return merged
    }

    /** Horas de descanso actuais (por omissão 22:00–07:00 locais). */
    @Synchronized
    fun quietHours(context: Context): QuietHours = store(context).quietHours()

    /** Configura as horas de descanso e rearma já com a nova janela. */
    @Synchronized
    fun setQuietHours(context: Context, quietHours: QuietHours) {
        val store = store(context)
        store.setQuietHours(quietHours)
        arm(context, store)
    }

    /** Follow-ups abertos (ou todos, com [includeFinished]), do mais próximo para o mais distante. */
    @Synchronized
    fun list(context: Context, threadId: String? = null, includeFinished: Boolean = false): List<FollowUp> =
        store(context).all()
            .filter { includeFinished || it.isOpen }
            .filter { threadId == null || it.threadId == threadId }
            .sortedBy { it.dueAtMs }

    @Synchronized
    fun get(context: Context, id: String): FollowUp? = store(context).get(id)

    /** Cancela um follow-up aberto. False se não existir ou já estiver fechado. */
    @Synchronized
    fun cancel(
        context: Context,
        id: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = close(context, id, FollowUpState.Cancelled, nowMs)

    /** Marca o assunto como resolvido. False se não existir ou já estiver fechado. */
    @Synchronized
    fun complete(
        context: Context,
        id: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = close(context, id, FollowUpState.Done, nowMs)

    private fun close(context: Context, id: String, state: FollowUpState, nowMs: Long): Boolean {
        val store = store(context)
        val current = store.get(id)?.takeIf { it.isOpen } ?: return false
        val event = if (state == FollowUpState.Done) {
            FollowUpEventType.Completed
        } else {
            FollowUpEventType.Cancelled
        }
        store.upsert(current.copy(state = state).withEvent(event, nowMs))
        arm(context, store)
        return true
    }

    /**
     * Rearma o alarme e dispara o que já venceu entretanto (ex.: telemóvel desligado
     * à hora marcada). Chamado no arranque e nas mudanças de hora/fuso/permissão;
     * nunca lança para o receptor de arranque.
     */
    @Synchronized
    fun rearm(context: Context) {
        runCatching { fireDue(context) }
            .onFailure { MikaLog.w(TAG, "follow-up rearm failed", it) }
    }

    /**
     * Dispara todos os follow-ups pendentes vencidos e rearma para o próximo.
     * A tentativa é gravada antes de retomar/notificar: se o processo morrer a meio,
     * o follow-up fica como reportado (com o relatório guardado) em vez de disparar
     * outra vez e duplicar a verificação.
     */
    @Synchronized
    fun fireDue(context: Context, nowMs: Long = System.currentTimeMillis()): List<FollowUp> {
        val store = store(context)
        val quiet = store.quietHours()
        val zone = ZoneId.systemDefault()
        val due = store.all()
            .filter { it.state == FollowUpState.Pending && it.dueAtMs <= nowMs }
            .sortedBy { it.dueAtMs }
        // Horas de descanso: vencido dentro da janela adia para o fim dela, sem
        // gastar tentativa (excepção Deadline com prazo real — ver FollowUpPolicy).
        val (deferred, ready) = due.partition {
            FollowUpPolicy.effectiveFireAtMs(it, quiet, zone, nowMs) > nowMs
        }
        deferred.forEach { followUp ->
            val at = FollowUpPolicy.effectiveFireAtMs(followUp, quiet, zone, nowMs)
            store.upsert(
                followUp.copy(dueAtMs = at).withEvent(
                    FollowUpEventType.Rescheduled, nowMs,
                    "adiado pelas horas de descanso para ${FollowUpPolicy.stamp(at, zone)}",
                ),
            )
        }
        val previousReports = ready.associate { it.id to it.lastReport }
        val fired = ready.map { followUp ->
            val attempt = followUp.attempts + 1
            val repeats = followUp.repeatsAfter(attempt)
            val escalates = !repeats && FollowUpPolicy.escalatesOnAttempt(followUp, attempt)
            var updated = followUp.copy(
                attempts = attempt,
                lastFiredAtMs = nowMs,
                state = if (repeats) FollowUpState.Pending else FollowUpState.Reported,
                // Da hora do disparo, não da hora marcada: sem rajadas de recuperação.
                dueAtMs = if (repeats) nowMs + (followUp.repeatIntervalMs ?: 0L) else followUp.dueAtMs,
                escalatedAtMs = if (escalates) nowMs else followUp.escalatedAtMs,
                lastReport = if (escalates) {
                    reportText(followUp) + "\n\n" +
                        FollowUpPolicy.escalationReport(
                            followUp.copy(attempts = attempt), zone,
                        )
                } else {
                    reportText(followUp)
                },
            ).withEvent(FollowUpEventType.Fired, nowMs, "tentativa $attempt")
            updated = when {
                repeats -> updated.withEvent(
                    FollowUpEventType.Rescheduled, nowMs,
                    "próxima verificação a ${FollowUpPolicy.stamp(updated.dueAtMs, zone)}",
                )
                escalates -> updated.withEvent(
                    FollowUpEventType.Escalated, nowMs,
                    "tentativas esgotadas; aguarda decisão do utilizador",
                )
                else -> updated.withEvent(FollowUpEventType.Reported, nowMs)
            }
            store.upsert(updated)
            updated
        }
        fired.forEach { dispatch(context, it, previousReports[it.id]) }
        arm(context, store)
        return fired
    }

    /** Exacto é permitido? Antes da API 31 não há permissão separada para pedir. */
    fun canScheduleExactly(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun dispatch(context: Context, followUp: FollowUp, previousReport: String? = null) {
        val report = followUp.lastReport ?: reportText(followUp)
        val threadId = followUp.threadId
        if (followUp.mode == FollowUpMode.ResumeAgent && threadId != null) {
            val started = runCatching {
                TaskService.startTrigger(
                    context,
                    goal = resumeGoal(followUp, previousReport),
                    threadId = threadId,
                    windowKey = "followup:${followUp.id}:${followUp.attempts}",
                )
            }.onFailure { MikaLog.w(TAG, "follow-up resume failed", it) }.isSuccess
            if (started) {
                notify(context, followUp, tr(R.string.followup_resume_notif_body, followUp.title))
                return
            }
            // Não conseguiu retomar: cai para relatório + notificação, nunca para silêncio.
        }
        if (threadId != null) injectReport(context, followUp, report)
        notify(context, followUp, report)
        runCatching {
            com.wangzan101.mika.channel.pushToOwnerChannel(
                context, "followup:${followUp.id}:${followUp.attempts}", report,
            )
        }.onFailure { MikaLog.w(TAG, "follow-up owner push failed", it) }
    }

    /** Relatório na conversa, uma vez por tentativa (mesmo padrão dos lembretes agendados). */
    private fun injectReport(context: Context, followUp: FollowUp, report: String) {
        val threadId = followUp.threadId ?: return
        runCatching {
            val conversations = ConversationStore.shared(context)
            val runId = "followup:${followUp.id}:${followUp.attempts}"
            if (conversations.turns(threadId).none { it.runId == runId }) {
                conversations.append(
                    threadId,
                    Turn(followUp.title, report, "unverified", runId = runId),
                )
            }
        }.onFailure { MikaLog.w(TAG, "follow-up report injection failed", it) }
    }

    private fun notify(context: Context, followUp: FollowUp, text: String) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return
        TaskService.ensureChannels(context)
        val open = PendingIntent.getActivity(
            context,
            notificationId(followUp),
            Intent(context, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                .apply {
                    followUp.threadId?.let { putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, it) }
                },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        runCatching {
            notifications.notify(
                notificationId(followUp),
                Notification.Builder(context, TaskService.CHANNEL_RESULT)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(tr(R.string.followup_notif_title))
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }.onFailure { MikaLog.w(TAG, "follow-up notification failed", it) }
    }

    private fun notificationId(followUp: FollowUp): Int = "followup:${followUp.id}".hashCode()

    /** Um alarme só, para o próximo pendente; sem pendentes, cancela o que houver. */
    private fun arm(context: Context, store: FollowUpStore) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context,
            ACTION.hashCode(),
            Intent(context, FollowUpAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        alarms.cancel(pending)
        // Alarme para a hora efectiva (horas de descanso incluídas): não acordar
        // o telemóvel dentro da janela só para adiar.
        val quiet = store.quietHours()
        val zone = ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()
        val at = store.all()
            .filter { it.state == FollowUpState.Pending }
            .minOfOrNull { FollowUpPolicy.effectiveFireAtMs(it, quiet, zone, nowMs) }
            ?: return
        try {
            if (canScheduleExactly(context)) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            }
        } catch (error: SecurityException) {
            // Permissão revogada entre a verificação e o agendamento: inexacto é melhor que nada.
            MikaLog.w(TAG, "exact follow-up alarm refused, falling back to inexact", error)
            runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending) }
                .onFailure { MikaLog.w(TAG, "follow-up alarm could not be set", it) }
        } catch (error: Exception) {
            MikaLog.w(TAG, "follow-up alarm could not be set", error)
        }
    }

    private fun store(context: Context): FollowUpStore =
        FollowUpStore(File(context.filesDir, FILE_NAME))

    internal fun kindLabel(kind: FollowUpKind): String = tr(
        when (kind) {
            FollowUpKind.AwaitingReply -> R.string.followup_kind_awaiting_reply
            FollowUpKind.Deadline -> R.string.followup_kind_deadline
            FollowUpKind.Verification -> R.string.followup_kind_verification
        },
    )

    /** Texto mostrado ao utilizador quando não há retomada do agente. Diz só o que é verdade. */
    internal fun reportText(followUp: FollowUp): String = tr(
        R.string.followup_report_body,
        kindLabel(followUp.kind),
        followUp.title,
        followUp.detail.ifBlank { followUp.checkInstruction },
    )

    /**
     * Instrução com que o agente é retomado: a base localizada mais o bloco de
     * contexto completo (tarefa original, o que verificar, estado anterior, as
     * três saídas e a regra dura por extenso — verificar e reportar sim; repetir
     * passo irreversível sem confirmação nova, nunca).
     */
    internal fun resumeGoal(followUp: FollowUp, previousReport: String? = null): String =
        tr(
            R.string.followup_resume_goal,
            kindLabel(followUp.kind),
            followUp.title,
            followUp.detail.ifBlank { followUp.title },
            followUp.checkInstruction.ifBlank { tr(R.string.followup_default_check) },
            followUp.irreversibleAction ?: tr(R.string.followup_no_irreversible),
        ) + "\n" + FollowUpPolicy.resumeContext(
            followUp, previousReport, ZoneId.systemDefault(),
        )
}
