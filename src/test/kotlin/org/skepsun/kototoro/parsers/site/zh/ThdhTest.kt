package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * THDH 离线测试。核心断言：播放地址从「详情页主封面目录」推导，页面上的播放页（游客一律被拦）从不访问；
 * m3u8 探测先主机后镜像，且只用主贴目录，不会串到相关推荐的作品。
 */
class ThdhTest {

    @Test
    fun `list page yields play links and paged urls`() = runBlocking {
        val context = offlineContext()
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val items = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf(PLAYER, PLAYER_VR), items.map { it.publicUrl })
        assertEquals(
            listOf("SONE-614 新人NO.1 STYLE 最強ヒロイン瀬戸環奈AVデビュー", "VRKM-802 【VR】天井特化アングルVR-cd1"),
            items.map { it.title },
        )
        assertEquals("https://cdn-a.example/20250424/SGWtbKjn/1.jpg", items[0].coverUrl)
        assertEquals("https://cdn-b.example/20261204/Z88ZoYsE/1.jpg", items[1].coverUrl)
        assertEquals(listOf(listPage(1)), context.requests)

        val second = parser.getList(items.size, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("第2页作品A", "第2页作品B"), second.map { it.title })
        assertEquals(listPage(2), context.requests.last())
    }

    @Test
    fun `sort order maps to site by-slug`() = runBlocking {
        val context = offlineContext(
            extra = mapOf(
                sortPage("hits", "34") to "thdh/list.html",
                sortPage("score", "34") to "thdh/list.html",
            ),
        )
        val parser = context.newParserInstance(ContentParserSource.THDH)
        parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(context.requests.single().contains("/by/hits/id/34/"), context.requests.toString())

        val rating = offlineContext(
            extra = mapOf(sortPage("score", "34") to "thdh/list.html"),
        )
        rating.newParserInstance(ContentParserSource.THDH).getList(0, SortOrder.RATING, ContentListFilter.EMPTY)
        assertTrue(rating.requests.single().contains("/by/score/id/34/"), rating.requests.toString())
    }

    @Test
    fun `tags year and letter build the catalog path`() = runBlocking {
        val context = offlineContext(
            extra = mapOf("$ORIGIN/index.php/vod/show/id/40/year/2020-2025/page/1.html" to "thdh/list.html"),
        )
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val filter = ContentListFilter(
            tags = setOf(ContentTag("日本有码", "cat:40", ContentParserSource.THDH)),
            yearFrom = 2020,
            yearTo = 2025,
        )
        parser.getList(0, SortOrder.UPDATED, filter)
        val url = context.requests.single()
        assertTrue(url.contains("/id/40"), url)
        assertTrue(url.contains("/year/2020-2025"), url)

        val letter = offlineContext(
            extra = mapOf("$ORIGIN/index.php/vod/show/id/34/letter/S/page/1.html" to "thdh/list.html"),
        )
        letter.newParserInstance(ContentParserSource.THDH).getList(
            0,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("S", "letter:S", ContentParserSource.THDH))),
        )
        assertTrue(letter.requests.single().contains("/letter/S"), letter.requests.toString())
    }

    @Test
    fun `search uses wd path and drops blank results`() = runBlocking {
        val context = offlineContext(extra = mapOf(SEARCH_EMPTY to "thdh/search-empty.html"))
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val empty = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = "zzqqxx"))
        assertTrue(empty.isEmpty(), "空搜索结果不能返回推荐内容")
        assertTrue(context.requests.single().startsWith(SEARCH_URL), context.requests.toString())

        val hit = offlineContext(extra = mapOf(SEARCH_HIT to "thdh/list.html"))
        val found = hit.newParserInstance(ContentParserSource.THDH)
            .getList(0, SortOrder.UPDATED, ContentListFilter(query = "巨乳"))
        assertEquals(listOf(PLAYER, PLAYER_VR), found.map { it.publicUrl })
    }

    @Test
    fun `search combines with category and sort`() = runBlocking {
        val combined = "$ORIGIN/index.php/vod/search/wd/%E5%B7%A8%E4%B9%B3/by/hits/class/%E6%97%A5%E6%9C%AC%E6%9C%89%E7%A0%81/id/40/page/1.html"
        val context = offlineContext(extra = mapOf(combined to "thdh/list.html"))
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val items = parser.getList(
            0,
            SortOrder.POPULARITY,
            ContentListFilter(
                query = "巨乳",
                tags = setOf(ContentTag("日本有码", "cat:40", ContentParserSource.THDH)),
            ),
        )
        assertEquals(listOf(PLAYER, PLAYER_VR), items.map { it.publicUrl })
        assertEquals(combined, context.requests.single())
    }

    @Test
    fun `details expose poster, tags, authors and the single episode`() = runBlocking {
        val context = offlineContext(extra = mapOf(DETAIL to "thdh/detail.html"))
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val content = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(content)
        assertEquals("SONE-614 新人NO.1 STYLE 最強ヒロイン瀬戸環奈AVデビュー", details.title)
        assertEquals("https://cdn-a.example/20250424/SGWtbKjn/1.jpg", details.largeCoverUrl)
        assertEquals(
            setOf("cat:39", "cat:49"),
            details.tags.map { it.key }.toSet(),
        )
        assertEquals(setOf("瀬戸環奈"), details.authors)
        val chapters = requireNotNull(details.chapters)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters.single().number)
        assertEquals("线路 1", chapters.single().branch)
    }

    @Test
    fun `playback resolves m3u8 from the poster directory without touching the gated play page`() = runBlocking {
        val context = offlineContext(
            extra = mapOf(
                DETAIL to "thdh/detail.html",
                PLAYER to "thdh/gated.html",
                "https://cdn-a.example/20250424/SGWtbKjn/index.m3u8" to "thdh/playlist.m3u8",
            ),
        )
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val chapter = runBlocking { chapterOf(parser, PLAYER) }
        val page = parser.getPages(chapter).single()
        assertEquals("https://cdn-a.example/20250424/SGWtbKjn/index.m3u8", parser.getPageUrl(page))
        assertEquals(PLAYER, page.preview)
        // 播放页被拦是常态，解析器不该请求它
        assertTrue(PLAYER !in context.requests, context.requests.toString())
        assertEquals(
            listOf(DETAIL, "https://cdn-a.example/20250424/SGWtbKjn/index.m3u8"),
            context.requests,
        )
    }

    @Test
    fun `dead poster host falls back to a mirror host with the same directory`() = runBlocking {
        val context = offlineContext(
            extra = mapOf(
                DETAIL to "thdh/detail-mirror.html",
                DEAD_COVER_INDEX to "thdh/not-found.html",
                MIRROR_COVER_INDEX to "thdh/playlist.m3u8",
            ),
            responseCodes = mapOf(DEAD_COVER_INDEX to 404),
        )
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val content = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(content)
        val chapter = requireNotNull(details.chapters).single()
        val page = parser.getPages(chapter).single()
        assertEquals(MIRROR_COVER_INDEX, parser.getPageUrl(page))
        // 主机变了、目录没变，才不会播到别的作品
        assertTrue(parser.getPageUrl(page).contains("/20250425/mirror01/"))
        assertTrue(resolutionOrder(context.requests).containsAll(listOf(DEAD_COVER_INDEX, MIRROR_COVER_INDEX)))
    }

    @Test
    fun `missing m3u8 everywhere reports the poster directory`() = runBlocking {
        val context = offlineContext(
            extra = mapOf(
                DETAIL to "thdh/detail.html",
                "https://cdn-a.example/20250424/SGWtbKjn/index.m3u8" to "thdh/not-found.html",
                "https://cdn-a.example/20250424/SGWtbKjn/2000kb/hls/index.m3u8" to "thdh/not-found.html",
            ),
            responseCodes = mapOf(
                "https://cdn-a.example/20250424/SGWtbKjn/index.m3u8" to 404,
                "https://cdn-a.example/20250424/SGWtbKjn/2000kb/hls/index.m3u8" to 404,
            ),
        )
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val chapter = chapterOf(parser, PLAYER)
        val error = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.message.orEmpty().contains("/20250424/SGWtbKjn/"), error.message.toString())
    }

    @Test
    fun `membership gate on the detail page still requires auth`() = runBlocking {
        val context = offlineContext(extra = mapOf(DETAIL to "thdh/gated.html"))
        val parser = context.newParserInstance(ContentParserSource.THDH)
        val chapter = chapterOf(parser, PLAYER)
        val error = assertThrows(AuthRequiredException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        assertEquals(ContentParserSource.THDH, error.source)
    }

    private suspend fun chapterOf(parser: org.skepsun.kototoro.parsers.ContentParser, playUrl: String) =
        org.skepsun.kototoro.parsers.model.ContentChapter(
            id = 1L,
            title = "第1集",
            number = 1f,
            volume = 0,
            url = playUrl.removePrefix(ORIGIN),
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.THDH,
        )

    private fun resolutionOrder(requests: List<String>): List<String> =
        requests.filter { it.startsWith("https://cdn-") && it.contains("/20250425/mirror01/") }

    private fun offlineContext(
        extra: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
    ) = OfflineContentLoaderContext(
        fixtures = listOf(
            listPage(1) to "thdh/list.html",
            listPage(2) to "thdh/list-page2.html",
        ).toMap() + extra,
        responseCodes = responseCodes,
    )

    private companion object {
        const val ORIGIN = "https://thdh.cc"
        const val PLAYER = ORIGIN + "/index.php/vod/play/id/157630/sid/1/nid/1.html"
        const val PLAYER_VR = ORIGIN + "/index.php/vod/play/id/212431/sid/1/nid/1.html"
        const val DETAIL = ORIGIN + "/index.php/vod/detail/id/157630.html"
        const val SEARCH_URL = ORIGIN + "/index.php/vod/search/wd/"
        const val SEARCH_EMPTY = SEARCH_URL + "zzqqxx/page/1.html"
        const val SEARCH_HIT = SEARCH_URL + "%E5%B7%A8%E4%B9%B3/page/1.html"
        const val DEAD_COVER_INDEX = "https://cdn-dead.example/20250425/mirror01/index.m3u8"
        const val MIRROR_COVER_INDEX = "https://cdn-a.example/20250425/mirror01/index.m3u8"

        fun listPage(page: Int) = "$ORIGIN/index.php/vod/show/id/34/page/$page.html"

        fun sortPage(slug: String, category: String) =
            "$ORIGIN/index.php/vod/show/by/$slug/id/$category/page/1.html"
    }
}
