package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.IOException
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.CloudFlareProtectedException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.OffsetDateTime
import java.util.Base64
import java.util.EnumSet
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class MeiriDasaiTest {

    private class InteractiveActionRequiredException : IOException("Interactive required")

    private val base = "https://www.mrds66.com"
    private val searchKeyword = "测试 关键词"
    private val searchKeywordUrl = "$base/search/%E6%B5%8B%E8%AF%95%20%E5%85%B3%E9%94%AE%E8%AF%8D/"
    private val junkQuery = "垃圾词"
    private val junkQueryUrl = "$base/search/%E5%9E%83%E5%9C%BE%E8%AF%8D/"
    private val collectionTag = ContentTag("合集", "tag:合集", ContentParserSource.MEIRIDASAI)

    private fun parser(
        extraFixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<MeiriDasai, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "$base/" to "meiridasai/list_home.html",
            "$base/page/2/" to "meiridasai/list_home_page2.html",
            "$base/page/3/" to "meiridasai/not_found.html",
            "$base/category/xazd/" to "meiridasai/list_category.html",
            "$base/category/xazd/2/" to "meiridasai/list_category_page2.html",
            "$base/tag/%E5%90%88%E9%9B%86/" to "meiridasai/list_tag.html",
            "$base/tag/%E5%90%88%E9%9B%86/2/" to "meiridasai/list_tag_page2.html",
            "$base/search/%E6%B5%8B%E8%AF%95%20%E5%85%B3%E9%94%AE%E8%AF%8D/" to "meiridasai/list_search.html",
            "$base/search/%E5%9E%83%E5%9C%BE%E8%AF%8D/" to "meiridasai/search_empty.html",
            "$base/search/%E5%9E%83%E5%9C%BE%E8%AF%8D/2/" to "meiridasai/not_found.html",
            "$base/search/404/" to "meiridasai/not_found.html",
            "$base/tags.html" to "meiridasai/tags_page1.html",
            "$base/tags/2/" to "meiridasai/tags_page2.html",
            "$base/archives/101/" to "meiridasai/detail_single.html",
            "$base/archives/102/" to "meiridasai/detail_multi.html",
            "$base/archives/103/" to "meiridasai/detail_no_video.html",
            "$base/archives/104/" to "meiridasai/detail_broken_json.html",
            "$base/archives/105/" to "meiridasai/detail_invalid_url.html",
            "$base/archives/106/" to "meiridasai/detail_mixed_players.html",
        )
        fixtures.putAll(extraFixtures)
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return MeiriDasai(context) to context
    }

    @Test
    fun `metadata config and capabilities match site`() {
        val (parser, _) = parser()

        assertEquals(listOf("www.mrds66.com", "mrds66.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.mrds66.com", parser.configKeyDomain.defaultValue)
        assertEquals(30, parser.pageSize)
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(EnumSet.of(SortOrder.NEWEST), parser.availableSortOrders)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentConfig = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentConfig.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentConfig), keys.toSet())

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertNotNull(headers["Accept"])
        assertEquals("zh-CN,zh;q=0.9,en;q=0.8", headers["Accept-Language"])

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
    }

    @Test
    fun `configured domain is used for requests while content ids stay domain independent`() = runBlocking {
        val mirror = "mirror.example"
        val (parser, context) = parser(
            extraFixtures = mapOf("https://$mirror/" to "meiridasai/list_home.html"),
        )
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf("https://$mirror/"), context.requests)
        assertEquals(
            "https://$mirror/category/xazd/2/",
            parser.buildListUrl(
                2,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(ContentTag("校园学生", "category:xazd", parser.source))),
            ),
        )
        assertTrue(items.isNotEmpty())
        val first = items.first()
        assertEquals(parser.generateUid("/archives/101/"), first.id)
        assertEquals("/archives/101/", first.url)
        assertEquals("https://$mirror/archives/101/", first.publicUrl)
    }

    @Test
    fun `filter options parse categories and first page tags without duplicates`() = runBlocking {
        val (parser, context) = parser()

        val options = parser.getFilterOptions()

        assertEquals(listOf("$base/tags.html"), context.requests)
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(listOf("分类", "标签"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups[0].isExclusive)
        assertTrue(options.tagGroups[1].isExclusive)

        val categories = options.tagGroups.first { it.title == "分类" }.tags
        assertEquals(
            listOf("category:mrds", "category:xazd", "category:fctg"),
            categories.map { it.key },
        )
        assertEquals(listOf("每日大赛", "校园学生", "反差泄密"), categories.map { it.title })
        assertTrue(categories.all { it.source == parser.source })

        val tags = options.tagGroups.first { it.title == "标签" }.tags
        assertEquals(
            listOf("tag:合集", "tag:反差", "tag:测试 标签"),
            tags.map { it.key },
        )
        assertEquals(listOf("合集", "反差", "测试 标签"), tags.map { it.title })
        assertEquals((categories + tags).toList(), options.availableTags.toList())
        assertEquals(6, options.availableTags.size)
    }

    @Test
    fun `filter options are cached per domain until ttl expires`() = runBlocking {
        val mirror = "mirror.example"
        val (parser, context) = parser(
            extraFixtures = mapOf(
                "https://$mirror/tags.html" to "meiridasai/tags_page1.html",
            ),
        )

        val first = parser.getFilterOptions()
        val cached = parser.getFilterOptions()

        assertSame(first, cached)
        assertEquals(listOf("$base/tags.html"), context.requests)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        val mirrorOptions = parser.getFilterOptions()
        val mirrorCached = parser.getFilterOptions()

        assertSame(mirrorOptions, mirrorCached)
        assertEquals(listOf("$base/tags.html", "https://$mirror/tags.html"), context.requests)
        assertEquals(6, mirrorOptions.availableTags.size)
    }

    @Test
    fun `filter options truncate tags at the limit without paging`() = runBlocking {
        val extraTags = buildString {
            repeat(900) { index ->
                val number = index + 1
                append(
                    """<a class="itags" href="https://www.mrds66.com/tag/%E5%A4%87%E7%94%A8$number/">备用$number</a>""",
                )
            }
        }
        val (parser, context) = parser(
            transformBody = { _, body -> body.replace("<!-- EXTRA_TAGS -->", extraTags) },
        )

        val options = parser.getFilterOptions()

        assertEquals(listOf("$base/tags.html"), context.requests)
        val tags = options.tagGroups.first { it.title == "标签" }.tags
        assertEquals(100, tags.size)
        assertEquals(100, tags.map { it.key }.toSet().size)
        assertTrue(tags.any { it.key == "tag:合集" })
        assertTrue(tags.any { it.key == "tag:备用1" })
        assertTrue(tags.any { it.key == "tag:备用97" })
        assertFalse(tags.any { it.key == "tag:备用98" })
        assertTrue(tags.all { it.key.startsWith("tag:") })
        assertEquals(3, options.tagGroups.first { it.title == "分类" }.tags.size)
        assertEquals(103, options.availableTags.size)
        assertTrue(options.availableTags.size <= 120)
    }

    @Test
    fun `filter options fall back to built in categories when tags page has none`() = runBlocking {
        val (parser, context) = parser(
            transformBody = { _, body ->
                body.replace(Regex("""<nav class="site-nav">.*?</nav>""", RegexOption.DOT_MATCHES_ALL), "")
                    .replace("下一页", "末页")
            },
        )

        val options = parser.getFilterOptions()

        assertEquals(listOf("$base/tags.html"), context.requests)
        val categories = options.tagGroups.first { it.title == "分类" }.tags
        assertEquals(20, categories.size)
        assertEquals("每日大赛", categories.first { it.key == "category:mrds" }.title)
        assertEquals("AI剧场", categories.first { it.key == "category:aijc" }.title)
        assertEquals(3, options.tagGroups.first { it.title == "标签" }.tags.size)
        assertEquals(23, options.availableTags.size)
    }

    @Test
    fun `buildListUrl encodes routes and respects query and tag precedence`() {
        val (parser, _) = parser()
        val category = ContentTag("校园学生", "category:xazd", parser.source)
        val spacedTag = ContentTag("测试 标签", "tag:测试 标签", parser.source)
        val searchFilter = ContentListFilter(query = searchKeyword)

        assertEquals("$base/", parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals("$base/page/2/", parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(searchKeywordUrl, parser.buildListUrl(1, SortOrder.NEWEST, searchFilter))
        assertEquals(
            "${searchKeywordUrl}2/",
            parser.buildListUrl(2, SortOrder.NEWEST, searchFilter),
        )
        assertEquals(
            searchKeywordUrl,
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = searchKeyword, tags = setOf(collectionTag))),
        )
        assertEquals(
            searchKeywordUrl,
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "  $searchKeyword  ")),
        )
        assertEquals(
            "$base/category/xazd/",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))),
        )
        assertEquals(
            "$base/category/xazd/3/",
            parser.buildListUrl(3, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))),
        )
        assertEquals(
            "$base/tag/%E5%90%88%E9%9B%86/",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(collectionTag))),
        )
        assertEquals(
            "$base/tag/%E6%B5%8B%E8%AF%95%20%E6%A0%87%E7%AD%BE/2/",
            parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(spacedTag))),
        )
        // 未知 key 或旧格式 key（只有标题）退化为站点标签路由
        assertEquals(
            "$base/tag/%E5%90%88%E9%9B%86/",
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(ContentTag("合集", "合集", parser.source))),
            ),
        )
        assertEquals(
            "$base/tag/%E5%90%88%E9%9B%86/",
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(ContentTag("合集", "tag:", parser.source))),
            ),
        )
        assertEquals(
            "$base/category/xazd/",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = linkedSetOf(category, collectionTag))),
        )
        assertEquals(
            "$base/",
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(ContentTag("空分类", "category:", parser.source))),
            ),
        )
    }

    @Test
    fun `list page parses cards removes badges and filters ads and recommendations`() = runBlocking {
        val (parser, context) = parser()

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf("$base/"), context.requests)
        assertEquals(2, items.size)
        assertEquals(listOf("/archives/101/", "/archives/102/"), items.map { it.url })

        val first = items[0]
        assertEquals(parser.generateUid("/archives/101/"), first.id)
        assertEquals("测试标题 A", first.title)
        assertEquals("$base/archives/101/", first.publicUrl)
        assertEquals("https://pic.example.test/covers/101.jpeg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(setOf("测试作者 A"), first.authors)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertTrue(first.tags.isEmpty())
        assertNull(first.state)
        assertNull(first.description)
        assertNull(first.chapters)
        assertEquals(parser.source, first.source)

        val second = items[1]
        assertEquals("测试标题 B", second.title)
        assertEquals("https://pic.example.test/covers/102.jpeg", second.coverUrl)
        assertEquals(setOf("测试作者 B"), second.authors)
    }

    @Test
    fun `list pagination routes home category and tag pages`() = runBlocking {
        val (parser, context) = parser()
        val category = ContentTag("校园学生", "category:xazd", parser.source)
        val tag = ContentTag("合集", "tag:合集", parser.source)

        val homePage2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val categoryPage1 = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category)),
        )
        val categoryPage2 = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category)),
        )
        val tagPage1 = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        val tagPage2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))

        assertEquals(
            listOf(
                "$base/page/2/",
                "$base/category/xazd/",
                "$base/category/xazd/2/",
                "$base/tag/%E5%90%88%E9%9B%86/",
                "$base/tag/%E5%90%88%E9%9B%86/2/",
            ),
            context.requests,
        )
        assertEquals(listOf("/archives/103/"), homePage2.map { it.url })
        assertEquals(listOf("/archives/104/"), categoryPage1.map { it.url })
        assertEquals(listOf("/archives/105/"), categoryPage2.map { it.url })
        assertEquals(listOf("/archives/106/"), tagPage1.map { it.url })
        assertEquals(listOf("/archives/107/"), tagPage2.map { it.url })
    }

    @Test
    fun `search returns real hits and empty list for no results`() = runBlocking {
        val (parser, context) = parser()

        val hits = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = searchKeyword),
        )
        val noResults = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = junkQuery),
        )

        assertEquals(listOf(searchKeywordUrl, junkQueryUrl), context.requests)
        assertEquals(2, hits.size)
        assertEquals(listOf("搜索命中 A", "搜索命中 B"), hits.map { it.title })
        assertTrue(noResults.isEmpty())
    }

    @Test
    fun `out of range list pages return empty but first page not found throws`() = runBlocking {
        val (page2Parser, page2Context) = parser(
            responseCodes = mapOf("$base/page/2/" to 404),
        )
        assertTrue(
            page2Parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty(),
        )
        assertEquals(listOf("$base/page/2/"), page2Context.requests)

        val (emptyPageParser, _) = parser()
        assertTrue(
            emptyPageParser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty(),
        )

        val (firstPageParser, firstPageContext) = parser(
            responseCodes = mapOf("$base/" to 404),
        )
        val error = assertThrows(NotFoundException::class.java) {
            runBlocking {
                firstPageParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals("$base/", error.url)
        assertEquals(listOf("$base/"), firstPageContext.requests)

        val (notFoundPageParser, _) = parser()
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                notFoundPageParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "404"))
            }
        }
    }

    @Test
    fun `missing list structure raises parse exception with context`() {
        val (parser, _) = parser(
            transformBody = { _, _ -> "<html><head><title>异常页面</title></head><body></body></html>" },
        )

        val error = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }

        assertTrue(error.message.orEmpty().contains("每日大赛"))
        assertTrue(error.message.orEmpty().contains("列表"))
        assertEquals("$base/", error.url)
    }

    @Test
    fun `detail parses metadata categories tags chapters and relative date`() = runBlocking {
        val (parser, context) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(seed)

        assertEquals(listOf("$base/", "$base/archives/101/"), context.requests)
        assertEquals(seed.id, details.id)
        assertEquals("/archives/101/", details.url)
        assertEquals("$base/archives/101/", details.publicUrl)
        assertEquals("测试标题 A", details.title)
        assertEquals("测试简介 A", details.description)
        assertEquals("https://pic.example.test/covers/101.jpeg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(setOf("测试作者 A"), details.authors)
        assertEquals(
            linkedSetOf(
                ContentTag("每日大赛", "category:mrds", parser.source),
                ContentTag("校园学生", "category:xazd", parser.source),
                ContentTag("合集", "tag:合集", parser.source),
                ContentTag("反差", "tag:反差", parser.source),
            ),
            details.tags,
        )

        val published = OffsetDateTime.parse("2026-12-10T19:50:00+07:00").toInstant().toEpochMilli()
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("/archives/101/|video:1"), chapter.id)
        assertEquals("视频 1", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("/archives/101/", chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(published, chapter.uploadDate)
        assertEquals(parser.source, chapter.source)
    }

    @Test
    fun `detail accepts public url and absolute urls but requests configured domain`() = runBlocking {
        val (parser1, context1) = parser()
        val seed = Content(
            id = parser1.generateUid("/archives/101/"),
            title = "种子",
            altTitles = emptySet(),
            url = "https://old-mirror.example/archives/101/",
            publicUrl = "https://old-mirror.example/archives/101/",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser1.source,
        )
        val fromAbsolute = parser1.getDetails(seed)
        assertEquals(listOf("$base/archives/101/"), context1.requests)
        assertEquals("/archives/101/", fromAbsolute.url)
        assertEquals("$base/archives/101/", fromAbsolute.publicUrl)

        val (parser2, context2) = parser()
        val fromPublic = parser2.getDetails(
            seed.copy(url = "", publicUrl = "$base/archives/101/"),
        )
        assertEquals(listOf("$base/archives/101/"), context2.requests)
        assertEquals("/archives/101/", fromPublic.url)
    }

    @Test
    fun `detail splits multiple players into ordered video chapters`() = runBlocking {
        val (parser, context) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(
                id = parser.generateUid("/archives/102/"),
                url = "/archives/102/",
                publicUrl = "$base/archives/102/",
            )

        val details = parser.getDetails(seed)

        assertEquals(listOf("$base/", "$base/archives/102/"), context.requests)
        assertEquals("测试多视频", details.title)
        assertEquals("测试多视频简介", details.description)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(
            linkedSetOf(
                ContentTag("每日大赛", "category:mrds", parser.source),
                ContentTag("校园学生", "category:xazd", parser.source),
            ),
            details.tags,
        )
        val published = OffsetDateTime.parse("2026-12-11T10:00:00+07:00").toInstant().toEpochMilli()
        val chapters = details.chapters.orEmpty()
        assertEquals(4, chapters.size)
        assertEquals(4, chapters.map { it.id }.toSet().size)
        chapters.forEachIndexed { index, chapter ->
            val number = index + 1
            assertEquals(parser.generateUid("/archives/102/|video:$number"), chapter.id)
            assertEquals("视频 $number", chapter.title)
            assertEquals(number.toFloat(), chapter.number)
            assertEquals(0, chapter.volume)
            assertEquals("/archives/102/", chapter.url)
            assertEquals(published, chapter.uploadDate)
            assertEquals(parser.source, chapter.source)
        }
        assertNotEquals(chapters[0].id, chapters[1].id)
    }

    @Test
    fun `browser challenge on uncached pages is handed to host browser`() {
        val item = articleWithChapters()
        val detailUrl = "$base/archives/101/"
        val pageUrl = "$base/page/2/"
        val tagsUrl = "$base/tags.html"
        val urls = listOf(detailUrl, pageUrl, tagsUrl)
        val (parser, context) = parser(
            extraFixtures = urls.associateWith { "meiridasai/browser_challenge.html" },
            responseCodes = urls.associateWith { 403 },
        )
        val hostError = InteractiveActionRequiredException()
        context.browserActionError = { hostError }

        val calls = listOf<Pair<String, suspend () -> Any>>(
            detailUrl to { parser.getDetails(item) },
            detailUrl to { parser.getPages(item.chapters.orEmpty().first()) },
            pageUrl to { parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) },
            tagsUrl to { parser.getFilterOptions() },
        )
        for ((_, call) in calls) {
            val error = assertThrows(InteractiveActionRequiredException::class.java) {
                runBlocking { call() }
            }
            assertSame(hostError, error)
        }
        assertEquals(calls.map { it.first }, context.browserActions)

        context.browserActionError = { IllegalStateException("host") }
        val wrapped = assertThrows(CloudFlareProtectedException::class.java) {
            runBlocking { parser.getDetails(item) }
        }
        assertEquals(detailUrl, wrapped.url)

        context.browserActionError = null
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(item) }
        }
    }

    @Test
    fun `ordinary forbidden page stays an http error without browser action`() {
        val item = articleWithChapters()
        val (parser, context) = parser(responseCodes = mapOf("$base/archives/101/" to 403))
        val error = assertThrows(HttpStatusException::class.java) {
            runBlocking { parser.getDetails(item) }
        }
        assertEquals(403, error.statusCode)
        assertTrue(context.browserActions.isEmpty())
    }

    @Test
    fun `detail without players returns empty chapters`() = runBlocking {
        val (parser, _) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(url = "/archives/103/", publicUrl = "$base/archives/103/")

        val details = parser.getDetails(seed)

        assertEquals("纯文字文章", details.title)
        assertEquals("无视频文章简介", details.description)
        assertEquals(
            linkedSetOf(
                ContentTag("热搜吃瓜", "category:rstt", parser.source),
                ContentTag("吃瓜", "tag:吃瓜", parser.source),
            ),
            details.tags,
        )
        assertTrue(details.chapters.orEmpty().isEmpty())
    }

    @Test
    fun `all invalid player configs degrade to empty chapters and getPages reports unavailable stream`() =
        runBlocking {
            val (brokenParser, _) = parser()
            val brokenSeed = Content(
                id = brokenParser.generateUid("/archives/104/"),
                title = "损坏配置",
                altTitles = emptySet(),
                url = "/archives/104/",
                publicUrl = "$base/archives/104/",
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = brokenParser.source,
            )
            val broken = brokenParser.getDetails(brokenSeed)
            assertEquals("损坏配置", broken.title)
            assertTrue(broken.chapters.orEmpty().isEmpty())

            val (invalidParser, _) = parser()
            val invalidSeed = brokenSeed.copy(
                id = invalidParser.generateUid("/archives/105/"),
                url = "/archives/105/",
                publicUrl = "$base/archives/105/",
            )
            val invalid = invalidParser.getDetails(invalidSeed)
            assertTrue(invalid.chapters.orEmpty().isEmpty())

            val placeholderChapter = ContentChapter(
                id = invalidParser.generateUid("/archives/105/|video:1"),
                title = "视频 1",
                number = 1f,
                volume = 0,
                url = "/archives/105/",
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = invalidParser.source,
            )
            val unavailable = assertThrows(ParseException::class.java) {
                runBlocking { invalidParser.getPages(placeholderChapter) }
            }
            assertEquals("$base/archives/105/", unavailable.url)
            assertTrue(unavailable.message.orEmpty().contains("未找到可播放视频"))
        }

    @Test
    fun `single broken player is skipped while valid player remains playable`() = runBlocking {
        val (parser, context) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(
                id = parser.generateUid("/archives/106/"),
                url = "/archives/106/",
                publicUrl = "$base/archives/106/",
            )

        val details = parser.getDetails(seed)

        assertEquals("测试混合播放器", details.title)
        assertEquals(setOf("测试作者 混合"), details.authors)
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/archives/106/|video:1"), chapter.id)
        assertEquals("视频 1", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals("/archives/106/", chapter.url)

        val page = parser.getPages(chapter).single()
        assertEquals(
            "https://hls.example.test/videos/106-good.m3u8?auth_key=test-token-mixed",
            page.url,
        )
        assertEquals("https://pic.example.test/covers/106.jpeg", page.preview)
        assertEquals("$base/archives/106/", page.headers?.get("Referer"))
        assertEquals(
            listOf("$base/", "$base/archives/106/", "$base/archives/106/"),
            context.requests,
        )
    }

    @Test
    fun `getPages refetches detail selects player and returns stream with headers`() = runBlocking {
        val (parser, context) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(seed)
        val chapter = details.chapters.orEmpty().single()

        val pages = parser.getPages(chapter)

        assertEquals(
            listOf("$base/", "$base/archives/101/", "$base/archives/101/"),
            context.requests,
        )
        val page = pages.single()
        assertEquals(parser.generateUid("/archives/101/|video:1|stream"), page.id)
        assertEquals(
            "https://hls.example.test/videos/101.m3u8?auth_key=test-token-a",
            page.url,
        )
        assertEquals("https://pic.example.test/covers/101.jpeg", page.preview)
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertEquals("$base/archives/101/", page.headers?.get("Referer"))
        assertEquals(parser.source, page.source)
        assertEquals(page.url, parser.getPageUrl(page))
    }

    @Test
    fun `getPages maps each video chapter and falls back to h265 stream`() = runBlocking {
        val (parser, context) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(
                id = parser.generateUid("/archives/102/"),
                url = "/archives/102/",
                publicUrl = "$base/archives/102/",
            )
        val details = parser.getDetails(seed)
        val chapters = details.chapters.orEmpty()

        val pages = chapters.map { parser.getPages(it).single() }

        assertEquals(
            listOf(
                "https://hls.example.test/videos/102-1.m3u8?auth_key=test-token-1",
                "https://hls.example.test/videos/102-2-h265.m3u8?auth_key=test-token-2",
                "https://hls.example.test/videos/102-3.mp4?auth_key=test-token-3",
                "https://hls.example.test/videos/102-4.m3u8?auth_key=test-token-4",
            ),
            pages.map { it.url },
        )
        assertEquals(6, context.requests.size)
        assertEquals(5, context.requests.count { it == "$base/archives/102/" })
        pages.forEach { page ->
            assertEquals("https://pic.example.test/covers/102.jpeg", page.preview)
            assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
            assertEquals("$base/archives/102/", page.headers?.get("Referer"))
            assertEquals(page.url, parser.getPageUrl(page))
        }
    }

    @Test
    fun `getPages reports missing chapter or article without video`() = runBlocking {
        val (parser, _) = parser()
        val seed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val chapter = parser.getDetails(seed).chapters.orEmpty().single()

        val missing = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getPages(chapter.copy(title = "视频 9", number = 9f))
            }
        }
        assertEquals("$base/archives/101/", missing.url)
        assertTrue(missing.message.orEmpty().contains("视频章节不存在"))

        val noVideo = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getPages(
                    chapter.copy(url = "/archives/103/", title = "视频 1", number = 1f),
                )
            }
        }
        assertEquals("$base/archives/103/", noVideo.url)
        assertTrue(noVideo.message.orEmpty().contains("未找到可播放视频"))
    }

    @Test
    fun `intercept decrypts encrypted covers and passes streams through`() {
        val (parser, _) = parser()
        val plain = Base64.getDecoder().decode(ONE_PIXEL_PNG)

        val (imageType, imageBytes) = requestThroughInterceptor(
            parser = parser,
            url = "https://pic.example.test/covers/encrypted.jpeg?auth_key=test",
            body = encrypt(plain),
            contentType = "binary/octet-stream",
        )
        assertEquals("image/png", imageType)
        assertArrayEquals(plain, imageBytes)

        val streamBody = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(Charsets.UTF_8)
        val (streamType, streamBytes) = requestThroughInterceptor(
            parser = parser,
            url = "https://hls.example.test/videos/101.m3u8?auth_key=test",
            body = streamBody,
            contentType = "application/vnd.apple.mpegurl",
        )
        assertEquals("application/vnd.apple.mpegurl", streamType)
        assertArrayEquals(streamBody, streamBytes)
    }

    private fun articleWithChapters(): Content = runBlocking {
        val (parser, _) = parser()
        parser.getDetails(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first())
    }

    private fun requestThroughInterceptor(
        parser: MeiriDasai,
        url: String,
        body: ByteArray,
        contentType: String,
    ): Pair<String, ByteArray> {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> parser.intercept(chain) }
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", contentType)
                    .body(body.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            val type = response.body.contentType().toString()
            val bytes = response.body.bytes()
            return type to bytes
        }
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val padding = 16 - plain.size % 16
        val padded = plain + ByteArray(padding) { padding.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(KEY, "AES"),
            IvParameterSpec(IV),
        )
        return cipher.doFinal(padded)
    }

    private companion object {
        val KEY = "f5d965df75336270".toByteArray(Charsets.UTF_8)
        val IV = "97b60394abc2fbe1".toByteArray(Charsets.UTF_8)

        /** 1x1 透明 PNG */
        const val ONE_PIXEL_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    }
}
