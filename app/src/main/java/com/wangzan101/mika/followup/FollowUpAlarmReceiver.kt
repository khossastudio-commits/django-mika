package com.wangzan101.mika.followup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wangzan101.mika.diag.MikaLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Alarme dos follow-ups. Registado no manifesto como não exportado, tal como o
 * TriggerAlarmReceiver; o trabalho corre em IO com goAsync para o sistema manter
 * o processo vivo enquanto dispara e rearma.
 */
class FollowUpAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != FollowUps.ACTION) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                FollowUps.fireDue(context.applicationContext)
            } catch (e: Throwable) {
                MikaLog.e("MikaFollowUp", "follow-up alarm dispatch failed", e)
            } finally {
                pending.finish()
            }
        }
    }
}
