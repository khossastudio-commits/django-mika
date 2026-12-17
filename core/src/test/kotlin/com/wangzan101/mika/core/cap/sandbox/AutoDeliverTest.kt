package com.wangzan101.mika.core.cap.sandbox

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AutoDeliverTest {
    private fun entry(path: String, size: Long = 100, mtime: Long = 1_000, sha: String? = null) =
        AutoDeliver.Entry(path, size, mtime, sha)

    @Test fun deliverableExtensionsAndExclusions() {
        for (p in listOf(
            "conversa.pdf", "relatorio.DOCX", "dados.xlsx", "dados.csv", "slides.pptx",
            "notas.md", "notas.txt", "backup.zip", "foto.png", "clip.mp4", "voz.mp3",
            "app.apk", "dados.json", "relatorio.html", "out/images/foto.jpg",
        )) assertTrue(p, AutoDeliver.isDeliverable(p))

        for (p in listOf(
            "script.py", "Main.kt", "sem-extensao", "arquivo.tar.gz",
            "inbox/anexo.pdf", ".mika/out-1.txt", ".hidden.pdf", "pasta/.oculto.pdf",
            ".git/config.txt", "node_modules/pacote/readme.md", "__pycache__/x.txt",
            "venv/lib/notas.txt", "relatorio.pdf.tmp", "download.part", "package.json",
            "a/b/c/d/e/f/g.pdf", // deeper than MAX_DEPTH
        )) assertFalse(p, AutoDeliver.isDeliverable(p))
    }

    @Test fun candidatesAreNewOrChangedOnly() {
        val before = mapOf(
            "antigo.pdf" to entry("antigo.pdf", size = 100, mtime = 1_000),
            "mudou.pdf" to entry("mudou.pdf", size = 100, mtime = 1_000),
            "reescrito.pdf" to entry("reescrito.pdf", size = 100, mtime = 1_000),
        )
        val after = listOf(
            entry("antigo.pdf", size = 100, mtime = 1_000),          // untouched
            entry("mudou.pdf", size = 250, mtime = 1_000),           // size changed
            entry("reescrito.pdf", size = 100, mtime = 2_000),       // mtime changed
            entry("conversa.pdf", size = 500, mtime = 2_000),        // new: the real case
            entry("vazio.pdf", size = 0, mtime = 2_000),             // empty: failed generation
            entry("enorme.pdf", size = ShareRules.MAX_BYTES + 1, mtime = 2_000),
            entry("codigo.py", size = 10, mtime = 2_000),            // not a deliverable
        )
        assertEquals(
            listOf("conversa.pdf", "mudou.pdf", "reescrito.pdf"),
            AutoDeliver.candidates(before, after).map { it.path }.sorted(),
        )
    }

    @Test fun generatedMediaIsNotDeliveredTwice() {
        val after = listOf(
            entry("out/images/foto.png", mtime = 2_000),
            entry("out/video/clip.mp4", mtime = 2_000),
            entry("out/audio/voz.mp3", mtime = 2_000),
            entry("relatorio.pdf", mtime = 2_000),
        )
        val media = setOf(
            "/workspace/out/images/foto.png",
            "/workspace/out/video/clip.mp4",
            "/workspace/out/audio/voz.mp3",
        )
        assertEquals(listOf("relatorio.pdf"), AutoDeliver.candidates(emptyMap(), after, media).map { it.path })
    }

    @Test fun alreadySharedIsDedupedByNameSizeAndHash() {
        val delivered = listOf(
            AutoDeliver.Delivered("relatorio.pdf", size = 100, sha256 = "aaa"),
            AutoDeliver.Delivered("tabela.xlsx", size = 200, sha256 = null),
        )
        val candidates = listOf(
            entry("relatorio.pdf", size = 100, sha = "aaa"),   // same content: duplicate
            entry("conversa.pdf", size = 100, sha = "aaa"),    // shared under another name: duplicate
            entry("out/relatorio.pdf", size = 100, sha = "bbb"), // new version: deliver
            entry("TABELA.XLSX", size = 200),                  // name+size, no hash: duplicate
            entry("outra-tabela.xlsx", size = 200),            // different name: deliver
            entry("tabela.xlsx", size = 300),                  // same name, new size: deliver
        )
        // "tabela.xlsx" (300) and "outra-tabela.xlsx" (200) differ in name+size, both stay;
        // the two relatorio.pdf entries collapse by name+size to the new version only
        // because the identical one was already dropped as delivered.
        assertEquals(
            listOf("out/relatorio.pdf", "outra-tabela.xlsx", "tabela.xlsx"),
            AutoDeliver.select(candidates, delivered).map { it.path }.sorted(),
        )
    }

    @Test fun copiesInDifferentFoldersCollapseToShallowest() {
        val candidates = listOf(
            entry("out/relatorio.pdf", size = 100, mtime = 3_000),
            entry("relatorio.pdf", size = 100, mtime = 2_000),
        )
        assertEquals(listOf("relatorio.pdf"), AutoDeliver.select(candidates, emptyList()).map { it.path })
    }

    @Test fun capKeepsShallowThenNewestAndReturnsOldestFirst() {
        val candidates = (1..12).map { entry("out/frame-$it.png", size = it.toLong(), mtime = it * 1_000L) } +
            entry("relatorio.pdf", size = 999, mtime = 500)
        val selected = AutoDeliver.select(candidates, emptyList())
        assertEquals(AutoDeliver.MAX_FILES, selected.size)
        assertTrue(selected.any { it.path == "relatorio.pdf" })
        // Newest frames survive the cap, oldest ones are dropped.
        assertTrue(selected.any { it.path == "out/frame-12.png" })
        assertFalse(selected.any { it.path == "out/frame-1.png" })
        assertEquals(selected.map { it.modifiedMs }.sorted(), selected.map { it.modifiedMs })
    }

    @Test fun scanSnapshotsDeliverablesAndSkipsTheRest() {
        val root = Files.createTempDirectory("auto-deliver").toFile()
        try {
            fun write(rel: String, text: String = "x") {
                File(root, rel).apply { parentFile.mkdirs() }.writeText(text)
            }
            write("conversa.pdf", "pdf")
            write("out/relatorio.md", "# hi")
            write("script.py")
            write("inbox/anexo.pdf")
            write(".mika/out-1.txt")
            write("node_modules/pacote/readme.md")
            // A symlink out of the workspace is never listed.
            val outside = Files.createTempFile("outside", ".pdf").toFile()
            try {
                Files.createSymbolicLink(File(root, "link.pdf").toPath(), outside.toPath())
                Files.createSymbolicLink(File(root, "linkdir").toPath(), outside.parentFile.toPath())
            } catch (_: Exception) {
                // Filesystem without symlink support: the rest still applies.
            }
            val snap = AutoDeliver.scan(root)
            assertEquals(setOf("conversa.pdf", "out/relatorio.md"), snap.keys)
            assertEquals(3L, snap.getValue("conversa.pdf").size)
            assertTrue(snap.getValue("conversa.pdf").modifiedMs > 0)
            outside.delete()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun scanOfMissingWorkspaceIsEmpty() {
        assertTrue(AutoDeliver.scan(File("/nonexistent-auto-deliver-dir")).isEmpty())
    }

    @Test fun endToEndDiffFindsTheForgottenPdf() {
        val root = Files.createTempDirectory("auto-deliver-e2e").toFile()
        try {
            File(root, "antigo.pdf").writeText("old")
            val before = AutoDeliver.scan(root)
            // The model creates the deliverable and only says it is ready.
            File(root, "conversa.pdf").writeText("the conversation")
            val after = AutoDeliver.scan(root)
            val selected = AutoDeliver.select(AutoDeliver.candidates(before, after.values), emptyList())
            assertEquals(listOf("conversa.pdf"), selected.map { it.path })
        } finally {
            root.deleteRecursively()
        }
    }
}
