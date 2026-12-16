package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents

internal class PandadiuTest {

    private val listUrl = "https://www.pandadiu.com/list-30-1.html"
    private val detailUrl = "https://www.pandadiu.com/show-31-13498-1.html"

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/pandadiu/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun `configuration capabilities and filters match site`() = runBlocking {
        val parser = Pandadiu(OfflineContentLoaderContext())

        assertEquals("www.pandadiu.com", parser.configKeyDomain.defaultValue)
        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        assertFalse(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)
        assertTrue(parser.filterCapabilities.isSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(8, options.availableTags.size)
        assertEquals(
            setOf("30", "31", "75", "26", "65", "89", "66", "88"),
            options.availableTags.mapTo(linkedSetOf()) { it.key },
        )
        assertEquals(listOf("COS", "写真"), options.tagGroups.map { it.title })
        assertEquals(3, options.tagGroups[0].tags.size)
        assertEquals(5, options.tagGroups[1].tags.size)
        assertTrue(options.tagGroups.all { it.isExclusive })
        assertEquals(
            setOf("COS最新", "正片", "场照", "写真最新", "摄影", "国风", "JK制服", "Lolita"),
            options.availableTags.mapTo(linkedSetOf()) { it.title },
        )
        assertEquals(setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)

        assertEquals(listUrl, parser.listUrl(1, ContentListFilter.EMPTY))
        assertEquals(
            "https://www.pandadiu.com/list-31-2.html",
            parser.listUrl(
                page = 2,
                filter = ContentListFilter(
                    tags = setOf(ContentTag("正片", "31", parser.source)),
                ),
            ),
        )
        val detailTags = mapOf(
            "original:示例原作" to "示例原作",
            "character:示例角色" to "示例角色",
            "tag:示例标签" to "示例标签",
        )
        for ((key, title) in detailTags) {
            assertEquals(
                parser.searchUrl(title, 2),
                parser.listUrl(
                    page = 2,
                    filter = ContentListFilter(
                        tags = setOf(ContentTag(title, key, parser.source)),
                    ),
                ),
                "详情页标签应通过站内搜索查询: $key",
            )
        }
        assertEquals(
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=cos&page=1",
            parser.searchUrl("cos", 1),
        )
        assertEquals(
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=%E7%A4%BA%E4%BE%8B&page=2",
            parser.searchUrl("示例", 2),
        )

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertTrue(configKeys.contains(parser.configKeyDomain))
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertEquals("https://www.pandadiu.com/", parser.getRequestHeaders()["Referer"])
    }

    @Test
    fun `list parses main cards with relative urls and normalized covers`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(listUrl to "pandadiu/list.html"))
        val parser = Pandadiu(context)

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)

        assertEquals(2, items.size)
        val first = items[0]
        assertEquals("示例作品一", first.title)
        assertEquals("/show-31-13498-1.html", first.url)
        assertEquals("https://www.pandadiu.com/show-31-13498-1.html", first.publicUrl)
        assertEquals("https://www.pandadiu.com/uploadfile/2026/1213/sample-cover-1.jpg", first.coverUrl)
        assertEquals(ContentParserSource.PANDADIU, first.source)
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(ContentRating.SAFE, first.contentRating)
        assertEquals("示例作品二", items[1].title)
        assertEquals("/show-31-13390-1.html", items[1].url)
        assertEquals("https://www.pandadiu.com/uploadfile/2026/1213/sample-cover-2.jpg", items[1].coverUrl)
        assertEquals(listOf(listUrl), context.requests)

        val doc = Jsoup.parse(readFixture("list.html"), listUrl)
        assertEquals(298, parser.parseTotalPages(doc))
        val mirrorDoc = Jsoup.parse(readFixture("list.html"), "https://mirror.example/list-30-1.html")
        val mirrorItems = parser.parseListDoc(mirrorDoc)
        assertEquals(first.id, mirrorItems.first().id)
        assertEquals(first.url, mirrorItems.first().url)
    }

    @Test
    fun `category filter switches list channel`() = runBlocking {
        val categoryUrl = "https://www.pandadiu.com/list-31-1.html"
        val context = OfflineContentLoaderContext(mapOf(categoryUrl to "pandadiu/list.html"))
        val parser = Pandadiu(context)
        val filter = ContentListFilter(tags = setOf(ContentTag("正片", "31", parser.source)))

        val items = parser.getListPage(1, SortOrder.UPDATED, filter)

        assertEquals(2, items.size)
        assertEquals(listOf(categoryUrl), context.requests)
    }

    @Test
    fun `out of range page returns empty even when fixture still has cards`() = runBlocking {
        val page299Url = "https://www.pandadiu.com/list-30-299.html"
        val context = OfflineContentLoaderContext(
            mapOf(page299Url to "pandadiu/list-out-of-range.html"),
        )
        val parser = Pandadiu(context)

        assertTrue(parser.getListPage(299, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())

        val doc = Jsoup.parse(readFixture("list-out-of-range.html"), page299Url)
        assertEquals(298, parser.parseTotalPages(doc))
        assertEquals(1, parser.parseListDoc(doc, page = 298).size)
        assertTrue(parser.parseListDoc(doc, page = 299).isEmpty())
        assertEquals(listOf(page299Url), context.requests)
    }

    @Test
    fun `last page with current number only in span is not treated as out of range`() = runBlocking {
        val listLastPageUrl = "https://www.pandadiu.com/list-30-298.html"
        val searchLastPageUrl =
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=cos&page=2"
        val context = OfflineContentLoaderContext(
            mapOf(
                listLastPageUrl to "pandadiu/list-last-page.html",
                searchLastPageUrl to "pandadiu/search-last-page.html",
            ),
        )
        val parser = Pandadiu(context)

        val listDoc = Jsoup.parse(readFixture("list-last-page.html"), listLastPageUrl)
        assertEquals(298, parser.parseTotalPages(listDoc))
        assertEquals(1, parser.parseListDoc(listDoc, page = 298).size)
        val listItems = parser.getListPage(298, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(1, listItems.size)
        assertEquals("示例末页作品", listItems.single().title)

        val searchDoc = Jsoup.parse(readFixture("search-last-page.html"), searchLastPageUrl)
        assertEquals(2, parser.parseTotalPages(searchDoc))
        assertEquals(1, parser.parseSearchDoc(searchDoc, page = 2).size)
        val searchItems = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "cos"))
        assertEquals(1, searchItems.size)
        assertEquals("示例末页搜索结果 cos", searchItems.single().title)
        assertEquals(listOf(listLastPageUrl, searchLastPageUrl), context.requests)
    }

    @Test
    fun `search parses hits and returns empty for both garbage queries`() = runBlocking {
        val searchUrl =
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=cos&page=1"
        val garbageQueries = listOf("zzqxjvkwp", "qwertyuiop987654")
        val garbageUrls = garbageQueries.map { query ->
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=$query&page=1"
        }
        val fixtures = buildMap {
            put(searchUrl, "pandadiu/search-hit.html")
            garbageUrls.forEach { put(it, "pandadiu/search-empty.html") }
        }
        val context = OfflineContentLoaderContext(fixtures)
        val parser = Pandadiu(context)

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "cos"))

        assertEquals(2, hits.size)
        assertEquals("示例标题 cos", hits[0].title)
        assertEquals("/show-31-13199-1.html", hits[0].url)
        assertEquals("https://www.pandadiu.com/uploadfile/2026/1025/sample-cos-1.jpg", hits[0].coverUrl)
        assertEquals(ContentRating.SAFE, hits[0].contentRating)
        assertEquals("/show-65-13200-1.html", hits[1].url)
        assertEquals(ContentRating.SUGGESTIVE, hits[1].contentRating)
        for (query in garbageQueries) {
            assertTrue(
                parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = query)).isEmpty(),
                "垃圾查询应返回空列表: $query",
            )
        }
        assertEquals(listOf(searchUrl) + garbageUrls, context.requests)

        val hitDoc = Jsoup.parse(readFixture("search-hit.html"), searchUrl)
        assertEquals(84, parser.parseTotalPages(hitDoc))
        assertTrue(parser.parseSearchDoc(hitDoc, page = 85).isEmpty())
    }

    @Test
    fun `detail tags are resolved through site search`() = runBlocking {
        val tagQuery = "示例原作"
        val searchUrl =
            "https://www.pandadiu.com/index.php?m=search&c=index&a=init&typeid=1&siteid=1" +
                "&q=%E7%A4%BA%E4%BE%8B%E5%8E%9F%E4%BD%9C&page=1"
        val context = OfflineContentLoaderContext(mapOf(searchUrl to "pandadiu/search-hit.html"))
        val parser = Pandadiu(context)
        val filter = ContentListFilter(
            tags = setOf(ContentTag(tagQuery, "original:$tagQuery", parser.source)),
        )

        val items = parser.getListPage(1, SortOrder.UPDATED, filter)

        assertEquals(2, items.size)
        assertEquals(searchUrl, parser.searchUrl(tagQuery, 1))
        assertEquals(listOf(searchUrl), context.requests)
    }

    @Test
    fun `details and pages parse metadata and gallery images`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf(
                listUrl to "pandadiu/list.html",
                detailUrl to "pandadiu/detail.html",
            ),
        )
        val parser = Pandadiu(context)
        val base = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(base)

        assertEquals("示例作品-示例角色", details.title)
        assertEquals("https://www.pandadiu.com/uploadfile/2026/1213/sample-1.jpg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(setOf("示例Coser"), details.authors)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertTrue(details.tags.any { it.title == "示例原作" && it.key == "original:示例原作" })
        assertTrue(details.tags.any { it.title == "示例角色" && it.key == "character:示例角色" })
        assertTrue(details.tags.any { it.title == "示例标签" && it.key == "tag:示例标签" })
        val description = details.description.orEmpty()
        assertTrue(description.contains("原作：示例原作"))
        assertTrue(description.contains("角色：示例角色"))
        assertTrue(description.contains("Cn：示例Coser"))
        assertTrue(description.contains("发布日期：2026-12-13"))

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(base.url, chapter.url)
        assertTrue(chapter.uploadDate > 0L)

        val pages = parser.getPages(chapter)

        assertEquals(
            listOf(
                "https://www.pandadiu.com/uploadfile/2026/1213/sample-1.jpg",
                "https://www.pandadiu.com/uploadfile/2026/1213/sample-2.jpg",
                "https://www.pandadiu.com/uploadfile/2026/1213/sample-3.jpg",
            ),
            pages.map { it.url },
        )
        assertEquals(pages.map { it.url }, pages.map { it.preview })
        assertEquals(3, pages.map { it.id }.toSet().size)
        assertEquals(listOf(listUrl, detailUrl, detailUrl), context.requests)

        val photoBase = base.copy(
            url = "/show-88-13498-1.html",
            publicUrl = "https://www.pandadiu.com/show-88-13498-1.html",
        )
        val photoDetails = parser.parseDetails(
            Jsoup.parse(readFixture("detail.html"), photoBase.publicUrl),
            photoBase,
        )
        assertEquals(ContentRating.SUGGESTIVE, photoDetails.contentRating)
    }

    @Test
    fun `http images are upgraded for pandadiu and custom domain`() {
        val offlineParser = Pandadiu(OfflineContentLoaderContext())
        val doc = Jsoup.parse(
            """
            <div class="show_cos">
                <div class="title"><h1>示例</h1></div>
                <div class="con">
                    <img src="http://www.pandadiu.com/uploadfile/a.jpg">
                    <img src="http://pandadiu.com/uploadfile/b.jpg">
                    <img src="http://www.pandadiu.com/uploadfile/a.jpg">
                </div>
            </div>
            """.trimIndent(),
            detailUrl,
        )
        val pages = offlineParser.parsePages(doc, "/show-31-13498-1.html")
        assertEquals(
            listOf(
                "https://www.pandadiu.com/uploadfile/a.jpg",
                "https://pandadiu.com/uploadfile/b.jpg",
            ),
            pages.map { it.url },
        )

        val customParser = Pandadiu(ContentLoaderContextMock)
        (customParser.config as SourceConfigMock).set(customParser.configKeyDomain, "mirror.example.com")
        val customDoc = Jsoup.parse(
            """
            <div class="show_cos">
                <div class="title"><h1>示例</h1></div>
                <div class="con">
                    <img src="http://mirror.example.com/uploadfile/custom.jpg">
                    <img src="http://www.mirror.example.com/uploadfile/custom-www.jpg">
                </div>
            </div>
            """.trimIndent(),
            "https://mirror.example.com/show-31-13498-1.html",
        )
        val customPages = customParser.parsePages(customDoc, "/show-31-13498-1.html")
        assertEquals(
            listOf(
                "https://mirror.example.com/uploadfile/custom.jpg",
                "https://www.mirror.example.com/uploadfile/custom-www.jpg",
            ),
            customPages.map { it.url },
        )
    }

    @Test
    fun `missing key structures throw ParseException with url`() {
        val parser = Pandadiu(OfflineContentLoaderContext())
        val base = Content(
            id = 1L,
            title = "示例",
            altTitles = emptySet(),
            url = "/show-31-13498-1.html",
            publicUrl = detailUrl,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser.source,
        )

        val listError = assertThrows<ParseException> {
            parser.parseListDoc(Jsoup.parse("<html></html>", listUrl))
        }
        assertEquals(listUrl, listError.url)
        assertTrue(listError.shortMessage.orEmpty().contains("cos_list_con"))

        val searchError = assertThrows<ParseException> {
            parser.parseSearchDoc(Jsoup.parse("<html></html>", listUrl))
        }
        assertEquals(listUrl, searchError.url)
        assertTrue(searchError.shortMessage.orEmpty().contains("cos-list"))

        val detailError = assertThrows<ParseException> {
            parser.parseDetails(Jsoup.parse("<html></html>", detailUrl), base)
        }
        assertEquals(detailUrl, detailError.url)
        assertTrue(detailError.shortMessage.orEmpty().contains("show_cos"))

        val noTitleDoc = Jsoup.parse(
            """<div class="show_cos"><div class="title"></div><div class="con"><img src="/a.jpg"></div></div>""",
            detailUrl,
        )
        val titleError = assertThrows<ParseException> {
            parser.parseDetails(noTitleDoc, base)
        }
        assertEquals(detailUrl, titleError.url)
        assertTrue(titleError.shortMessage.orEmpty().contains("标题"))

        val noImageDoc = Jsoup.parse(
            """<div class="show_cos"><div class="title"><h1>标题</h1></div><div class="con"></div></div>""",
            detailUrl,
        )
        val pagesError = assertThrows<ParseException> {
            parser.parsePages(noImageDoc, base.url)
        }
        assertEquals(detailUrl, pagesError.url)
        assertTrue(pagesError.shortMessage.orEmpty().contains("图片"))
    }
}
