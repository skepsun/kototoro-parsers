package org.skepsun.kototoro.parsers.util

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * WP-Script 主题的搜索命中数判定。
 *
 * 结构取自 CosXplay / XAnimu 线上搜索页（用户另存）：
 * `<body class="search search-results ...">` + `<div class="top-h1"><h1>huge tits Porn (299 Videos)</h1></div>`
 * + `<div class="video-loop">` 结果网格。无命中时标题数字变 0，且卡片网格里会换成推荐作品。
 */
class WpScriptUtilsTest {

    private fun page(bodyClasses: String, header: String): org.jsoup.nodes.Document = Jsoup.parse(
        """
        <html><body class="$bodyClasses">
          <div id="content">
            <div class="hero"><div class="top-all"><div class="top-h1"><h1>$header</h1></div></div></div>
            <div class="container"><div class="video-loop">
              <div class="video-block"><a class="thumb" href="/1234-random-rec/"><img class="video-img"/></a><span class="title">rec</span></div>
            </div></div>
          </div>
        </body></html>
        """.trimIndent(),
        "https://cosxplay.com/?s=huge+tits",
    )

    @Test
    fun `hit count is read from the results header`() {
        assertEquals(299, page("search search-results", "huge tits Porn (299 Videos)").wpScriptSearchHitCount())
        assertEquals(1299, page("search search-results", "a Porn (1,299 Videos)").wpScriptSearchHitCount())
        assertEquals(1, page("search search-results", "a Porn (1 Video)").wpScriptSearchHitCount())
    }

    @Test
    fun `hit count tolerates templates without parentheses`() {
        assertEquals(0, page("search search-results", "0 Videos").wpScriptSearchHitCount())
    }

    @Test
    fun `zero hits are detected`() {
        val zero = page("search search-results", "zzzz Porn (0 Videos)")
        assertTrue(zero.wpScriptSearchHasNoHits())
        assertFalse(page("search search-results", "huge tits Porn (299 Videos)").wpScriptSearchHasNoHits())
    }

    @Test
    fun `wordpress no-results body class is enough on its own`() {
        val noResults = page("search search-no-results", "zzzz")
        assertNull(noResults.wpScriptSearchHitCount())
        assertTrue(noResults.wpScriptSearchHasNoHits())
    }

    @Test
    fun `unknown markup keeps the previous behaviour`() {
        val browse = Jsoup.parse("<html><body class=\"home\"><h1>Cosplay porn</h1></body></html>")
        assertNull(browse.wpScriptSearchHitCount())
        assertFalse(browse.wpScriptSearchHasNoHits())
    }
}
