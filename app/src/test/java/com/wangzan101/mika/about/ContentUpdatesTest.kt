package com.wangzan101.mika.about

import com.wangzan101.mika.cap.sandbox.SkillsSync
import com.wangzan101.mika.core.prompt.Prompts
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ContentUpdatesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val served = mutableMapOf<String, ByteArray>()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val bytes = served[request.path] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setBody(bytes.toString(Charsets.UTF_8))
            }
        }
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
        // apply/rollback ligam o overlay global; não deixar estado para outros testes.
        Prompts.overlayDir = null
        Prompts.clearCache()
        SkillsSync.overlay = { emptyMap() }
    }

    // --- helpers -------------------------------------------------------------

    private fun entry(path: String, content: String): ContentFileEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        return ContentFileEntry(path, sha256Hex(bytes), bytes.size.toLong(), ContentPaths.validate(path))
    }

    private fun manifestJson(version: String, vararg files: Pair<String, String>): String {
        val entries = files.joinToString(",") { (path, content) ->
            val e = entry(path, content)
            val kind = if (e.kind == ContentKind.PROMPT) "prompt" else "skill"
            """{"path":"$path","sha256":"${e.sha256}","size":${e.size},"kind":"$kind"}"""
        }
        return """{"version":"$version","generatedAt":"2026-12-17T12:00:00Z","changelogPt":"novidades","files":[$entries]}"""
    }

    private class FakeStore : GenerationStore {
        var cur: RecordedGeneration? = null
        var prev: RecordedGeneration? = null
        override fun current() = cur
        override fun previous() = prev
        override fun save(current: RecordedGeneration?, previous: RecordedGeneration?): Boolean {
            cur = current; prev = previous; return true
        }
    }

    private fun updates(
        store: FakeStore = FakeStore(),
        classpath: Map<String, String> = emptyMap(),
        bundledSkills: Map<String, String> = emptyMap(),
    ) = ContentUpdates(
        filesDir = tmp.root,
        store = store,
        client = OkHttpClient(),
        now = { 1_234_567L },
        bundledSkills = { bundledSkills.mapValues { it.value.toByteArray(Charsets.UTF_8) } },
        classpath = { path -> classpath[path]?.toByteArray(Charsets.UTF_8) },
    )

    private fun serve(version: String, vararg files: Pair<String, String>) {
        served["/manifest.json"] = manifestJson(version, *files).toByteArray(Charsets.UTF_8)
        for ((path, content) in files) served["/raw/$path"] = content.toByteArray(Charsets.UTF_8)
    }

    private fun manifestUrl() = server.url("/manifest.json").toString()
    private fun rawUrl() = server.url("/raw").toString()
    private fun contentFile(path: String) = File(tmp.root, "updates/content/$path")

    private fun rejects(block: () -> Unit) {
        try {
            block()
            fail("devia ter lançado ContentUpdateException")
        } catch (expected: ContentUpdateException) {
            // esperado
        }
    }

    // --- lógica pura: hash, paths, manifesto ---------------------------------

    @Test
    fun sha256HexMatchesKnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun validPaths() {
        assertEquals(ContentKind.PROMPT, ContentPaths.validate("prompts/tools/x.md"))
        assertEquals(ContentKind.PROMPT, ContentPaths.validate("prompts/README.md"))
        assertEquals(ContentKind.SKILL, ContentPaths.validate("skills/documents/SKILL.md"))
        assertEquals(ContentKind.SKILL, ContentPaths.validate("skills/documents/scripts/extract_pdf.py"))
        assertEquals(ContentKind.SKILL, ContentPaths.validate("skills/miniapp-authoring/examples/ledger.json"))
    }

    @Test
    fun invalidPaths() {
        for (path in listOf(
            "../prompts/tools/x.md",
            "prompts/../skills/x/y.md",
            "/prompts/tools/x.md",
            "prompts\\tools\\x.md",
            "prompts//x.md",
            "prompts/./x.md",
            "knowledge/apps/x/APP.md",
            "prompts/tools/x.exe",
            "prompts/tools/x.MD",
            "skills/x.md",
            "prompts",
            "prompts/tools/x.md/extra",
            "prompts/tools/x y.md",
            "",
        )) rejects { ContentPaths.validate(path) }
    }

    @Test
    fun parsesValidManifest() {
        val m = ContentManifestParser.parse(
            manifestJson("2026.12.17-1", "prompts/tools/x.md" to "ola", "skills/documents/SKILL.md" to "skill"),
        )
        assertEquals("2026.12.17-1", m.version)
        assertEquals("novidades", m.changelogPt)
        assertEquals(2, m.files.size)
        assertEquals(ContentKind.SKILL, m.files[1].kind)
    }

    @Test
    fun rejectsInvalidManifests() {
        val good = entry("prompts/tools/x.md", "ola")
        fun fileJson(
            path: String = good.path, sha: String = good.sha256, size: String = good.size.toString(),
            kind: String = "prompt", extra: String = "",
        ) = """{"path":"$path","sha256":"$sha","size":$size,"kind":"$kind"$extra}"""
        fun wrap(files: String, version: String = "v1", extraRoot: String = "") =
            """{"version":"$version","generatedAt":"2026-12-17T12:00:00Z","changelogPt":"x","files":[$files]$extraRoot}"""

        rejects { ContentManifestParser.parse("não é json") }
        rejects { ContentManifestParser.parse("""{"version":"v1"}""") }
        rejects { ContentManifestParser.parse(wrap(fileJson(), extraRoot = ""","surpresa":1""")) }
        rejects { ContentManifestParser.parse(wrap(fileJson(extra = ""","surpresa":1"""))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(), version = "v 1")) }
        rejects { ContentManifestParser.parse(wrap(fileJson(path = "prompts/../x.md"))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(path = "skills/documents/SKILL.md"))) } // kind não corresponde
        rejects { ContentManifestParser.parse(wrap(fileJson(kind = "outro"))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(sha = good.sha256.uppercase()))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(sha = "abc"))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(size = "0"))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(size = (512 * 1024 + 1).toString()))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(size = "\"3\""))) }
        rejects { ContentManifestParser.parse(wrap(fileJson(size = "3.5"))) }
        rejects { ContentManifestParser.parse(wrap(fileJson() + "," + fileJson())) } // duplicado
        // Total acima de 8 MB mesmo com cada ficheiro dentro do limite.
        val many = (1..17).joinToString(",") { i ->
            fileJson(path = "prompts/tools/f$i.md", size = (512 * 1024).toString())
        }
        rejects { ContentManifestParser.parse(wrap(many)) }
    }

    // --- lógica pura: diff e conflitos ----------------------------------------

    @Test
    fun conflictMatrix() {
        // Sem overlay: nunca conflito. Overlay igual ao manifesto: nada a sobrescrever.
        assertFalse(ContentDiff.isConflict(null, "a", "b"))
        assertFalse(ContentDiff.isConflict("b", "a", "b"))
        // Overlay igual ao registado: é o que aplicámos, pode actualizar.
        assertFalse(ContentDiff.isConflict("a", "a", "b"))
        // Overlay diferente do registado e do manifesto: edição local.
        assertTrue(ContentDiff.isConflict("local", "a", "b"))
        // Overlay sem registo: não dá para provar que é nosso.
        assertTrue(ContentDiff.isConflict("local", null, "b"))
    }

    @Test
    fun diffClassifiesChanges() {
        val manifest = ContentManifestParser.parse(
            manifestJson(
                "v2",
                "prompts/tools/igual.md" to "igual",
                "prompts/tools/mudou.md" to "novo",
                "prompts/tools/novo.md" to "estreia",
                "prompts/tools/editado.md" to "remoto",
            ),
        )
        val current = mapOf(
            "prompts/tools/igual.md" to sha256Hex("igual".toByteArray()),
            "prompts/tools/mudou.md" to sha256Hex("velho".toByteArray()),
            "prompts/tools/editado.md" to sha256Hex("local".toByteArray()),
        )
        val overlay = mapOf("prompts/tools/editado.md" to sha256Hex("local".toByteArray()))
        val recorded = mapOf(
            "prompts/tools/editado.md" to sha256Hex("aplicado".toByteArray()),
            "prompts/tools/saiu.md" to sha256Hex("saiu".toByteArray()),
        )
        val check = ContentDiff.compute(
            manifest,
            currentSha256 = { current[it.path] },
            overlaySha256 = { overlay[it] },
            recorded = recorded,
        )
        assertEquals(1, check.unchanged)
        assertEquals(listOf("prompts/tools/saiu.md"), check.removed)
        val byPath = check.changes.associateBy { it.entry.path }
        assertEquals(setOf("prompts/tools/mudou.md", "prompts/tools/novo.md", "prompts/tools/editado.md"), byPath.keys)
        assertTrue(byPath.getValue("prompts/tools/novo.md").isNew)
        assertFalse(byPath.getValue("prompts/tools/mudou.md").conflict)
        assertTrue(byPath.getValue("prompts/tools/editado.md").conflict)
    }

    // --- integração: check/apply/rollback -------------------------------------

    @Test
    fun checkAndApplyInstallsOverlay() = runTest {
        serve(
            "v1",
            "prompts/tools/x.md" to "prompt novo",
            "skills/documents/scripts/extract_pdf.py" to "print('novo')",
        )
        val u = updates(
            classpath = mapOf("prompts/tools/x.md" to "prompt velho"),
            bundledSkills = mapOf("skills/documents/scripts/extract_pdf.py" to "print('velho')"),
        )
        val check = u.check(manifestUrl())
        assertEquals(2, check.changes.size)
        assertEquals("novidades", check.changelogPt)
        assertFalse("check não aplica nada", contentFile("prompts/tools/x.md").exists())

        val applied = u.apply(check, rawUrl())
        assertEquals("v1", applied.version)
        assertEquals(1_234_567L, applied.appliedAtMillis)
        assertEquals("prompt novo", contentFile("prompts/tools/x.md").readText())
        assertEquals("print('novo')", contentFile("skills/documents/scripts/extract_pdf.py").readText())
        assertEquals("v1", u.appliedVersion())
        // Overlay ligado: prompts lêem do overlay e SkillsSync soma as skills.
        assertEquals(File(tmp.root, "updates/content/prompts"), Prompts.overlayDir)
        assertEquals(
            "print('novo')",
            SkillsSync.overlay().getValue("skills/documents/scripts/extract_pdf.py").toString(Charsets.UTF_8),
        )
        // Segunda verificação: nada mudou.
        assertFalse(u.check(manifestUrl()).hasChanges)
    }

    @Test
    fun hashMismatchAbortsAndLeavesCurrentIntact() = runTest {
        serve("v1", "prompts/tools/x.md" to "prompt novo")
        val u = updates(classpath = mapOf("prompts/tools/x.md" to "prompt velho"))
        val check = u.check(manifestUrl())
        // Servidor entrega bytes errados com o mesmo tamanho.
        served["/raw/prompts/tools/x.md"] = "prompt XXXX".toByteArray(Charsets.UTF_8)
        try {
            u.apply(check, rawUrl())
            fail("devia ter lançado ContentUpdateException")
        } catch (expected: ContentUpdateException) {
            assertTrue(expected.message!!.contains("sha256"))
        }
        assertFalse(contentFile("prompts/tools/x.md").exists())
        assertFalse(File(tmp.root, "updates/staging").exists())
        assertNull(u.appliedVersion())
    }

    @Test
    fun localEditConflictsUntilForce() = runTest {
        val u = updates(classpath = mapOf("prompts/tools/x.md" to "bundled"))
        serve("v1", "prompts/tools/x.md" to "versao um")
        u.apply(u.check(manifestUrl()), rawUrl())
        contentFile("prompts/tools/x.md").writeText("edição local")

        serve("v2", "prompts/tools/x.md" to "versao dois")
        val check = u.check(manifestUrl())
        assertEquals(1, check.changes.size)
        assertTrue(check.changes.single().conflict)
        try {
            u.apply(check, rawUrl())
            fail("devia ter lançado ContentUpdateException")
        } catch (expected: ContentUpdateException) {
            assertTrue(expected.message!!.contains("force"))
        }
        assertEquals("edição local", contentFile("prompts/tools/x.md").readText())
        assertEquals("v1", u.appliedVersion())

        u.apply(check, rawUrl(), force = true)
        assertEquals("versao dois", contentFile("prompts/tools/x.md").readText())
        assertEquals("v2", u.appliedVersion())
    }

    @Test
    fun rollbackRestoresPreviousGenerationAndIsReversible() = runTest {
        val u = updates(classpath = mapOf("prompts/tools/x.md" to "bundled"))
        serve("v1", "prompts/tools/x.md" to "versao um")
        u.apply(u.check(manifestUrl()), rawUrl())
        serve("v2", "prompts/tools/x.md" to "versao dois")
        u.apply(u.check(manifestUrl()), rawUrl())

        assertEquals("v1", u.rollback())
        assertEquals("versao um", contentFile("prompts/tools/x.md").readText())
        assertEquals("v1", u.appliedVersion())

        assertEquals("v2", u.rollback())
        assertEquals("versao dois", contentFile("prompts/tools/x.md").readText())
    }

    @Test
    fun rollbackOfFirstGenerationRemovesOverlay() = runTest {
        val u = updates(classpath = mapOf("prompts/tools/x.md" to "bundled"))
        serve("v1", "prompts/tools/x.md" to "versao um")
        u.apply(u.check(manifestUrl()), rawUrl())

        assertNull(u.rollback())
        assertFalse(contentFile("prompts/tools/x.md").exists())
        assertNull(u.appliedVersion())
        assertNull(Prompts.overlayDir)
    }

    @Test
    fun removedFilesArePrunedButLocalEditsKept() = runTest {
        val u = updates()
        serve(
            "v1",
            "prompts/tools/a.md" to "a um",
            "prompts/tools/b.md" to "b um",
            "prompts/tools/c.md" to "c um",
        )
        u.apply(u.check(manifestUrl()), rawUrl())
        contentFile("prompts/tools/b.md").writeText("b editado localmente")

        serve("v2", "prompts/tools/a.md" to "a dois")
        val check = u.check(manifestUrl())
        assertEquals(listOf("prompts/tools/b.md", "prompts/tools/c.md"), check.removed)
        val applied = u.apply(check, rawUrl())
        assertEquals("a dois", contentFile("prompts/tools/a.md").readText())
        assertEquals("b editado localmente", contentFile("prompts/tools/b.md").readText())
        assertFalse(contentFile("prompts/tools/c.md").exists())
        assertEquals(listOf("prompts/tools/b.md"), applied.keptLocalEdits)
        assertEquals(listOf("prompts/tools/c.md"), applied.removedPaths)
    }

    @Test
    fun plainHttpOutsideLoopbackIsRejected() = runTest {
        val u = updates()
        try {
            u.check("http://example.com/manifest.json")
            fail("devia ter lançado ContentUpdateException")
        } catch (expected: ContentUpdateException) {
            assertTrue(expected.message!!.contains("HTTPS"))
        }
    }
}
