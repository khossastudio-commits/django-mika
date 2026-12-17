package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.action.ActionRisk
import com.wangzan101.mika.core.action.Risk as ApprovalRisk
import com.wangzan101.mika.core.followup.FollowUpKind
import com.wangzan101.mika.core.followup.FollowUpPort
import com.wangzan101.mika.core.followup.FollowUpRecord
import com.wangzan101.mika.core.followup.FollowUpRequest
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.tool.str
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Ferramenta `followup`: verificações futuras de assuntos pendentes desta conversa
 * (à espera de resposta, prazo a aproximar-se, confirmar um resultado). O motor e a
 * regra dura — disparar nunca repete acção irreversível — vivem no app; aqui só se
 * valida o pedido e se traduz para a porta. Ver docs/followup.md.
 */
internal object FollowUpTool : AgentTool {
    override val verb = Verb.FollowUp
    override val risk = Risk.External
    override val approvalRisk = ApprovalRisk(ActionRisk.External)
    override val offScreen = true
    override val logged = true
    override val def = ToolDef("followup", Prompts.tool("followup"), mapOf(
        "op" to str("create (default), list, cancel, or complete.",
            listOf("create", "list", "cancel", "complete")),
        "followUpId" to str("Follow-up ID returned by create or list; required for cancel/complete."),
        "title" to str("create: the pending matter, short, in the user's words when possible. Reusing the same title and kind while one is still open returns the existing follow-up instead of creating a duplicate."),
        "detail" to str("create: context needed to check later without rereading the whole conversation (who, what was sent or promised, references). No secrets."),
        "kind" to str("create: awaiting_reply (waiting for someone to answer), deadline (a real deadline is coming; check early enough to prepare), or verification (confirm something already done actually worked). Default verification.",
            listOf("awaiting_reply", "deadline", "verification")),
        "at" to str("create: when to check, ISO 8601 with timezone, in the future. For a deadline this is the early warning, well before deadlineAt, not the deadline itself."),
        "deadlineAt" to str("create, with kind=deadline: the real deadline, ISO 8601 with timezone; at must be before it."),
        "check" to str("create: what to verify concretely when it fires (where to look, what counts as resolved)."),
        "irreversibleAction" to str("create: an irreversible step still pending (send, pay, delete, call, publish), recorded only so it can be asked about with fresh confirmation when the follow-up fires. It is never done automatically."),
        "repeatMinutes" to int("create: check again every this many minutes while it stays pending (minimum 5). Omit for a single check.", 5, 525600),
        "maxAttempts" to int("create, with repeatMinutes: maximum number of checks before it stops (1-20, default 3 when repeating).", 1, 20),
    ), emptyList())

    override fun available(ctx: ToolContext) = ctx.config.followUps != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val thread = ctx.config.conversationId
            ?: return ToolExecution(okObj { put("created", false); put("reason", "no_thread") })
        val port = ctx.config.followUps
            ?: return ToolExecution(okObj { put("ok", false); put("reason", "unavailable") })
        return when (val op = a.str("op") ?: "create") {
            "list" -> ToolExecution(okObj {
                val open = port.list(thread)
                put("followUps", buildJsonArray { open.forEach { add(recordJson(it)) } })
                put("count", open.size)
                put("exactAlarm", port.canScheduleExactly())
            })
            "cancel", "complete" -> {
                val id = a.str("followUpId")
                    ?: return ToolExecution(okObj { put("changed", false); put("reason", "missing_followup_id") })
                val changed = if (op == "cancel") port.cancel(thread, id) else port.complete(thread, id)
                ToolExecution(committed = changed, content = okObj {
                    put("changed", changed)
                    put("followUpId", id)
                    if (!changed) {
                        put("reason", "followup_not_found")
                        put("message", "No open follow-up with that ID in this conversation; it may already be closed. Use op=list to see what is open.")
                    }
                })
            }
            "create" -> create(a, thread, port)
            else -> ToolExecution(okObj { put("created", false); put("reason", "invalid_op"); put("op", op) })
        }
    }

    private fun create(a: Args, thread: String, port: FollowUpPort): ToolExecution {
        fun refused(reason: String, message: String? = null) = ToolExecution(okObj {
            put("created", false); put("reason", reason); message?.let { put("message", it) }
        })
        val title = a.str("title", max = 200) ?: return refused("missing_title")
        val atMs = parseTime(a.str("at")) ?: return refused("invalid_time",
            "at must be ISO 8601 with timezone, e.g. 2026-12-20T09:00:00+02:00.")
        if (atMs <= System.currentTimeMillis()) return refused("time_not_future",
            "at is in the past; pick a future check time.")
        val deadlineRaw = a.str("deadlineAt")
        val deadlineMs = deadlineRaw?.let { parseTime(it) ?: return refused("invalid_time",
            "deadlineAt must be ISO 8601 with timezone, e.g. 2026-12-20T17:00:00+02:00.") }
        if (deadlineMs != null && deadlineMs < atMs) return refused("deadline_before_check",
            "at is after deadlineAt; schedule the check before the deadline, with time to prepare.")
        val kind = when (a.str("kind")) {
            null, "verification" -> FollowUpKind.Verification
            "awaiting_reply" -> FollowUpKind.AwaitingReply
            "deadline" -> FollowUpKind.Deadline
            else -> return refused("invalid_kind")
        }
        val repeatMinutes = a.int("repeatMinutes", 5, 525600)
        val maxAttempts = a.int("maxAttempts", 1, 20)
        if (repeatMinutes == null && maxAttempts != null && maxAttempts > 1) return refused(
            "max_attempts_without_repeat",
            "maxAttempts only applies with repeatMinutes; add repeatMinutes or drop maxAttempts.")
        val request = FollowUpRequest(
            title = title,
            detail = a.str("detail", max = 4000).orEmpty(),
            kind = kind,
            dueAtMs = atMs,
            deadlineAtMs = deadlineMs,
            checkInstruction = a.str("check", max = 2000).orEmpty(),
            irreversibleAction = a.str("irreversibleAction", max = 500),
            repeatIntervalMs = repeatMinutes?.toLong()?.times(60_000),
            // Repetir sem tecto explícito não pode virar verificação infinita nem única:
            // o motor trata maxAttempts=1 como "não repete", por isso o omisso é 3.
            maxAttempts = if (repeatMinutes == null) 1 else (maxAttempts ?: DEFAULT_MAX_ATTEMPTS),
        )
        val result = try {
            port.create(thread, request)
        } catch (e: IllegalArgumentException) {
            return refused("invalid_followup", e.message)
        }
        val record = result.record
        val notes = buildList {
            if (!result.createdNew) add(
                "An open follow-up with this title and kind already exists in this conversation, so nothing new was scheduled; " +
                    "the existing one is returned. If it already fired and you need another check later, complete or cancel it first, then create again.")
            if (!result.exactAlarm) add(
                "Saved, but the phone has not granted Mika the alarms & reminders permission, so this check may run late. " +
                    "Tell the user plainly that follow-ups need this permission to fire on time.")
        }
        return ToolExecution(committed = result.createdNew, content = okObj {
            put("created", result.createdNew)
            put("duplicate", !result.createdNew)
            put("followUpId", record.id)
            put("title", record.title)
            put("kind", kindWire(record.kind))
            put("state", record.state.name.lowercase())
            put("dueAt", Instant.ofEpochMilli(record.dueAtMs).toString())
            put("dueAtMs", record.dueAtMs)
            record.deadlineAtMs?.let { put("deadlineAt", Instant.ofEpochMilli(it).toString()) }
            record.repeatIntervalMs?.let { put("repeatMinutes", it / 60_000) }
            put("maxAttempts", record.maxAttempts)
            put("exactAlarm", result.exactAlarm)
            if (notes.isNotEmpty()) put("message", notes.joinToString(" "))
        })
    }

    private fun recordJson(record: FollowUpRecord): JsonObject = buildJsonObject {
        put("id", record.id)
        put("title", record.title)
        if (record.detail.isNotBlank()) put("detail", record.detail)
        put("kind", kindWire(record.kind))
        put("state", record.state.name.lowercase())
        put("dueAt", Instant.ofEpochMilli(record.dueAtMs).toString())
        put("dueAtMs", record.dueAtMs)
        record.deadlineAtMs?.let { put("deadlineAt", Instant.ofEpochMilli(it).toString()) }
        put("attempts", record.attempts)
        put("maxAttempts", record.maxAttempts)
        record.repeatIntervalMs?.let { put("repeatMinutes", it / 60_000) }
        record.lastFiredAtMs?.let { put("lastFiredAt", Instant.ofEpochMilli(it).toString()) }
        if (record.checkInstruction.isNotBlank()) put("check", record.checkInstruction)
        record.irreversibleAction?.let { put("irreversibleAction", it) }
    }

    private fun kindWire(kind: FollowUpKind): String = when (kind) {
        FollowUpKind.AwaitingReply -> "awaiting_reply"
        FollowUpKind.Deadline -> "deadline"
        FollowUpKind.Verification -> "verification"
    }

    private fun parseTime(raw: String?): Long? =
        raw?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private const val DEFAULT_MAX_ATTEMPTS = 3
}
