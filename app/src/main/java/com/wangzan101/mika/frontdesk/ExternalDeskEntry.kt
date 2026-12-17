package com.wangzan101.mika.frontdesk

import android.net.Uri
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.SharedFile
import com.wangzan101.mika.chat.AndroidBranchWorkspace
import com.wangzan101.mika.chat.BranchWorkspace
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.RetryAttachmentStatus
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.chat.ui.ChatReduce
import com.wangzan101.mika.core.agent.DeskTurn
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.cap.sandbox.ShareRules
import com.wangzan101.mika.core.frontdesk.DeskEvent
import com.wangzan101.mika.core.frontdesk.DeskFeed
import com.wangzan101.mika.core.frontdesk.DeskReport
import com.wangzan101.mika.core.frontdesk.DeskSurface
import com.wangzan101.mika.core.frontdesk.DeskTaskView
import com.wangzan101.mika.core.frontdesk.DeskTranscript
import com.wangzan101.mika.core.remote.ClientHolds
import com.wangzan101.mika.core.remote.ExternalDesk
import com.wangzan101.mika.core.remote.RemoteUploads
import com.wangzan101.mika.core.remote.Upload
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * 别的 AI 经 MCP 交来的话([ExternalDesk])在手机上的那一头:话交给对话的前台一轮([DeskTurns],和聊天页同一条、同一个回话队列),
 * 回给对方的是那段对话写成的文字([DeskTranscript])和游标([DeskFeed])。
 *
 * 对话怎么接:对方带了对话编号就接那段;没带时接着这个 AI 最近说过话的那段,不论隔了多久;对方说开新的才开新的。
 * 接着的那段在手机上被删了,开一段新的,并说一句之前那段已被删除。
 *
 * 通知:对方在 [read] 里跟着一段对话时,这里替它接住前台的汇报(写进对话,不发通知,它会自己告诉用户);
 * 要用户在手机上动手的照常交给兜底发通知。它没在跟时什么也不接,汇报照常写进对话、发通知。
 */
class ExternalDeskEntry(
    private val app: MikaApp,
    /** 电脑交来的文件先传到这里(和任务接口同一份分块上传);手机不收文件时为 null。 */
    override val uploads: RemoteUploads?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : ExternalDesk {
    private val conversations: ConversationStore get() = app.conversations
    private val latest = LatestConversations(File(app.filesDir, "external-desk/latest.json"))

    /** 每个 AI 的一次调用攥多久:按它实际在多久时放弃学的,记在文件里。 */
    private val holds = ClientHolds(File(app.filesDir, "external-desk/holds.json"))

    override fun holdMs(caller: ExternalDesk.Caller): Long = holds.holdMs(caller.key)

    override fun gaveUp(caller: ExternalDesk.Caller, afterMs: Long) {
        holds.gaveUp(caller.key, afterMs)
    }

    override suspend fun send(
        caller: ExternalDesk.Caller, text: String, conversation: String?, new: Boolean, attachments: List<String>, waitMs: Long,
    ): ExternalDesk.Reply {
        if (text.isBlank() && attachments.isEmpty()) throw ExternalDesk.Refused(tr(R.string.external_nothing_to_send))
        val (id, note) = withContext(Dispatchers.IO) { pick(caller, conversation, new) }
        val before = withContext(Dispatchers.IO) { snapshot(id) }
        val line = app.deskTurns.line(id)
        val brain = if (attachments.isEmpty()) {
            textDeskBrain(app, id, conversations.runMainChoice(id), via = caller.label)
                ?: throw ExternalDesk.Refused(tr(R.string.external_no_model))
        } else null
        latest.remember(caller.key, id)
        line.remember(text)
        line.name(text.ifBlank { attachments.joinToString() })
        val runId = DeskTurn.RUN_PREFIX + UUID.randomUUID()
        val startedAt = System.currentTimeMillis()
        val job = if (brain != null) {
            scope.launch { line.queue.withLock { line.reply(brain, text, runId, startedAt, object : DeskTurnSink {}, via = caller.label) } }
        } else {
            // 带附件的一句和 Mika 里一样不经前台模型,直接派成一件新任务;文件先放进这段对话,再复制进那件任务
            val files = withContext(Dispatchers.IO) { importUploads(id, attachments) }
            val goal = ChatReduce.withAttachments(text, files)
            scope.launch {
                val (tasks, failure) = line.dispatchFiles(line.remember(text), text.ifBlank { files.first().first.substringAfterLast('/') }) { child ->
                    copyInto(id, child, files)?.let { ChatReduce.withAttachments(text, it) }
                }
                line.queue.withLock {
                    line.persist(Turn(goal, "", DeskTurn.STATUS, note = failure, runId = runId, atMs = startedAt, deskTasks = tasks, via = caller.label))
                }
            }
        }
        val done = withTimeoutOrNull(waitMs) { job.join() } != null
        val after = withContext(Dispatchers.IO) { snapshot(id) }
        val delta = DeskFeed.since(after.rows, after.views, before.cursor)
        return ExternalDesk.Reply(id, delta.text, delta.cursor.encode(), replying = !done, note = note)
    }

    override suspend fun read(caller: ExternalDesk.Caller, conversation: String, cursor: String?, waitMs: Long): ExternalDesk.Reply {
        if (!withContext(Dispatchers.IO) { conversations.exists(conversation) }) throw ExternalDesk.Refused(tr(R.string.external_conversation_gone))
        val since = DeskFeed.Cursor.decode(cursor)
        val desk = withContext(Dispatchers.IO) { app.desks.desk(conversation) }
        val deadline = System.currentTimeMillis() + waitMs
        // 跟着的这段时间替对方接住汇报:写进对话,不发通知;别的入口(聊天页、通话)接着时不抢
        val surface = Follower(conversation)
        var handle: AutoCloseable? = null
        try {
            while (true) {
                if (handle == null && desk.attached.value == null) handle = desk.attach(surface)
                val now = withContext(Dispatchers.IO) { snapshot(conversation) }
                val delta = DeskFeed.since(now.rows, now.views, since)
                val left = deadline - System.currentTimeMillis()
                if (delta.urgent || left <= 0) return ExternalDesk.Reply(conversation, delta.text, delta.cursor.encode())
                // 等对话存进新的一轮,或在办的事有变化;普通的进展攒着,到点或有要紧的再一起给
                withTimeoutOrNull(left) {
                    merge(conversations.changes.filter { it == conversation }.map { }, desk.active.filter { it != now.views }.map { }).first()
                }
            }
        } finally {
            handle?.close()
        }
    }

    override fun list(caller: ExternalDesk.Caller): List<ExternalDesk.Line> =
        conversations.listPage(0, LIST_SIZE).map { s ->
            val turns = runCatching { conversations.turns(s.id) }.getOrDefault(emptyList())
            ExternalDesk.Line(
                s.id, s.title, turns.firstOrNull()?.via, s.updatedAt,
                app.desks.existing(s.id)?.active?.value?.let(DeskTranscript::active),
            )
        }

    override fun file(conversation: String, id: String, offset: Long): ExternalDesk.FileChunk {
        val item = items(conversation).firstOrNull { it.item.id == id } ?: throw ExternalDesk.Refused(tr(R.string.external_file_gone))
        return item.read(offset)
    }

    /** 对方要接哪段对话;第二个是要原样转给用户的一句(之前那段已被删除)。 */
    private fun pick(caller: ExternalDesk.Caller, asked: String?, new: Boolean): Pair<String, String?> {
        if (asked != null) {
            if (conversations.exists(asked) && conversations.deskParent(asked) == null) return asked to null
            return fresh(caller) to tr(R.string.external_conversation_replaced)
        }
        if (new) return fresh(caller) to null
        val last = latest.of(caller.key) ?: return fresh(caller) to null
        if (conversations.exists(last)) return last to null
        return fresh(caller) to tr(R.string.external_conversation_replaced)
    }

    private fun fresh(caller: ExternalDesk.Caller): String = conversations.newConversation().also { latest.remember(caller.key, it) }

    private class Snapshot(val rows: List<DeskTranscript.Row>, val views: List<DeskTaskView>) {
        val cursor get() = DeskFeed.cursor(rows, views)
    }

    private fun snapshot(conversation: String): Snapshot {
        val rows = items(conversation).groupBy { it.turn }.let { byTurn ->
            records(conversation).mapIndexed { i, (turn, _) -> DeskTranscript.Row(turn, byTurn[i].orEmpty().map { it.item }) }
        }
        val views = app.desks.existing(conversation)?.active?.value.orEmpty()
        return Snapshot(rows, views)
    }

    private fun records(conversation: String): List<Pair<Turn, List<SharedFile>>> =
        runCatching { conversations.records(conversation) }.getOrDefault(emptyList())

    /** 对话里每一轮带的东西:用户上传的、交给用户的文件、生成的图、视频、音频(见 [deskItemRefs])。 */
    private fun items(conversation: String): List<Located> =
        deskItemRefs(conversation, records(conversation)).map { Located(it) }

    /** 对话里的一样东西,和怎么读到它:交给用户的文件按地址读,其余(上传、生成的图和音视频)按工作区路径读(这段对话的或它派出的任务的)。 */
    private inner class Located(private val ref: DeskItemRef) {
        val turn: Int get() = ref.turn
        val item: DeskTranscript.Item get() = ref.item
        private val uri: String? get() = ref.uri
        private val path: String? get() = ref.path
        private val workspaces: List<String> get() = ref.workspaces
        fun read(offset: Long): ExternalDesk.FileChunk {
            val mime = mimeOf(item.name)
            val whole = mime.startsWith("image/")
            uri?.let { u ->
                val size = item.size ?: 0
                val bytes = app.contentResolver.openInputStream(Uri.parse(u))?.use { input ->
                    if (whole) input.readBytes() else chunk(input, offset)
                } ?: throw ExternalDesk.Refused(tr(R.string.external_file_gone))
                val from = if (whole) 0 else offset
                val next = (from + bytes.size).takeIf { !whole && it < size }
                return ExternalDesk.FileChunk(item.name, mime, size, null, from, bytes, next)
            }
            val dirs = SandboxDirs(app)
            val rel = path!!.removePrefix("/workspace/")
            workspaces.forEach { ws ->
                val read = runCatching {
                    dirs.gate.openRead(dirs.workspace(WorkspaceResolver.resolveFor(app, ws)), rel).use { f ->
                        val from = if (whole) 0 else offset
                        val len = if (whole) f.size else minOf(CHUNK.toLong(), (f.size - from).coerceAtLeast(0))
                        val bytes = f.read(from, len.toInt())
                        ExternalDesk.FileChunk(item.name, mime, f.size, null, from, bytes, (from + bytes.size).takeIf { !whole && it < f.size })
                    }
                }.getOrNull()
                if (read != null) return read
            }
            throw ExternalDesk.Refused(tr(R.string.external_file_gone))
        }
    }

    /** 上传完的文件放进这段对话的 /workspace/inbox/,返回 (沙箱路径, 字节数)。 */
    private fun importUploads(conversation: String, ids: List<String>): List<Pair<String, Long>> {
        val dirs = SandboxDirs(app)
        val root = dirs.workspace(WorkspaceResolver.resolveFor(app, conversation))
        return uploadsOrRefuse().consume(ids) { list: List<Upload> ->
            kotlinx.coroutines.runBlocking {
                dirs.tree.shared {
                    list.map { u ->
                        val (name, out) = dirs.gate.createNumbered(root, INBOX, ShareRules.fitName(u.name.takeIf(ShareRules::plainName) ?: "file"))
                        out.use { g -> u.path.inputStream().use { "/workspace/$INBOX/$name" to it.copyTo(g.output()) } }
                    }
                }
            }
        }
    }

    private fun uploadsOrRefuse(): RemoteUploads = uploads ?: throw ExternalDesk.Refused(tr(R.string.external_no_files))

    /** 和聊天页一样:这段对话 inbox 里的这几个文件复制进新任务 [child];有一个没复制成就整件不派(null)。 */
    private suspend fun copyInto(parent: String, child: String, files: List<Pair<String, Long>>): List<Pair<String, Long>>? {
        val maxBytes = maxOf(BranchWorkspace.DEFAULT_MAX_BYTES, files.sumOf { it.second })
        val copied = AndroidBranchWorkspace(app).copyInboxForRetry(parent, child, files.map { it.first }, maxBytes)
        if (copied.size != files.size || copied.any { it.status != RetryAttachmentStatus.COPIED || it.sizeBytes == null }) return null
        return copied.map { it.path to it.sizeBytes!! }
    }

    /**
     * 对方在 [read] 里跟着时接上前台的入口:收尾的汇报照兜底的样子写进对话(不发通知,对方会告诉用户);
     * 要用户在手机上动手的交回兜底,照常发通知;开始、排队、进度、问问题不另写,对方从在办的事里看得到。
     */
    private inner class Follower(private val conversation: String) : DeskSurface {
        private val rows = DeskNotifier(conversations) { }

        override suspend fun deliver(report: DeskReport): Boolean {
            if (report.event is DeskEvent.NeedsAction) return false
            runCatching { rows.record(conversation, report) }.onFailure { MikaLog.w(TAG, "could not write a report row", it) }
            return true
        }
    }

    private companion object {
        const val TAG = "MikaExternalDesk"
        const val INBOX = "inbox"
        const val CHUNK = 128 * 1024
        const val LIST_SIZE = 20

        /** 从 [offset] 起读一段(最多 [CHUNK] 字节)。 */
        fun chunk(input: java.io.InputStream, offset: Long): ByteArray {
            var skip = offset
            while (skip > 0) {
                val n = input.skip(skip)
                if (n <= 0) { if (input.read() < 0) return ByteArray(0); skip-- } else skip -= n
            }
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < CHUNK) {
                val n = input.read(buf, 0, minOf(buf.size, CHUNK - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        /** MIME 先按扩展名认([com.wangzan101.mika.ui.viewer.FileMimes]),认不出再问系统,最后通配二进制。 */
        fun mimeOf(name: String): String =
            com.wangzan101.mika.ui.viewer.FileMimes.of(name)
                ?: runCatching {
                    android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                }.getOrNull()
                ?: "application/octet-stream"
    }
}

/** 对话里一样东西的引用:在哪一轮、给对方看的样子([item]),和怎么读到它(地址或工作区路径)。 */
internal data class DeskItemRef(
    val turn: Int,
    val item: DeskTranscript.Item,
    val uri: String? = null,
    val path: String? = null,
    val workspaces: List<String> = emptyList(),
)

/**
 * 对话里每一轮带的东西,按轮次和出现先后:用户上传的附件(消息末尾的附件行,见
 * [com.wangzan101.mika.core.agent.AttachmentLines];在对话的 inbox 里,派出的任务里也复制了一份,所以两个工作区都试)、
 * 交给用户的文件、生成的图、视频、音频。编号由它在哪、叫什么定(同一个东西每次编号一样);
 * 同一轮里编号重复的只留第一份。纯逻辑,单元测试直接能测。
 */
internal fun deskItemRefs(conversation: String, records: List<Pair<Turn, List<SharedFile>>>): List<DeskItemRef> =
    records.flatMapIndexed { i, (turn, files) ->
        val workspaces = listOf(conversation) + turn.deskTasks
        fun located(prefix: String, kind: String, path: String) = DeskItemRef(
            i,
            DeskTranscript.Item(deskItemId(prefix, path + workspaces.joinToString()), path.substringAfterLast('/'), null, kind),
            path = path, workspaces = workspaces,
        )
        val uploads = com.wangzan101.mika.core.agent.AttachmentLines.parse(turn.userText).files
            .map { it.first }.distinct()
            .map { path -> located("u", com.wangzan101.mika.ui.viewer.FileMimes.kind(path.substringAfterLast('/')), path) }
        val shared = files.map { f ->
            DeskItemRef(
                i,
                DeskTranscript.Item(deskItemId("f", f.uri), f.name, f.size, com.wangzan101.mika.ui.viewer.FileMimes.kind(f.name)),
                uri = f.uri,
            )
        }
        (uploads + shared +
            turn.photos.map { located("i", "image", it.path) } +
            turn.videos.map { located("v", "video", it.path) } +
            turn.audios.map { located("a", "audio", it.path) })
            .distinctBy { it.item.id }
    }

internal fun deskItemId(prefix: String, key: String): String =
    prefix + MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

/** 每个 AI 最近说过话的那段对话(按 [ExternalDesk.Caller.key]),存在一个小文件里,重启后照样接着。 */
private class LatestConversations(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private var map: MutableMap<String, String>? = null

    @Synchronized fun of(key: String): String? = load()[key]

    @Synchronized fun remember(key: String, conversation: String) {
        val m = load()
        if (m[key] == conversation) return
        m[key] = conversation
        try {
            file.parentFile?.mkdirs()
            com.wangzan101.mika.core.workspace.AtomicFiles.write(file, json.encodeToString(MapSerializer(String.serializer(), String.serializer()), m), durable = false)
        } catch (_: java.io.IOException) {
            // 记不下也照样接着这次的对话,只是重启后不知道接哪段
        }
    }

    private fun load(): MutableMap<String, String> = map ?: runCatching {
        json.decodeFromString<Map<String, String>>(file.readText()).toMutableMap()
    }.getOrDefault(mutableMapOf()).also { map = it }
}
