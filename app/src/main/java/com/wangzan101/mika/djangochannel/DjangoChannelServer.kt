package com.wangzan101.mika.djangochannel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.diag.MikaLog
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Servidor HTTP leve do canal django↔Mika (v72), ServerSocket puro, sem
 * dependências novas. Escuta na porta [PORT] em todas as interfaces (tailnet e
 * LAN), mas SÓ responde a pedidos com `Authorization: Bearer <token>` válido;
 * sem token: 401 seco, sem detalhes. Comparação em tempo constante.
 *
 * Endpoints JSON:
 *  - GET  /ping      -> {ok, app, versionCode, aparelho, android}
 *  - GET  /estado    -> bateria, ecrã ligado, app visível, hora
 *  - POST /mensagem  {texto, de} -> notificação + registo; {ok, id}
 *  - POST /tarefa    {texto}     -> registo como pedido PENDENTE + notificação;
 *    {ok, id, estado:"pendente"}. Nunca executa nada sozinho: acções sensíveis
 *    (enviar a terceiros, pagar, apagar, ligar) exigem confirmação do Sr.
 *    Denzel no telemóvel — o pedido fica à espera dele no ecrã Canal django.
 *  - GET  /respostas?desde=<id>  -> registos com id maior que <id>
 *
 * Vive numa thread daemon com restart simples (se o socket morrer, tenta de
 * novo com espera crescente). No Android 8/EMUI o processo pode ser morto em
 * segundo plano; abrir o Mika religa o canal. Sem foreground service novo para
 * não somar notificações permanentes nem peso ao arranque Legacy.
 */
object DjangoChannelServer {
    const val PORT = 8769
    private const val TAG = "DjangoChannel"
    private const val NOTIF_CHANNEL = "django-channel"
    private const val MAX_BODY = 64 * 1024

    @Volatile var listening: Boolean = false
        private set
    @Volatile private var started = false

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        Thread({ serveLoop(app) }, "django-channel").apply { isDaemon = true }.start()
    }

    private fun serveLoop(context: Context) {
        var backoffMs = 2_000L
        while (true) {
            try {
                ServerSocket(PORT).use { server ->
                    listening = true
                    backoffMs = 2_000L
                    MikaLog.w(TAG, "listening on port $PORT")
                    while (true) {
                        val socket = server.accept()
                        Thread({ runCatching { handle(context, socket) }
                            .onFailure { MikaLog.w(TAG, "request failed", it) } },
                            "django-channel-req").apply { isDaemon = true }.start()
                    }
                }
            } catch (t: Throwable) {
                listening = false
                MikaLog.w(TAG, "server socket died, restarting in ${backoffMs}ms", t)
                runCatching { Thread.sleep(backoffMs) }
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun handle(context: Context, socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return respond(s, 400, errorJson("bad request"))
            val method = parts[0]
            val path = parts[1]
            var auth: String? = null
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                if (name == "authorization") auth = value
                if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
            }
            if (!authorized(context, auth)) return respond(s, 401, errorJson("unauthorized"))
            val body = if (contentLength > 0) {
                val buf = CharArray(contentLength.coerceAtMost(MAX_BODY))
                var read = 0
                while (read < buf.size) {
                    val n = reader.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read)
            } else ""
            val route = path.substringBefore('?')
            when {
                method == "GET" && route == "/ping" -> respond(s, 200, pingJson(context))
                method == "GET" && route == "/estado" -> respond(s, 200, estadoJson(context))
                method == "GET" && route == "/respostas" -> {
                    val desde = path.substringAfter("desde=", "0").substringBefore('&').toLongOrNull() ?: 0L
                    val array = JSONArray()
                    DjangoChannelStore.since(context, desde).forEach { array.put(it.toJson()) }
                    respond(s, 200, JSONObject().put("ok", true).put("registos", array))
                }
                method == "POST" && route == "/mensagem" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                        ?: return respond(s, 400, errorJson("json invalido"))
                    val texto = o.optString("texto").trim()
                    if (texto.isEmpty()) return respond(s, 400, errorJson("texto vazio"))
                    val de = o.optString("de", "django").ifBlank { "django" }
                    val record = DjangoChannelStore.add(context, "mensagem", texto, de, "recebida")
                    notify(context, "Mensagem de $de", texto, record.id)
                    respond(s, 200, JSONObject().put("ok", true).put("id", record.id))
                }
                method == "POST" && route == "/tarefa" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                        ?: return respond(s, 400, errorJson("json invalido"))
                    val texto = o.optString("texto").trim()
                    if (texto.isEmpty()) return respond(s, 400, errorJson("texto vazio"))
                    // Pedido do django fica PENDENTE para o Sr. Denzel confirmar no
                    // telemóvel. Nada é executado aqui, sensível ou não.
                    val record = DjangoChannelStore.add(context, "tarefa", texto, "django", "pendente")
                    notify(context, "Pedido do django (pendente)", texto, record.id)
                    respond(s, 200, JSONObject().put("ok", true).put("id", record.id).put("estado", "pendente"))
                }
                else -> respond(s, 404, errorJson("not found"))
            }
        }
    }

    private fun authorized(context: Context, auth: String?): Boolean {
        val presented = auth?.removePrefix("Bearer ")?.trim() ?: return false
        val expected = DjangoChannelStore.token(context)
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
    }

    private fun pingJson(context: Context): JSONObject {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION") (info?.versionCode ?: 0).toLong()
        }
        return JSONObject()
            .put("ok", true)
            .put("app", "Django Mika")
            .put("versionCode", versionCode)
            .put("aparelho", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    }

    private fun estadoJson(context: Context): JSONObject {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val charging = (battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1) ==
            BatteryManager.BATTERY_STATUS_CHARGING
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = runCatching { power?.isInteractive ?: false }.getOrDefault(false)
        val appVisible = runCatching {
            (context.applicationContext as? MikaApp)?.foreground?.visible?.value ?: false
        }.getOrDefault(false)
        return JSONObject()
            .put("ok", true)
            .put("bateria", percent)
            .put("a_carregar", charging)
            .put("ecra_ligado", screenOn)
            .put("app_visivel", appVisible)
            .put("hora_ms", System.currentTimeMillis())
    }

    private fun notify(context: Context, title: String, text: String, id: Long) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL, "Canal django", NotificationManager.IMPORTANCE_DEFAULT),
                )
            }
            val notification = NotificationCompat.Builder(context, NOTIF_CHANNEL)
                .setSmallIcon(R.drawable.mika_launcher_foreground)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            manager.notify((10_000 + (id % 10_000)).toInt(), notification)
        }.onFailure { MikaLog.w(TAG, "notify failed", it) }
    }

    private fun errorJson(message: String): JSONObject =
        JSONObject().put("ok", false).put("erro", message)

    private fun respond(socket: Socket, code: Int, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(body)
            flush()
        }
    }
}
