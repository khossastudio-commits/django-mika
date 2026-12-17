package com.wangzan101.mika.core.cap.sandbox

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Auto-delivery safety net: a model sometimes creates the deliverable in /workspace
 * (e.g. `conversa.pdf`) and only *says* it is ready, without calling share_file, so no
 * file card ever appears. The task layer snapshots the workspace before the run and,
 * before the turn is recorded, diffs it: new/changed deliverable-looking files that were
 * not already handed over are shared through the exact same path as share_file.
 *
 * This object is the pure part (what counts, what changed, what is a duplicate) plus a
 * bounded, symlink-safe scan. It never decides on its own to share: the caller re-checks
 * every selected path with [ShareRules.check] and shares via the sandbox port, so all
 * containment/size/quota rules of share_file still apply.
 */
object AutoDeliver {
    /** At most this many files are auto-delivered per task; the rest stay in the workspace. */
    const val MAX_FILES = 9

    /** Workspace-relative path segments; deeper files are treated as build/intermediate output. */
    const val MAX_DEPTH = 6

    /** Scan budget (files + directories visited). Beyond it the snapshot is truncated. */
    const val MAX_SCAN_ENTRIES = 4_000

    /** One workspace file at snapshot time. [path] is workspace-relative, `/`-separated. */
    data class Entry(val path: String, val size: Long, val modifiedMs: Long, val sha256: String? = null) {
        val name: String get() = path.substringAfterLast('/')
        val depth: Int get() = path.count { it == '/' } + 1
    }

    /** A file already handed over in this task (share_file, `mika share`, saved media). */
    data class Delivered(val name: String, val size: Long, val sha256: String? = null)

    private val EXTENSIONS = setOf(
        // documents / data
        "pdf", "doc", "docx", "odt", "rtf", "epub",
        "xls", "xlsx", "csv", "tsv", "ods",
        "ppt", "pptx", "odp",
        "txt", "md", "json", "html", "htm",
        // archives / packages
        "zip", "apk",
        // images
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "avif", "heic",
        // video
        "mp4", "mov", "mkv", "webm", "avi", "m4v", "3gp",
        // audio
        "mp3", "wav", "ogg", "m4a", "aac", "flac", "opus",
    )

    /** Non-hidden directories that only ever hold intermediates/caches, at any depth. */
    private val EXCLUDED_DIRS = setOf("node_modules", "__pycache__", "venv", "site-packages")

    /** Config files that change as a side effect of tooling; never a deliverable by themselves. */
    private val EXCLUDED_NAMES = setOf(
        "package.json", "package-lock.json", "tsconfig.json", "composer.json", "composer.lock",
        ".ds_store", "thumbs.db",
    )

    private val TEMP_SUFFIXES = listOf(".tmp", ".part", ".partial", ".crdownload", ".download", ".swp", ".swo", "~")

    /**
     * Whether [path] (workspace-relative) looks like a file made for the user: a deliverable
     * extension, not hidden, not under `inbox/` (user attachments), a cache/dependency
     * directory, or a temporary name. Size is judged in [candidates], not here, so the
     * snapshot also tracks a file that later shrinks into the shareable range.
     */
    fun isDeliverable(path: String): Boolean {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > MAX_DEPTH) return false
        if (segments.first() == "inbox") return false
        if (segments.any { it.startsWith(".") || it in EXCLUDED_DIRS }) return false
        val name = segments.last()
        val lower = name.lowercase()
        if (lower in EXCLUDED_NAMES) return false
        if (TEMP_SUFFIXES.any { lower.endsWith(it) }) return false
        val ext = lower.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext in EXTENSIONS
    }

    /**
     * Files in [after] that are new or changed versus [before] (size or mtime), look like
     * deliverables, fit the share size limit, and are not already recorded as generated
     * media. [mediaPaths] are sandbox paths (`/workspace/out/images/…`) of this task's
     * generated photos/videos/audios, which have their own cards in the turn.
     * Zero-byte files are skipped: an empty deliverable is a failed generation, not a result.
     */
    fun candidates(
        before: Map<String, Entry>,
        after: Collection<Entry>,
        mediaPaths: Set<String> = emptySet(),
        maxBytes: Long = ShareRules.MAX_BYTES,
    ): List<Entry> {
        val media = mediaPaths.mapTo(HashSet()) { it.removePrefix("/workspace/").trimStart('/') }
        return after.filter { e ->
            e.size in 1..maxBytes && isDeliverable(e.path) && e.path !in media &&
                before[e.path].let { it == null || it.size != e.size || it.modifiedMs != e.modifiedMs }
        }
    }

    /**
     * Drops duplicates of [delivered] and of each other, then caps at [limit].
     * A candidate duplicates a delivered file when both hashes are known and equal (even
     * if share_file delivered it under a different name), or the name matches
     * (case-insensitive), the hash is unknown on one side, and the sizes match.
     * Same name+size but a different known hash is a new version: delivered.
     * Among candidates, copies of the same name+size in different folders collapse to one.
     * When over the cap, shallower paths win first (a root deliverable over nested
     * intermediates), then the most recently modified; the result is returned oldest-first
     * so cards appear in creation order.
     */
    fun select(candidates: List<Entry>, delivered: Collection<Delivered>, limit: Int = MAX_FILES): List<Entry> {
        if (limit <= 0) return emptyList()
        val fresh = candidates.filter { e ->
            delivered.none { d ->
                if (d.sha256 != null && e.sha256 != null) d.sha256.equals(e.sha256, ignoreCase = true)
                else d.name.equals(e.name, ignoreCase = true) && d.size == e.size
            }
        }
        val deduped = fresh
            .sortedWith(compareBy<Entry>({ it.depth }, { -it.modifiedMs }, { it.path }))
            .distinctBy { it.name.lowercase() to it.size }
        return deduped.take(limit)
            .sortedWith(compareBy<Entry>({ it.modifiedMs }, { it.path }))
    }

    /**
     * Bounded snapshot of the deliverable-looking files under [root]: workspace-relative
     * path → (size, mtime). Never follows symlinks (a linked file or directory is skipped,
     * so nothing outside the workspace is even listed), skips excluded directories without
     * descending, and stops after [MAX_SCAN_ENTRIES] visited entries. A missing root (the
     * workspace was never created) snapshots as empty. Throws only on unexpected IO errors
     * reading the root itself; per-entry failures are skipped.
     */
    fun scan(root: File): Map<String, Entry> {
        val rootPath = root.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return emptyMap()
        val out = LinkedHashMap<String, Entry>()
        var visited = 0
        Files.walkFileTree(rootPath, emptySet(), MAX_DEPTH, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == rootPath) return FileVisitResult.CONTINUE
                if (++visited > MAX_SCAN_ENTRIES) return FileVisitResult.TERMINATE
                val rel = rel(dir)
                // Hidden/cache/attachment trees are not descended into at all.
                val name = dir.fileName?.toString().orEmpty()
                return if (attrs.isSymbolicLink || name.startsWith(".") || name in EXCLUDED_DIRS ||
                    rel == "inbox"
                ) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++visited > MAX_SCAN_ENTRIES) return FileVisitResult.TERMINATE
                if (!attrs.isRegularFile || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                val rel = rel(file)
                if (isDeliverable(rel)) {
                    out[rel] = Entry(rel, attrs.size(), attrs.lastModifiedTime().toMillis())
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                if (file == rootPath) throw exc else FileVisitResult.CONTINUE

            private fun rel(p: Path): String =
                rootPath.relativize(p).joinToString("/") { it.toString() }
        })
        return out
    }
}
