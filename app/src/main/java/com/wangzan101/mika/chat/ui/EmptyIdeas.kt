package com.wangzan101.mika.chat.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.i18n.uiLocale
import com.wangzan101.mika.settings.RecommendedTask
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * Conversa vazia: três sugestões dinâmicas (ver [DynamicSuggestions.kt] — pool
 * local categorizado, rotação por dia/parte do dia/abertura, sinais do aparelho,
 * sem rede). Este ficheiro só junta as fontes ao pool: o pool fixo, a biblioteca
 * de exemplos por app instalada ([IdeaLibrary]), os exemplos de acções do sistema
 * ([seeds]) e as promos antigas (GitHub/criador/partilha) — estas últimas agora
 * são só mais uma categoria ocasional de peso baixo, já não ocupam sempre os
 * três lugares; tocada uma vez, sai do pool como antes ([PromoSeen]).
 * Tocar numa sugestão segue o fluxo de sempre: preenche a caixa de texto com o
 * prompt (via `onPick`/`pickTask`), para rever antes de enviar.
 */
internal data class Idea(
    val task: RecommendedTask,
    val icon: ImageVector,
    val scene: String? = null,
    val promoId: String? = null,
    /** Funcionalidade que a sugestão ensina/usa; tocar conta como descoberta. */
    val feature: String? = null,
)

/** Conversa vazia mostra no máximo quantas sugestões. */
internal const val EMPTY_IDEAS = 3

/** Exemplos de acções do sistema: texto + acção para encontrar a app que o trata; só entram se houver app. */
private class Seed(val id: String, val text: Int, val category: SuggestionCategory, val intent: () -> Intent, val icon: ImageVector)

private val seeds = listOf(
    Seed("maps", R.string.chat_idea_maps, SuggestionCategory.Go, { Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=coffee")) }, MikaIcons.Car),
    Seed("camera", R.string.chat_idea_camera, SuggestionCategory.Phone, { Intent(MediaStore.ACTION_IMAGE_CAPTURE) }, MikaIcons.Camera),
    Seed("sms", R.string.chat_idea_sms, SuggestionCategory.Social, { Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")) }, MikaIcons.Message),
    Seed("news", R.string.chat_idea_news, SuggestionCategory.WeatherNews, { Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")) }, MikaIcons.Search),
    Seed("dark", R.string.chat_idea_dark, SuggestionCategory.Phone, { Intent(Settings.ACTION_SETTINGS) }, MikaIcons.Moon),
    Seed("music", R.string.chat_idea_music, SuggestionCategory.Fun, { Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC) }, MikaIcons.Video),
    Seed("email", R.string.chat_idea_email, SuggestionCategory.Productivity, { Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_EMAIL) }, MikaIcons.Message),
    Seed("screenshot", R.string.chat_idea_screenshot, SuggestionCategory.Files, { Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY) }, MikaIcons.Photo),
    Seed("meeting", R.string.chat_idea_meeting, SuggestionCategory.Productivity, { Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR) }, MikaIcons.Calendar),
)

/** Promos já tocadas ficam registadas aqui e saem do pool (comportamento antigo, mantido). */
internal object PromoSeen {
    private const val PREFS = "chat_empty_state"
    private const val KEY = "promos_done"
    fun all(context: Context): Set<String> = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).orEmpty()
    fun mark(context: Context, id: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putStringSet(KEY, prefs.getStringSet(KEY, emptySet()).orEmpty() + id).apply()
    }
}

/** Cena da biblioteca de exemplos → categoria do pool. */
internal fun sceneCategory(scene: String): SuggestionCategory = when (scene) {
    "food" -> SuggestionCategory.Food
    "shop" -> SuggestionCategory.Shop
    "go" -> SuggestionCategory.Go
    "fun" -> SuggestionCategory.Fun
    "social" -> SuggestionCategory.Social
    "news" -> SuggestionCategory.WeatherNews
    else -> SuggestionCategory.Creative
}

/**
 * Monta o pool completo e escolhe o trio desta abertura. Lê PackageManager,
 * prefs e stores locais — chamar em thread de fundo. Sem rede.
 */
internal fun loadEmptyIdeas(context: Context): List<Idea> {
    val pm = context.packageManager
    fun installed(pkg: String) = runCatching { pm.getApplicationInfo(pkg, 0); true }.getOrDefault(false)
    fun handler(intent: Intent): String? = runCatching {
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.firstOrNull { it != "android" && !isOwn(context, it) }
    }.getOrNull()

    val pool = suggestionPool().toMutableList()

    // Promos antigas: categoria social ocasional (peso baixo), fora do pool depois de tocadas.
    // Seguir criador em chinês pede Xiaohongshu; resumir grupo pede WeChat; estrela/partilha dão em qualquer telemóvel.
    val zh = uiLocale().language == "zh"
    val seen = PromoSeen.all(context)
    ChatCopy.promos.forEachIndexed { i, p ->
        val needs = when (p.kind) {
            ChatCopy.ExampleKind.Follow -> "com.xingin.xhs".takeIf { zh }
            ChatCopy.ExampleKind.GroupChat -> "com.tencent.mm"
            else -> null
        }
        if (p.kind.name in seen || (needs != null && !installed(needs))) return@forEachIndexed
        pool += Suggestion(
            id = "promo-$i",
            category = SuggestionCategory.Social,
            title = p.title,
            prompt = p.prompt,
            icon = promoIcon(p.kind),
            weight = 2.5,
            promoId = p.kind.name,
        )
    }

    // Biblioteca de exemplos: só os de apps instaladas, cena vira categoria.
    IdeaLibrary.load(context, uiLocale()).forEachIndexed { i, e ->
        if (e.packages.none(::installed)) return@forEachIndexed
        pool += Suggestion(
            id = "idea-lib-$i",
            category = sceneCategory(e.scene),
            title = e.text,
            prompt = e.text,
            icon = sceneIcon(e.scene),
            weight = 9.0,
        )
    }

    // Acções do sistema: só as que têm app para as tratar.
    seeds.forEach { seed ->
        handler(seed.intent()) ?: return@forEach
        val text = tr(seed.text)
        pool += Suggestion(
            id = "idea-${seed.id}",
            category = seed.category,
            title = text,
            prompt = text,
            icon = seed.icon,
            weight = 8.0,
            onlyParts = if (seed.id == "dark") setOf(DayPart.Evening, DayPart.Night) else emptySet(),
            parts = if (seed.id == "music") setOf(DayPart.Evening, DayPart.Night) else emptySet(),
        )
    }

    val signals = readSuggestionSignals(context)
    val seed = currentSuggestionSeed(context, signals)
    val picked = selectSuggestions(pool, signals, seed, SuggestionPrefs.lastShown(context))
    SuggestionPrefs.saveShown(context, picked.map { it.id })
    return picked.map { s ->
        Idea(RecommendedTask(s.id, s.title, s.prompt), s.icon, promoId = s.promoId, feature = s.feature)
    }
}

/** O próprio Mika (e variantes de desenvolvimento/teste) não conta como app que trata o exemplo. */
private fun isOwn(context: Context, pkg: String) = pkg == context.packageName || pkg.startsWith("com.wangzan101.mika")

private fun promoIcon(kind: ChatCopy.ExampleKind): ImageVector = when (kind) {
    ChatCopy.ExampleKind.Web -> MikaIcons.Star
    ChatCopy.ExampleKind.Follow -> MikaIcons.Person
    ChatCopy.ExampleKind.GroupChat -> MikaIcons.Message
    ChatCopy.ExampleKind.Share -> MikaIcons.Share
    ChatCopy.ExampleKind.Alarm -> MikaIcons.Alarm
    ChatCopy.ExampleKind.Schedule -> MikaIcons.Calendar
}

/** Cena da biblioteca → ícone. */
internal fun sceneIcon(scene: String): ImageVector = when (scene) {
    "food" -> MikaIcons.Cup
    "shop" -> MikaIcons.Bag
    "go" -> MikaIcons.Car
    "fun" -> MikaIcons.Video
    "social" -> MikaIcons.Message
    "news" -> MikaIcons.Search
    else -> MikaIcons.Spark
}
