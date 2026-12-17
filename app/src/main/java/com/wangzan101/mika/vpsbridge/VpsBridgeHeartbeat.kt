package com.wangzan101.mika.vpsbridge

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Presença periódica na ponte.
 *
 * O projecto não tem WorkManager; o mecanismo existente é AlarmManager
 * (ver task/TriggerRuntime.kt). [schedule] agenda um alarme inexacto de
 * repetição — API 26+ sem permissões especiais (alarmes exactos é que
 * exigiriam SCHEDULE_EXACT_ALARM no Android 12+; presença não precisa).
 *
 * LIGAÇÃO PENDENTE (1 linha no AndroidManifest.xml, junto dos outros
 * receivers — não foi mexido aqui para não colidir com trabalho paralelo):
 *
 *     <receiver android:name=".vpsbridge.VpsBridgeHeartbeatReceiver"
 *               android:exported="false" />
 *
 * e chamar VpsBridgeHeartbeat.schedule(context) ao guardar a configuração /
 * no arranque, e cancel(context) ao desligar a ponte.
 *
 * Enquanto o processo está vivo, [runLoop] também mantém presença e
 * processa pendentes com confirmação.
 */
object VpsBridgeHeartbeat {
    const val INTERVAL_MS = 15 * 60 * 1000L

    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        alarms.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + INTERVAL_MS,
            INTERVAL_MS,
            pendingIntent(context),
        )
    }

    fun cancel(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        alarms.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, VpsBridgeHeartbeatReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private const val REQUEST_CODE = 0x5650 // "VP"

    /**
     * Ciclo enquanto o processo vive: heartbeat a cada [intervalMs] e
     * processamento de pendentes (com a confirmação dada). Falhas de rede
     * são ignoradas até ao próximo ciclo — presença é best-effort.
     */
    fun runLoop(
        scope: CoroutineScope,
        config: VpsBridgeConfig,
        confirmer: TaskConfirmer = VpsBridgeTasks.denyAllConfirmer,
        executor: TaskExecutor = VpsBridgeTasks.defaultExecutor,
        intervalMs: Long = 60_000L,
    ) {
        scope.launch {
            while (isActive) {
                runCatching {
                    VpsBridgeClient.fromConfig(config)?.let { client ->
                        client.heartbeat()
                        VpsBridgeTasks.processPending(client, confirmer, executor)
                    }
                }
                delay(intervalMs)
            }
        }
    }
}

/** Acorda pelo AlarmManager: um heartbeat e sai. Sem UI, sem execução de tarefas. */
class VpsBridgeHeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                VpsBridgeClient.fromConfig(VpsBridgeConfig(context))?.heartbeat()
            } catch (_: Throwable) {
                // Sem rede/configuração: o próximo alarme tenta outra vez.
            } finally {
                pending.finish()
            }
        }
    }
}
