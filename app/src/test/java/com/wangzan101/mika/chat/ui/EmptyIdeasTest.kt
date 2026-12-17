package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Testes da selecção pura das sugestões dinâmicas (sem Android, sem rede). */
class EmptyIdeasTest {
    private fun sug(
        id: String,
        category: SuggestionCategory,
        weight: Double = 10.0,
        parts: Set<DayPart> = emptySet(),
        onlyParts: Set<DayPart> = emptySet(),
        requirement: SuggestionRequirement = SuggestionRequirement.None,
        feature: String? = null,
    ) = Suggestion(id, category, id, id, MikaIcons.Spark, weight, parts, onlyParts, requirement, feature)

    /** Pool variado: duas por categoria, para a rotação ter por onde andar. */
    private fun pool(): List<Suggestion> = SuggestionCategory.entries.flatMap { cat ->
        listOf(sug("${cat.name}-a", cat), sug("${cat.name}-b", cat))
    }

    private val morning = SuggestionSignals(hour = 9, accessibilityOn = true, googleConnected = true)

    /** Determinística: mesmos sinais/semente/últimas → mesmo trio. */
    @Test fun deterministicForSameSeed() {
        val a = selectSuggestions(pool(), morning, seed = 42L)
        val b = selectSuggestions(pool(), morning, seed = 42L)
        assertEquals(a.map { it.id }, b.map { it.id })
        assertEquals(3, a.size)
    }

    /** Roda entre aberturas: sementes seguintes não dão sempre o mesmo trio. */
    @Test fun rotatesAcrossOpenings() {
        val trios = (1..12).map { rotation ->
            selectSuggestions(pool(), morning, suggestionSeed(epochDay = 20_000L, DayPart.Morning, rotation))
                .map { it.id }.toSet()
        }
        assertTrue("trio não rodou: $trios", trios.distinct().size >= 4)
    }

    /** Nunca o mesmo trio seguido: as últimas mostradas ficam de fora. */
    @Test fun neverRepeatsLastShown() {
        var last = emptySet<String>()
        repeat(30) { rotation ->
            val picked = selectSuggestions(pool(), morning, suggestionSeed(20_000L, DayPart.Morning, rotation), last)
            assertEquals(3, picked.size)
            assertTrue("repetiu ${picked.map { it.id }} depois de $last", picked.none { it.id in last })
            last = picked.map { it.id }.toSet()
        }
    }

    /** Três categorias distintas sempre que o pool o permite. */
    @Test fun distinctCategories() {
        repeat(50) { rotation ->
            val picked = selectSuggestions(pool(), morning, suggestionSeed(20_000L, DayPart.Afternoon, rotation))
            assertEquals(picked.map { it.category }.distinct().size, picked.size)
        }
    }

    /** Parte do dia: sugestão só da manhã não aparece à noite havendo alternativas. */
    @Test fun dayPartAffinityAndOnlyParts() {
        val p = pool() + sug("plan-day", SuggestionCategory.Productivity, weight = 50.0, onlyParts = setOf(DayPart.Morning))
        val atNight = selectSuggestions(p, SuggestionSignals(hour = 22), seed = 7L)
        assertTrue(atNight.none { it.id == "plan-day" })
        val inMorning = selectSuggestions(p, SuggestionSignals(hour = 8), seed = 7L)
        assertTrue(inMorning.any { it.id == "plan-day" })
        assertEquals(DayPart.Morning, dayPartOf(9))
        assertEquals(DayPart.Afternoon, dayPartOf(15))
        assertEquals(DayPart.Evening, dayPartOf(20))
        assertEquals(DayPart.Night, dayPartOf(2))
    }

    /** Sem conector ligado não se sugere e-mail; sugere-se ligar. Com conector, o contrário. */
    @Test fun connectorSignalsGateEmail() {
        val p = listOf(
            sug("email-check", SuggestionCategory.Productivity, weight = 50.0, requirement = SuggestionRequirement.GoogleConnected),
            sug("discover-connectors", SuggestionCategory.Discover, weight = 50.0, requirement = SuggestionRequirement.GoogleDisconnected, feature = "connectors"),
        ) + pool()
        val disconnected = selectSuggestions(p, SuggestionSignals(hour = 9, googleConnected = false), seed = 3L)
        assertTrue(disconnected.none { it.id == "email-check" })
        val connected = selectSuggestions(p, SuggestionSignals(hour = 9, googleConnected = true, usedFeatures = setOf("connectors")), seed = 3L)
        assertTrue(connected.none { it.id == "discover-connectors" })
        assertTrue(connected.any { it.id == "email-check" })
    }

    /** Acessibilidade desligada → sugestão de activar; ligada → operar apps. */
    @Test fun accessibilitySignals() {
        val p = listOf(
            sug("a11y-enable", SuggestionCategory.Phone, weight = 50.0, requirement = SuggestionRequirement.AccessibilityOff),
            sug("whatsapp-unread", SuggestionCategory.Phone, weight = 50.0, requirement = SuggestionRequirement.AccessibilityOn),
        ) + pool()
        val off = selectSuggestions(p, SuggestionSignals(hour = 9, accessibilityOn = false), seed = 5L)
        assertTrue(off.any { it.id == "a11y-enable" })
        assertTrue(off.none { it.id == "whatsapp-unread" })
        val on = selectSuggestions(p, SuggestionSignals(hour = 9, accessibilityOn = true), seed = 5L)
        assertTrue(on.none { it.id == "a11y-enable" })
    }

    /** Funcionalidade nunca usada ganha bónus de descoberta; já usada perde-o. */
    @Test fun undiscoveredFeatureIsBoosted() {
        val discover = sug("discover-voice", SuggestionCategory.Discover, feature = "voice")
        val plain = sug("plain", SuggestionCategory.Creative)
        val fresh = SuggestionSignals(hour = 9)
        val used = SuggestionSignals(hour = 9, usedFeatures = setOf("voice"))
        assertTrue(suggestionScore(discover, fresh, 1L) > suggestionScore(plain, fresh, 1L) + 5)
        assertTrue(suggestionScore(discover, used, 1L) < suggestionScore(discover, fresh, 1L))
        // No trio: com pool pequeno, a descoberta entra enquanto não for usada.
        val p = listOf(discover, plain, sug("x", SuggestionCategory.Files), sug("y", SuggestionCategory.Phone))
        assertTrue(selectSuggestions(p, fresh, seed = 1L).any { it.id == "discover-voice" })
    }

    /** Pool pequeno: relaxa sem falhar e nunca devolve o trio anterior havendo alternativa. */
    @Test fun smallPoolRelaxesButAvoidsSameTrio() {
        val p = listOf(
            sug("a", SuggestionCategory.Files), sug("b", SuggestionCategory.Files),
            sug("c", SuggestionCategory.Files), sug("d", SuggestionCategory.Files),
        )
        val picked = selectSuggestions(p, morning, seed = 9L, lastShown = setOf("a", "b", "c"))
        assertEquals(3, picked.size)
        assertNotEquals(setOf("a", "b", "c"), picked.map { it.id }.toSet())
        assertEquals(0, selectSuggestions(emptyList(), morning, seed = 9L).size)
        assertEquals(2, selectSuggestions(p.take(2), morning, seed = 9L).size)
    }

    /** Semente muda com dia, parte do dia e rotação. */
    @Test fun seedVaries() {
        val base = suggestionSeed(20_000L, DayPart.Morning, 1)
        assertNotEquals(base, suggestionSeed(20_001L, DayPart.Morning, 1))
        assertNotEquals(base, suggestionSeed(20_000L, DayPart.Evening, 1))
        assertNotEquals(base, suggestionSeed(20_000L, DayPart.Morning, 2))
    }

    /** Cada conjunto da biblioteca cobre três cenas, sem perk, todas com ícone e categoria. */
    @Test fun librarySetsCoverThreeScenes() {
        val root = Json.parseToJsonElement(File("src/main/assets/chat/empty_ideas.json").readText()).jsonObject
        listOf("zh", "intl").forEach { set ->
            val scenes = root.getValue(set).jsonArray.map { it.jsonObject.getValue("scene").jsonPrimitive.content }
            assertTrue("$set cenas insuficientes", scenes.distinct().size >= 3)
            assertTrue("$set não devia ter perk", "perk" !in scenes)
            scenes.forEach {
                assertTrue("$set cena $it sem ícone", sceneIcon(it) != MikaIcons.Spark)
                sceneCategory(it) // não rebenta: toda a cena tem categoria
            }
        }
    }
}
