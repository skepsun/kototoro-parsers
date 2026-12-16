package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder

class OmoFunTest {

    private val parser = OmoFun(ContentLoaderContextMock)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/omofun/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseShowList() {
        val doc = Jsoup.parse(readFixture("show.html"), "https://omofun.in/vod/show/anime.html")
        val list = parser.parseShowCards(doc)
        assertEquals(40, list.size)
        val first = list.first()
        assertEquals("我心里危险的东西 第二季", first.title)
        assertEquals("/vod/detail/2024450084.html", first.url)
        assertTrue(!first.coverUrl.isNullOrEmpty() && !first.coverUrl!!.contains("loading.gif"))
    }

    @Test
    fun parseFilteredAndOutOfBoundsShowList() {
        val filteredDoc = Jsoup.parse(
            readFixture("show_filter.html"),
            "https://omofun.in/vod/show/anime.html?class=qi-huan&year=2026",
        )
        val filtered = parser.parseShowCards(filteredDoc)
        assertEquals(29, filtered.size)
        assertTrue(filtered.any { it.title.contains("葬送的芙莉莲") })

        val oobDoc = Jsoup.parse(
            readFixture("show_oob.html"),
            "https://omofun.in/vod/show/anime.html?page=999",
        )
        val oob = parser.parseShowCards(oobDoc)
        assertTrue(oob.isEmpty())
    }

    @Test
    fun parseSearchHitAndGarbageEmpty() {
        val hitDoc = Jsoup.parse(
            readFixture("search_hit.html"),
            "https://omofun.in/vod/search.html?wd=%E8%8A%99%E8%8E%89%E8%8E%B2",
        )
        val hits = parser.parseSearchCards(hitDoc)
        assertTrue(hits.isNotEmpty())
        assertTrue(hits.any { it.title.contains("葬送的芙莉莲") })
        assertTrue(hits.all { it.url.startsWith("/vod/detail/") })

        val emptyDoc = Jsoup.parse(
            readFixture("search_empty.html"),
            "https://omofun.in/vod/search.html?wd=zzzznonexistent12345",
        )
        val empty = parser.parseSearchCards(emptyDoc)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun parseDetailsAndEpisodes() {
        val doc = Jsoup.parse(readFixture("detail.html"), "https://omofun.in/vod/detail/2026838825.html")
        val base = Content(
            id = 1L,
            title = "葬送的芙莉莲 第二季",
            altTitles = emptySet(),
            url = "/vod/detail/2026838825.html",
            publicUrl = "https://omofun.in/vod/detail/2026838825.html",
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.OMOFUN,
        )
        val details = parser.parseDetails(doc, base)
        assertEquals("葬送的芙莉莲 第二季", details.title)
        assertTrue(details.coverUrl?.endsWith("/vodimg/default/2026838825.jpg") == true)
        assertTrue(!details.description.isNullOrEmpty())
        assertFalse(details.description!!.startsWith("葬送的芙莉莲 第二季剧情:"))
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.authors.contains("北川朋哉"))
        assertTrue(details.authors.contains("种崎敦美"))
        assertTrue(details.tags.any { it.title == "奇幻" && it.key == "class:qi-huan" })
        assertTrue(details.tags.any { it.title == "冒险" && it.key == "class:mao-xian" })

        val chapters = details.chapters.orEmpty()
        assertEquals(10, chapters.size)
        assertEquals("/vod/play/2026838825/ep1.html", chapters.first().url)
        assertEquals(1f, chapters.first().number)
    }

    @Test
    fun parsePlayPageAndDynPlaysJson() {
        val playHtml = readFixture("play.html")
        val ajaxPath = parser.extractDynPlaysPath(playHtml)
        assertEquals("/_dyn_plays/2026838825/ep1", ajaxPath)

        val streams = parser.parseDynPlaysJson(readFixture("dyn_plays.json"))
        assertEquals(5, streams.size)
        assertTrue(streams.all { it.startsWith("https://") && it.contains(".m3u8") })

        val dirtyJson = """
            {
              "video_plays": [
                {"play_data": "", "src_site": "empty"},
                {"play_data": "/_player_x_/https://example.com/a.m3u8", "src_site": "bad"},
                {"play_data": "https://other.example.com/video.mp4", "src_site": "other"},
                {"play_data": "https://nonpreferred.example.com/live/index.m3u8", "src_site": "other_m3u8"},
                {"play_data": "https://hn.bfvvs.com/play/123/index.m3u8", "src_site": "bfzy"},
                {"play_data": "https://hn.bfvvs.com/play/123/index.m3u8", "src_site": "dup"}
              ]
            }
        """.trimIndent()
        val filtered = parser.parseDynPlaysJson(dirtyJson, "https://omofun.in/_dyn_plays/1/ep1")
        assertEquals(
            listOf(
                "https://hn.bfvvs.com/play/123/index.m3u8",
                "https://nonpreferred.example.com/live/index.m3u8",
                "https://other.example.com/video.mp4",
            ),
            filtered,
        )

        assertNull(parser.extractDynPlaysPath("<html><body>no play endpoint</body></html>"))
        assertTrue(
            parser.parseDynPlaysJson(
                """{"video_plays":[{"play_data":"","src_site":"empty"}]}""",
                "https://omofun.in/_dyn_plays/1/ep1",
            ).isEmpty(),
        )
        assertThrows(ParseException::class.java) {
            parser.parseDynPlaysJson("not-json", "https://omofun.in/_dyn_plays/1/ep1")
        }
    }

    @Test
    fun buildUrlsAndFilterOptions() = runTest {
        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertTrue(parser.filterCapabilities.isYearSupported)

        val options = parser.getFilterOptions()
        assertEquals(3, options.tagGroups.size)
        assertTrue(options.availableTags.any { it.key == "channel:movie" })
        assertTrue(options.availableTags.any { it.key == "class:qi-huan" })
        assertTrue(options.availableTags.any { it.key == "year:lt__2010" })

        val showUrl = parser.buildShowUrl(
            page = 2,
            filter = ContentListFilter(
                tags = setOf(
                    ContentTag("剧场版", "channel:movie", ContentParserSource.OMOFUN),
                    ContentTag("奇幻", "class:qi-huan", ContentParserSource.OMOFUN),
                ),
                year = 2005,
            ),
        )
        assertEquals(
            "https://omofun.in/vod/show/movie.html?class=qi-huan&year=2005&page=2",
            showUrl,
        )

        val searchUrl = parser.buildSearchUrl("葬送的芙莉莲", page = 2)
        assertTrue(searchUrl.startsWith("https://omofun.in/vod/search.html?wd="))
        assertTrue(searchUrl.endsWith("&page=2"))
    }
}
