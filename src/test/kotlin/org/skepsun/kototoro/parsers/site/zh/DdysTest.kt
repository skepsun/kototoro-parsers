package org.skepsun.kototoro.parsers.site.zh

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException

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
    fun `parses episodes across seasons with stable chapter addresses`() {
        val doc = Jsoup.parse("""
            <script class="ddys-playlist-data" type="application/json">{"seasons":[
              {"season":1,"tracks":[{"episode":1,"title":"1","src":"https://example.com/1.mp4"}]},
              {"season":2,"tracks":[{"episode":1,"title":"1","src":"https://example.com/2.mp4"}]}
            ]}</script>
        """.trimIndent())
        val chapters = parser.parseChapters(doc, "/show/")
        assertEquals(listOf(2, 1), chapters.map { it.volume })
        assertEquals("/show/#ddys-1-0", chapters.first().url)
        assertEquals(2, chapters.map { it.id }.distinct().size)
    }

    @Test
    fun `missing playlist reports parse error`() {
        assertThrows(ParseException::class.java) { parser.parseChapters(Jsoup.parse(""), "/show/") }
    }
}
