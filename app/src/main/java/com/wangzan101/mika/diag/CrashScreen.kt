package com.wangzan101.mika.diag

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import com.wangzan101.mika.BuildConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Diagnóstico de crash de arranque (2026-12-17, Honor Android 8: ecrã branco e fecha em ~1 s,
 * mesmo depois do crashfix). Instalado em `MikaApp.attachBaseContext`, o ponto mais cedo do
 * nosso código: os ContentProviders da biblioteca correm depois do attachBaseContext e antes
 * do Application.onCreate, por isso este handler também apanha crashes de provider — coisa que
 * o [CrashGuard] (instalado já dentro do onCreate) nunca via.
 *
 * Ao apanhar uma excepção não tratada: grava o stack trace completo em
 * `getExternalFilesDir(null)/crash-ultimo.txt` (acessível por gestor de ficheiros/USB sem root)
 * e em `filesDir/crash/ultimo.txt`, abre [CrashActivity] com o erro no ecrã em vez de fechar
 * em branco, e só depois mata o processo. Não substitui o [CrashGuard]: quando este já está
 * instalado, ele regista primeiro e chama este handler a seguir (é o "previous" dele).
 */
// Nome do processo actual sem API 28+ (Application.getProcessName): lê /proc/self/cmdline.
object ProcessName {
    fun current(): String = runCatching {
        java.io.File("/proc/self/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray()
            .toString(Charsets.UTF_8).trim()
    }.getOrDefault("")

    /** True no processo isolado do ecrã de erro (manifesto android:process=":crash"). */
    fun isCrashProcess(): Boolean = current().endsWith(":crash")
}

object StartupCrash {
    private val installed = AtomicBoolean(false)
    private val showing = AtomicBoolean(false)

    fun install(app: Application) {
        // v70: no processo :crash não relançar o ecrã de erro (loop); só sair.
        if (ProcessName.isCrashProcess()) {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> kill() }
            return
        }
        if (!installed.compareAndSet(false, true)) return
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (!showing.compareAndSet(false, true)) {
                // Segundo crash já com o ecrã de erro aberto: não relançar, só sair.
                kill()
                return@setDefaultUncaughtExceptionHandler
            }
            val text = report(thread, error)
            runCatching { write(app, text) }
            runCatching {
                app.startActivity(
                    Intent(app, CrashActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        .putExtra(CrashActivity.EXTRA_TRACE, text.take(CrashActivity.MAX_TRACE_CHARS)),
                )
            }
            // v70: a CrashActivity corre no processo :crash, por isso este processo pode
            // morrer já sem fechar o ecrã de erro. A espera curta só garante a entrega do Intent.
            runCatching { Thread.sleep(350) }
            kill()
        }
    }

    private fun kill() {
        android.os.Process.killProcess(android.os.Process.myPid())
        kotlin.system.exitProcess(10)
    }

    internal fun report(thread: Thread, error: Throwable): String = buildString {
        appendLine("Django Mika ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) — crash")
        appendLine("quando: ${java.time.Instant.now()}")
        appendLine("aparelho: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("thread: ${thread.name}")
        appendLine()
        append(error.stackTraceToString())
    }

    internal fun write(app: Application, text: String) {
        runCatching { app.getExternalFilesDir(null)?.let { File(it, "crash-ultimo.txt").writeText(text) } }
        runCatching { File(app.filesDir, "crash").apply { mkdirs() }.let { File(it, "ultimo.txt").writeText(text) } }
    }
}

/**
 * Erros de corrotinas de fundo (arranque, cápsula, sandbox) deixam de matar o processo:
 * ficam registados no log e em `crash-ultimo-fundo.txt`, e o app continua. Antes, um
 * `Error` (OOM a descompactar a sandbox, NoClassDefFoundError) numa corrotina com
 * SupervisorJob ia ao handler global e fechava o app ~1 s depois de abrir, sem UI.
 */
object BackgroundErrors {
    fun handler(app: Application, tag: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, error ->
            if (error is kotlinx.coroutines.CancellationException) return@CoroutineExceptionHandler
            runCatching { MikaLog.e(tag, "background coroutine failed (app kept alive)", error) }
            runCatching {
                val text = StartupCrash.report(Thread.currentThread(), error)
                app.getExternalFilesDir(null)?.let { File(it, "crash-ultimo-fundo.txt").writeText(text) }
            }
        }
}

/** Ecrã simples, sem Compose, que mostra o stack trace do crash em vez de fechar em branco. */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent?.getStringExtra(EXTRA_TRACE)
            ?: runCatching { File(getExternalFilesDir(null), "crash-ultimo.txt").readText() }.getOrNull()
            ?: "(sem stack trace)"
        val text = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(32, 32, 32, 32)
            this.text = "O Django Mika fechou com um erro.\n" +
                "Tire uma captura deste ecrã e envie-a, ou envie o ficheiro " +
                "Android/data/${packageName}/files/crash-ultimo.txt\n\n" + trace
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }

    companion object {
        const val EXTRA_TRACE = "crash_trace"
        const val MAX_TRACE_CHARS = 12_000
    }
}
