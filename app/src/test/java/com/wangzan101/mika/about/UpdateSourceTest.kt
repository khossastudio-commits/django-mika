package com.wangzan101.mika.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateSourceTest {

    @Test fun defaultIsDjangoMikaFork() {
        assertEquals("khossastudio-commits/django-mika", UpdateSource.DEFAULT.slug)
        assertEquals(
            "https://github.com/khossastudio-commits/django-mika",
            UpdateSource.DEFAULT.repoUrl,
        )
        assertEquals(
            "https://github.com/khossastudio-commits/django-mika/releases",
            UpdateSource.DEFAULT.releasesUrl,
        )
        assertEquals(
            "https://api.github.com/repos/khossastudio-commits/django-mika/releases/latest",
            UpdateSource.DEFAULT.latestReleaseApi,
        )
        assertEquals(
            "https://raw.githubusercontent.com/khossastudio-commits/django-mika/main/update-manifest.json",
            UpdateSource.DEFAULT.manifestUrl,
        )
        // MikaLinks por omissão aponta para o mesmo repo.
        assertEquals(UpdateSource.DEFAULT.repoUrl, MikaLinks.REPO)
        assertEquals(UpdateSource.DEFAULT.releasesUrl, MikaLinks.RELEASES)
        assertEquals(UpdateSource.DEFAULT.latestReleaseApi, MikaLinks.LATEST_RELEASE_API)
    }

    @Test fun parseAcceptsSlugAndUrlForms() {
        assertEquals(UpdateSource("a-b", "c.d_e"), UpdateSource.parse("a-b/c.d_e"))
        assertEquals(
            UpdateSource.DEFAULT,
            UpdateSource.parse("https://github.com/khossastudio-commits/django-mika"),
        )
        assertEquals(
            UpdateSource.DEFAULT,
            UpdateSource.parse(" khossastudio-commits/django-mika.git "),
        )
    }

    @Test fun parseRejectsInvalidSlugs() {
        for (raw in listOf(
            null, "", "  ", "owneronly", "a/b/c", "-owner/repo", "owner-/repo",
            "own--er/repo", "owner/repo name", "owner/..", "owner/.",
            "https://evil.test/owner/repo", "owner/repo?x=1",
        )) {
            assertNull("expected rejection: $raw", UpdateSource.parse(raw))
        }
    }
}
