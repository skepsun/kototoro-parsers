package org.skepsun.kototoro.parsers.site.zh

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*

class DdysTest {
    private val parser = Ddys(ContentLoaderContextMock)

    @Test
    fun `parses list cards and ignores unrelated articles`() {
        val doc = Jsoup.parse("""
            <main><article class="post-box"><div class="post-box-image" style="background-image: url(https://img.example/cover.jpg)"></div>
            <h2 class="post-box-title"><a href="https://ddys.app/show/">作品</a></h2></article>
            <article><a href="/recommend/">推荐</a></article></main>
        """.trimIndent(), "https://ddys.app/")
        val items = parser.parseCards(doc)
        assertEquals(1, items.size)
        assertEquals("/show/", items.single().url)
        assertEquals("https://img.example/cover.jpg", items.single().coverUrl)
    }

    @Test
    fun `parses search results and empty searches`() {
        val result = Jsoup.parse("""<main><article class="post type-post"><h2 class="post-title"><a href="https://ddys.app/loki/">洛基</a></h2></article></main>""", "https://ddys.app/")
        assertEquals("洛基", parser.parseCards(result).single().title)
        val empty = Jsoup.parse("<main><h1>未有发现</h1></main>")
        assertEquals(emptyList<Any>(), parser.parseCards(empty))
    }

    @Test
    fun `detail tag archive retains tag on later pages`() {
        assertEquals("https://ddys.app/tag/comedy/", parser.archiveUrl("/tag/comedy/", 1))
        assertEquals("https://ddys.app/tag/comedy/page/2/", parser.archiveUrl("/tag/comedy/", 2))
        assertEquals("https://ddys.app/category/anime/page/2/", parser.archiveUrl("/category/anime/", 2))
    }

    @Test
    fun `discovery sorts and combines filters`() {
        val mappings = mapOf(
            SortOrder.UPDATED to "modified", SortOrder.ADDED to "published", SortOrder.NEWEST to "year",
            SortOrder.RATING to "score", SortOrder.POPULARITY_WEEK to "heat_desc", SortOrder.POPULARITY to "heat_all_desc",
        )
        val filter = ContentListFilter(
            tags = setOf(ContentTag("动画", "categories[]:90", parser.source), ContentTag("日本", "regions[]:日本", parser.source)),
            yearFrom = 2020, yearTo = 2025,
        )
        mappings.forEach { (order, value) ->
            val url = parser.discoverUrl(2, order, filter).toHttpUrl()
            assertEquals(value, url.queryParameter("sort"))
            assertEquals("2", url.queryParameter("pg"))
            assertEquals("90", url.queryParameter("categories[]"))
            assertEquals("日本", url.queryParameter("regions[]"))
            assertEquals("2020", url.queryParameter("year_min"))
            assertEquals("2025", url.queryParameter("year_max"))
        }
    }

    @Test
    fun `discovery cards and filter groups are parsed`() {
        val doc = Jsoup.parse("""
            <form id="ddys-discover-form"><label><input type="checkbox" name="categories[]" value="90"><span>动画</span></label>
            <label><input type="checkbox" name="regions[]" value="日本"><span>日本</span></label></form>
            <main><article class="ddys-discover-card"><a class="ddys-discover-poster"><img src="https://example.com/a.jpg"></a>
            <h2><a href="https://ddys.app/show/">作品</a></h2></article></main>
        """.trimIndent(), "https://ddys.app/")
        assertEquals(setOf("categories[]:90", "regions[]:日本"), parser.parseFilters(doc).availableTags.map { it.key }.toSet())
        assertEquals("https://example.com/a.jpg", parser.parseCards(doc).single().coverUrl)
    }

    @Test
    fun `parses episodes across seasons with stable chapter addresses`() {
        val doc = Jsoup.parse("""
            <script class="ddys-playlist-data" type="application/json">{"seasons":[
              {"season":1,"tracks":[{"episode":1,"title":"1","src":"https://example.com/1.mp4"},
                                    {"episode":2,"title":"2","src":"https://example.com/2.mp4"}]},
              {"season":2,"tracks":[{"episode":1,"title":"1","src":"https://example.com/2.mp4"}]}
            ]}</script>
        """.trimIndent())
        val chapters = parser.parseChapters(doc, "/show/")
        assertEquals(listOf(1, 1, 2), chapters.map { it.volume })
        assertEquals(listOf(1f, 2f, 1f), chapters.map { it.number })
        assertEquals(listOf("/show/#ddys-0-0", "/show/#ddys-0-1", "/show/#ddys-1-0"), chapters.map { it.url })
        assertEquals(3, chapters.map { it.id }.distinct().size)
    }

    @Test
    fun `detail extracts metadata from first subject`() {
        val doc = Jsoup.parse("""
            <h1 class="post-title">作品</h1>
            <div class="meta_categories"><a href="/category/anime/">动画</a></div>
            <div class="doulist-item"><div class="doulist-subject">
            <div class="post"><img src="/poster.jpg"></div><div class="rating"><span class="rating_nums">8.5</span></div>
            <div class="abstract">又名: 别名一 / Alias<br>导演: 导演一 / 导演二<br>简介: 剧情简介</div>
            </div></div>
            <script class="ddys-playlist-data" type="application/json">{"seasons":[{"season":1,"tracks":[{"episode":1}]}]}</script>
        """.trimIndent(), "https://ddys.app/")
        val card = parser.parseCards(Jsoup.parse("""<main><article class="post"><h2 class="post-title"><a href="/show/">作品</a></h2></article></main>""", "https://ddys.app/")).single()
        val details = parser.parseDetails(doc, card)
        assertEquals(setOf("别名一", "Alias"), details.altTitles)
        assertEquals(setOf("导演一", "导演二"), details.authors)
        assertEquals("https://ddys.app/poster.jpg", details.coverUrl)
        assertEquals(0.85f, details.rating)
        assertEquals("剧情简介", details.description)
        assertEquals("动画", details.tags.single().title)
        assertEquals(1, details.chapters?.size)
    }

    @Test
    fun `missing playlist reports parse error`() {
        assertThrows(ParseException::class.java) { parser.parseChapters(Jsoup.parse(""), "/show/") }
    }
}
