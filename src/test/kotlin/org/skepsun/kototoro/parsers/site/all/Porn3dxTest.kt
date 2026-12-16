package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

class Porn3dxTest {

    private val parser = Porn3dx(
        OfflineContentLoaderContext(
            mapOf("https://porn3dx.com/post/1/test" to "porn3dx/post_video.html"),
        ),
    )

    @Test
    fun `video page reads og video meta`() = runBlocking {
        val chapter = ContentChapter(
            id = 1L,
            url = "/post/1/test",
            title = "Watch",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)
        assertEquals(
            listOf("https://m.porn3dx.com/media/test/hls-v5/master.m3u8"),
            pages.map { it.url },
        )
    }

    @Test
    fun `image list uses gallery api pagination and local ai filter`() = runBlocking {
        val listPage1 = "https://porn3dx.com/api/explore?type=gallery&sort=trending&page=1"
        val listPage2 = "https://porn3dx.com/api/explore?type=gallery&sort=latest&page=2"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listPage1 to "porn3dx/explore_gallery.json",
                listPage2 to "porn3dx/explore_gallery.json",
            ),
        )
        val parser = Porn3dxImage(context)

        assertEquals(
            setOf(
                SortOrder.UPDATED,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_MONTH,
            ),
            parser.availableSortOrders,
        )
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(30, parser.pageSize)
        assertFalse(parser.filterCapabilities.isSearchWithFiltersSupported)

        val first = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf("Sample Gallery", "AI Gallery"), first.map { it.title })
        assertEquals(listOf("/post/7/sample", "/post/8/ai-sample"), first.map { it.url })
        assertEquals(
            listOf(
                "https://m.porn3dx.com/media/gallery/thumb.jpg",
                "https://m.porn3dx.com/media/ai/thumb.jpg",
            ),
            first.map { it.coverUrl },
        )
        assertEquals(setOf("image"), first.first().tags.map { it.key }.toSet())
        assertEquals(setOf("ai-generated", "image"), first.last().tags.map { it.key }.toSet())

        val aiOnly = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(tags = setOf(ContentTag("AI Generated", "ai:ai_only", parser.source))),
        )
        assertEquals(listOf("AI Gallery"), aiOnly.map { it.title })

        val withoutAi = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(tags = setOf(ContentTag("Original", "ai:hide_ai", parser.source))),
        )
        assertEquals(listOf("Sample Gallery"), withoutAi.map { it.title })

        val second = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(2, second.size)
        assertEquals(
            listOf(listPage1, listPage1, listPage1, listPage2),
            context.requests,
        )
    }

    @Test
    fun `search and tag filters use their native json endpoints`() = runBlocking {
        val searchPage1 = "https://porn3dx.com/api/search/posts?q=sample+test&type=gallery&sort=latest&page=1"
        val searchEmpty = "https://porn3dx.com/api/search/posts?q=missing&type=gallery&sort=latest&page=1"
        val searchContext = OfflineContentLoaderContext(
            fixtures = mapOf(
                searchPage1 to "porn3dx/search_gallery.json",
                searchEmpty to "porn3dx/search_empty.json",
            ),
        )
        val searchParser = Porn3dxImage(searchContext)

        val results = searchParser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "sample test"),
        )
        assertEquals(listOf("Sample Gallery"), results.map { it.title })
        assertEquals(setOf("Sample Author"), results.single().authors)
        assertTrue(
            searchParser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "missing")).isEmpty(),
        )
        assertEquals(listOf(searchPage1, searchEmpty), searchContext.requests)

        val tagPage = "https://porn3dx.com/tag/picture"
        val tagApi = "https://porn3dx.com/api/explore?tagId=719&type=gallery&sort=latest&page=1"
        val tagContext = OfflineContentLoaderContext(
            fixtures = mapOf(
                tagPage to "porn3dx/tag_picture.html",
                tagApi to "porn3dx/explore_gallery.json",
            ),
        )
        val tagParser = Porn3dxImage(tagContext)
        val tagFilter = ContentListFilter(
            tags = setOf(ContentTag("Picture", "picture", tagParser.source)),
        )

        val tagResults = tagParser.getListPage(1, SortOrder.UPDATED, tagFilter)
        assertEquals(listOf("Sample Gallery", "AI Gallery"), tagResults.map { it.title })
        assertEquals(listOf(tagPage, tagApi), tagContext.requests)
    }

    @Test
    fun `sort orders map to site query values`() = runBlocking {
        val sorts = listOf(
            SortOrder.POPULARITY to "trending",
            SortOrder.UPDATED to "latest",
            SortOrder.POPULARITY_WEEK to "week",
            SortOrder.POPULARITY_MONTH to "month",
        )
        val urls = sorts.map { (_, sort) ->
            "https://porn3dx.com/api/explore?type=gallery&sort=$sort&page=1"
        }
        val context = OfflineContentLoaderContext(
            fixtures = urls.associateWith { "porn3dx/explore_gallery.json" },
        )
        val parser = Porn3dxImage(context)

        for ((order, _) in sorts) {
            parser.getListPage(1, order, ContentListFilter.EMPTY)
        }
        assertEquals(urls, context.requests)
    }

    @Test
    fun `image detail extracts all media from the nextjs payload`() = runBlocking {
        val listPage = "https://porn3dx.com/api/explore?type=gallery&sort=trending&page=1"
        val detailPage = "https://porn3dx.com/post/7/sample"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listPage to "porn3dx/explore_gallery.json",
                detailPage to "porn3dx/post_gallery.html",
            ),
        )
        val parser = Porn3dxImage(context)
        val item = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)
        assertEquals("Sample Gallery", details.title)
        assertEquals("Sample gallery description", details.description)
        assertEquals("https://m.porn3dx.com/media/gallery/1.jpg", details.coverUrl)

        val chapter = requireNotNull(details.chapters).single()
        assertEquals("/post/7/sample", chapter.url)
        assertEquals(
            listOf(
                "https://m.porn3dx.com/media/gallery/1.jpg",
                "https://m.porn3dx.com/media/gallery/2.jpg",
            ),
            parser.getPages(chapter).map { it.url },
        )
    }
}
