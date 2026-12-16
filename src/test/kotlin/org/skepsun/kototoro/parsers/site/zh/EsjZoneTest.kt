package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.Buffer
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.newParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import java.util.Base64

/**
 * ESJ Zone 离线单测：夹具在 `src/test/resources/fixtures/esjzone/`，
 * 全部请求由 [OfflineContentLoaderContext] 拦截，不访问网络。
 */
class EsjZoneTest {

    private fun parser(
        fixtures: Map<String, String> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<EsjZone, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(fixtures, transformBody = transformBody)
        return EsjZone(context) to context
    }

    private fun seed(
        p: EsjZone,
        url: String,
        title: String = "占位作品",
        contentRating: ContentRating? = ContentRating.SAFE,
    ) = Content(
        id = 1L,
        title = title,
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://www.esjzone.cc$url",
        rating = RATING_UNKNOWN,
        contentRating = contentRating,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = p.source,
    )

    private fun chapter(p: EsjZone, url: String, title: String = "第一话") = ContentChapter(
        id = 1L,
        title = title,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = p.source,
    )

    private fun contextWithCookies(
        base: OfflineContentLoaderContext,
        cookies: List<Cookie>,
    ): EsjZone {
        val fakeJar = object : okhttp3.CookieJar {
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: okhttp3.HttpUrl): List<Cookie> = cookies
        }
        return EsjZone(
            object : org.skepsun.kototoro.parsers.ContentLoaderContext() {
                override val cookieJar = fakeJar
                override val httpClient = base.httpClient
                override fun newParserInstance(source: ContentSource) =
                    (source as ContentParserSource).newParser(this)
                override fun getConfig(source: ContentSource) = SourceConfigMock()
                override fun getDefaultUserAgent() = "Offline parser test"
                override fun newLinkResolver(link: okhttp3.HttpUrl) =
                    error("Browser unavailable in offline tests")
                @Deprecated("Provide a base url")
                override suspend fun evaluateJs(script: String): String? = error("JS unavailable in offline tests")
                override suspend fun evaluateJs(baseUrl: String, script: String): String? =
                    error("JS unavailable in offline tests")
                override fun redrawImageResponse(
                    response: okhttp3.Response,
                    redraw: (org.skepsun.kototoro.parsers.bitmap.Bitmap) -> org.skepsun.kototoro.parsers.bitmap.Bitmap,
                ) = error("Bitmap unavailable in offline tests")
                override fun createBitmap(
                    width: Int,
                    height: Int,
                ): org.skepsun.kototoro.parsers.bitmap.Bitmap =
                    error("Bitmap unavailable in offline tests")
            },
        )
    }

    private fun cookie(domain: String, name: String, value: String): Cookie = Cookie.Builder()
        .domain(domain)
        .path("/")
        .name(name)
        .value(value)
        .build()

    private fun requestBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun `registration exposes expected sort orders and capabilities`() {
        val (p, _) = parser()
        assertEquals("ESJZONE", p.source.name)
        assertEquals("zh", p.source.locale)
        assertEquals(ContentType.NOVEL, p.source.contentType)
        assertEquals(
            setOf(SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.RATING, SortOrder.POPULARITY),
            p.availableSortOrders,
        )
        assertEquals(SortOrder.UPDATED, p.defaultSortOrder)
        val caps = p.filterCapabilities
        assertTrue(caps.isSearchSupported, "应支持搜索")
        assertFalse(caps.isSearchWithFiltersSupported, "站点搜索不支持叠加筛选")
        assertFalse(caps.isMultipleTagsSupported, "站点一次只能按一个标签浏览")
        assertEquals(false, caps.isTagsExclusionSupported)
        assertTrue(caps.isAuthorSearchSupported, "作者链接即 /tags/{author}/")
    }

    @Test
    fun `domain and user agent config are registered`() {
        val (p, _) = parser()
        val keys = mutableListOf<ConfigKey<*>>()
        p.onCreateConfig(keys)
        val domainKey = keys.filterIsInstance<ConfigKey.Domain>().single()
        assertEquals(listOf("www.esjzone.cc", "www.esjzone.one"), domainKey.presetValues.toList())
        val uaKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, uaKey.defaultValue)
        assertEquals(setOf(domainKey, uaKey), keys.toSet(), "onCreateConfig 应同时注册 domain 与 UA")
    }

    @Test
    fun `list page parses cards and marks 18+ as adult`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/list-21/" to "esjzone/list.html"),
        )
        val list = p.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertEquals(2, list.size, "只应解析主列表卡片，不含侧边栏推荐")
        val adult = list.first { it.title == "异世界的闯入者" }
        assertEquals("/detail/1637136602.html", adult.url)
        assertEquals("https://www.esjzone.cc/detail/1637136602.html", adult.publicUrl)
        assertEquals(ContentRating.ADULT, adult.contentRating)
        assertEquals("德特尔菲", adult.authors.single())
        assertTrue(adult.tags.isEmpty(), "作者不应被塞进 tags")
        assertEquals(
            "https://s1.imagehub.cc/images/2026/11/25/ba70ce94884872e89fd735934964982e.png",
            adult.coverUrl,
        )
        val safe = list.first { it.title == "雨狐小姐的日常" }
        assertEquals(ContentRating.SAFE, safe.contentRating)
        assertEquals("/detail/1788983302.html", safe.url)
        assertEquals("https://img.ketiv.net/image/qBTSbdh2XULwQqIk", safe.coverUrl)
        assertEquals("明太子沙律", safe.authors.single())
        assertTrue(safe.tags.isEmpty())
    }

    @Test
    fun `out of range list page returns empty list using bootpag total`() = runBlocking {
        val (p, ctx) = parser(
            mapOf(
                "https://www.esjzone.cc/list-21/999.html" to "esjzone/list_oob.html",
                "https://www.esjzone.cc/tags-21/%E7%99%BE%E5%90%88/999.html" to "esjzone/search_oob.html",
            ),
        )
        // 夹具本身带一张卡片，模拟站点越界仍返回末页卡片
        val list = p.getListPage(999, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isEmpty(), "page > bootpag total 必须返回空列表")
        val tag = p.getListPage(
            999,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("百合", "百合", p.source))),
        )
        assertTrue(tag.isEmpty(), "标签越界页也必须返回空列表")
        assertEquals(
            listOf(
                "https://www.esjzone.cc/list-21/999.html",
                "https://www.esjzone.cc/tags-21/%E7%99%BE%E5%90%88/999.html",
            ),
            ctx.requests,
        )
        val doc = Jsoup.parse(fixtureText("esjzone/list_oob.html"))
        assertEquals(59, p.parseTotalPages(doc))
        assertEquals(4, p.parseTotalPages(Jsoup.parse(fixtureText("esjzone/search_oob.html"))))
        assertEquals(null, p.parseTotalPages(Jsoup.parse("<html><body>no pager</body></html>")))
    }

    @Test
    fun `sort orders and pagination map to real site urls`() {
        val (p, _) = parser()
        val filter = ContentListFilter()
        assertEquals("https://www.esjzone.cc/list-21/", p.buildListUrl(1, SortOrder.UPDATED, filter))
        assertEquals("https://www.esjzone.cc/list-22/", p.buildListUrl(1, SortOrder.NEWEST, filter))
        assertEquals("https://www.esjzone.cc/list-23/", p.buildListUrl(1, SortOrder.RATING, filter))
        assertEquals("https://www.esjzone.cc/list-24/", p.buildListUrl(1, SortOrder.POPULARITY, filter))
        assertEquals("https://www.esjzone.cc/list-21/2.html", p.buildListUrl(2, SortOrder.UPDATED, filter))
        assertEquals("https://www.esjzone.cc/list-22/3.html", p.buildListUrl(3, SortOrder.NEWEST, filter))
    }

    @Test
    fun `search maps to tags endpoint and garbage query yields empty list`() = runBlocking {
        val (p, _) = parser(
            mapOf(
                "https://www.esjzone.cc/tags-21/%E7%99%BE%E5%90%88/" to "esjzone/search_hit.html",
                "https://www.esjzone.cc/tags-21/zzqqxxnotexist12345/" to "esjzone/search_empty.html",
            ),
        )
        val hit = p.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "百合"))
        assertEquals(2, hit.size, "只应取 div.card.mb-30，侧边栏推荐不能混入")
        val empty = p.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzqqxxnotexist12345"))
        assertTrue(empty.isEmpty(), "不存在的关键词必须返回空列表: $empty")
    }

    @Test
    fun `tag and author filters map to tags endpoint with sort on first page`() {
        val (p, _) = parser()
        val byTag = p.buildListUrl(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("百合", "百合", p.source))),
        )
        assertEquals("https://www.esjzone.cc/tags-21/%E7%99%BE%E5%90%88/", byTag)
        val byTagPage2 = p.buildListUrl(
            2,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(ContentTag("百合", "百合", p.source))),
        )
        assertEquals("https://www.esjzone.cc/tags-22/%E7%99%BE%E5%90%88/2.html", byTagPage2)
        val byTagRating = p.buildListUrl(
            1,
            SortOrder.RATING,
            ContentListFilter(tags = setOf(ContentTag("百合", "百合", p.source))),
        )
        assertEquals("https://www.esjzone.cc/tags-23/%E7%99%BE%E5%90%88/", byTagRating)
        val byAuthor = p.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(author = "明太子沙律"))
        assertEquals("https://www.esjzone.cc/tags-21/%E6%98%8E%E5%A4%AA%E5%AD%90%E6%B2%99%E5%BE%8B/", byAuthor)
    }

    @Test
    fun `filter options expose real tags`() = runBlocking {
        val (p, _) = parser()
        val options = p.getFilterOptions()
        val keys = options.availableTags.map { it.key }.toSet()
        assertTrue(keys.containsAll(setOf("R18", "TS", "百合", "奇幻")), "缺少常见真实标签: $keys")
        assertTrue(options.tagGroups.isNotEmpty())
        assertTrue(options.availableTags.all { it.source == p.source })
    }

    @Test
    fun `detail page flattens details volumes and keeps chapter info`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/detail/1788983302.html" to "esjzone/detail_details.html"),
        )
        val details = p.getDetails(seed(p, "/detail/1788983302.html", "雨狐小姐的日常"))
        assertEquals("雨狐小姐的日常", details.title)
        assertEquals("https://img.ketiv.net/image/qBTSbdh2XULwQqIk", details.coverUrl)
        assertEquals("明太子沙律", details.authors.single())
        assertTrue(details.altTitles.contains("雨狐小姐"))
        assertNotNull(details.description)
        assertTrue(details.description!!.contains("圖書館"), "简介应来自 #details .description")
        assertTrue(details.description!!.contains("\n"), "简介应保留换行: ${details.description}")
        val tagNames = details.tags.map { it.key }.toSet()
        assertTrue(tagNames.containsAll(setOf("TS", "百合", "變百", "都市傳說")), "详情标签: $tagNames")
        assertEquals(ContentRating.SAFE, details.contentRating)

        val chapters = details.chapters.orEmpty()
        assertEquals(7, chapters.size, "识别出: " + chapters.map { it.title })
        assertEquals(
            listOf(
                "提問", "歷代封面/圖片(1)", "第四話：情債1", "第七話：情債4 ▣",
                "第十一話：雨過之後", "第十五話：無門2", "第十六話：無門3 ▣",
            ),
            chapters.map { it.title },
        )
        assertEquals(0, chapters[0].volume, "顶层章节不属于任何卷")
        assertNull(chapters[0].scanlator)
        assertEquals("/forum/1788983302/634847.html", chapters[0].url)
        assertEquals("《情債》", chapters[2].scanlator)
        assertEquals(1, chapters[2].volume)
        assertEquals("/forum/1788983302/580240.html", chapters[2].url)
        assertEquals("《情債》", chapters[3].scanlator)
        assertEquals(1, chapters[3].volume)
        // </details> 之后的顶层章节不能沿用上一个 details 的 summary
        assertNull(chapters[4].scanlator, "details 外部顶层章节不应有卷名")
        assertEquals(0, chapters[4].volume, "details 外部顶层章节 volume 应为 0")
        assertEquals("/forum/1788983302/583003.html", chapters[4].url)
        assertEquals("《無門》", chapters[5].scanlator)
        assertEquals(2, chapters[5].volume)
        assertNull(chapters[6].scanlator, "第二个 details 闭合后的顶层章节也不应有卷名")
        assertEquals(0, chapters[6].volume)
        assertEquals("第十六話：無門3 ▣", chapters[6].title)
        assertEquals(1f, chapters.first().number)
        assertEquals(7f, chapters.last().number)
        // 章节 id 与域名无关
        assertEquals(p.generateUid("/forum/1788983302/580240.html"), chapters[2].id)
    }

    @Test
    fun `detail page with p non volumes keeps external link chapters and marks R18 adult`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/detail/1578022447.html" to "esjzone/detail_pnon.html"),
        )
        val details = p.getDetails(
            seed(p, "/detail/1578022447.html", "魅魔的我", contentRating = null),
        )
        assertEquals(ContentRating.ADULT, details.contentRating, "详情标签含 R18 应为 ADULT")
        assertTrue(details.tags.any { it.key == "R18" })
        val chapters = details.chapters.orEmpty()
        assertEquals(5, chapters.size, "4 个站内章节 + 1 个外链章节")
        assertEquals("第一卷", chapters[0].scanlator)
        assertEquals(1, chapters[0].volume)
        assertEquals("第一卷01——从绝望开始的故事", chapters[0].title)
        assertEquals("第一卷", chapters[2].scanlator, "空 <p class=\"non\"><br></p> 不应打断当前卷")
        assertEquals(1, chapters[2].volume)
        assertEquals("第二卷", chapters[3].scanlator)
        assertEquals(2, chapters[3].volume)
        val external = chapters.last()
        assertEquals("外链章节：作者访谈", external.title)
        assertEquals("https://external.example.org/post/998877", external.url)
        assertFalse(p.isInternalChapterUrl(external.url))
        assertEquals("第二卷", external.scanlator)
        assertEquals(2, external.volume)
    }

    @Test
    fun `chapter content extracts paragraphs and images`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/forum/1788983302/626961.html" to "esjzone/chapter.html"),
        )
        val ch = chapter(p, "/forum/1788983302/626961.html", "第一話：問書少女")
        val content = requireNotNull(p.getChapterContent(ch))
        assertTrue(content.html.contains("<h1>第一話：問書少女</h1>"))
        val doc = Jsoup.parse(content.html)
        val text = doc.body().text()
        assertTrue(text.contains("讀研這活"), "正文段落应保留")
        assertTrue(text.contains("占位正文第二段"), "正文其他段落应保留")
        assertFalse(text.contains("明太子沙律"), "只取 div.forum-content，不应混入容器外的作者栏")
        val img = doc.selectFirst("img")
        assertNotNull(img)
        assertEquals("https://img.ketiv.net/image/qBTSbdh2XULwQqIk", img!!.attr("src"))
        assertEquals("no-referrer", img.attr("referrerpolicy"))
        assertEquals(1, content.images.size)
        assertEquals("https://img.ketiv.net/image/qBTSbdh2XULwQqIk", content.images.single().url)
        assertEquals("https://www.esjzone.cc/", content.images.single().headers["Referer"])

        val pages = p.getPages(ch)
        assertEquals(1, pages.size)
        val pageUrl = p.getPageUrl(pages.single())
        assertTrue(pageUrl.startsWith("data:text/html;charset=utf-8;base64,"))
        val decoded = String(Base64.getDecoder().decode(pageUrl.substringAfter("base64,")), Charsets.UTF_8)
        assertTrue(decoded.contains("讀研這活"))
    }

    @Test
    fun `chapter html strips event attributes and javascript links`() = runBlocking {
        val (p, _) = parser(
            fixtures = mapOf("https://www.esjzone.cc/forum/1788983302/626961.html" to "esjzone/chapter.html"),
            transformBody = { _, body ->
                body
                    .replace(
                        "<p>讀研這活，占位正文第一段。<br>",
                        "<p onclick=\"evil()\" onmouseover='bad()'>讀研這活，占位正文第一段。",
                    )
                    .replace(
                        "<p>「找到書了嗎？」</p>",
                        "<p>「找到書了嗎？」</p>" +
                            "<a href=\"javascript:alert(1)\">危险链接</a>" +
                            "<a href=\"jav&#9;ascript:alert(2)\">制表链接</a>" +
                            "<a href=\"data:text/html,<b>x</b>\">数据链接</a>" +
                            "<a href=\"/forum/1788983302/1.html\">相对链接</a>" +
                            "<a href=\"https://example.org/a\">外链</a>" +
                            "<svg onload=\"evil()\"><circle r=\"1\"/></svg>" +
                            "<object data=\"https://evil.example/x.swf\"></object>" +
                            "<embed src=\"https://evil.example/y.swf\">" +
                            "<form action=\"/steal\"><input name=\"a\"></form>" +
                            "<meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\">",
                    )
            },
        )
        val content = requireNotNull(
            p.getChapterContent(chapter(p, "/forum/1788983302/626961.html", "第一話：問書少女")),
        )
        assertFalse(content.html.contains("onclick="), "应移除 on* 事件属性")
        assertFalse(content.html.contains("onmouseover="), "应移除 on* 事件属性")
        assertFalse(content.html.contains("onload="), "应移除 on* 事件属性")
        assertFalse(content.html.contains("javascript:"), "应移除 javascript: 链接")
        assertFalse(content.html.contains("jav\tascript:"), "应移除控制字符混淆的 javascript 链接")
        assertFalse(content.html.contains("data:text/html"), "应移除 data: 链接")
        assertFalse(content.html.contains("<svg"), "应移除 svg")
        assertFalse(content.html.contains("<object"), "应移除 object")
        assertFalse(content.html.contains("<embed"), "应移除 embed")
        assertFalse(content.html.contains("<form"), "应移除 form")
        assertFalse(content.html.contains("<input"), "应移除 form 内的 input")
        assertFalse(content.html.contains("http-equiv"), "应移除 meta")
        assertTrue(content.html.contains("危险链接"), "链接文本应保留")
        assertTrue(content.html.contains("制表链接"), "链接文本应保留")
        assertTrue(content.html.contains("数据链接"), "链接文本应保留")
        val doc = Jsoup.parse(content.html)
        val anchors = doc.select("a")
        assertEquals(listOf("危险链接", "制表链接", "数据链接", "相对链接", "外链"), anchors.map { it.text() })
        assertFalse(anchors[0].hasAttr("href"), "javascript: 的 href 应被移除")
        assertFalse(anchors[1].hasAttr("href"), "jav\\tascript: 的 href 应被移除")
        assertFalse(anchors[2].hasAttr("href"), "data: 的 href 应被移除")
        assertEquals("/forum/1788983302/1.html", anchors[3].attr("href"), "相对路径应保留")
        assertEquals("https://example.org/a", anchors[4].attr("href"), "http(s) 外链应保留")
        assertTrue(content.html.contains("讀研這活"))
    }

    @Test
    fun `chapter title and unknown chapter url are handled safely`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/forum/1788983302/626961.html" to "esjzone/chapter.html"),
        )
        val title = "名称 <b>\"引号\"</b>"
        val content = requireNotNull(p.getChapterContent(chapter(p, "/forum/1788983302/626961.html", title)))
        assertTrue(content.html.contains("<h1>名称 &lt;b&gt;&quot;引号&quot;&lt;/b&gt;</h1>"))
    }

    @Test
    fun `external chapter in getPages returns hint page instead of crashing`() = runBlocking {
        val (p, _) = parser()
        val ch = chapter(p, "https://external.example.org/post/998877", "外链章节")
        val content = requireNotNull(p.getChapterContent(ch))
        assertTrue(content.html.contains("外部链接"))
        assertTrue(content.html.contains("https://external.example.org/post/998877"))
        assertTrue(content.images.isEmpty())
        assertEquals(1, p.getPages(ch).size)
    }

    @Test
    fun `chapters with non http external links and invalid hrefs are filtered`() {
        val (p, _) = parser()
        val doc = Jsoup.parse(
            """
            <div id="chapterList">
              <a href="#top" data-title="锚点">锚点</a>
              <a href="javascript:alert(1)" data-title="脚本">脚本</a>
              <a href="magnet:?xt=urn:btih:abc" data-title="磁链">磁链</a>
              <a href="mailto:a@b.c" data-title="邮件">邮件</a>
              <a href="https://external.example.org/post/1" data-title="外链">外链</a>
              <a href="https://www.esjzone.one/forum/1788983302/580240.html" data-title="one 站内">one 站内</a>
              <a href="/forum/1788983302/580241.html?x=1" data-title="带参站内">带参站内</a>
              <a href="https://www.esjzone.cc/forum/1788983302/580242.html?from=list#top" data-title="绝对带参">绝对带参</a>
            </div>
            """.trimIndent(),
        )
        val chapters = p.parseChapters(doc)
        assertEquals(listOf("外链", "one 站内", "带参站内", "绝对带参"), chapters.map { it.title })
        assertEquals("https://external.example.org/post/1", chapters[0].url)
        assertEquals("/forum/1788983302/580240.html", chapters[1].url)
        assertEquals("/forum/1788983302/580241.html", chapters[2].url, "站内章节 ?query 应去掉")
        assertEquals("/forum/1788983302/580242.html", chapters[3].url, "绝对站内章节 ?query/#hash 应去掉")
        assertTrue(p.isInternalChapterUrl("/forum/1788983302/580241.html?x=1"))
        assertEquals("/forum/1788983302/580241.html", p.normalizeHref("/forum/1788983302/580241.html?x=1"))
    }

    @Test
    fun `missing work page throws parse exception with url context`() = runBlocking {
        val (p, _) = parser(
            mapOf(
                "https://www.esjzone.cc/detail/1712397853.html" to "esjzone/detail_notfound.html",
                "https://www.esjzone.cc/forum/1712397853/1.html" to "esjzone/detail_notfound.html",
            ),
        )
        val seedContent = seed(p, "/detail/1712397853.html").copy(
            chapters = listOf(chapter(p, "/forum/1712397853/1.html", "旧章节")),
        )
        val error = assertThrows(ParseException::class.java) {
            runBlocking { p.getDetails(seedContent) }
        }
        assertEquals("https://www.esjzone.cc/detail/1712397853.html", error.url)
        assertTrue(error.message!!.contains("不存在"))
        val chapterError = assertThrows(ParseException::class.java) {
            runBlocking { p.getChapterContent(chapter(p, "/forum/1712397853/1.html")) }
        }
        assertEquals("https://www.esjzone.cc/forum/1712397853/1.html", chapterError.url)
    }

    @Test
    fun `login page soft block throws auth required in getDetails and getPages`() = runBlocking {
        val (p, _) = parser(
            mapOf(
                "https://www.esjzone.cc/detail/1793526804.html" to "esjzone/blocked_login.html",
                "https://www.esjzone.cc/forum/1793526804/609078.html" to "esjzone/blocked_login.html",
            ),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { p.getDetails(seed(p, "/detail/1793526804.html", "会员作品", null)) }
        }
        val ch = chapter(p, "/forum/1793526804/609078.html")
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { p.getChapterContent(ch) }
        }
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { p.getPages(ch) }
        }
    }

    @Test
    fun `forum home soft block throws auth required in getChapterContent`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/forum/1544163514/1.html" to "esjzone/blocked_forum.html"),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { p.getChapterContent(chapter(p, "/forum/1544163514/1.html")) }
        }
    }

    @Test
    fun `normal chapter page with forum h1 is not treated as blocked`() {
        val (p, _) = parser()
        val doc = Jsoup.parse(fixtureText("esjzone/chapter.html"))
        assertEquals("論壇", doc.selectFirst("h1")?.text(), "夹具页头带 論壇 h1，用来验证不会误判")
        p.ensureNotAuthBlocked(doc)
    }

    @Test
    fun `login flow posts getAuthToken then mem login with authorization header and url encoded form`() =
        runBlocking {
            val captured = mutableListOf<Triple<String, String?, String?>>()
            val (p, ctx) = parser(
                fixtures = mapOf(
                    "https://www.esjzone.cc/my/login" to "esjzone/auth_token.txt",
                    "https://www.esjzone.cc/inc/mem_login.php" to "esjzone/login_success.json",
                ),
                transformBody = { request: Request, body: String ->
                    captured += Triple(request.url.toString(), request.header("authorization"), requestBody(request))
                    body
                },
            )
            assertTrue(p.login("a+b@example.com", "p&ss=word 1"))
            assertEquals(
                listOf(
                    "https://www.esjzone.cc/my/login",
                    "https://www.esjzone.cc/inc/mem_login.php",
                ),
                ctx.requests,
            )
            val (tokenUrl, tokenAuth, tokenBody) = captured[0]
            assertEquals("https://www.esjzone.cc/my/login", tokenUrl)
            assertNull(tokenAuth, "取 token 请求不应带 authorization 头")
            assertEquals("plxf=getAuthToken", tokenBody)
            val (loginUrl, auth, body) = captured[1]
            assertEquals("https://www.esjzone.cc/inc/mem_login.php", loginUrl)
            assertEquals("testtoken-placeholder-0001", auth, "应把 token 写入 authorization 头")
            val loginBody = requireNotNull(body)
            assertTrue(loginBody.contains("email=a%2Bb%40example.com"), "email 的 + 和 @ 必须编码: $loginBody")
            assertTrue(loginBody.contains("pwd=p%26ss%3Dword+1"), "pwd 的 & = 空格必须编码: $loginBody")
            assertTrue(loginBody.contains("remember_me=1"))
        }

    @Test
    fun `login returns false when server rejects credentials`() = runBlocking {
        val (p, ctx) = parser(
            fixtures = mapOf(
                "https://www.esjzone.cc/my/login" to "esjzone/auth_token.txt",
                "https://www.esjzone.cc/inc/mem_login.php" to "esjzone/login_fail.json",
            ),
        )
        assertFalse(p.login("user@example.com", "wrongpass"))
        assertEquals(2, ctx.requests.size)
    }

    @Test
    fun `login fails with parse exception when auth token is missing or invalid`() = runBlocking {
        val (p, _) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/login" to "esjzone/blocked_login.html"),
        )
        val error = assertThrows(ParseException::class.java) {
            runBlocking { p.login("user@example.com", "password123") }
        }
        assertEquals("https://www.esjzone.cc/my/login", error.url)
        assertEquals("tok-123", p.parseAuthToken("<JinJing>tok-123</JinJing>"))
        assertEquals("tok-456", p.parseAuthToken("junk<JinJing>tok-456</JinJing>"))
        assertNull(p.parseAuthToken("  plain  "), "无 JinJing 包装不应接受裸文本 token")
        assertNull(p.parseAuthToken("<html><body>login</body></html>"))
        assertNull(p.parseAuthToken("<JinJing>unclosed"))
        assertNull(p.parseAuthToken("<JinJing></JinJing>"))
    }

    @Test
    fun `login status code parsing and authUrl follow domain`() = runBlocking {
        val (p, _) = parser()
        assertTrue(p.parseLoginResponse(301))
        assertFalse(p.parseLoginResponse(203))
        assertFalse(p.parseLoginResponse(202))

        val (p7, _) = parser()
        (p7.config as SourceConfigMock).set(p7.configKeyDomain, "www.esjzone.one")
        assertEquals("https://www.esjzone.one/my/login", p7.authUrl, "authUrl 应动态读取 domain")
    }

    @Test
    fun `isAuthorized checks server username instead of cookies`() = runBlocking {
        val (p, _) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/my_profile.html"),
        )
        assertTrue(p.isAuthorized(), "个人页带非空用户名的页面应判定为已登录")
        assertEquals("https://www.esjzone.cc/my/login", p.authUrl)

        // 匿名访问也会下发 ews_key/ews_token，但页面无用户名 → 不能视为已登录
        val (_, anonCtx) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/my_anonymous.html"),
        )
        val anon = contextWithCookies(
            anonCtx,
            listOf(
                cookie("www.esjzone.cc", "ews_key", "anon-key"),
                cookie("www.esjzone.cc", "ews_token", "anon-token"),
            ),
        )
        assertFalse(anon.isAuthorized(), "有匿名 Cookie 但页面无 user-name 必须判定未登录")

        // 匿名重定向到登录页
        val (_, loginCtx) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/blocked_login.html"),
        )
        val loginPage = contextWithCookies(
            loginCtx,
            listOf(
                cookie("www.esjzone.cc", "ews_key", "anon-key"),
                cookie("www.esjzone.cc", "ews_token", "anon-token"),
            ),
        )
        assertFalse(loginPage.isAuthorized(), "跳转回登录页必须判定未登录")

        // 匿名 JS 跳转页（无 user-name）
        val (_, redirectCtx) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/detail_notfound.html"),
        )
        val redirect = contextWithCookies(
            redirectCtx,
            listOf(
                cookie("www.esjzone.cc", "ews_key", "anon-key"),
                cookie("www.esjzone.cc", "ews_token", "anon-token"),
            ),
        )
        assertFalse(redirect.isAuthorized())
    }

    @Test
    fun `get username reads server profile page and throws on anonymous pages`() = runBlocking {
        val (p, _) = parser(
            mapOf("https://www.esjzone.cc/my/" to "esjzone/my_profile.html"),
        )
        assertEquals("測試用戶", p.getUsername())

        val (_, anonCtx) = parser(
            fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/my_anonymous.html"),
        )
        val anon = contextWithCookies(
            anonCtx,
            listOf(
                cookie("www.esjzone.cc", "ews_key", "anon-key"),
                cookie("www.esjzone.cc", "ews_token", "anon-token"),
            ),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { anon.getUsername() }
        }

        val (_, blockedCtx) = parser(fixtures = mapOf("https://www.esjzone.cc/my/" to "esjzone/blocked_login.html"))
        val p3 = contextWithCookies(
            blockedCtx,
            listOf(cookie("www.esjzone.cc", "ews_key", "anon-key")),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { p3.getUsername() }
        }
    }

    @Test
    fun `login rejects blank username or password without network requests`() = runBlocking {
        val (p, ctx) = parser()
        assertFalse(p.login("", "password"))
        assertFalse(p.login("user@example.com", ""))
        assertFalse(p.login("   ", "  "))
        assertTrue(ctx.requests.isEmpty(), "空凭据不应发起任何网络请求: ${ctx.requests}")
    }

    @Test
    fun `href normalization is domain independent and honors custom domain`() {
        val (p, _) = parser()
        assertEquals("/detail/1788983302.html", p.normalizeHref("https://www.esjzone.cc/detail/1788983302.html"))
        assertEquals("/detail/1788983302.html", p.normalizeHref("https://www.esjzone.one/detail/1788983302.html"))
        assertEquals("/forum/1788983302/634847.html", p.normalizeHref("/forum/1788983302/634847.html"))
        assertEquals(null, p.normalizeHref("javascript:void(0)"))
        assertEquals(null, p.normalizeHref("#top"))
        assertEquals(null, p.normalizeHref("https://evil.example/forum/1788983302/634847.html"))
        assertTrue(p.isInternalChapterUrl("/forum/1788983302/634847.html"))
        assertTrue(p.isInternalChapterUrl("https://www.esjzone.one/forum/1788983302/634847.html"))
        assertFalse(p.isInternalChapterUrl("https://external.example.org/post/998877"))
        assertFalse(p.isInternalChapterUrl("https://evil.example/forum/1788983302/634847.html/forum/1/2.html"))

        val (p2, _) = parser()
        (p2.config as SourceConfigMock).set(p2.configKeyDomain, "www.esjzone.one")
        assertEquals("https://www.esjzone.one/list-21/", p2.buildListUrl(1, SortOrder.UPDATED, ContentListFilter()))
        assertEquals(
            "https://www.esjzone.one/detail/1788983302.html",
            p2.normalizeHref("https://www.esjzone.cc/detail/1788983302.html")!!.toAbsoluteUrl(p2.domain),
        )
        assertTrue(p2.isInternalChapterUrl("https://www.esjzone.one/forum/1788983302/634847.html"))

        val (p3, _) = parser()
        (p3.config as SourceConfigMock).set(p3.configKeyDomain, "custom.esjzone.example")
        assertEquals(
            "/detail/1788983302.html",
            p3.normalizeHref("https://custom.esjzone.example/detail/1788983302.html"),
            "normalizeHref 应兼容用户自定义的当前 domain",
        )
        assertTrue(
            p3.isInternalChapterUrl("https://custom.esjzone.example/forum/1788983302/634847.html"),
            "isInternalChapterUrl 应识别自定义域名",
        )
        assertEquals(
            "https://custom.esjzone.example/list-21/",
            p3.buildListUrl(1, SortOrder.UPDATED, ContentListFilter()),
        )
        assertEquals(p.generateUid("/forum/1788983302/634847.html"), p3.generateUid("/forum/1788983302/634847.html"))
    }

    private fun fixtureText(name: String): String =
        javaClass.getResourceAsStream("/fixtures/$name")!!.bufferedReader().readText()
}
