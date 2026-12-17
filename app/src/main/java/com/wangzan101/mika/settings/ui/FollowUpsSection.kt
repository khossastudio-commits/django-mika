package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.followup.FollowUp
import com.wangzan101.mika.followup.FollowUpKind
import com.wangzan101.mika.followup.FollowUpState
import com.wangzan101.mika.followup.FollowUps
import com.wangzan101.mika.followup.QuietHours
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Separador Follow-ups: lista dos abertos (assunto, tipo, hora, prazo,
 * tentativas), cancelar com confirmação, marcar resolvido e horas de
 * descanso editáveis. Criar follow-ups é trabalho do agente na conversa;
 * aqui o dono vê e manda.
 */
@Composable
internal fun FollowUpsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf(0) }
    val followUps = remember(refresh) { FollowUps.list(context) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var cancelling by remember { mutableStateOf<FollowUp?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    HubError(error)
    if (followUps.isEmpty()) {
        StateCard(
            icon = MikaIcons.Clock,
            title = stringResource(R.string.remote_hub_followups_empty),
            subtitle = stringResource(R.string.remote_hub_followups_empty_sub),
        )
    } else {
        GroupCard {
            followUps.forEachIndexed { index, followUp ->
                ListRow(
                    MikaIcons.Clock,
                    followUp.title,
                    listOfNotNull(
                        followUpKindLabel(followUp.kind),
                        stringResource(R.string.remote_hub_due, hubFormatDateTime(followUp.dueAtMs)),
                        followUp.deadlineAtMs?.let {
                            stringResource(R.string.remote_hub_deadline, hubFormatDateTime(it))
                        },
                    ).joinToString("\n"),
                    first = index == 0,
                    detail = stringResource(
                        R.string.remote_hub_attempts, followUp.attempts, followUp.maxAttempts,
                    ),
                    onClick = { selectedId = if (selectedId == followUp.id) null else followUp.id },
                ) {
                    StatusPill(
                        stringResource(
                            if (followUp.state == FollowUpState.Reported)
                                R.string.remote_hub_state_reported
                            else R.string.remote_hub_state_pending,
                        ),
                        if (followUp.state == FollowUpState.Reported) PillTone.Warn else PillTone.Neutral,
                    )
                    RowChevron()
                }
            }
        }
    }

    followUps.firstOrNull { it.id == selectedId }?.let { followUp ->
        if (followUp.detail.isNotBlank()) HubNote(followUp.detail)
        followUp.lastReport?.takeIf { it.isNotBlank() }?.let { HubNote(it) }
        HubCard {
            HubActionRow(stringResource(R.string.remote_hub_complete_followup), first = true) {
                scope.launch {
                    withContext(Dispatchers.IO) { FollowUps.complete(context, followUp.id) }
                    selectedId = null
                    refresh++
                }
            }
            HubActionRow(stringResource(R.string.remote_hub_cancel_followup)) {
                cancelling = followUp
            }
        }
    }

    QuietHoursForm(onError = { error = it })

    cancelling?.let { followUp ->
        HubConfirmDialog(
            title = stringResource(R.string.remote_hub_cancel_followup),
            body = stringResource(R.string.remote_hub_cancel_followup_body),
            confirmLabel = stringResource(R.string.remote_hub_cancel_followup),
            onDismiss = { cancelling = null },
            onConfirm = {
                cancelling = null
                scope.launch {
                    withContext(Dispatchers.IO) { FollowUps.cancel(context, followUp.id) }
                    selectedId = null
                    refresh++
                }
            },
        )
    }
}

@Composable
private fun followUpKindLabel(kind: FollowUpKind): String = stringResource(
    when (kind) {
        FollowUpKind.AwaitingReply -> R.string.remote_hub_kind_reply
        FollowUpKind.Deadline -> R.string.remote_hub_kind_deadline
        FollowUpKind.Verification -> R.string.remote_hub_kind_verification
    },
)

@Composable
private fun QuietHoursForm(onError: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { FollowUps.quietHours(context) }
    var enabled by remember { mutableStateOf(initial.enabled) }
    var start by remember { mutableStateOf(minuteToText(initial.startMinuteOfDay)) }
    var end by remember { mutableStateOf(minuteToText(initial.endMinuteOfDay)) }
    var saved by remember { mutableStateOf(false) }

    HubSectionLabel(stringResource(R.string.remote_hub_quiet_hours))
    GroupCard {
        Column {
            ListRow(null, stringResource(R.string.remote_hub_quiet_enabled), first = true) {
                MikaSwitch(enabled, { enabled = it; saved = false })
            }
            HubField(stringResource(R.string.remote_hub_quiet_start), start,
                { start = it.take(5); saved = false }, placeholder = "22:00")
            HubField(stringResource(R.string.remote_hub_quiet_end), end,
                { end = it.take(5); saved = false }, placeholder = "07:00")
            HubNote(stringResource(R.string.remote_hub_quiet_note))
            if (saved) HubOk("OK")
            HubPrimaryButton(stringResource(R.string.remote_hub_save)) {
                val startMinute = textToMinute(start)
                val endMinute = textToMinute(end)
                if (startMinute == null || endMinute == null) {
                    onError("Horas inválidas: use HH:MM (ex.: 22:00).")
                } else {
                    onError(null)
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            FollowUps.setQuietHours(
                                context,
                                QuietHours(
                                    enabled = enabled,
                                    startMinuteOfDay = startMinute,
                                    endMinuteOfDay = endMinute,
                                ),
                            )
                        }
                        saved = true
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun minuteToText(minuteOfDay: Int): String =
    "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)

private fun textToMinute(text: String): Int? {
    val parts = text.trim().split(":")
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}
