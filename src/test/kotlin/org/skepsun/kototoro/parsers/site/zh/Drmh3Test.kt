package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl

/**
 * 大人漫画（drmh3）离线测试：夹具位于 `src/test/resources/fixtures/drmh3/`，
 * 端到端用例通过 [OfflineContentLoaderContext] 回放，默认测试不访问网络。
 */
class Drmh3Test {

    private fun fixture(name: String): String = requireNotNull(
        javaClass.getResourceAsStream("/fixtures/drmh3/$name"),
    ) { "Missing fixture: drmh3/$name" }.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun document(name: String, baseUri: String = "https://drmh3.com/"): Document =
        Jsoup.parse(fixture(name), baseUri)

    private fun parseHtml(html: String, baseUri: String = "https://drmh3.com/"): Document =
        Jsoup.parse(html, baseUri)

    private fun parser(context: org.skepsun.kototoro.parsers.ContentLoaderContext = ContentLoaderContextMock): Drmh3 =
        Drmh3(context)

    private fun config(parser: Drmh3): SourceConfigMock =
        parser.config as? SourceConfigMock ?: error("Expected SourceConfigMock")

    private fun seedContent(
        parser: Drmh3,
        url: String = "/comics-reading/35688.html",
        description: String? = null,
        authors: Set<String> = emptySet(),
    ): Content = Content(
        id = parser.generateUid(url),
        title = "旧标题",
        altTitles = setOf("别名"),
        url = url,
        publicUrl = url.toAbsoluteUrl("drmh3.com"),
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = authors,
        description = description,
        source = parser.source,
    )

    private fun chapter(
        parser: Drmh3,
        url: String = "/comics-reading/35688/kMNuBkwfcwgtlghFCooi.html",
    ): ContentChapter = ContentChapter(
        id = parser.generateUid(url),
        title = "第1话-门缝传出呻吟声",
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0,
        branch = null,
        source = parser.source,
    )

    @Test
    fun `registration exposes adult manga source metadata`() {
        val created = ContentLoaderContextMock.newParserInstance(ContentParserSource.DRMH3)
        val source = created.source as ContentParserSource
        assertEquals(ContentParserSource.DRMH3, source)
        assertEquals("DRMH3", source.name)
        assertEquals("大人漫画", source.title)
        assertEquals("zh", created.source.locale)
        assertEquals(ContentType.HENTAI_MANGA, created.source.contentType)
    }

    @Test
    fun `domain presets and user agent are configurable and used by requests`() {
        val parser = parser()
        assertEquals("drmh3.com", parser.configKeyDomain.defaultValue)
        assertEquals(listOf("drmh3.com", "drmh8.org"), parser.configKeyDomain.presetValues.toList())
        assertEquals("drmh3.com", parser.domain)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(parser.configKeyDomain in keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, parser.config[userAgentKey])

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://drmh3.com/", headers["Referer"])
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])

        config(parser).set(userAgentKey, "CustomTestAgent/1.0")
        assertEquals("CustomTestAgent/1.0", parser.getRequestHeaders()["User-Agent"])

        config(parser).set(parser.configKeyDomain, "drmh8.org")
        assertEquals("drmh8.org", parser.domain)
        assertEquals("https://drmh8.org/", parser.getRequestHeaders()["Referer"])
        assertEquals(
            "https://drmh8.org/latest-comics",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals("https://drmh8.org/cata.php?key=%E7%A7%98%E5%AF%86", parser.searchUrl("秘密", 1))
        val item = parser.parseList(document("list.html")).first()
        assertEquals("https://drmh8.org/comics-reading/37666.html", item.publicUrl)
    }

    @Test
    fun `sort orders capabilities and filter options reflect the site`() = runBlocking {
        val parser = parser()
        assertEquals(setOf(SortOrder.UPDATED, SortOrder.POPULARITY), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        assertEquals(
            ContentListFilterCapabilities(
                isMultipleTagsSupported = false,
                isSearchSupported = true,
                isSearchWithFiltersSupported = false,
            ),
            parser.filterCapabilities,
        )

        val options = parser.getFilterOptions()
        assertEquals(setOf("韩漫", "日漫", "真人", "3D漫画"), options.availableTags.mapTo(linkedSetOf()) { it.title })
        assertTrue(options.availableTags.all { it.key == it.title && it.source == parser.source })
        val group = options.tagGroups.single()
        assertEquals("分类", group.title)
        assertTrue(group.isExclusive)
        assertEquals(options.availableTags, group.tags)
        assertEquals(setOf(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_MANGA), options.availableContentTypes)
    }

    @Test
    fun `list urls map category sort state and pagination`() {
        val parser = parser()
        val hanman = ContentTag("韩漫", "韩漫", parser.source)
        val customLabel = ContentTag("显示名", "3D漫画", parser.source)

        assertEquals(
            "https://drmh3.com/latest-comics",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/all/ob/time/st/all/page/2",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/all/ob/hits/st/all",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/all/ob/hits/st/serialized/page/2",
            parser.buildListUrl(
                2,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.ONGOING)),
            ),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/all/ob/time/st/completed",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(states = setOf(ContentState.FINISHED)),
            ),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/all/ob/time/st/all/page/3",
            parser.buildListUrl(
                3,
                SortOrder.UPDATED,
                ContentListFilter(states = setOf(ContentState.ONGOING, ContentState.FINISHED)),
            ),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/%E9%9F%A9%E6%BC%AB/ob/time/st/all",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(hanman))),
        )
        assertEquals(
            "https://drmh3.com/comics-catalog/%E9%9F%A9%E6%BC%AB/ob/hits/st/completed/page/2",
            parser.buildListUrl(
                2,
                SortOrder.POPULARITY,
                ContentListFilter(
                    tags = setOf(hanman),
                    states = setOf(ContentState.FINISHED),
                ),
            ),
        )
        // 路径使用标签 key 而不是显示标题
        assertEquals(
            "https://drmh3.com/comics-catalog/3D%E6%BC%AB%E7%94%BB/ob/time/st/all",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(customLabel))),
        )
    }

    @Test
    fun `search urls encode query for first page and subsequent paths`() {
        val parser = parser()
        assertEquals("https://drmh3.com/cata.php?key=%E7%A7%98%E5%AF%86", parser.searchUrl("秘密", 1))
        assertEquals("https://drmh3.com/comics-searching/%E7%A7%98%E5%AF%86/page/2", parser.searchUrl("秘密", 2))
        assertEquals("https://drmh3.com/cata.php?key=hello+world", parser.searchUrl("hello world", 1))
        assertEquals(
            "https://drmh3.com/comics-searching/hello%20world/page/3",
            parser.searchUrl("hello world", 3),
        )
    }

    @Test
    fun `parse list deduplicates cards and maps fields`() {
        val parser = parser()
        val items = parser.parseList(document("list.html"))

        assertEquals(2, items.size)
        val first = items[0]
        assertEquals(parser.generateUid("/comics-reading/37666.html"), first.id)
        assertEquals("办公室的恋爱游戏", first.title)
        assertEquals("/comics-reading/37666.html", first.url)
        assertEquals("https://drmh3.com/comics-reading/37666.html", first.publicUrl)
        assertEquals("https://img.example/cover-37666.webp", first.coverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.state)
        assertEquals(ContentParserSource.DRMH3, first.source)

        assertEquals("金家杂货店", items[1].title)
        assertEquals("https://img.example/cover-37658.webp", items[1].coverUrl)
        assertTrue(items.none { it.url == "/comics-reading/99999.html" }, "推荐区卡片不应进入列表")

        // 域名切换不影响内容 ID，只影响绝对链接
        config(parser).set(parser.configKeyDomain, "drmh8.org")
        val mirrorItems = parser.parseList(document("list.html"))
        assertEquals(items.map { it.id }, mirrorItems.map { it.id })
        assertEquals("https://drmh8.org/comics-reading/37666.html", mirrorItems.first().publicUrl)
    }

    @Test
    fun `parse list falls back to anchor title when title block is missing`() {
        val parser = parser()
        val html = """
            <ul class="hl-vod-list">
              <li class="hl-list-item">
                <a class="hl-item-thumb" href="/comics-reading/123.html"
                   title="仅属性标题" data-original="/uploads/123.webp"></a>
              </li>
            </ul>
        """.trimIndent()
        val item = parser.parseList(parseHtml(html)).single()
        assertEquals("仅属性标题", item.title)
        assertEquals("https://drmh3.com/uploads/123.webp", item.coverUrl)
    }

    @Test
    fun `parse list returns empty for out of range pages even with leftover cards`() {
        val parser = parser()
        assertTrue(parser.parseList(document("list_out_of_range.html")).isEmpty())
        assertTrue(parser.parseList(document("list.html"), requestedPage = 130).isEmpty())
        assertFalse(parser.parseList(document("list.html"), requestedPage = 2).isEmpty())
    }

    @Test
    fun `search page parses hits and discards recommendation cards`() {
        val parser = parser()
        val items = parser.parseList(document("search_hit.html"))
        assertEquals(listOf("秘密教学", "秘密花园"), items.map { it.title })
        assertEquals(2, items.map { it.id }.distinct().size)
        assertTrue(parser.parseList(document("search_empty.html")).isEmpty())
    }

    @Test
    fun `garbage search queries return empty through offline replay`() = runBlocking {
        val firstQuery = "qzxwvutrr"
        val secondQuery = "不存在的漫画xyz987"
        val probe = parser()
        val context = OfflineContentLoaderContext(
            mapOf(
                probe.searchUrl(firstQuery, 1) to "drmh3/search_empty_garbage1.html",
                probe.searchUrl(secondQuery, 1) to "drmh3/search_empty_garbage2.html",
            ),
        )
        val parser = Drmh3(context)

        assertTrue(parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = firstQuery)).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = secondQuery)).isEmpty())
        assertEquals(
            listOf(
                "https://drmh3.com/cata.php?key=qzxwvutrr",
                "https://drmh3.com/cata.php?key=%E4%B8%8D%E5%AD%98%E5%9C%A8%E7%9A%84%E6%BC%AB%E7%94%BBxyz987",
            ),
            context.requests,
        )
    }

    @Test
    fun `search requests use first page query and paged search path`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf(
                "https://drmh3.com/cata.php?key=%E7%A7%98%E5%AF%86" to "drmh3/search_hit.html",
                "https://drmh3.com/comics-searching/%E7%A7%98%E5%AF%86/page/2" to "drmh3/search_hit.html",
            ),
        )
        val parser = Drmh3(context)
        val filter = ContentListFilter(query = "秘密")

        val first = parser.getListPage(1, SortOrder.UPDATED, filter)
        val second = parser.getListPage(2, SortOrder.POPULARITY, filter)
        assertEquals(2, first.size)
        assertEquals(2, second.size)
        assertEquals(
            listOf(
                "https://drmh3.com/cata.php?key=%E7%A7%98%E5%AF%86",
                "https://drmh3.com/comics-searching/%E7%A7%98%E5%AF%86/page/2",
            ),
            context.requests,
        )
    }

    @Test
    fun `latest feed is sliced to page size while parseList keeps all cards`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf("https://drmh3.com/latest-comics" to "drmh3/latest_many.html"),
        )
        val parser = Drmh3(context)

        val page = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(24, page.size)
        assertEquals("最新作品1", page.first().title)
        assertEquals("最新作品24", page.last().title)
        assertEquals(26, parser.parseList(document("latest_many.html")).size)
        assertEquals(listOf("https://drmh3.com/latest-comics"), context.requests)
    }

    @Test
    fun `getList paginates from latest feed to catalog second page`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf(
                "https://drmh3.com/latest-comics" to "drmh3/list.html",
                "https://drmh3.com/comics-catalog/all/ob/time/st/all/page/2" to "drmh3/list.html",
            ),
        )
        val parser = Drmh3(context)

        val first = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val second = parser.getList(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(2, first.size)
        assertEquals(2, second.size)
        assertEquals(
            listOf(
                "https://drmh3.com/latest-comics",
                "https://drmh3.com/comics-catalog/all/ob/time/st/all/page/2",
            ),
            context.requests,
        )
    }

    @Test
    fun `parse details extracts metadata and sorted chapters`() {
        val parser = parser()
        val base = seedContent(parser)
        val details = parser.parseDetails(document("detail.html"), base)

        assertEquals("秘密教学", details.title)
        assertEquals("https://img.example/detail-35688.webp", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals(setOf("测试作者"), details.authors)
        assertEquals("测试用简介内容，不包含任何真实作品信息。", details.description)
        assertEquals(
            listOf("韩漫", "3D漫画"),
            details.tags.map { it.title },
            "分类行里的重复链接需要按文本去重",
        )
        assertEquals(2, details.tags.size)
        assertTrue(details.tags.all { it.key == it.title && it.source == parser.source })
        assertEquals(0.77f, details.rating, 0.0001f)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(base.id, details.id)
        assertEquals(base.url, details.url)
        assertEquals(base.altTitles, details.altTitles)
        assertEquals(base.source, details.source)

        val chapters = details.chapters.orEmpty()
        assertEquals(3, chapters.size)
        assertEquals(
            listOf(
                "第1话-门缝传出呻吟声",
                "第2话-你要…学学看吗",
                "第3话-不能跟别人说喔",
            ),
            chapters.map { it.title },
            "章节标题优先取 a[title] 的完整文本",
        )
        assertEquals(listOf(1f, 2f, 3f), chapters.map { it.number })
        assertEquals(
            listOf(
                "/comics-reading/35688/kMNuBkwfcwgtlghFCooi.html",
                "/comics-reading/35688/mLEMPUFVrhVCiCaviJdk.html",
                "/comics-reading/35688/vHYWpoihAiamfkcGHCdo.html",
            ),
            chapters.map { it.url },
        )
        assertEquals(3, chapters.map { it.id }.distinct().size)
        assertTrue(
            chapters.all {
                it.id == parser.generateUid(it.url) &&
                    it.volume == 0 &&
                    it.uploadDate == 0L &&
                    it.scanlator == null &&
                    it.branch == null &&
                    it.source == parser.source
            },
        )
    }

    @Test
    fun `details tolerate empty authors and description and fall back chapter title text`() {
        val parser = parser()
        val base = seedContent(parser)
        val html = """
            <!doctype html>
            <html><body>
              <div class="hl-detail-content">
                <div class="hl-dc-pic">
                  <span class="hl-item-thumb" data-original="https://img.example/blank.webp"></span>
                </div>
                <div class="hl-dc-content">
                  <h1 class="hl-dc-title">《空白元信息》</h1>
                  <ul>
                    <li><em class="hl-text-muted">状态：</em><span class="hl-text-conch">已完结</span></li>
                    <li>
                      <em class="hl-text-muted">分类：</em>
                      <a href="/comics-catalog/日漫" class="detail-tags-item">日漫</a>
                    </li>
                    <li><em class="hl-text-muted">作者：</em><a href="/comics-searching/empty"> </a></li>
                    <li class="blurb"><em class="hl-text-muted">简介：</em> </li>
                    <li><em class="hl-text-muted">更新：</em>12-01</li>
                  </ul>
                </div>
              </div>
              <ul id="hl-plays-list">
                <li><a href="/comics-reading/35688/fallback.html">第4话 番外篇</a></li>
              </ul>
            </body></html>
        """.trimIndent()

        val details = parser.parseDetails(parseHtml(html), base)
        assertEquals("空白元信息", details.title)
        assertEquals(ContentState.FINISHED, details.state)
        assertTrue(details.authors.isEmpty())
        assertNull(details.description)
        assertEquals(setOf("日漫"), details.tags.mapTo(linkedSetOf()) { it.title })
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals("https://img.example/blank.webp", details.coverUrl)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("第4话 番外篇", chapter.title)
        assertEquals(4f, chapter.number)
        assertEquals("/comics-reading/35688/fallback.html", chapter.url)
    }

    @Test
    fun `parse chapters skips wrong books duplicates and unknown numbering`() {
        val parser = parser()
        val manga = seedContent(parser)
        val html = """
            <ul id="hl-plays-list">
              <li><a href="/comics-reading/35688/one.html" title="第1话-开始">第1话-开</a></li>
              <li><a href="/comics-reading/35688/one.html" title="第1话-开始">第1话-开</a></li>
              <li><a href="/comics-reading/35688/side.html">番外篇</a></li>
              <li><a href="https://example.com/comics-reading/35688/ext.html" title="第2话-外链">第2话-外链</a></li>
              <li><a href="/comics-reading/99999/other.html" title="第3话-别的作品">第3话-别的作品</a></li>
            </ul>
        """.trimIndent()

        val chapters = parser.parseChapters(parseHtml(html), manga)
        assertEquals(listOf("第1话-开始", "番外篇"), chapters.map { it.title })
        assertEquals(listOf(1f, 0f), chapters.map { it.number })
        assertEquals(
            listOf("/comics-reading/35688/one.html", "/comics-reading/35688/side.html"),
            chapters.map { it.url },
        )
    }

    @Test
    fun `parse pages resolves lazy images in order and filters tracking pixels`() = runBlocking {
        val parser = parser()
        val chapter = chapter(parser)
        val pages = parser.parsePages(document("chapter.html"), chapter)

        assertEquals(
            listOf(
                "https://img.example/chapter/1.jpg",
                "https://img.example/chapter/2.jpg",
                "https://img.example/chapter/3.jpg",
            ),
            pages.map { it.url },
        )
        assertTrue(pages.all { it.preview == it.url && it.source == parser.source })
        assertEquals(3, pages.map { it.id }.distinct().size)
        assertEquals(parser.generateUid("${chapter.url}:0"), pages[0].id)
        assertEquals(pages.map { it.url }, pages.map { parser.getPageUrl(it) })

        val absoluteChapter = chapter.copy(url = "https://drmh3.com${chapter.url}")
        assertEquals(pages.map { it.id }, parser.parsePages(document("chapter.html"), absoluteChapter).map { it.id })

        val html = """
            <div id="conch-content">
              <div class="hl-rb-vod">
                <img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="
                     data-original="/img/first.webp">
                <img data-src="/img/second.webp">
                <img src="/img/third.webp">
                <img src="https://mc.yandex.ru/watch/97591407">
                <img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==">
              </div>
            </div>
        """.trimIndent()
        val resolved = parser.parsePages(parseHtml(html), chapter).map { it.url }
        assertEquals(
            listOf(
                "https://drmh3.com/img/first.webp",
                "https://drmh3.com/img/second.webp",
                "https://drmh3.com/img/third.webp",
            ),
            resolved,
        )
    }

    @Test
    fun `details and pages requests use configured domain and headers`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf(
                "https://drmh8.org/comics-reading/35688.html" to "drmh3/detail.html",
                "https://drmh8.org/comics-reading/35688/kMNuBkwfcwgtlghFCooi.html" to "drmh3/chapter.html",
            ),
        )
        val parser = Drmh3(context)
        config(parser).set(parser.configKeyDomain, "drmh8.org")

        val base = seedContent(parser)
        val details = parser.getDetails(base)
        assertEquals("秘密教学", details.title)
        val chapter = details.chapters.orEmpty().first()
        val pages = parser.getPages(chapter)
        assertEquals(3, pages.size)
        assertEquals(
            listOf(
                "https://drmh8.org/comics-reading/35688.html",
                "https://drmh8.org/comics-reading/35688/kMNuBkwfcwgtlghFCooi.html",
            ),
            context.requests,
        )
    }

    @Test
    fun `missing key structures throw ParseException with context`() {
        val parser = parser()
        val base = seedContent(parser)

        val listError = assertThrows(ParseException::class.java) {
            parser.parseList(
                parseHtml(
                    "<html><body><div class='empty'>空列表页</div></body></html>",
                    "https://drmh3.com/comics-catalog",
                ),
            )
        }
        assertTrue(listError.message.orEmpty().contains("列表页缺少漫画列表"))
        assertTrue(listError.url.startsWith("https://drmh3.com/comics-catalog"))

        val noInfo = assertThrows(ParseException::class.java) {
            parser.parseDetails(
                parseHtml(fixture("detail.html").replace("class=\"hl-dc-content\"", "class=\"hl-dc-info\"")),
                base,
            )
        }
        assertTrue(noInfo.message.orEmpty().contains("详情页缺少信息区"))
        assertEquals("https://drmh3.com/comics-reading/35688.html", noInfo.url)

        val noTitle = assertThrows(ParseException::class.java) {
            val html = fixture("detail.html").replace(Regex("(?s)<h1[^>]*>.*?</h2>"), "")
            parser.parseDetails(parseHtml(html), base)
        }
        assertTrue(noTitle.message.orEmpty().contains("详情页缺少标题"))
        assertEquals("https://drmh3.com/comics-reading/35688.html", noTitle.url)

        val noCover = assertThrows(ParseException::class.java) {
            val html = fixture("detail.html").replace("data-original=\"https://img.example/detail-35688.webp\"", "")
            parser.parseDetails(parseHtml(html), base)
        }
        assertTrue(noCover.message.orEmpty().contains("详情页缺少封面"))
        assertEquals("https://drmh3.com/comics-reading/35688.html", noCover.url)

        val noChapters = assertThrows(ParseException::class.java) {
            val html = fixture("detail.html").replace(Regex("(?s)<ul[^>]*id=\"hl-plays-list\".*?</ul>"), "")
            parser.parseDetails(parseHtml(html), base)
        }
        assertTrue(noChapters.message.orEmpty().contains("详情页缺少章节列表"))
        assertEquals("https://drmh3.com/comics-reading/35688.html", noChapters.url)

        val chapter = chapter(parser)
        val noContent = assertThrows(ParseException::class.java) {
            parser.parsePages(parseHtml("<div id='conch-content'></div>"), chapter)
        }
        assertTrue(noContent.message.orEmpty().contains("阅读页缺少内容区"))
        assertEquals("https://drmh3.com${chapter.url}", noContent.url)

        val noImages = assertThrows(ParseException::class.java) {
            val html = """
                <div id="conch-content">
                  <div class="hl-rb-vod">
                    <img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==">
                    <img src="https://mc.yandex.ru/watch/97591407">
                  </div>
                </div>
            """.trimIndent()
            parser.parsePages(parseHtml(html), chapter)
        }
        assertTrue(noImages.message.orEmpty().contains("阅读页缺少图片"))
        assertEquals("https://drmh3.com/comics-reading/35688/kMNuBkwfcwgtlghFCooi.html", noImages.url)
    }
}
