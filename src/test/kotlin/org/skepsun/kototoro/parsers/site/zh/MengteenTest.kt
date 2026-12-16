package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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

class MengteenTest {

    private val parser = Mengteen(ContentLoaderContextMock)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/mengteen/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun baseContent(url: String, title: String = "示例标题"): Content = Content(
        id = 1L,
        title = title,
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://www.635k.com$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.SUGGESTIVE,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.MENGTEEN,
    )

    @Test
    fun parseListCards() {
        val doc = Jsoup.parse(readFixture("list.html"), "https://www.635k.com/")
        val items = parser.parseListDoc(doc, 1)

        assertEquals(3, items.size)
        val first = items.first()
        assertEquals("[斯文传媒SIW] 雯静 淑女宠趣", first.title)
        assertEquals("/post/4691.html", first.url)
        assertEquals("https://www.635k.com/post/4691.html", first.publicUrl)
        assertEquals("https://mt.tpimg.xyz/t4/2021101400/2021101400v4jzxegmp2p.jpg", first.coverUrl)
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(ContentParserSource.MENGTEEN, first.source)
        assertEquals(ContentRating.SUGGESTIVE, first.contentRating)
        assertTrue(first.tags.any { it.title == "丝袜套图" && it.key == "siwataotu" })
        assertEquals("克拉女神", items[1].tags.single().title)
    }

    @Test
    fun outOfBoundsListReturnsEmptyEvenWhenCardsExist() {
        val oobDoc = Jsoup.parse(readFixture("list_oob.html"), "https://www.635k.com/page_392.html")
        assertEquals(2, oobDoc.select("#post_list_box > li.lpost").size)
        assertTrue(parser.parseListDoc(oobDoc, 392).isEmpty())
        assertEquals(2, parser.parseListDoc(oobDoc, 391).size)

        val searchDoc = Jsoup.parse(
            readFixture("search_hit.html"),
            "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C.html",
        )
        assertEquals(3, searchDoc.select("#post_list_box > li.lpost").size)
        assertTrue(parser.parseListDoc(searchDoc, 15).isEmpty())
    }

    @Test
    fun searchHitAndGarbageQueriesReturnExpected() {
        val hitDoc = Jsoup.parse(
            readFixture("search_hit.html"),
            "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C.html",
        )
        val hits = parser.parseListDoc(hitDoc, 1)
        assertEquals(3, hits.size)
        assertTrue(hits.any { it.title.contains("丝袜") })
        assertTrue(hits.all { it.url.startsWith("/post/") && it.url.endsWith(".html") })

        val emptyDoc = Jsoup.parse(
            readFixture("search_empty.html"),
            "https://www.635k.com/search/zzqxjvkwp.html",
        )
        assertTrue(parser.parseListDoc(emptyDoc, 1).isEmpty())

        val garbageDoc = Jsoup.parse(
            readFixture("search_empty.html"),
            "https://www.635k.com/search/qwertyuiop987654.html",
        )
        assertTrue(parser.parseListDoc(garbageDoc, 1).isEmpty())
    }

    @Test
    fun searchRecommendationFallbackIsIgnored() {
        val html = """
            <html><body>
            <ul id="post_list_box">
                <div class="recommend">
                    <li class="lpost"><h2><a href="https://www.635k.com/post/1.html">推荐卡片</a></h2></li>
                </div>
                <li class="lpost"><h2><a href="https://www.635k.com/post/2.html">真实结果</a></h2></li>
            </ul>
            <div class="related">
                <li class="lpost"><h2><a href="https://www.635k.com/post/3.html">相关推荐</a></h2></li>
            </div>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://www.635k.com/search/test.html")
        val items = parser.parseListDoc(doc, 1)
        assertEquals(listOf("真实结果"), items.map { it.title })
    }

    @Test
    fun parseDetailsAndTags() {
        val doc = Jsoup.parse(readFixture("detail.html"), "https://www.635k.com/post/4691.html")
        val base = baseContent("/post/4691.html")
        val details = parser.parseDetails(doc, base)

        assertEquals("[斯文传媒SIW] 雯静 淑女宠趣", details.title)
        assertEquals("https://mt.tpimg.xyz/t4/2021101400/2021101400v4jzxegmp2p.jpg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(3, details.tags.size)
        assertTrue(details.tags.any { it.title == "肉丝" && it.key == "tags-肉丝" })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals("[斯文传媒SIW] 雯静 淑女宠趣", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals("/post/4691.html", chapter.url)
        assertEquals(ContentParserSource.MENGTEEN, chapter.source)
        assertTrue(chapter.uploadDate > 0L)

        assertEquals(
            listOf(
                "https://www.635k.com/post/4691.html?page=2",
                "https://www.635k.com/post/4691.html?page=3",
            ),
            parser.parseGalleryPageUrls(doc, "/post/4691.html"),
        )
    }

    @Test
    fun singlePageGalleryContract() = runTest {
        val doc = Jsoup.parse(readFixture("detail_single.html"), "https://www.635k.com/post/2143.html")
        val base = baseContent("/post/2143.html", "SHENSHI绅士 - SS231 一墨")
        val details = parser.parseDetails(doc, base)

        assertEquals("SHENSHI绅士 - SS231 一墨", details.title)
        assertTrue(details.tags.isEmpty())
        assertEquals(ContentState.FINISHED, details.state)
        val chapter = details.chapters.orEmpty().single()
        assertTrue(chapter.uploadDate > 0L)
        assertTrue(parser.parseGalleryPageUrls(doc, chapter.url).isEmpty())

        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://www.635k.com/post/2143.html" to "mengteen/detail_single.html",
            ),
        )
        val offlineParser = Mengteen(context)
        val pages = offlineParser.getPages(chapter)
        assertEquals(2, pages.size)
        assertEquals("https://mt.tpimg.xyz/t15/20230724/2023072420bnndztkqdro.jpg", pages.first().url)
        assertEquals("https://mt.tpimg.xyz/t15/20230724/2023072420rw4tzdydzqs.jpg", pages.last().url)
        assertTrue(pages.all { it.source == ContentParserSource.MENGTEEN && it.preview == it.url })
    }

    @Test
    fun offlineListSearchAndMirrorFlows() = runTest {
        var capturedHeaders: Headers? = null
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://www.635k.com/" to "mengteen/list.html",
                "https://www.635k.com/page_2.html" to "mengteen/list.html",
                "https://www.635k.com/page_392.html" to "mengteen/list_oob.html",
                "https://www.635k.com/liguiligui.html" to "mengteen/list.html",
                "https://www.635k.com/tags-%E8%82%89%E4%B8%9D.html" to "mengteen/tag_list.html",
                "https://www.635k.com/tags-%E8%82%89%E4%B8%9D_2.html" to "mengteen/tag_list.html",
                "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C.html" to "mengteen/search_hit.html",
                "https://www.635k.com/search/zzqxjvkwp.html" to "mengteen/search_empty.html",
                "https://www.635k.com/search/qwertyuiop987654.html" to "mengteen/search_empty.html",
            ),
            transformBody = { request, body ->
                if (capturedHeaders == null) {
                    capturedHeaders = request.headers
                }
                body
            },
        )
        val offlineParser = Mengteen(context)

        assertEquals(3, offlineParser.getListPage(1, SortOrder.UPDATED, ContentListFilter()).size)
        assertEquals(3, offlineParser.getListPage(2, SortOrder.UPDATED, ContentListFilter()).size)
        assertTrue(offlineParser.getListPage(392, SortOrder.UPDATED, ContentListFilter()).isEmpty())

        val categoryFilter = ContentListFilter(
            tags = setOf(ContentTag("Ligui丽柜", "liguiligui", ContentParserSource.MENGTEEN)),
        )
        assertEquals(3, offlineParser.getListPage(1, SortOrder.UPDATED, categoryFilter).size)
        val tagFilter = ContentListFilter(
            tags = setOf(ContentTag("肉丝", "tags-肉丝", ContentParserSource.MENGTEEN)),
        )
        assertEquals(2, offlineParser.getListPage(1, SortOrder.UPDATED, tagFilter).size)
        assertEquals(2, offlineParser.getListPage(2, SortOrder.UPDATED, tagFilter).size)
        assertEquals(3, offlineParser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "丝袜")).size)
        assertTrue(
            offlineParser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "zzqxjvkwp"),
            ).isEmpty(),
        )
        assertTrue(
            offlineParser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "qwertyuiop987654"),
            ).isEmpty(),
        )
        assertEquals(
            listOf(
                "https://www.635k.com/",
                "https://www.635k.com/page_2.html",
                "https://www.635k.com/page_392.html",
                "https://www.635k.com/liguiligui.html",
                "https://www.635k.com/tags-%E8%82%89%E4%B8%9D.html",
                "https://www.635k.com/tags-%E8%82%89%E4%B8%9D_2.html",
                "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C.html",
                "https://www.635k.com/search/zzqxjvkwp.html",
                "https://www.635k.com/search/qwertyuiop987654.html",
            ),
            context.requests,
        )
        assertEquals(offlineParser.getRequestHeaders()["User-Agent"], capturedHeaders?.get("User-Agent"))
        assertEquals("https://www.635k.com/", capturedHeaders?.get("Referer"))
        assertTrue(capturedHeaders?.get("Accept-Language").orEmpty().startsWith("zh-CN"))
    }

    @Test
    fun outOfBoundsNotFoundReturnsEmpty() = runTest {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://www.635k.com/page_9999.html" to "mengteen/list_oob.html",
            ),
            responseCodes = mapOf(
                "https://www.635k.com/page_9999.html" to 404,
            ),
        )
        val offlineParser = Mengteen(context)
        assertTrue(offlineParser.getListPage(9999, SortOrder.UPDATED, ContentListFilter()).isEmpty())
        assertEquals(listOf("https://www.635k.com/page_9999.html"), context.requests)
    }

    @Test
    fun offlineMultiPageGalleryTraversalAndDeduplication() = runTest {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://635k.com/post/4691.html" to "mengteen/detail.html",
                "https://635k.com/post/4691.html?page=2" to "mengteen/detail_page2.html",
                "https://635k.com/post/4691.html?page=3" to "mengteen/detail_page3.html",
            ),
        )
        val offlineParser = Mengteen(context)
        (offlineParser.config as SourceConfigMock).set(offlineParser.configKeyDomain, "635k.com")

        val base = baseContent("/post/4691.html")
        val details = offlineParser.getDetails(base)
        val pages = offlineParser.getPages(details.chapters.orEmpty().single())

        assertEquals(
            listOf(
                "https://mt.tpimg.xyz/t4/2021101400/2021101400v4jzxegmp2p.jpg",
                "https://mt.tpimg.xyz/t4/2021101400/2021101400tjg13ehvidm.jpg",
                "https://mt.tpimg.xyz/t4/2021101400/202110140053olmnd1itq.jpg",
                "https://mt.tpimg.xyz/t4/2021101400/2021101400xgw4pxhy5xa.jpg",
            ),
            pages.map { it.url },
        )
        assertEquals(4, pages.map { it.id }.toSet().size)
        assertEquals(
            listOf(
                "https://635k.com/post/4691.html",
                "https://635k.com/post/4691.html",
                "https://635k.com/post/4691.html?page=2",
                "https://635k.com/post/4691.html?page=3",
            ),
            context.requests,
        )
    }

    @Test
    fun capabilitiesUrlsConfigAndHeaders() = runTest {
        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertFalse(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)

        val options = parser.getFilterOptions()
        assertEquals(10, options.availableTags.size)
        assertEquals(1, options.tagGroups.size)
        assertTrue(options.availableTags.any { it.title == "异思趣向" && it.key == "IESSyisiquxiang" })
        assertEquals(setOf(ContentRating.SUGGESTIVE), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertEquals(
            listOf("www.635k.com", "635k.com"),
            parser.configKeyDomain.presetValues.toList(),
        )
        assertEquals("www.635k.com", parser.configKeyDomain.defaultValue)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val uaKey = keys.filterIsInstance<ConfigKey.UserAgent>().singleOrNull()
        assertNotNull(uaKey, "Mengteen 应注册 UA 配置项: ${keys.map { it.key }}")
        assertTrue(uaKey!!.defaultValue.contains("Chrome/"))
        assertTrue(keys.contains(parser.configKeyDomain))

        val headers = parser.getRequestHeaders()
        assertEquals(uaKey.defaultValue, headers["User-Agent"])
        assertEquals("https://www.635k.com/", headers["Referer"])
        assertTrue(headers["Accept-Language"].orEmpty().startsWith("zh-CN"))

        assertEquals("https://www.635k.com/", parser.listUrl(1, ContentListFilter()))
        assertEquals("https://www.635k.com/page_2.html", parser.listUrl(2, ContentListFilter()))

        val categoryFilter = ContentListFilter(
            tags = setOf(ContentTag("Ligui丽柜", "liguiligui", ContentParserSource.MENGTEEN)),
        )
        assertEquals("https://www.635k.com/liguiligui.html", parser.listUrl(1, categoryFilter))
        assertEquals("https://www.635k.com/liguiligui_2.html", parser.listUrl(2, categoryFilter))
        val tagFilter = ContentListFilter(
            tags = setOf(ContentTag("肉丝", "tags-肉丝", ContentParserSource.MENGTEEN)),
        )
        assertEquals("https://www.635k.com/tags-%E8%82%89%E4%B8%9D.html", parser.listUrl(1, tagFilter))
        assertEquals("https://www.635k.com/tags-%E8%82%89%E4%B8%9D_2.html", parser.listUrl(2, tagFilter))
        val encodedTagFilter = ContentListFilter(
            tags = setOf(ContentTag("肉丝", "tags-%E8%82%89%E4%B8%9D", ContentParserSource.MENGTEEN)),
        )
        assertEquals("https://www.635k.com/tags-%E8%82%89%E4%B8%9D.html", parser.listUrl(1, encodedTagFilter))
        assertEquals(
            "https://www.635k.com/",
            parser.listUrl(
                1,
                ContentListFilter(
                    tags = setOf(ContentTag("空标签", "tags-", ContentParserSource.MENGTEEN)),
                ),
            ),
        )
        assertEquals(
            "https://www.635k.com/",
            parser.listUrl(
                1,
                ContentListFilter(
                    tags = setOf(ContentTag("未知", "unknown", ContentParserSource.MENGTEEN)),
                ),
            ),
        )

        assertEquals(
            "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C.html",
            parser.listUrl(1, ContentListFilter(query = "丝袜")),
        )
        assertEquals(
            "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C_2.html",
            parser.listUrl(2, ContentListFilter(query = "丝袜")),
        )
        assertEquals(
            "https://www.635k.com/search/%E4%B8%9D%E8%A2%9C%20%E7%BE%8E%E8%84%9A.html",
            parser.listUrl(1, ContentListFilter(query = "丝袜 美脚")),
        )
    }

    @Test
    fun malformedStructuresThrowParseExceptionWithUrl() = runTest {
        val base = baseContent("/post/1.html")
        val missingArticle = Jsoup.parse(
            "<html><body><h1 class='focusbox-title'>标题</h1></body></html>",
            "https://www.635k.com/post/1.html",
        )
        val articleError = assertThrows(ParseException::class.java) {
            parser.parseDetails(missingArticle, base)
        }
        assertTrue(articleError.url.contains("/post/1.html"))
        assertNotNull(articleError.shortMessage)

        val missingTitle = Jsoup.parse(
            "<html><body><article id='lightgallery'><img src='https://mt.tpimg.xyz/a.jpg'></article></body></html>",
            "https://www.635k.com/post/1.html",
        )
        val titleError = assertThrows(ParseException::class.java) {
            parser.parseDetails(missingTitle, base)
        }
        assertTrue(titleError.url.contains("/post/1.html"))
        assertNotNull(titleError.shortMessage)

        val offlineParser = Mengteen(
            OfflineContentLoaderContext(
                fixtures = mapOf(
                    "https://www.635k.com/post/1.html" to "mengteen/detail_empty_gallery.html",
                ),
            ),
        )
        val chapters = offlineParser.getDetails(base).chapters.orEmpty()
        assertEquals(1, chapters.size)
        val galleryError = runCatching {
            offlineParser.getPages(chapters.single())
        }.exceptionOrNull()
        assertTrue(galleryError is ParseException)
        val parseError = galleryError as ParseException
        assertTrue(parseError.url.contains("/post/1.html"))
        assertNotNull(parseError.shortMessage)
    }
}
