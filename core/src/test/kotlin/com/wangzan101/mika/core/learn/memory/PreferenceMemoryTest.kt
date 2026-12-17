package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.execute
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Preferências ditas em conversa numa língua de alfabeto latino (PT/EN) têm de guardar.
 * Regressão: o detector de «detalhes não ditos» contava cada palavra latina como detalhe
 * inventado, por isso qualquer paráfrase em terceira pessoa era recusada e nada persistia.
 */
class PreferenceMemoryTest {
    private fun ToolDispatcher.run(name: String, args: JsonObject) = runBlocking { execute(memCall(name, args)).content }
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private fun savePreference(store: MemoryStore, said: String, content: String, quote: String, keywords: List<String>): JsonObject {
        val d = toolDispatcher(FakeScreen(), memory = store, utterances = UserUtterances().apply { add(said) })
        return d.run("memory_save", buildJsonObject {
            put("kind", "preference"); put("content", content); put("quote", quote)
            putJsonArray("keywords") { keywords.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
        })
    }

    @Test fun portugueseFormOfAddressSavesAndVerifies() {
        val store = memStore()
        val r = savePreference(
            store,
            said = "trata-me por Sr. Almeida, por favor",
            content = "Prefere ser tratado por Sr. Almeida",
            quote = "trata-me por Sr. Almeida",
            keywords = listOf("tratamento", "nome"),
        )
        assertEquals("true", r.s("ok"))
        assertEquals("true", r.s("verified"))
        assertEquals(listOf("Prefere ser tratado por Sr. Almeida"), store.items.value.map { it.content })
    }

    @Test fun portugueseLocationAndLanguageSave() {
        val store = memStore()
        val loc = savePreference(
            store,
            said = "eu vivo em Coimbra",
            content = "O utilizador vive em Coimbra",
            quote = "vivo em Coimbra",
            keywords = listOf("localização", "cidade"),
        )
        assertEquals("true", loc.s("ok"))
        // Acentos escritos de forma diferente dos do utilizador não são um detalhe inventado
        val lang = savePreference(
            store,
            said = "responde-me sempre em portugues",
            content = "Prefere respostas em português",
            quote = "responde-me sempre em portugues",
            keywords = listOf("idioma", "língua"),
        )
        assertEquals("true", lang.s("ok"))
        assertEquals(2, store.items.value.size)
    }

    @Test fun inventedProperNameStillRefused() {
        val store = memStore()
        val r = savePreference(
            store,
            said = "guarda a minha cidade",
            content = "O utilizador vive em Coimbra",
            quote = "guarda a minha cidade",
            keywords = listOf("cidade"),
        )
        assertEquals("content_not_from_user", r.s("error"))
        assertTrue(store.items.value.isEmpty())
    }

    @Test fun samePreferenceTwiceIsAlreadySavedNotDuplicated() {
        val store = memStore()
        val args = Triple("trata-me por Sr. Almeida", "Prefere ser tratado por Sr. Almeida", "trata-me por Sr. Almeida")
        assertEquals("true", savePreference(store, args.first, args.second, args.third, emptyList()).s("ok"))
        val again = savePreference(store, args.first, args.second, args.third, emptyList())
        assertEquals("true", again.s("ok"))
        assertEquals("true", again.s("already_saved"))
        assertEquals(1, store.items.value.size)
    }

    @Test fun profileSentenceWithAbbreviationSaves() {
        var rows = emptyList<ProfileEntry>()
        val backend = object : ProfileBackend {
            override fun read() = rows
            override fun write(entries: List<ProfileEntry>) { rows = entries }
        }
        var seq = 0
        val profile = ProfileStore(backend, { 1L }, { "p${++seq}" })
        val d = toolDispatcher(
            FakeScreen(), memory = memStore(), profile = profile,
            utterances = UserUtterances().apply { add("trata-me por Sr. Almeida") },
        )
        val r = d.run("profile_edit", buildJsonObject {
            put("op", "add"); put("text", "Prefere ser tratado por Sr. Almeida."); put("quote", "trata-me por Sr. Almeida")
        })
        assertEquals("true", r.s("ok"))
        assertEquals("true", r.s("verified"))
        assertEquals(listOf("Prefere ser tratado por Sr. Almeida."), profile.snapshot().map { it.text })
        // E entra no contexto da conversa seguinte
        assertTrue(ProfileContext.render(profile.snapshot())!!.contains("Sr. Almeida"))
    }

    @Test fun profileWriteThatDoesNotPersistIsHonestFailure() {
        val backend = object : ProfileBackend {
            override fun read() = emptyList<ProfileEntry>()
            override fun write(entries: List<ProfileEntry>) { /* escrita perdida em silêncio */ }
        }
        val profile = ProfileStore(backend, { 1L }, { "p1" })
        val change = profile.add("Prefere ser tratado por Sr. Almeida.")
        assertEquals("write_failed", (change as ProfileChange.Rejected).code)
    }

    @Test fun memoryWriteFailureIsUnavailableNotSuccess() {
        val failing = object : MemoryPersistence {
            override fun load() = emptyList<MemoryItem>()
            override fun save(items: List<MemoryItem>) { throw java.io.IOException("disk full") }
        }
        val store = MemoryStore(failing, clock = { 1L }, ids = { "id1" })
        val r = store.add(MemoryKind.preference, "Prefere respostas curtas", emptyList(),
            MemorySource("user_said", "respostas curtas", null, 1L), userAsked = true)
        assertEquals("unavailable", (r.exceptionOrNull() as MemoryRejected).code)
        assertTrue(store.items.value.isEmpty())
    }

    @Test fun profileEditAndDeleteByIdForMemoryScreen() {
        var rows = emptyList<ProfileEntry>()
        val backend = object : ProfileBackend {
            override fun read() = rows
            override fun write(entries: List<ProfileEntry>) { rows = entries }
        }
        var seq = 0
        val profile = ProfileStore(backend, { 1L }, { "p${++seq}" })
        val added = (profile.add("Vive em Coimbra.") as ProfileChange.Applied).entry!!
        assertTrue(profile.editById(added.id, "Vive no Porto.") is ProfileChange.Applied)
        assertEquals(listOf("Vive no Porto."), profile.snapshot().map { it.text })
        val current = profile.snapshot().single()
        assertTrue(profile.deleteById(current.id) is ProfileChange.Applied)
        assertTrue(profile.snapshot().isEmpty())
        profile.add("Prefere respostas em português.")
        profile.clearAll()
        assertTrue(profile.snapshot().isEmpty())
        assertTrue(rows.isEmpty())
    }
}
