package com.wangzan101.mika.task

import android.util.Log
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.core.cap.sandbox.AutoDeliver
import com.wangzan101.mika.core.cap.sandbox.ShareRules
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.diag.MikaLog
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Auto-entrega de ficheiros gerados: rede de segurança para quando o modelo cria o
// entregável em /workspace mas não chama share_file (só diz que está pronto) e nenhum
// cartão aparece. Snapshot no início da tarefa, diff antes de gravar o turno, e os
// ficheiros novos/alterados entram pelo mesmo caminho do share_file
// (ShareRules.check → AndroidSandbox.share → onShared → sharedFiles), por isso aparecem
// como cartão na conversa e na entrega MCP. Nunca falha a tarefa: tudo em runCatching.

/** Tecto de tempo da auto-entrega no fim da tarefa; o que não couber fica no workspace. */
private const val AUTO_DELIVER_TIMEOUT_MS = 120_000L

/**
 * Fotografa o workspace da conversa antes de a tarefa correr (ver [AutoDeliver.scan]).
 * Convidado de grupo não tem sandbox: sem snapshot, sem auto-entrega. Se o scan falhar,
 * o snapshot fica null e a auto-entrega desliga-se nesta tarefa — melhor não entregar
 * do que entregar ficheiros antigos como se fossem novos.
 */
internal suspend fun TaskRun.snapshotWorkspaceForAutoDeliver() {
    if (guest) return
    workspaceSnapshot = runCatching {
        withContext(Dispatchers.IO) {
            sandbox.tree.shared { AutoDeliver.scan(SandboxDirs(service).workspace(workspaceKey)) }
        }
    }.onFailure {
        if (it is CancellationException) throw it
        MikaLog.w(TaskRun.TAG, "auto-deliver snapshot failed; auto-delivery off for this task", it)
    }.getOrNull()
}

/**
 * Entrega os ficheiros gerados nesta tarefa que ainda não foram entregues. Chamado no
 * fim da tarefa (sucesso, falha ou cancelamento), antes de `remoteTasks.ended` e de
 * `recordTurn`, para entrarem em [TaskRun.sharedFiles] a tempo do cartão e do MCP.
 * Idempotente e nunca lança: uma falha aqui não muda o desfecho da tarefa.
 */
internal suspend fun TaskRun.autoDeliverGeneratedFiles() {
    if (guest || autoDeliverDone) return
    autoDeliverDone = true
    val before = workspaceSnapshot ?: return
    // NonCancellable: no caminho de cancelamento o job já está cancelado, mas o turno
    // ainda vai ser gravado e o ficheiro gerado deve ir com ele. O timeout trava cópias
    // grandes para o «parar» não ficar à espera indefinidamente.
    runCatching {
        withContext(NonCancellable) {
            withTimeoutOrNull(AUTO_DELIVER_TIMEOUT_MS) { deliverNewFiles(before) }
                ?: MikaLog.w(TaskRun.TAG, "auto-deliver timed out; remaining files stay in the workspace")
        }
    }.onFailure { MikaLog.w(TaskRun.TAG, "auto-deliver failed", it) }
}

private suspend fun TaskRun.deliverNewFiles(before: Map<String, AutoDeliver.Entry>) {
    val root = SandboxDirs(service).workspace(workspaceKey)
    val after = withContext(Dispatchers.IO) { sandbox.tree.shared { AutoDeliver.scan(root) } }
    val mediaPaths = photos.value.map { it.path } + videos.value.map { it.path } + audios.value.map { it.path }
    val delivered = sharedFiles.value.map { AutoDeliver.Delivered(it.name, it.size, it.sha256) }
    var candidates = AutoDeliver.candidates(before, after.values, mediaPaths.toSet())
    if (candidates.isEmpty()) return
    // Hash só onde o tamanho colide com um já entregue com sha conhecido: é o único
    // caso em que o conteúdo decide se é duplicado (mesmo com outro nome) ou versão nova.
    candidates = candidates.map { e ->
        val collides = delivered.any { it.sha256 != null && it.size == e.size }
        if (!collides) e else e.copy(sha256 = hashWorkspaceFile(root, e.path))
    }
    val selected = AutoDeliver.select(candidates, delivered)
    for (entry in selected) {
        val shared = runCatching {
            val (file, name) = withContext(Dispatchers.IO) {
                ShareRules.check(sandbox, workspaceKey.wire, "/workspace/${entry.path}", null)
            }
            // download=false: entra na conversa como cartão, igual ao share_file normal.
            sandbox.share(file, name, download = false)
        }
        shared.onSuccess { Log.i(TaskRun.TAG, "auto-delivered ${entry.path}") }
            .onFailure {
                if (it is CancellationException) throw it
                MikaLog.w(TaskRun.TAG, "auto-deliver failed for ${entry.path}", it)
                // Quota de partilha da tarefa esgotada: os seguintes falhariam igual.
                if (it is SandboxError && it.code == "share_limit") return
            }
    }
}

/** sha256 de um ficheiro do workspace pelo gate (sem seguir links); null se não der para ler. */
private suspend fun TaskRun.hashWorkspaceFile(root: java.io.File, rel: String): String? = runCatching {
    withContext(Dispatchers.IO) {
        sandbox.tree.shared {
            sandbox.files.openRead(root, rel).use { gated ->
                val digest = MessageDigest.getInstance("SHA-256")
                gated.input().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }
    }
}.onFailure {
    if (it is CancellationException) throw it
    MikaLog.w(TaskRun.TAG, "auto-deliver hash failed for $rel", it)
}.getOrNull()
