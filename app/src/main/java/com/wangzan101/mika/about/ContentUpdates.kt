package com.wangzan101.mika.about

import android.content.Context
import android.content.SharedPreferences
import com.wangzan101.mika.cap.sandbox.SkillsSync
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.core.prompt.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Motor de actualização remota de conteúdo (prompts + skills bundled), sem recompilar o APK.
 *
 * Modelo: o servidor publica um manifesto JSON com a listagem COMPLETA dos ficheiros de conteúdo
 * e, ao lado, os ficheiros em bruto. [check] compara hashes e diz o que mudou (não aplica nada);
 * [apply] descarrega só os mudados, verifica sha256+tamanho de cada um antes de tocar no que está
 * em uso, monta a nova geração em staging e troca-a para `filesDir/updates/content/`, guardando a
 * geração anterior em `content.prev` para [rollback]. Qualquer falha a meio deixa a geração actual
 * intacta e devolve [ContentUpdateException] com o motivo.
 *
 * Âmbito estrito: só `prompts/**` e `skills/**` (texto). Skills pessoais/importadas do utilizador
 * vivem noutro sítio (PersonalSkillFiles/imported) e nunca são tocadas aqui; no [SkillsSync] o
 * imported continua a vencer este overlay.
 *
 * Limites honestos:
 * - O manifesto tem de ser a listagem completa: ficheiros do overlay que saírem do manifesto são
 *   removidos na geração seguinte (excepto edições locais, que ficam e são reportadas).
 * - A troca de directórios são dois renames (não há rename atómico de directório não-vazio):
 *   na janela entre eles, leituras de prompts caem para o classpath e o overlay de skills vem vazio.
 * - Skills: o overlay alimenta o [SkillsSync] (scripts sincronizados para a sandbox). O corpo
 *   SKILL.md que o GuideCatalog lê do classpath NÃO é substituído por esta via.
 * - Sem assinatura criptográfica: a confiança é a do transporte (HTTPS obrigatório, excepto
 *   loopback para testes) mais o sha256 do manifesto.
 */

enum class ContentKind { PROMPT, SKILL }

data class ContentFileEntry(val path: String, val sha256: String, val size: Long, val kind: ContentKind)

data class ContentManifest(
    val version: String,
    val generatedAt: String,
    val changelogPt: String,
    val files: List<ContentFileEntry>,
)

/** Um ficheiro que difere do manifesto. [conflict]: o overlay foi editado localmente e não deve ser sobrescrito sem force. */
data class ContentChange(
    val entry: ContentFileEntry,
    val currentSha256: String?,
    val conflict: Boolean,
) {
    val isNew: Boolean get() = currentSha256 == null
}

data class ContentCheck(
    val manifest: ContentManifest,
    val changes: List<ContentChange>,
    val unchanged: Int,
    /** Paths da geração registada que já não vêm no manifesto (serão removidos ao aplicar, salvo edição local). */
    val removed: List<String>,
) {
    val changelogPt: String get() = manifest.changelogPt
    val hasChanges: Boolean get() = changes.isNotEmpty() || removed.isNotEmpty()
}

data class ContentApplied(
    val version: String,
    val appliedAtMillis: Long,
    val appliedPaths: List<String>,
    val removedPaths: List<String>,
    /** Edições locais mantidas apesar de terem saído do manifesto. */
    val keptLocalEdits: List<String>,
)

class ContentUpdateException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** SHA-256 em hex minúsculo, o formato do manifesto. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * Validação pura de paths do manifesto. Devolve o [ContentKind] implícito no prefixo ou lança
 * [ContentUpdateException]. Só `prompts/...` e `skills/<nome>/...`, segmentos simples, extensões de texto.
 */
internal object ContentPaths {
    val ALLOWED_EXTENSIONS = setOf("md", "txt", "json", "py", "sh", "js", "ts")
    private val SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    fun validate(path: String): ContentKind {
        fun bad(reason: String): Nothing = throw ContentUpdateException("path inválido no manifesto: '$path' ($reason)")
        if (path.isEmpty() || path.length > 256) bad("comprimento")
        if (path.startsWith("/") || path.contains('\\') || path.any { it.code < 0x20 }) bad("absoluto ou caracteres de controlo")
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) bad("segmento vazio, '.' ou '..'")
        if (segments.any { !SEGMENT.matches(it) }) bad("segmento com caracteres não permitidos")
        val kind = when (segments.first()) {
            "prompts" -> ContentKind.PROMPT
            "skills" -> ContentKind.SKILL
            else -> bad("só prompts/ ou skills/")
        }
        if (kind == ContentKind.PROMPT && segments.size < 2) bad("prompts/ precisa de ficheiro")
        if (kind == ContentKind.SKILL && segments.size < 3) bad("skills/ precisa de <nome>/<ficheiro>")
        val ext = segments.last().substringAfterLast('.', "")
        if (ext !in ALLOWED_EXTENSIONS) bad("extensão não permitida")
        return kind
    }
}

/** Parse + validação estrita do manifesto. Lógica pura, sem rede nem disco. */
internal object ContentManifestParser {
    const val MAX_FILE_BYTES = 512L * 1024
    const val MAX_TOTAL_BYTES = 8L * 1024 * 1024
    private const val MAX_FILES = 2000
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
    private val INTEGER = Regex("[0-9]+")

    fun parse(json: String): ContentManifest {
        fun bad(reason: String): Nothing = throw ContentUpdateException("manifesto inválido: $reason")
        val root = try {
            Json.parseToJsonElement(json)
        } catch (e: Exception) {
            bad("JSON ilegível (${e.message})")
        } as? JsonObject ?: bad("a raiz não é um objecto")
        if (root.keys != setOf("version", "generatedAt", "changelogPt", "files")) {
            bad("campos da raiz têm de ser exactamente version/generatedAt/changelogPt/files")
        }
        fun text(key: String, max: Int): String {
            val p = root[key] as? JsonPrimitive ?: bad("'$key' em falta ou não é texto")
            if (!p.isString) bad("'$key' não é texto")
            if (p.content.length > max) bad("'$key' demasiado longo")
            return p.content
        }
        val version = text("version", 64)
        if (!VERSION.matches(version)) bad("version com formato não permitido")
        val generatedAt = text("generatedAt", 64)
        if (generatedAt.isBlank()) bad("generatedAt vazio")
        val changelogPt = text("changelogPt", 20_000)
        val filesArray = root["files"] as? JsonArray ?: bad("'files' não é uma lista")
        if (filesArray.size > MAX_FILES) bad("demasiados ficheiros (${filesArray.size})")

        val seen = HashSet<String>()
        var total = 0L
        val files = filesArray.map { element ->
            val o = element as? JsonObject ?: bad("entrada de 'files' não é um objecto")
            if (o.keys != setOf("path", "sha256", "size", "kind")) {
                bad("cada ficheiro tem de ter exactamente path/sha256/size/kind")
            }
            fun field(key: String): JsonPrimitive =
                o[key] as? JsonPrimitive ?: bad("'$key' em falta ou não é primitivo")
            val pathP = field("path"); if (!pathP.isString) bad("'path' não é texto")
            val path = pathP.content
            val kind = ContentPaths.validate(path)
            if (!seen.add(path)) bad("path duplicado: $path")
            val shaP = field("sha256"); if (!shaP.isString || !SHA256.matches(shaP.content)) {
                bad("sha256 de $path não é hex minúsculo de 64 caracteres")
            }
            val sizeP = field("size")
            if (sizeP.isString || !INTEGER.matches(sizeP.content)) bad("size de $path não é um inteiro")
            val size = sizeP.content.toLongOrNull() ?: bad("size de $path ilegível")
            if (size !in 1..MAX_FILE_BYTES) bad("size de $path fora de 1..$MAX_FILE_BYTES")
            total += size
            if (total > MAX_TOTAL_BYTES) bad("total acima de $MAX_TOTAL_BYTES bytes")
            val kindP = field("kind"); if (!kindP.isString) bad("'kind' não é texto")
            val declared = when (kindP.content) {
                "prompt" -> ContentKind.PROMPT
                "skill" -> ContentKind.SKILL
                else -> bad("kind desconhecido: '${kindP.content}'")
            }
            if (declared != kind) bad("kind de $path não corresponde ao prefixo")
            ContentFileEntry(path, shaP.content, size, kind)
        }
        return ContentManifest(version, generatedAt, changelogPt, files)
    }
}

/** Comparação pura manifesto ↔ estado actual. Separada para testes sem rede/disco. */
internal object ContentDiff {
    /**
     * Conflito = existe ficheiro no overlay, difere do manifesto, e não é o que a geração registada
     * aplicou (edição local, ou overlay sem registo — não dá para provar que é nosso, trata-se como local).
     */
    fun isConflict(overlaySha256: String?, recordedSha256: String?, manifestSha256: String): Boolean =
        overlaySha256 != null && overlaySha256 != manifestSha256 && overlaySha256 != recordedSha256

    fun compute(
        manifest: ContentManifest,
        currentSha256: (ContentFileEntry) -> String?,
        overlaySha256: (String) -> String?,
        recorded: Map<String, String>,
    ): ContentCheck {
        val changes = mutableListOf<ContentChange>()
        var unchanged = 0
        for (entry in manifest.files) {
            val current = currentSha256(entry)
            if (current == entry.sha256) {
                unchanged++
            } else {
                changes += ContentChange(
                    entry = entry,
                    currentSha256 = current,
                    conflict = isConflict(overlaySha256(entry.path), recorded[entry.path], entry.sha256),
                )
            }
        }
        val inManifest = manifest.files.mapTo(HashSet()) { it.path }
        val removed = recorded.keys.filter { it !in inManifest }.sorted()
        return ContentCheck(manifest, changes, unchanged, removed)
    }
}

/** Geração aplicada registada (versão + data + hashes do manifesto, para detectar edições locais). */
internal data class RecordedGeneration(
    val version: String,
    val appliedAtMillis: Long,
    val hashes: Map<String, String>,
)

internal interface GenerationStore {
    fun current(): RecordedGeneration?
    fun previous(): RecordedGeneration?
    /** Grava as duas gerações de uma vez; false = não ficou gravado. */
    fun save(current: RecordedGeneration?, previous: RecordedGeneration?): Boolean
}

/** Registo em SharedPreferences ("content-updates"): versão/data da geração actual e da anterior. */
internal class PrefsGenerationStore(private val prefs: SharedPreferences) : GenerationStore {
    override fun current(): RecordedGeneration? = read("current")
    override fun previous(): RecordedGeneration? = read("previous")

    override fun save(current: RecordedGeneration?, previous: RecordedGeneration?): Boolean {
        val editor = prefs.edit()
        write(editor, "current", current)
        write(editor, "previous", previous)
        return editor.commit()
    }

    private fun write(editor: SharedPreferences.Editor, prefix: String, gen: RecordedGeneration?) {
        if (gen == null) {
            editor.remove("$prefix.version").remove("$prefix.appliedAt").remove("$prefix.hashes")
            return
        }
        val hashes = buildJsonObject { gen.hashes.forEach { (path, sha) -> put(path, sha) } }
        editor.putString("$prefix.version", gen.version)
            .putLong("$prefix.appliedAt", gen.appliedAtMillis)
            .putString("$prefix.hashes", hashes.toString())
    }

    private fun read(prefix: String): RecordedGeneration? {
        val version = prefs.getString("$prefix.version", null) ?: return null
        val hashesJson = prefs.getString("$prefix.hashes", null) ?: return null
        val hashes = runCatching {
            val obj = Json.parseToJsonElement(hashesJson) as JsonObject
            obj.mapValues { (_, v) -> (v as JsonPrimitive).content }
        }.getOrNull() ?: return null
        return RecordedGeneration(version, prefs.getLong("$prefix.appliedAt", 0L), hashes)
    }
}

class ContentUpdates internal constructor(
    private val filesDir: File,
    private val store: GenerationStore,
    private val client: OkHttpClient = defaultClient(),
    private val now: () -> Long = System::currentTimeMillis,
    private val bundledSkills: () -> Map<String, ByteArray> = { GuideCatalog.loadBundled().scriptFiles() },
    private val classpath: (String) -> ByteArray? = { path ->
        ContentUpdates::class.java.getResourceAsStream("/$path")?.use { it.readBytes() }
    },
) {
    private val mutex = Mutex()
    private val updatesDir: File get() = File(filesDir, "updates")
    private val contentDir: File get() = File(updatesDir, "content")
    private val prevDir: File get() = File(updatesDir, "content.prev")
    private val stagingDir: File get() = File(updatesDir, "staging")
    private val bundledSkillsCache: Map<String, ByteArray> by lazy { bundledSkills() }

    /** Versão da geração aplicada, ou null se nunca se aplicou nenhuma (só bundled). */
    fun appliedVersion(): String? = store.current()?.version

    /**
     * Descarrega o manifesto e compara com o estado actual (overlay se existir, senão bundled).
     * Não aplica nada. Lança [ContentUpdateException] se a rede ou o manifesto falharem.
     */
    suspend fun check(manifestUrl: String): ContentCheck = withContext(Dispatchers.IO) {
        val bytes = download(manifestUrl, MAX_MANIFEST_BYTES, "manifesto")
        val manifest = ContentManifestParser.parse(decodeUtf8(bytes, "manifesto"))
        val recorded = store.current()?.hashes.orEmpty()
        ContentDiff.compute(
            manifest = manifest,
            currentSha256 = { entry -> currentBytes(entry)?.let(::sha256Hex) },
            overlaySha256 = { path -> overlayBytes(path)?.let(::sha256Hex) },
            recorded = recorded,
        )
    }

    /**
     * Aplica [check]: descarrega só os ficheiros mudados de `baseRawUrl/<path>`, verifica cada um
     * (tamanho, sha256, UTF-8; .md não vazio) em staging antes de trocar a geração. Conflitos de
     * edição local abortam tudo sem [force] confirmado pelo chamador. Em qualquer falha, a geração
     * actual fica intacta.
     */
    suspend fun apply(check: ContentCheck, baseRawUrl: String, force: Boolean = false): ContentApplied =
        mutex.withLock {
            withContext(Dispatchers.IO) { applyLocked(check, baseRawUrl, force) }
        }

    private fun applyLocked(check: ContentCheck, baseRawUrl: String, force: Boolean): ContentApplied {
        val manifest = check.manifest
        // Revalidar mesmo vindo de check(): o chamador pode ter construído o objecto à mão,
        // e os paths de removed vêm do registo em prefs (File(staging, path) não pode sair do staging).
        manifest.files.forEach { entry ->
            if (ContentPaths.validate(entry.path) != entry.kind) {
                throw ContentUpdateException("kind de ${entry.path} não corresponde ao prefixo")
            }
            if (entry.size !in 1..ContentManifestParser.MAX_FILE_BYTES ||
                !Regex("[0-9a-f]{64}").matches(entry.sha256)
            ) {
                throw ContentUpdateException("entrada inválida no manifesto: ${entry.path}")
            }
        }
        check.removed.forEach { ContentPaths.validate(it) }
        requireTrustedUrl(baseRawUrl, "baseRawUrl")
        val recorded = store.current()
        val recordedHashes = recorded?.hashes.orEmpty()

        // Conflitos recalculados agora: uma edição local entre check() e apply() também conta.
        val conflicts = check.changes.filter { change ->
            ContentDiff.isConflict(
                overlayBytes(change.entry.path)?.let(::sha256Hex),
                recordedHashes[change.entry.path],
                change.entry.sha256,
            )
        }
        if (conflicts.isNotEmpty() && !force) {
            throw ContentUpdateException(
                "edições locais no overlay seriam sobrescritas: " +
                    conflicts.joinToString(", ") { it.entry.path } +
                    " — confirma force para substituir",
            )
        }

        val staging = stagingDir
        try {
            deleteTree(staging)
            if (!staging.mkdirs() && !staging.isDirectory) {
                throw ContentUpdateException("não consegui criar staging em ${staging.path}")
            }
            // Semear com a geração actual: ficheiros inalterados não são descarregados outra vez.
            if (contentDir.isDirectory) copyTree(contentDir, staging)

            // Remoções: saíram do manifesto. Edição local fica (reportada), salvo force.
            val removedPaths = mutableListOf<String>()
            val keptLocalEdits = mutableListOf<String>()
            for (path in check.removed) {
                val overlayHash = overlayBytes(path)?.let(::sha256Hex)
                val locallyEdited = overlayHash != null && overlayHash != recordedHashes[path]
                if (locallyEdited && !force) {
                    keptLocalEdits += path
                } else if (File(staging, path).delete()) {
                    removedPaths += path
                }
            }

            // Descarregar e verificar tudo em staging; content/ ainda não foi tocado.
            val base = baseRawUrl.trimEnd('/')
            for (change in check.changes) {
                val entry = change.entry
                val bytes = download("$base/${entry.path}", entry.size + 1, entry.path)
                if (bytes.size.toLong() != entry.size) {
                    throw ContentUpdateException("${entry.path}: tamanho ${bytes.size} != manifesto ${entry.size}")
                }
                val sha = sha256Hex(bytes)
                if (sha != entry.sha256) {
                    throw ContentUpdateException("${entry.path}: sha256 não confere com o manifesto")
                }
                val text = decodeUtf8(bytes, entry.path)
                if (entry.path.endsWith(".md") && text.isBlank()) {
                    throw ContentUpdateException("${entry.path}: .md vazio")
                }
                val target = File(staging, entry.path)
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { out -> out.write(bytes); out.fd.sync() }
            }

            // Troca de geração: content -> content.prev, staging -> content.
            deleteTree(prevDir)
            val hadContent = contentDir.isDirectory
            if (hadContent && !contentDir.renameTo(prevDir)) {
                throw ContentUpdateException("não consegui guardar a geração anterior (content -> content.prev)")
            }
            if (!staging.renameTo(contentDir)) {
                if (hadContent) prevDir.renameTo(contentDir) // rollback da troca
                throw ContentUpdateException("não consegui pôr a nova geração no lugar (staging -> content)")
            }

            val appliedAt = now()
            val newRecord = RecordedGeneration(
                version = manifest.version,
                appliedAtMillis = appliedAt,
                hashes = manifest.files.associate { it.path to it.sha256 },
            )
            if (!store.save(current = newRecord, previous = recorded)) {
                // Sem registo não há detecção de conflitos fiável: desfazer a troca.
                deleteTree(contentDir)
                if (hadContent) prevDir.renameTo(contentDir)
                throw ContentUpdateException("não consegui registar a geração aplicada; troca desfeita")
            }

            installOverlay(filesDir)
            return ContentApplied(
                version = manifest.version,
                appliedAtMillis = appliedAt,
                appliedPaths = check.changes.map { it.entry.path },
                removedPaths = removedPaths,
                keptLocalEdits = keptLocalEdits,
            )
        } catch (e: CancellationException) {
            runCatching { deleteTree(staging) }
            throw e
        } catch (e: ContentUpdateException) {
            runCatching { deleteTree(staging) }
            throw e
        } catch (e: Exception) {
            runCatching { deleteTree(staging) }
            throw ContentUpdateException("actualização de conteúdo falhou: ${e.message}", e)
        }
    }

    /**
     * Repõe a geração anterior. Reversível: chamar outra vez volta à geração de onde se saiu.
     * Sem geração anterior nenhuma, lança [ContentUpdateException].
     */
    suspend fun rollback(): String? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = store.current()
            val previous = store.previous()
            when {
                prevDir.isDirectory -> {
                    // Trocar content <-> content.prev via nome temporário.
                    val swap = File(updatesDir, "content.swap")
                    deleteTree(swap)
                    val hadContent = contentDir.isDirectory
                    if (hadContent && !contentDir.renameTo(swap)) {
                        throw ContentUpdateException("rollback: não consegui afastar a geração actual")
                    }
                    if (!prevDir.renameTo(contentDir)) {
                        if (hadContent) swap.renameTo(contentDir)
                        throw ContentUpdateException("rollback: não consegui repor a geração anterior")
                    }
                    if (hadContent && !swap.renameTo(prevDir)) {
                        throw ContentUpdateException("rollback feito, mas não consegui guardar a geração afastada")
                    }
                }
                contentDir.isDirectory && previous == null && current != null -> {
                    // Primeira geração aplicada: anterior é "sem overlay" (só bundled).
                    if (!contentDir.renameTo(prevDir)) {
                        throw ContentUpdateException("rollback: não consegui afastar a geração actual")
                    }
                }
                else -> throw ContentUpdateException("sem geração anterior para repor")
            }
            if (!store.save(current = previous, previous = current)) {
                throw ContentUpdateException("rollback feito no disco, mas o registo em prefs falhou")
            }
            installOverlay(filesDir)
            previous?.version
        }
    }

    // --- estado actual -------------------------------------------------------

    /** Bytes em uso para [entry]: overlay se existir, senão bundled (skills via scriptFiles, resto classpath). */
    private fun currentBytes(entry: ContentFileEntry): ByteArray? =
        overlayBytes(entry.path) ?: when (entry.kind) {
            // scriptFiles() só traz scripts do manifest.json de cada skill; SKILL.md e afins vêm do classpath.
            ContentKind.SKILL -> bundledSkillsCache[entry.path] ?: classpath(entry.path)
            ContentKind.PROMPT -> classpath(entry.path)
        }

    private fun overlayBytes(path: String): ByteArray? {
        val root = contentDir
        if (!root.isDirectory) return null
        val file = File(root, path)
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return null
        val canonicalRoot = root.canonicalFile
        if (!file.canonicalFile.path.startsWith(canonicalRoot.path + File.separator)) return null
        if (file.length() > ContentManifestParser.MAX_FILE_BYTES) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    // --- rede ----------------------------------------------------------------

    private fun download(url: String, maxBytes: Long, what: String): ByteArray {
        requireTrustedUrl(url, what)
        val request = Request.Builder().url(url).header("User-Agent", "Mika-ContentUpdates").build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ContentUpdateException("$what: HTTP ${response.code} ao descarregar")
                }
                val body = response.body ?: throw ContentUpdateException("$what: resposta sem corpo")
                val stream = body.byteStream()
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > maxBytes) {
                        throw ContentUpdateException("$what: maior do que o limite de $maxBytes bytes")
                    }
                    out.write(buffer, 0, read)
                }
                return out.toByteArray()
            }
        } catch (e: ContentUpdateException) {
            throw e
        } catch (e: IOException) {
            throw ContentUpdateException("$what: falha de rede (${e.message})", e)
        } catch (e: IllegalArgumentException) {
            throw ContentUpdateException("$what: URL inválido ($url)", e)
        }
    }

    /** HTTPS obrigatório (o manifesto manda em prompts/scripts); loopback livre para testes/dev. */
    private fun requireTrustedUrl(url: String, what: String) {
        val parsed = url.toHttpUrlOrNull()
            ?: throw ContentUpdateException("$what: URL inválido ($url)")
        val loopback = parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "::1"
        if (!parsed.isHttps && !loopback) {
            throw ContentUpdateException("$what: só HTTPS (recebido ${parsed.scheme}://${parsed.host})")
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw ContentUpdateException("$what: URL com credenciais não é aceite")
        }
    }

    private fun decodeUtf8(bytes: ByteArray, what: String): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) {
        throw ContentUpdateException("$what: não é UTF-8 válido", e)
    }

    // --- árvores de ficheiros --------------------------------------------------

    /** Apaga sem seguir links: um link é apagado como link, nunca o alvo. */
    private fun deleteTree(file: File) {
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            file.delete()
            return
        }
        file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    /** Copia só ficheiros regulares; link ou ficheiro gigante no overlay é erro honesto, não cópia silenciosa. */
    private fun copyTree(from: File, to: File) {
        var total = 0L
        fun walk(src: File, dst: File) {
            if (Files.isSymbolicLink(src.toPath())) {
                throw ContentUpdateException("overlay com link não é aceite: ${src.path}")
            }
            if (src.isDirectory) {
                dst.mkdirs()
                src.listFiles()?.forEach { child -> walk(child, File(dst, child.name)) }
            } else if (src.isFile) {
                total += src.length()
                if (total > MAX_OVERLAY_TOTAL_BYTES) {
                    throw ContentUpdateException("overlay actual demasiado grande para semear staging")
                }
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
            }
        }
        walk(from, to)
    }

    companion object {
        private const val MAX_MANIFEST_BYTES = 2L * 1024 * 1024
        private const val MAX_OVERLAY_TOTAL_BYTES = 16L * 1024 * 1024

        /** Como o [UpdateChecker]: OkHttp através do proxy das definições ([NetProxy.shared]). */
        fun defaultClient(): OkHttpClient = NetProxy.shared.client(
            OkHttpClient.Builder()
                // Redirects dentro do mesmo esquema sim; descer de https para http não.
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS),
        )

        fun create(context: Context, client: OkHttpClient = defaultClient()): ContentUpdates =
            ContentUpdates(
                filesDir = context.filesDir,
                store = PrefsGenerationStore(
                    context.getSharedPreferences("content-updates", Context.MODE_PRIVATE),
                ),
                client = client,
            )

        /**
         * Liga o overlay em uso: prompts passam a ler de `updates/content/prompts` (se existir) e o
         * [SkillsSync] soma `updates/content/skills` ao bundled. Chamar no arranque e é chamado
         * automaticamente após apply/rollback. Não sincroniza a sandbox: quem chama decide quando
         * correr SkillsSync.sync (precisa do estado da sandbox).
         */
        fun installOverlay(context: Context) = installOverlay(context.filesDir)

        internal fun installOverlay(filesDir: File) {
            val promptsDir = File(filesDir, "updates/content/prompts")
            Prompts.overlayDir = promptsDir.takeIf { it.isDirectory }
            Prompts.clearCache()
            SkillsSync.overlay = { readOverlaySkills(filesDir) }
        }

        /**
         * Ficheiros de skills do overlay com chaves `skills/<nome>/...` (as mesmas de scriptFiles()).
         * Qualquer violação (link, tamanho, extensão) devolve vazio: overlay adulterado não entra.
         */
        internal fun readOverlaySkills(filesDir: File): Map<String, ByteArray> {
            val root = File(filesDir, "updates/content/skills")
            if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return emptyMap()
            val out = sortedMapOf<String, ByteArray>()
            var total = 0L
            val stack = ArrayDeque<File>()
            stack.add(root)
            while (stack.isNotEmpty()) {
                val dir = stack.removeLast()
                val children = dir.listFiles() ?: return emptyMap()
                for (child in children) {
                    if (Files.isSymbolicLink(child.toPath())) return emptyMap()
                    if (child.isDirectory) {
                        stack.add(child)
                    } else if (child.isFile) {
                        val rel = child.relativeTo(root).path.replace(File.separatorChar, '/')
                        val ext = child.name.substringAfterLast('.', "")
                        if (ext !in ContentPaths.ALLOWED_EXTENSIONS) return emptyMap()
                        if (child.length() !in 1..ContentManifestParser.MAX_FILE_BYTES) return emptyMap()
                        total += child.length()
                        if (total > ContentManifestParser.MAX_TOTAL_BYTES) return emptyMap()
                        out["skills/$rel"] = runCatching { child.readBytes() }.getOrElse { return emptyMap() }
                    } else {
                        return emptyMap()
                    }
                }
            }
            return out
        }
    }
}
