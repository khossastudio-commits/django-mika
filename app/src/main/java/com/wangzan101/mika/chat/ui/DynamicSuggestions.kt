package com.wangzan101.mika.chat.ui

import android.content.Context
import androidx.compose.ui.graphics.vector.ImageVector
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.connectors.ConnectorStore
import com.wangzan101.mika.followup.FollowUps
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.remote.RemoteDeviceStore
import com.wangzan101.mika.smarthome.SmartDeviceStore
import com.wangzan101.mika.ui.theme.MikaIcons
import java.time.LocalDate
import java.time.LocalTime
import kotlin.random.Random

/**
 * Sugestões dinâmicas do ecrã inicial (conversa vazia): pool local categorizado,
 * selecção determinística mas rotativa, sem rede nenhuma.
 *
 * Como roda: a semente mistura o dia, a parte do dia (manhã/tarde/noite/madrugada)
 * e um contador de aberturas guardado em prefs — cada abertura (ou toque em
 * «Outras sugestões») avança o contador, por isso o trio muda; as últimas três
 * mostradas ficam guardadas e são excluídas da selecção seguinte, por isso nunca
 * se repete o mesmo trio seguido (enquanto o pool tiver alternativas).
 *
 * Sinais locais (sem rede): hora, acessibilidade ligada, conectores Google/Facebook
 * ligados, computadores SSH registados, aparelhos de casa guardados, follow-ups
 * existentes e funcionalidades já tocadas/usadas (prefs + derivadas dos sinais).
 * Quem nunca usou uma funcionalidade vê «Descobre: …» com bónus; e-mail/calendário
 * só aparecem com o conector ligado — desligado, aparece a sugestão de ligar.
 * Clima/notícias são só prompts tocáveis: quem trata dos dados é o Mika na conversa.
 */

/** Categorias do pool; o trio mostra sempre três categorias distintas (se houver pool). */
internal enum class SuggestionCategory {
    Productivity, WeatherNews, Files, Phone, HomePc, FollowUp, Discover, Creative, Social,
    // Cenas da biblioteca de exemplos (empty_ideas.json), mantidas como categorias próprias.
    Food, Shop, Go, Fun,
}

/** Parte do dia para afinidade das sugestões (alinhada com a saudação de [ChatCopy.greeting]). */
internal enum class DayPart { Morning, Afternoon, Evening, Night }

internal fun dayPartOf(hour: Int): DayPart = when (hour) {
    in 5..11 -> DayPart.Morning
    in 12..17 -> DayPart.Afternoon
    in 18..22 -> DayPart.Evening
    else -> DayPart.Night
}

/** O que uma sugestão exige do aparelho/contas para fazer sentido aparecer. */
internal enum class SuggestionRequirement {
    None,
    GoogleConnected, GoogleDisconnected,
    AccessibilityOn, AccessibilityOff,
    HasRemoteDevice, NoRemoteDevice,
    HasSmartDevice, NoSmartDevice,
    HasFollowUps,
}

/** Sinais locais lidos no aparelho, sem rede. [usedFeatures] = funcionalidades já usadas/tocadas. */
internal data class SuggestionSignals(
    val hour: Int,
    val accessibilityOn: Boolean = false,
    val googleConnected: Boolean = false,
    val facebookConnected: Boolean = false,
    val hasRemoteDevice: Boolean = false,
    val hasSmartDevice: Boolean = false,
    val hasFollowUps: Boolean = false,
    val usedFeatures: Set<String> = emptySet(),
) {
    val dayPart: DayPart get() = dayPartOf(hour)

    fun meets(requirement: SuggestionRequirement): Boolean = when (requirement) {
        SuggestionRequirement.None -> true
        SuggestionRequirement.GoogleConnected -> googleConnected
        SuggestionRequirement.GoogleDisconnected -> !googleConnected
        SuggestionRequirement.AccessibilityOn -> accessibilityOn
        SuggestionRequirement.AccessibilityOff -> !accessibilityOn
        SuggestionRequirement.HasRemoteDevice -> hasRemoteDevice
        SuggestionRequirement.NoRemoteDevice -> !hasRemoteDevice
        SuggestionRequirement.HasSmartDevice -> hasSmartDevice
        SuggestionRequirement.NoSmartDevice -> !hasSmartDevice
        SuggestionRequirement.HasFollowUps -> hasFollowUps
    }
}

/**
 * Uma sugestão do pool, já com o texto resolvido na língua da interface.
 * [parts] = partes do dia preferidas (bónus); [onlyParts] = só nessas partes
 * (filtro, relaxado apenas se o pool não chegar para três).
 * [feature] marca a funcionalidade que a sugestão ensina/usa: tocar nela conta
 * como descoberta, e «Descobre: …» de funcionalidade nunca usada ganha bónus.
 * [promoId] mantém o comportamento antigo das promos: tocada uma vez, sai do pool.
 */
internal data class Suggestion(
    val id: String,
    val category: SuggestionCategory,
    val title: String,
    val prompt: String,
    val icon: ImageVector,
    val weight: Double = 10.0,
    val parts: Set<DayPart> = emptySet(),
    val onlyParts: Set<DayPart> = emptySet(),
    val requirement: SuggestionRequirement = SuggestionRequirement.None,
    val feature: String? = null,
    val promoId: String? = null,
)

/** Semente da rotação: dia + parte do dia + contador de aberturas. Pura e testável. */
internal fun suggestionSeed(epochDay: Long, part: DayPart, rotation: Int): Long =
    epochDay * 1_000L + part.ordinal * 100L + rotation

private const val DISCOVER_BONUS = 14.0
private const val USED_FEATURE_PENALTY = 8.0
private const val DAY_PART_BONUS = 6.0
private const val JITTER_RANGE = 9.0

/** Pontuação de uma sugestão para estes sinais/semente. Determinística. */
internal fun suggestionScore(s: Suggestion, signals: SuggestionSignals, seed: Long): Double {
    var score = s.weight
    if (signals.dayPart in s.parts) score += DAY_PART_BONUS
    val feature = s.feature
    if (feature != null) {
        score += if (feature in signals.usedFeatures) -USED_FEATURE_PENALTY else DISCOVER_BONUS
    }
    // Tremor determinístico por (semente, id): é o que faz o trio rodar entre aberturas.
    score += Random(seed * 31L + s.id.hashCode()).nextDouble() * JITTER_RANGE
    return score
}

/**
 * Escolhe [count] sugestões: categorias distintas, sem repetir as últimas mostradas,
 * respeitando requisitos (duros) e partes do dia exclusivas (relaxáveis).
 * Relaxações por ordem, só se o pool não chegar: 1) ignorar [Suggestion.onlyParts];
 * 2) permitir repetir categoria; 3) permitir as últimas mostradas (mas nunca o
 * mesmo conjunto, se houver qualquer alternativa). Requisitos nunca relaxam:
 * sem conector ligado não se sugere verificar e-mail.
 */
internal fun selectSuggestions(
    pool: List<Suggestion>,
    signals: SuggestionSignals,
    seed: Long,
    lastShown: Set<String> = emptySet(),
    count: Int = EMPTY_IDEAS,
): List<Suggestion> {
    val eligible = pool.filter { signals.meets(it.requirement) }
    if (eligible.isEmpty() || count <= 0) return emptyList()
    val ranked = eligible.sortedByDescending { suggestionScore(it, signals, seed) }

    fun pick(ignoreOnlyParts: Boolean, allowRepeatCategory: Boolean, allowLastShown: Boolean): List<Suggestion> {
        val out = mutableListOf<Suggestion>()
        val usedCategories = HashSet<SuggestionCategory>()
        for (s in ranked) {
            if (out.size >= count) break
            if (!ignoreOnlyParts && s.onlyParts.isNotEmpty() && signals.dayPart !in s.onlyParts) continue
            if (!allowLastShown && s.id in lastShown) continue
            if (!allowRepeatCategory && s.category in usedCategories) continue
            out += s
            usedCategories += s.category
        }
        return out
    }

    val stages = listOf(
        Triple(false, false, false),
        Triple(true, false, false),
        Triple(true, true, false),
        Triple(true, true, true),
    )
    var best: List<Suggestion> = emptyList()
    for ((ignoreOnly, repeatCat, allowLast) in stages) {
        val picked = pick(ignoreOnly, repeatCat, allowLast)
        if (picked.size > best.size) best = picked
        if (picked.size >= count) {
            // Última rede: nunca devolver exactamente o trio anterior havendo alternativa fora dele.
            if (picked.map { it.id }.toSet() == lastShown && ranked.any { it.id !in lastShown }) continue
            return picked
        }
    }
    return best
}

/**
 * Estado local das sugestões (prefs `chat_empty_state`, a mesma das promos):
 * contador de rotação, últimas três mostradas e funcionalidades já tocadas.
 */
internal object SuggestionPrefs {
    private const val PREFS = "chat_empty_state"
    private const val KEY_ROTATION = "suggestions_rotation"
    private const val KEY_LAST_SHOWN = "suggestions_last_shown"
    private const val KEY_USED_FEATURES = "suggestions_used_features"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Lê o estado e avança a rotação: cada abertura/refresh pede o trio seguinte. */
    fun nextRotation(context: Context): Int {
        val p = prefs(context)
        val next = p.getInt(KEY_ROTATION, 0) + 1
        p.edit().putInt(KEY_ROTATION, next).apply()
        return next
    }

    fun lastShown(context: Context): Set<String> =
        prefs(context).getString(KEY_LAST_SHOWN, null)?.split(',')?.filter { it.isNotBlank() }?.toSet().orEmpty()

    fun saveShown(context: Context, ids: List<String>) {
        prefs(context).edit().putString(KEY_LAST_SHOWN, ids.joinToString(",")).apply()
    }

    fun usedFeatures(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_USED_FEATURES, emptySet()).orEmpty()

    /** Tocar numa sugestão de funcionalidade conta como descoberta dela. */
    fun markFeatureUsed(context: Context, feature: String) {
        val p = prefs(context)
        p.edit().putStringSet(KEY_USED_FEATURES, p.getStringSet(KEY_USED_FEATURES, emptySet()).orEmpty() + feature).apply()
    }
}

/** Lê os sinais locais. Só leituras no aparelho; chamar fora da thread principal. */
internal fun readSuggestionSignals(context: Context): SuggestionSignals {
    val connectors = runCatching { ConnectorStore.get(context).state.value }.getOrNull()
    val google = connectors?.googleConnected == true && "gmail" !in connectors.disabled
    val facebook = connectors?.facebookConnected == true && "facebook" !in connectors.disabled
    val hasRemote = runCatching { RemoteDeviceStore.create(context).devices.value.isNotEmpty() }.getOrDefault(false)
    val hasSmart = runCatching { SmartDeviceStore.create(context).savedDevices.value.isNotEmpty() }.getOrDefault(false)
    val hasFollowUps = runCatching { FollowUps.list(context, includeFinished = true).isNotEmpty() }.getOrDefault(false)

    // Funcionalidades já usadas: tocadas nas sugestões + derivadas do estado real.
    val used = SuggestionPrefs.usedFeatures(context).toMutableSet()
    if (google || facebook) used += "connectors"
    if (hasRemote) used += "ssh"
    if (hasSmart) used += "smarthome"
    if (hasFollowUps) used += "followups"

    return SuggestionSignals(
        hour = LocalTime.now().hour,
        accessibilityOn = ScreenAccessibility.instance.value != null,
        googleConnected = google,
        facebookConnected = facebook,
        hasRemoteDevice = hasRemote,
        hasSmartDevice = hasSmart,
        hasFollowUps = hasFollowUps,
        usedFeatures = used,
    )
}

/** Semente de agora: dia de hoje + parte do dia + rotação desta abertura. */
internal fun currentSuggestionSeed(context: Context, signals: SuggestionSignals): Long =
    suggestionSeed(LocalDate.now().toEpochDay(), signals.dayPart, SuggestionPrefs.nextRotation(context))

private fun sug(
    id: String,
    category: SuggestionCategory,
    titleRes: Int,
    promptRes: Int,
    icon: ImageVector,
    weight: Double = 10.0,
    parts: Set<DayPart> = emptySet(),
    onlyParts: Set<DayPart> = emptySet(),
    requirement: SuggestionRequirement = SuggestionRequirement.None,
    feature: String? = null,
) = Suggestion(id, category, tr(titleRes), tr(promptRes), icon, weight, parts, onlyParts, requirement, feature)

/**
 * Pool local fixo (textos em strings PT/EN; outras línguas caem para o inglês,
 * padrão do projecto). A biblioteca de exemplos por app e as promos entram à
 * parte em [loadEmptyIdeas] — nada do que existia foi removido, só deixou de
 * ocupar sempre os três lugares.
 */
internal fun suggestionPool(): List<Suggestion> {
    val morning = setOf(DayPart.Morning)
    val day = setOf(DayPart.Morning, DayPart.Afternoon)
    val evening = setOf(DayPart.Evening, DayPart.Night)
    return listOf(
        // Produtividade / e-mail / calendário
        sug("email-check", SuggestionCategory.Productivity, R.string.chat_sug_email_check_title, R.string.chat_sug_email_check, MikaIcons.Message, weight = 13.0, parts = day, requirement = SuggestionRequirement.GoogleConnected, feature = "connectors"),
        sug("calendar-today", SuggestionCategory.Productivity, R.string.chat_sug_calendar_today_title, R.string.chat_sug_calendar_today, MikaIcons.Calendar, weight = 12.0, parts = day, requirement = SuggestionRequirement.GoogleConnected, feature = "connectors"),
        sug("calendar-add", SuggestionCategory.Productivity, R.string.chat_sug_calendar_add_title, R.string.chat_sug_calendar_add, MikaIcons.Calendar, requirement = SuggestionRequirement.GoogleConnected, feature = "connectors"),
        sug("plan-day", SuggestionCategory.Productivity, R.string.chat_sug_plan_day_title, R.string.chat_sug_plan_day, MikaIcons.ListChecks, weight = 12.0, onlyParts = morning),
        sug("summary-day", SuggestionCategory.Productivity, R.string.chat_sug_summary_day_title, R.string.chat_sug_summary_day, MikaIcons.Doc, weight = 12.0, onlyParts = evening),
        // Clima / notícias (prompts tocáveis; os dados são tratados na conversa)
        sug("weather-today", SuggestionCategory.WeatherNews, R.string.chat_sug_weather_today_title, R.string.chat_sug_weather_today, MikaIcons.Sun, weight = 13.0, parts = day),
        sug("weather-tomorrow", SuggestionCategory.WeatherNews, R.string.chat_sug_weather_tomorrow_title, R.string.chat_sug_weather_tomorrow, MikaIcons.Sun, weight = 12.0, onlyParts = evening),
        sug("news-today", SuggestionCategory.WeatherNews, R.string.chat_sug_news_today_title, R.string.chat_sug_news_today, MikaIcons.Globe, weight = 11.0, parts = day),
        sug("news-tech", SuggestionCategory.WeatherNews, R.string.chat_sug_news_tech_title, R.string.chat_sug_news_tech, MikaIcons.Search),
        // Ficheiros / documentos
        sug("pdf-summary", SuggestionCategory.Files, R.string.chat_example_pdf_title, R.string.chat_example_pdf, MikaIcons.Doc),
        sug("drive-search", SuggestionCategory.Files, R.string.chat_sug_drive_search_title, R.string.chat_sug_drive_search, MikaIcons.Folder, requirement = SuggestionRequirement.GoogleConnected, feature = "connectors"),
        sug("organize-files", SuggestionCategory.Files, R.string.chat_sug_organize_files_title, R.string.chat_sug_organize_files, MikaIcons.Folder),
        // Telemóvel / apps
        sug("a11y-enable", SuggestionCategory.Phone, R.string.chat_sug_a11y_enable_title, R.string.chat_sug_a11y_enable, MikaIcons.TouchControl, weight = 16.0, requirement = SuggestionRequirement.AccessibilityOff),
        sug("whatsapp-unread", SuggestionCategory.Phone, R.string.chat_sug_whatsapp_unread_title, R.string.chat_sug_whatsapp_unread, MikaIcons.Message, weight = 12.0, requirement = SuggestionRequirement.AccessibilityOn),
        sug("battery-storage", SuggestionCategory.Phone, R.string.chat_sug_battery_title, R.string.chat_sug_battery, MikaIcons.Data),
        sug("apps-space", SuggestionCategory.Phone, R.string.chat_sug_apps_space_title, R.string.chat_sug_apps_space, MikaIcons.Apps),
        // Casa / computadores
        sug("ssh-check", SuggestionCategory.HomePc, R.string.chat_sug_ssh_check_title, R.string.chat_sug_ssh_check, MikaIcons.Terminal, weight = 12.0, requirement = SuggestionRequirement.HasRemoteDevice, feature = "ssh"),
        sug("wake-pc", SuggestionCategory.HomePc, R.string.chat_sug_wake_pc_title, R.string.chat_sug_wake_pc, MikaIcons.Desktop, requirement = SuggestionRequirement.HasRemoteDevice, feature = "ssh"),
        sug("smart-home", SuggestionCategory.HomePc, R.string.chat_sug_smart_home_title, R.string.chat_sug_smart_home, MikaIcons.Home, weight = 12.0, requirement = SuggestionRequirement.HasSmartDevice, feature = "smarthome"),
        // Follow-ups / lembretes
        sug("followup-create", SuggestionCategory.FollowUp, R.string.chat_sug_followup_create_title, R.string.chat_sug_followup_create, MikaIcons.Bell, weight = 11.0, feature = "followups"),
        sug("followup-list", SuggestionCategory.FollowUp, R.string.chat_sug_followup_list_title, R.string.chat_sug_followup_list, MikaIcons.ListChecks, weight = 12.0, requirement = SuggestionRequirement.HasFollowUps, feature = "followups"),
        sug("reminder-daily", SuggestionCategory.FollowUp, R.string.chat_example_schedule_title, R.string.chat_example_schedule, MikaIcons.Clock, parts = evening),
        sug("alarms", SuggestionCategory.FollowUp, R.string.chat_example_alarms_title, R.string.chat_example_alarms, MikaIcons.Alarm, parts = evening),
        // Descobrir funcionalidades (uma por funcionalidade; bónus enquanto nunca usada)
        sug("discover-followups", SuggestionCategory.Discover, R.string.chat_sug_discover_followups_title, R.string.chat_sug_discover_followups, MikaIcons.Bell, feature = "followups"),
        sug("discover-ssh", SuggestionCategory.Discover, R.string.chat_sug_discover_ssh_title, R.string.chat_sug_discover_ssh, MikaIcons.Terminal, requirement = SuggestionRequirement.NoRemoteDevice, feature = "ssh"),
        sug("discover-smarthome", SuggestionCategory.Discover, R.string.chat_sug_discover_smarthome_title, R.string.chat_sug_discover_smarthome, MikaIcons.Home, requirement = SuggestionRequirement.NoSmartDevice, feature = "smarthome"),
        sug("discover-connectors", SuggestionCategory.Discover, R.string.chat_sug_discover_connectors_title, R.string.chat_sug_discover_connectors, MikaIcons.Link, weight = 13.0, requirement = SuggestionRequirement.GoogleDisconnected, feature = "connectors"),
        sug("discover-memory", SuggestionCategory.Discover, R.string.chat_sug_discover_memory_title, R.string.chat_sug_discover_memory, MikaIcons.Book, feature = "memory"),
        sug("discover-updates", SuggestionCategory.Discover, R.string.chat_sug_discover_updates_title, R.string.chat_sug_discover_updates, MikaIcons.Refresh, feature = "updates"),
        sug("discover-voice", SuggestionCategory.Discover, R.string.chat_sug_discover_voice_title, R.string.chat_sug_discover_voice, MikaIcons.Mic, feature = "voice"),
        sug("discover-capsule", SuggestionCategory.Discover, R.string.chat_sug_discover_capsule_title, R.string.chat_sug_discover_capsule, MikaIcons.Spark, feature = "capsule"),
        // Criativo
        sug("image-create", SuggestionCategory.Creative, R.string.chat_sug_image_create_title, R.string.chat_sug_image_create, MikaIcons.Photo),
        sug("pdf-create", SuggestionCategory.Creative, R.string.chat_sug_pdf_create_title, R.string.chat_sug_pdf_create, MikaIcons.Doc),
        sug("write-text", SuggestionCategory.Creative, R.string.chat_sug_write_text_title, R.string.chat_sug_write_text, MikaIcons.Edit),
        sug("translate", SuggestionCategory.Creative, R.string.chat_sug_translate_title, R.string.chat_sug_translate, MikaIcons.Globe),
    )
}
