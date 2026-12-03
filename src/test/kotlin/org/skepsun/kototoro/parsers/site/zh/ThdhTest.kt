package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.SortOrder

class ThdhTest {

    @Test
    fun `home cards resolve both playback routes without requesting a detail page`() = runBlocking {
        val context = offlineContext()
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val items = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(listOf(FREE_PLAYER, PLAYER), items.map { it.publicUrl })
        assertEquals(listOf("免费测试视频", "测试视频"), items.map { it.title })
        assertEquals("https://thdh.cc/upload/list-cover.jpg", items[1].coverUrl)

        for (item in items) {
            val chapter = requireNotNull(parser.getDetails(item).chapters).single()
            assertEquals(item.url, chapter.url)
            val page = parser.getPages(chapter).single()
            assertEquals("https://media.example/42/index.m3u8?token=fixture", parser.getPageUrl(page))
            assertEquals(item.publicUrl, page.preview)
        }
        assertEquals(listOf(HOME, FREE_PLAYER, PLAYER), context.requests)
    }

    @Test
    fun `previously saved detail links still load episodes`() = runBlocking {
        val context = offlineContext()
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val content = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter.EMPTY).last()
        val details = parser.getDetails(content.copy(url = DETAIL_PATH, publicUrl = DETAIL))
        assertEquals("测试视频详情", details.title)
        assertEquals("https://images.example/42/cover.jpg", details.coverUrl)
        val chapters = requireNotNull(details.chapters)
        assertEquals(listOf("第一集", "第二集"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f), chapters.map { it.number })

        val page = parser.getPages(chapters.first()).single()
        assertEquals("https://media.example/42/index.m3u8?token=fixture", parser.getPageUrl(page))
        assertEquals(PLAYER, page.preview)
        assertEquals(listOf(HOME, DETAIL, PLAYER), context.requests)
    }

    @Test
    fun `membership prompt stops playback resolution`() {
        assertAccessDenied(url = FREE_PLAYER, playerFixture = "gated.html", status = 200)
    }

    @Test
    fun `HTTP forbidden stops playback resolution`() {
        assertAccessDenied(url = PLAYER, playerFixture = "player.html", status = 403)
    }

    private fun assertAccessDenied(url: String, playerFixture: String, status: Int) {
        val context = offlineContext(url, playerFixture, status)
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val chapter = runBlocking {
            val content = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter.EMPTY).single { it.publicUrl == url }
            requireNotNull(parser.getDetails(content).chapters).single()
        }
        val error = assertThrows(AuthRequiredException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        assertEquals(ContentParserSource.THDH, error.source)
        assertEquals(listOf(HOME, url), context.requests)
    }

    private fun offlineContext(
        url: String = PLAYER,
        playerFixture: String = "player.html",
        status: Int = 200,
    ) = OfflineContentLoaderContext(
        fixtures = mapOf(
            HOME to "thdh/home.html",
            DETAIL to "thdh/detail.html",
            PLAYER to "thdh/player.html",
            FREE_PLAYER to "thdh/player.html",
            url to "thdh/$playerFixture",
        ),
        responseCodes = mapOf(url to status),
    )

    private companion object {
        const val ORIGIN = "https://thdh.cc"
        const val HOME = ORIGIN + "/index.php/index/home/home.html"
        const val DETAIL_PATH = "/index.php/vod/detail/id/42.html"
        const val DETAIL = ORIGIN + DETAIL_PATH
        const val PLAYER = ORIGIN + "/index.php/vod/play/id/42/sid/1/nid/1.html"
        const val FREE_PLAYER = ORIGIN + "/index.php/vod/free/id/43/sid/1/nid/1.html?from=home"
    }
}
