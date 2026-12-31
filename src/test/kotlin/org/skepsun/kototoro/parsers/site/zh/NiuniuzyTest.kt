package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

class NiuniuzyTest {
    private val base = "https://api.niuniuzy.me"
    private val search = "$base/index.php/vod/search.html?wd=test"
    private val filter = ContentListFilter(query = "test")

    @Test
    fun `actual verification page requests manual action at the search URL`() {
        val ctx = OfflineContentLoaderContext(mapOf(search to "niuniuzy/challenge.html"))
        val expected = IllegalStateException("user action needed")
        ctx.browserActionError = { expected }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { Niuniuzy(ctx).getList(0, SortOrder.NEWEST, filter) }
        }
        assertSame(expected, error)
        assertEquals(listOf(search), ctx.browserActions)
        assertEquals(listOf(search), ctx.requests)
    }

    @Test
    fun `a host without a browser shows a useful verification message`() {
        val ctx = OfflineContentLoaderContext(mapOf(search to "niuniuzy/challenge.html"))
        val error = assertThrows(ParseException::class.java) {
            runBlocking { Niuniuzy(ctx).getList(0, SortOrder.NEWEST, filter) }
        }
        assertEquals("牛牛资源：请在浏览器中完成搜索验证后重试", error.shortMessage)
        assertEquals(search, error.url)
    }

    @Test
    fun `empty result and end of pagination never request verification or recommendations`() = runBlocking {
        val next = "$search&page=2"
        val ctx = OfflineContentLoaderContext(mapOf(search to "niuniuzy/empty.html", next to "niuniuzy/last_page.html"))
        val parser = Niuniuzy(ctx)
        assertEquals(0, parser.getListPage(1, SortOrder.NEWEST, filter).size)
        assertEquals(0, parser.getListPage(2, SortOrder.NEWEST, filter).size)
        assertEquals(emptyList<String>(), ctx.browserActions)
        assertEquals(listOf(search, next), ctx.requests)
    }

    @Test
    fun `unexpected HTML is a parse error not an empty result or captcha`() {
        val ctx = OfflineContentLoaderContext(mapOf(search to "niuniuzy/unknown.html"))
        val error = assertThrows(ParseException::class.java) {
            runBlocking { Niuniuzy(ctx).getList(0, SortOrder.NEWEST, filter) }
        }
        assertEquals("牛牛资源：无法识别搜索结果页面", error.shortMessage)
        assertEquals(emptyList<String>(), ctx.browserActions)
    }

    @Test
    fun `a title mentioning verification is a regular search hit enriched by the API`() = runBlocking {
        val detail = "$base/api.php/provide/vod/?ac=detail&ids=42"
        val ctx = OfflineContentLoaderContext(mapOf(search to "niuniuzy/match.html", detail to "niuniuzy/detail.json"))
        assertEquals("系统安全验证", Niuniuzy(ctx).getList(0, SortOrder.NEWEST, filter).single().title)
        assertEquals(listOf(search, detail), ctx.requests)
        assertEquals(emptyList<String>(), ctx.browserActions)
    }
}
