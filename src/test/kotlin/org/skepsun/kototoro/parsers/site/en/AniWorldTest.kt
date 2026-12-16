package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.SortOrder

class AniWorldTest {

    @Test
    fun `popular cards use the new anime paths and deduplicate seasons`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/beliebte-animes" to "aniworld/list_popular.html",
        ))
        val parser = AniWorld(context)

        val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertEquals(listOf("Foo Show", "Bar Show"), list.map { it.title })
        assertEquals(listOf("/anime/foo", "/anime/bar"), list.map { it.url })
        assertEquals("https://aniworld.to/anime/foo", list.first().publicUrl)
        assertEquals("https://aniworld.to/media/images/channel/desktop/foo?format=jpg", list.first().coverUrl)
        assertTrue(list.none { it.url.endsWith("/stream") })
    }

    @Test
    fun `episode updates are split locally into stable pages`() = runBlocking {
        val parser = AniWorld(OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/neue-episoden" to "aniworld/neue_episoden.html",
        )))

        val first = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val second = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)

        assertEquals(30, first.size)
        assertEquals(5, second.size)
        assertTrue(first.map { it.url }.toSet().intersect(second.map { it.url }.toSet()).isEmpty())
        assertEquals(listOf("/anime/show-01", "/anime/show-30"), listOf(first.first().url, first.last().url))
        assertEquals(listOf("/anime/show-31", "/anime/show-35"), listOf(second.first().url, second.last().url))
    }

    @Test
    fun `search uses the current endpoint and only returns the anime section`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/suche?term=naruto" to "aniworld/search.html",
            "https://aniworld.to/suche?term=missing" to "aniworld/search_empty.html",
        ))
        val parser = AniWorld(context)

        val result = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "naruto"))
        assertEquals(listOf("Naruto", "Naruto Shippuden"), result.map { it.title })
        assertTrue(result.none { it.url.contains("one-piece") })

        val empty = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "missing"))
        assertTrue(empty.isEmpty())
        assertEquals(
            listOf("https://aniworld.to/suche?term=naruto", "https://aniworld.to/suche?term=missing"),
            context.requests,
        )
    }

    @Test
    fun `details accept the new episode path without stream segment`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/anime/foo" to "aniworld/detail.html",
            "https://aniworld.to/beliebte-animes" to "aniworld/list_popular.html",
        ))
        val parser = AniWorld(context)
        val item = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)
        val chapters = requireNotNull(details.chapters)

        assertEquals(listOf("/anime/foo/staffel-1/episode-1", "/anime/foo/staffel-1/episode-2"), chapters.map { it.url })
        assertEquals(listOf(1f, 2f), chapters.map { it.number })
        assertEquals("https://aniworld.to/media/images/foo-poster.jpg", details.largeCoverUrl)
        assertFalse(parser.availableSortOrders.contains(SortOrder.NEWEST))
    }

    @Test
    fun `play servers use data-play-url and keep signed stream queries`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/anime/foo/staffel-1/episode-1" to "aniworld/episode.html",
            "https://aniworld.to/r?t=one" to "aniworld/provider_vidmoly.html",
            "https://aniworld.to/r?t=two" to "aniworld/provider_empty.html",
        ))
        val parser = AniWorld(context)
        val chapter = ContentChapter(
            id = 1L,
            url = "/anime/foo/staffel-1/episode-1",
            title = "Episode 1",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)

        assertEquals(2, pages.size)
        assertEquals("https://cdn.example/hls/master.m3u8?token=abc&s=1", pages.first().url)
        assertEquals("Vidmoly · Deutsch · Untertitel", pages.first().preview)
        assertEquals("https://aniworld.to/r?t=two", pages.last().url)
        assertEquals("VOE · Englisch · Untertitel", pages.last().preview)
    }

    @Test
    fun `relative player iframe is resolved against the site domain`() = runBlocking {
        val parser = AniWorld(OfflineContentLoaderContext(mapOf(
            "https://aniworld.to/anime/foo/staffel-1/episode-1" to "aniworld/episode_iframe.html",
        )))
        val chapter = ContentChapter(
            id = 1L,
            url = "/anime/foo/staffel-1/episode-1",
            title = "Episode 1",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)

        assertEquals(listOf("https://aniworld.to/r?t=iframe"), pages.map { it.url })
    }
}
