package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import java.net.URLEncoder

/**
 * 离线夹具测试：包子漫画 2026-12 镜像站的列表、搜索、详情与阅读页。
 */
internal class BaozimhTest {

    private val listUrl =
        "https://cn.webmota.com/api/bzmhq/amp_comic_list?filter=*&region=all&type=all&state=all&limit=36&page=1"
    private val classifyUrl = "https://cn.webmota.com/classify"
    private val detailUrl = "https://cn.webmota.com/comic/jianzunguilai-bigalico"
    private val chapterUrl =
        "https://cn.webmota.com/user/page_direct?comic_id=jianzunguilai-bigalico_yq6j54&section_slot=0&chapter_slot=0"
    private val chapterPageUrl =
        "https://cn.webmota.com/comic/chapter/jianzunguilai-bigalico_yq6j54/0_0.html"

    @Test
    fun `default domain is a working mirror and list parses`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(listUrl to "baozimh/list.json"))
        val parser = Baozimh(context)

        assertEquals("webmota.com", parser.configKeyDomain.defaultValue)
        assertEquals(
            listOf("webmota.com", "kukuc.co", "twmanga.com", "dinnerku.com", "bzmgcn.com", "baozimhcn.com", "baozimh.com"),
            parser.configKeyDomain.presetValues.toList(),
        )

        val items = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertEquals(2, items.size)
        assertEquals("剑尊归来", items[0].title)
        assertEquals("https://cn.webmota.com/comic/jianzunguilai-bigalico", items[0].url)
        assertEquals("https://cn.webmota.com/comic/jianzunguilai-bigalico", items[0].publicUrl)
        assertEquals("https://static-tw.baozimh.com/cover/jianzunguilai-bigalico.jpg", items[0].coverUrl)
        assertEquals(setOf("Bigalico"), items[0].authors)
        assertEquals(ContentParserSource.BAOZIMH, items[0].source)
        assertEquals(listOf(listUrl), context.requests)
    }

    @Test
    fun `search parses result cards and stops after first page`() = runBlocking {
        val query = "剑尊归来"
        val searchUrl = "https://cn.webmota.com/search?q=" +
            URLEncoder.encode(query, Charsets.UTF_8.name())
        val context = OfflineContentLoaderContext(mapOf(searchUrl to "baozimh/search.html"))
        val parser = Baozimh(context)
        val filter = ContentListFilter(query = query)

        val items = parser.getListPage(1, SortOrder.POPULARITY, filter)

        assertEquals(1, items.size)
        assertEquals("剑尊归来", items.single().title)
        assertEquals("https://cn.webmota.com/comic/jianzunguilai-bigalico", items.single().url)
        assertEquals(
            "https://static-tw.baozimh.com/cover/jianzunguilai-bigalico.jpg?w=285&h=375&q=100",
            items.single().coverUrl,
        )
        assertTrue(parser.getListPage(2, SortOrder.POPULARITY, filter).isEmpty())
        assertEquals(listOf(searchUrl), context.requests)
    }

    @Test
    fun `classify page provides filter tags`() = runBlocking {
        val parser = Baozimh(OfflineContentLoaderContext(mapOf(classifyUrl to "baozimh/classify.html")))

        val options = parser.getFilterOptions()

        assertEquals(
            setOf("恋爱", "古风", "热血", "其它"),
            options.availableTags.mapTo(linkedSetOf()) { it.title },
        )
        assertEquals(setOf(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)
    }

    @Test
    fun `details map mirror chapters and simplified state`() = runBlocking {
        val parser = Baozimh(
            OfflineContentLoaderContext(
                mapOf(
                    detailUrl to "baozimh/detail.html",
                    classifyUrl to "baozimh/classify.html",
                ),
            ),
        )
        val manga = Content(
            id = 1L,
            title = "剑尊归来",
            altTitles = emptySet(),
            url = detailUrl,
            publicUrl = detailUrl,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser.source,
        )

        val details = parser.getDetails(manga)

        assertEquals(ContentState.ONGOING, details.state)
        assertEquals("剑尊大战魔尊后同归于尽，百年后重生为落魄小乞丐。", details.description)
        assertEquals(listOf("第1话", "第2话", "第3话"), details.chapters?.map { it.title })
        assertEquals(
            listOf(
                chapterUrl,
                "https://cn.webmota.com/user/page_direct?comic_id=jianzunguilai-bigalico_yq6j54&section_slot=0&chapter_slot=1",
                "https://cn.webmota.com/user/page_direct?comic_id=jianzunguilai-bigalico_yq6j54&section_slot=0&chapter_slot=2",
            ),
            details.chapters?.map { it.url },
        )
        assertTrue(details.tags.mapTo(linkedSetOf()) { it.title }.containsAll(listOf("热血", "古风")))
    }

    @Test
    fun `chapter pages use mirror URL and direct image nodes`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(chapterPageUrl to "baozimh/chapter.html"))
        val parser = Baozimh(context)
        val chapter = ContentChapter(
            id = 1L,
            title = "第1话",
            number = 1f,
            volume = 0,
            url = chapterUrl,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)

        assertEquals(
            listOf(
                "https://s1.bzcdn.net/scomic/jianzunguilai-bigalico/0/0/1.jpg",
                "https://s2.bzcdn.net/scomic/jianzunguilai-bigalico/0/0/2.jpg",
            ),
            pages.map { it.url },
        )
        assertEquals(listOf(chapterPageUrl), context.requests)
    }

    @Test
    fun `chapter pages still accept the old wrapped image markup`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(chapterPageUrl to "baozimh/chapter_wrapped.html"))
        val parser = Baozimh(context)
        val chapter = ContentChapter(
            id = 1L,
            title = "第1话",
            number = 1f,
            volume = 0,
            url = chapterUrl,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)

        assertEquals(
            listOf(
                "https://s1.bzcdn.net/scomic/jianzunguilai-bigalico/0/0/1.jpg",
                "https://s1.bzcdn.net/scomic/jianzunguilai-bigalico/0/0/2.jpg",
            ),
            pages.map { it.url },
        )
    }
}
