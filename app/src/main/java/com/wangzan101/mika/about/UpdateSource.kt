package com.wangzan101.mika.about

import android.content.Context

/**
 * Fonte de actualizações configurável: o repositório GitHub (`owner/repo`) de
 * onde o Django Mika verifica e descarrega novas versões.
 *
 * Por omissão é o repositório do fork ([DEFAULT]); o utilizador pode apontar
 * para outro repositório (guardado localmente nas prefs [PREFS]) sem tocar em
 * código. Um valor inválido nas prefs cai para o por omissão — nunca parte a
 * verificação de actualizações.
 *
 * Sem telemetria: aqui só se guarda o slug localmente e se derivam URLs.
 * Quem faz pedidos é o [UpdateChecker]/[ApkUpdater], como antes.
 */
data class UpdateSource(val owner: String, val repo: String) {

    /** `owner/repo`, tal como o GitHub o escreve. */
    val slug: String get() = "$owner/$repo"

    /** Página do repositório. */
    val repoUrl: String get() = "https://github.com/$slug"

    /** Página de releases (changelog / descarregar à mão). */
    val releasesUrl: String get() = "$repoUrl/releases"

    /** API da release mais recente (o que o [UpdateChecker] consulta). */
    val latestReleaseApi: String get() = "https://api.github.com/repos/$slug/releases/latest"

    /** Manifesto de actualização na branch `main` (ficheiro cru). */
    val manifestUrl: String get() = "https://raw.githubusercontent.com/$slug/main/update-manifest.json"

    /** Alias com o nome do ficheiro, para quem lê o manifesto. */
    val updateManifestUrl: String get() = manifestUrl

    companion object {
        /** Prefs onde o slug configurado vive (só isto, mais nada). */
        const val PREFS = "update-source"
        private const val KEY_SLUG = "repo-slug"

        const val DEFAULT_OWNER = "khossastudio-commits"
        const val DEFAULT_REPO = "django-mika"

        /** Repositório do Django Mika, usado quando nada está configurado. */
        val DEFAULT = UpdateSource(DEFAULT_OWNER, DEFAULT_REPO)

        // Regras do GitHub: owner só alfanuméricos e hífens simples (nunca no
        // início/fim nem duplos), até 39 caracteres.
        private val OWNER = Regex("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}")

        // Repo: alfanuméricos, `.`, `-`, `_`, até 100 caracteres
        // (`.`/`..` sozinhos são recusados em [parse]).
        private val REPO = Regex("[A-Za-z0-9._-]{1,100}")

        /**
         * Lê `owner/repo` (aceita também a forma URL `https://github.com/owner/repo`
         * e o sufixo `.git` de clone). Devolve null se não for um slug GitHub válido.
         */
        fun parse(raw: String?): UpdateSource? {
            var s = raw?.trim().orEmpty()
            if (s.isEmpty()) return null
            for (prefix in listOf("https://github.com/", "http://github.com/", "github.com/")) {
                if (s.startsWith(prefix, ignoreCase = true)) {
                    s = s.substring(prefix.length)
                    break
                }
            }
            s = s.trimEnd('/').removeSuffix(".git").trimEnd('/')
            val parts = s.split('/')
            if (parts.size != 2) return null
            val (owner, repo) = parts
            if (!OWNER.matches(owner) || !REPO.matches(repo)) return null
            if (repo == "." || repo == ".." || repo.all { it == '.' }) return null
            return UpdateSource(owner, repo)
        }

        fun isValid(raw: String?): Boolean = parse(raw) != null

        /** A fonte configurada neste aparelho, ou [DEFAULT] se não houver/for inválida. */
        fun current(context: Context): UpdateSource =
            parse(context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SLUG, null)) ?: DEFAULT

        /**
         * Guarda [raw] como fonte. Devolve a fonte guardada, ou null (sem
         * guardar nada) se [raw] não for um slug válido.
         *
         * Nota: o [UpdateChecker] recebe as URLs quando é criado (MikaApp) e
         * o DownloadUrls é configurado no arranque — uma fonte nova só entra
         * em vigor no próximo arranque do processo, a menos que quem a guarda
         * também actualize `DownloadUrls.configuredRepoSlug`.
         */
        fun save(context: Context, raw: String): UpdateSource? {
            val parsed = parse(raw) ?: return null
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SLUG, parsed.slug).apply()
            return parsed
        }

        /** Volta ao repositório por omissão. */
        fun reset(context: Context): UpdateSource {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_SLUG).apply()
            return DEFAULT
        }
    }
}
