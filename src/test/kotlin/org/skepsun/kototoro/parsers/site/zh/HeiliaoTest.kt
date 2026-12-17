package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.ContentParser
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.bitmap.Bitmap
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.config.ContentSourceConfig
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.LinkResolver
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid
import java.io.IOException
import java.net.URLDecoder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HeiliaoTest {

    private val context = ContentLoaderContextMock
    private val parser = Heiliao(context)

    private fun readFixtureText(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/heiliao/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun seed(
        parser: Heiliao,
        archiveId: String,
        title: String = "测试作品",
        cover: String? = null,
    ): Content {
        val path = "/archives/$archiveId/"
        return Content(
            id = parser.generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = "https://heiliao.com$path",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.HEILIAO,
        )
    }

    private fun baseResponder(request: RecordedRequest): Reply {
        if (request.method == "POST") {
            val form = parseForm(request.body.orEmpty())
            val word = form["word"].orEmpty()
            val page = form["page"]?.toIntOrNull() ?: 1
            return when {
                word in GARBAGE_QUERIES -> Reply(200, JSON, readFixtureText("search_empty.json"))
                page == 9999 -> Reply(200, JSON, readFixtureText("search_oob.json"))
                page == 2 -> Reply(200, JSON, readFixtureText("search_page2.json"))
                else -> Reply(200, JSON, readFixtureText("search_real.json"))
            }
        }
        val path = request.url.encodedPath
        return when {
            path == "/" -> Reply(200, HTML, readFixtureText("home.html"))
            path == "/page/2/" || path == "/hlcg/page/2/" ->
                Reply(200, HTML, readFixtureText("list_page2.html"))
            path == "/hlcg/" -> Reply(200, HTML, readFixtureText("list.html"))
            path == "/tags/" -> Reply(200, HTML, readFixtureText("tags.html"))
            path == "/archives/501/" -> Reply(200, HTML, readFixtureText("detail.html"))
            path.startsWith("/tag/") -> {
                val page = request.url.pathSegments.getOrNull(2)?.toIntOrNull()
                when (page) {
                    9999 -> Reply(404, HTML, "not found")
                    2 -> Reply(200, HTML, readFixtureText("tag_page2.html"))
                    else -> Reply(200, HTML, readFixtureText("tag_page.html"))
                }
            }
            path == "/archives/9999999/" -> Reply(404, HTML, "not found")
            else -> Reply(404, HTML, "not found")
        }
    }

    @Test
    fun metadataConfigurationAndCapabilities() {
        assertEquals(listOf("heiliao.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("heiliao.com", parser.configKeyDomain.defaultValue)
        assertEquals(ContentParserSource.HEILIAO, parser.source)

        val keys = ArrayList<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.contains(parser.configKeyDomain))
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(2, keys.size)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])
        assertTrue(headers["Accept"].orEmpty().contains("text/html"))

        assertEquals(EnumSet.of(SortOrder.UPDATED), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertNull(parser.authorizationProvider)
    }

    @Test
    fun listPageParsesPinnedAndNormalCardsSkipsHiddenAdsAndDedupes() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val list = replayParser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertEquals(2, list.size)

        val first = list[0]
        assertEquals("置顶测试视频 A", first.title)
        assertEquals("/archives/101/", first.url)
        assertEquals("https://heiliao.com/archives/101/", first.publicUrl)
        assertEquals("https://img.example.com/covers/101.jpg", first.coverUrl)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(RATING_UNKNOWN, first.rating, 0.001f)
        assertEquals(ContentParserSource.HEILIAO, first.source)
        assertEquals(replayParser.generateUid("/archives/101/"), first.id)
        assertTrue(first.altTitles.isEmpty())
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertNull(first.state)

        val second = list[1]
        assertEquals("普通测试视频 B", second.title)
        assertEquals("/archives/102/", second.url)
        assertEquals("https://heiliao.com/uploads/102.jpg", second.coverUrl)
        assertEquals(replayParser.generateUid("/archives/102/"), second.id)

        val request = replay.requests.single()
        assertEquals("GET", request.method)
        assertEquals("https://heiliao.com/", request.url.toString())
        assertEquals(UserAgents.CHROME_DESKTOP, request.headers["User-Agent"])
        assertEquals("zh-CN,zh;q=0.9", request.headers["Accept-Language"])
        assertNotNull(request.headers["Accept"])
    }

    @Test
    fun listPaginationCategoryRoutingAndOutOfBounds404() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val page2 = replayParser.getListPage(2, SortOrder.POPULARITY, ContentListFilter())
        assertEquals(listOf("第二页测试视频 A", "第二页置顶测试视频 B"), page2.map { it.title })
        assertEquals("https://heiliao.com/page/2/", replay.requests.last().url.toString())
        assertNull(replay.requests.last().url.query)

        val category = ContentTag("最新黑料", "category:hlcg", replayParser.source)
        val categoryPage1 = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(category)),
        )
        assertEquals(listOf("分类测试视频 A", "置顶分类测试视频 B"), categoryPage1.map { it.title })
        assertEquals("https://heiliao.com/hlcg/", replay.requests.last().url.toString())

        val categoryPage2 = replayParser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(category)),
        )
        assertEquals(2, categoryPage2.size)
        assertEquals("https://heiliao.com/hlcg/page/2/", replay.requests.last().url.toString())

        assertTrue(
            replayParser.getListPage(9999, SortOrder.UPDATED, ContentListFilter()).isEmpty(),
        )
        assertEquals("https://heiliao.com/page/9999/", replay.requests.last().url.toString())

        assertTrue(
            replayParser.getListPage(
                page = 9999,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(tags = setOf(category)),
            ).isEmpty(),
        )
        assertEquals("https://heiliao.com/hlcg/page/9999/", replay.requests.last().url.toString())

        val home = ContentTag("首页", "category:home", replayParser.source)
        replayParser.getListPage(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(home)))
        assertEquals("https://heiliao.com/page/2/", replay.requests.last().url.toString())

        val invalid = ContentTag("无效分类", "category:../evil", replayParser.source)
        val invalidRequests = replay.requests.size
        val invalidError = assertThrows(ParseException::class.java) {
            runBlocking {
                replayParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(tags = setOf(invalid)),
                )
            }
        }
        assertEquals(invalidRequests, replay.requests.size)
        assertEquals("https://heiliao.com/", invalidError.url)
        assertTrue(invalidError.message.orEmpty().contains("黑料网"))
        assertTrue(invalidError.message.orEmpty().contains("category:../evil"))

        val special = ContentTag("有料局", "category:youliao", replayParser.source)
        val specialError = assertThrows(ParseException::class.java) {
            runBlocking {
                replayParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(tags = setOf(special)),
                )
            }
        }
        assertEquals(invalidRequests, replay.requests.size)
        assertEquals("https://heiliao.com/", specialError.url)
        assertTrue(specialError.message.orEmpty().contains("黑料网"))
        assertTrue(specialError.message.orEmpty().contains("youliao"))

        val namedTag = ContentTag("测试标签一", "tag:测试标签一", replayParser.source)
        replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(namedTag, category)),
        )
        assertEquals("https://heiliao.com/hlcg/", replay.requests.last().url.toString())
    }

    @Test
    fun invalidOrUnknownFilterTagKeysThrowParseExceptionWithoutFallback() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)
        val invalidKeys = listOf(
            "unknown:foo" to "unknown:foo",
            "" to "无法识别",
            " category:hlcg" to "category:hlcg",
            "category:" to "无效的分类",
            "category:../evil" to "category:../evil",
            "category:youliao" to "youliao",
            "category:tags" to "category:tags",
            "tag:" to "无效的标签",
            "tag:   " to "无效的标签",
        )
        for ((key, fragment) in invalidKeys) {
            val requestsBefore = replay.requests.size
            val tag = ContentTag("非法标签", key, replayParser.source)
            val error = assertThrows(ParseException::class.java) {
                runBlocking {
                    replayParser.getListPage(
                        page = 1,
                        order = SortOrder.UPDATED,
                        filter = ContentListFilter(tags = setOf(tag)),
                    )
                }
            }
            assertEquals(requestsBefore, replay.requests.size, "非法 key 不应发出 HTTP 请求: $key")
            assertEquals("https://heiliao.com/", error.url)
            assertTrue(error.message.orEmpty().contains("黑料网"), "错误应包含站点: ${error.message}")
            assertTrue(
                error.message.orEmpty().contains(fragment),
                "错误应包含 $fragment: ${error.message}",
            )
        }

        val mixedTags = setOf(
            ContentTag("有料局", "category:youliao", replayParser.source),
            ContentTag("合法标签", "tag:2", replayParser.source),
        )
        val mixedError = assertThrows(ParseException::class.java) {
            runBlocking {
                replayParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(tags = mixedTags),
                )
            }
        }
        assertTrue(mixedError.message.orEmpty().contains("黑料网"))
        assertTrue(replay.requests.isEmpty())

        val buildUrlError = assertThrows(ParseException::class.java) {
            replayParser.buildListUrl(
                1,
                ContentListFilter(tags = setOf(ContentTag("未知", "bad:key", replayParser.source))),
            )
        }
        assertTrue(buildUrlError.message.orEmpty().contains("bad:key"))
    }

    @Test
    fun filterOptionsContainNavCategoriesAndTagCloud() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val options = replayParser.getFilterOptions()
        assertEquals(
            listOf("https://heiliao.com/", "https://heiliao.com/tags/"),
            replay.requests.map { it.url.toString() },
        )

        assertEquals(2, options.tagGroups.size)
        val categories = options.tagGroups[0]
        assertEquals("分类", categories.title)
        assertTrue(categories.isExclusive)
        assertEquals(
            listOf("category:home", "category:hlcg", "category:jrrs"),
            categories.tags.map { it.key },
        )
        assertEquals(listOf("首页", "最新黑料", "今日热瓜"), categories.tags.map { it.title })
        assertFalse(categories.tags.any { it.key == "category:youliao" })
        assertFalse(categories.tags.any { it.key == "category:tags" })

        val tags = options.tagGroups[1]
        assertEquals("标签", tags.title)
        assertTrue(tags.isExclusive)
        assertEquals(listOf("tag:测试标签一", "tag:测试标签二"), tags.tags.map { it.key })
        assertEquals(listOf("测试标签一", "测试标签二"), tags.tags.map { it.title })

        assertEquals(
            listOf(
                "category:home",
                "category:hlcg",
                "category:jrrs",
                "tag:测试标签一",
                "tag:测试标签二",
            ),
            options.availableTags.map { it.key },
        )
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun filterOptionsAreCachedPerDomainAndRefreshOnDomainChange() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val first = replayParser.getFilterOptions()
        assertEquals(
            listOf("https://heiliao.com/", "https://heiliao.com/tags/"),
            replay.requests.map { it.url.toString() },
        )

        val second = replayParser.getFilterOptions()
        assertSame(first, second, "同一域名 TTL 内应命中缓存")
        assertEquals(2, replay.requests.size, "命中缓存后不应再发 HTTP 请求")

        val config = replayParser.config as SourceConfigMock
        config.set(replayParser.configKeyDomain, "mirror.example")
        val third = replayParser.getFilterOptions()
        assertEquals(4, replay.requests.size, "切换域名后应重新加载缓存")
        assertEquals(
            listOf("https://mirror.example/", "https://mirror.example/tags/"),
            replay.requests.takeLast(2).map { it.url.toString() },
        )
        assertEquals(
            first.availableTags.map { it.key },
            third.availableTags.map { it.key },
        )

        assertSame(third, replayParser.getFilterOptions())
        assertEquals(4, replay.requests.size, "新域名 TTL 内应命中缓存")
    }

    @Test
    fun filterOptionsFailureIsNotCached() = runBlocking {
        var failTags = true
        val replay = ReplayContext { request ->
            if (request.url.encodedPath == "/tags/" && failTags) {
                throw IOException("tags offline")
            }
            baseResponder(request)
        }
        val replayParser = Heiliao(replay)

        val error = assertThrows(IOException::class.java) {
            runBlocking { replayParser.getFilterOptions() }
        }
        assertTrue(error.message.orEmpty().contains("tags offline"))
        assertEquals(2, replay.requests.size)

        failTags = false
        val options = replayParser.getFilterOptions()
        assertEquals(4, replay.requests.size, "失败后下一次调用应重新请求")
        assertTrue(options.availableTags.isNotEmpty())

        assertSame(options, replayParser.getFilterOptions())
        assertEquals(4, replay.requests.size, "成功结果应写入缓存")
    }

    @Test
    fun filterOptionsLimitTotalTagCountAndKeepCategoryOrder() = runBlocking {
        val categoryAnchors = buildString {
            append("""<a class="category-nav__link" href="/"><span class="category-nav__label">首页</span></a>""")
            for (i in 0 until 8) {
                append(
                    """<a class="category-nav__link" href="/cat$i/">""" +
                        """<span class="category-nav__label">分类$i</span></a>""",
                )
            }
        }
        val tagAnchors = buildString {
            for (i in 0 until 150) {
                append("""<a href="/tag/tag$i/">标签$i</a>""")
            }
        }
        val replay = ReplayContext { request ->
            when (request.url.encodedPath) {
                "/" -> Reply(200, HTML, """<html><body><nav>$categoryAnchors</nav></body></html>""")
                "/tags/" -> Reply(
                    200,
                    HTML,
                    """<html><body><div class="tags-cloud-list">$tagAnchors</div></body></html>""",
                )
                else -> Reply(404, HTML, "not found")
            }
        }
        val replayParser = Heiliao(replay)

        val options = replayParser.getFilterOptions()
        val categories = options.tagGroups.first { it.title == "分类" }.tags
        val tags = options.tagGroups.first { it.title == "标签" }.tags
        assertEquals(9, categories.size)
        assertEquals(111, tags.size)
        assertEquals(120, options.availableTags.size)
        assertTrue(options.availableTags.size <= 120)
        assertEquals(listOf("category:home", "category:cat0"), categories.take(2).map { it.key })
        assertEquals("tag:tag0", tags.first().key)
        assertEquals("tag:tag110", tags.last().key)
        assertEquals(
            (categories.map { it.key } + tags.map { it.key }),
            options.availableTags.map { it.key },
        )
    }

    @Test
    fun tagPagesParseResultsAndRouteNumericAndEncodedTagNames() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val numeric = ContentTag("标签甲", "tag:2", replayParser.source)
        val page1 = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(numeric)),
        )
        assertEquals(listOf("标签测试视频 A", "标签测试视频 B"), page1.map { it.title })
        assertEquals("https://heiliao.com/tag/2/", replay.requests.last().url.toString())
        assertEquals("/archives/301/", page1.first().url)
        assertEquals("https://img.example.com/tag/301.jpg", page1.first().coverUrl)
        assertEquals("https://heiliao.com/uploads/tag/302.jpg", page1.last().coverUrl)
        assertTrue(page1.all { it.contentRating == ContentRating.ADULT })
        assertTrue(page1.all { it.state == null && it.rating == RATING_UNKNOWN })

        val page2 = replayParser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(numeric)),
        )
        assertEquals(listOf("标签第二页测试视频"), page2.map { it.title })
        assertEquals("https://heiliao.com/tag/2/2/", replay.requests.last().url.toString())

        val named = ContentTag("测试标签一", "tag:测试标签一", replayParser.source)
        val namedPage = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(named)),
        )
        assertEquals(
            "https://heiliao.com/tag/%E6%B5%8B%E8%AF%95%E6%A0%87%E7%AD%BE%E4%B8%80/",
            replay.requests.last().url.toString(),
        )
        assertEquals(2, namedPage.size)
        assertEquals(
            "https://heiliao.com/tag/%E6%B5%8B%E8%AF%95%E6%A0%87%E7%AD%BE%E4%B8%80/2/",
            replayParser.buildListUrl(2, ContentListFilter(tags = setOf(named))),
        )
        val namedPage2 = replayParser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(named)),
        )
        assertEquals(
            "https://heiliao.com/tag/%E6%B5%8B%E8%AF%95%E6%A0%87%E7%AD%BE%E4%B8%80/2/",
            replay.requests.last().url.toString(),
        )
        assertEquals(listOf("标签第二页测试视频"), namedPage2.map { it.title })

        assertTrue(
            replayParser.getListPage(
                page = 9999,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(tags = setOf(numeric)),
            ).isEmpty(),
        )
        assertEquals("https://heiliao.com/tag/2/9999/", replay.requests.last().url.toString())

        val options = replayParser.getFilterOptions()
        val cloudTag = options.availableTags.first { it.key == "tag:测试标签二" }
        val cloudPage = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(cloudTag)),
        )
        assertEquals(
            "https://heiliao.com/tag/%E6%B5%8B%E8%AF%95%E6%A0%87%E7%AD%BE%E4%BA%8C/",
            replay.requests.last().url.toString(),
        )
        assertEquals(2, cloudPage.size)
    }

    @Test
    fun detailParsesTitleDescriptionTagsCoverChaptersAndTimestamp() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)
        val base = seed(replayParser, "501", title = "旧标题")

        val details = replayParser.getDetails(base)
        assertEquals("https://heiliao.com/archives/501/", replay.requests.single().url.toString())
        assertEquals(base.id, details.id)
        assertEquals(base.url, details.url)
        assertEquals(base.source, details.source)
        assertEquals("测试详情视频标题", details.title)
        assertEquals("测试详情简介，仅用于离线夹具。", details.description)
        assertEquals("https://heiliao.com/archives/501/", details.publicUrl)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals("https://img.example.com/poster1.jpg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(setOf("测试作者"), details.authors)
        assertEquals(listOf("tag:2", "tag:测试标签一"), details.tags.map { it.key })
        assertEquals(listOf("标签甲", "测试标签一"), details.tags.map { it.title })

        val chapters = details.chapters.orEmpty()
        assertEquals(2, chapters.size)
        assertEquals(listOf("视频 1", "视频 2"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f), chapters.map { it.number })
        assertEquals(listOf(0, 0), chapters.map { it.volume })
        assertEquals(
            listOf("/archives/501/#video-1", "/archives/501/#video-2"),
            chapters.map { it.url },
        )
        assertEquals(2, chapters.map { it.id }.toSet().size)
        assertTrue(chapters.all { it.id == replayParser.generateUid(it.url) })
        assertTrue(chapters.all { it.scanlator == null && it.branch == null })
        assertTrue(chapters.all { it.source == ContentParserSource.HEILIAO })
        val expectedUploadDate = OffsetDateTime.parse("2026-01-02T03:04:05+08:00")
            .toInstant()
            .toEpochMilli()
        assertTrue(chapters.all { it.uploadDate == expectedUploadDate })

        val withCover = base.copy(coverUrl = "https://img.example.com/base-cover.jpg")
        val detailsWithCover = replayParser.getDetails(withCover)
        assertEquals("https://img.example.com/base-cover.jpg", detailsWithCover.coverUrl)
        assertEquals("https://img.example.com/base-cover.jpg", detailsWithCover.largeCoverUrl)
    }

    @Test
    fun detailFallbackCoverDateOnlyDescriptionAndBaseFields() = runBlocking {
        val replay = ReplayContext { request ->
            if (request.method == "GET" && request.url.encodedPath == "/archives/501/") {
                Reply(200, HTML, readFixtureText("detail_fallback.html"))
            } else {
                baseResponder(request)
            }
        }
        val replayParser = Heiliao(replay)
        val base = seed(replayParser, "501", title = "旧标题").copy(
            authors = setOf("原始作者"),
            tags = setOf(ContentTag("原始标签", "tag:原始标签", replayParser.source)),
        )

        val details = replayParser.getDetails(base)
        assertEquals("测试兜底详情标题", details.title)
        assertEquals("测试兜底正文简介。", details.description)
        assertEquals("https://img.example.com/body-cover-fallback.jpg", details.coverUrl)
        assertEquals("https://img.example.com/body-cover-fallback.jpg", details.largeCoverUrl)
        assertEquals(setOf("原始作者"), details.authors)
        assertEquals(listOf("tag:原始标签"), details.tags.map { it.key })

        val chapter = details.chapters.orEmpty().single()
        assertEquals("视频 1", chapter.title)
        val expectedUploadDate = LocalDate.parse("2026-01-02")
            .atStartOfDay(ZoneId.of("Asia/Shanghai"))
            .toInstant()
            .toEpochMilli()
        assertEquals(expectedUploadDate, chapter.uploadDate)

        val pages = replayParser.getPages(chapter)
        val page = pages.single()
        assertEquals("https://cdn.example.com/video/501-1.m3u8?token=offline-token", page.url)
        assertNull(page.preview)
    }

    @Test
    fun getPagesRefetchesDetailReturnsStreamHeadersAndNeverFetchesMedia() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)
        val details = replayParser.getDetails(seed(replayParser, "501"))
        val chapters = details.chapters.orEmpty()
        replay.requests.clear()

        val firstPage = replayParser.getPages(chapters[0]).single()
        assertEquals("https://cdn.example.com/video/501-1.m3u8?token=offline-token", firstPage.url)
        assertEquals("https://img.example.com/poster1.jpg", firstPage.preview)
        assertEquals("https://heiliao.com/archives/501/", firstPage.headers?.get("Referer"))
        assertEquals(UserAgents.CHROME_DESKTOP, firstPage.headers?.get("User-Agent"))
        assertEquals(ContentParserSource.HEILIAO, firstPage.source)
        assertEquals(replayParser.generateUid("/archives/501/#video-1"), firstPage.id)
        assertEquals(1, replay.requests.size)
        assertEquals("https://heiliao.com/archives/501/", replay.requests.single().url.toString())
        assertTrue(replay.requests.none { it.url.host == "cdn.example.com" })

        val secondPage = replayParser.getPages(chapters[1]).single()
        assertEquals("https://cdn.example.com/video/501-2.mp4?token=offline-token", secondPage.url)
        assertEquals("https://img.example.com/poster2.jpg", secondPage.preview)
        assertEquals("https://heiliao.com/archives/501/", secondPage.headers?.get("Referer"))
        assertEquals(replayParser.generateUid("/archives/501/#video-2"), secondPage.id)
        assertNotEquals(firstPage.id, secondPage.id)
        assertEquals(2, replay.requests.size)
        assertTrue(replay.requests.all { it.url.host == "heiliao.com" })

        val outOfRange = assertThrows(ParseException::class.java) {
            runBlocking {
                val chapter = chapters[0].copy(url = "/archives/501/#video-99")
                replayParser.getPages(chapter)
            }
        }
        assertTrue(outOfRange.message.orEmpty().contains("黑料网"))
        assertTrue(outOfRange.message.orEmpty().contains("播放器"))
    }

    @Test
    fun searchPostsFormIgnoresRecommendationsAndReturnsEmptyForGarbageAndOob() = runBlocking {
        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)

        val results = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(query = "测试关键词"),
        )
        assertEquals(listOf("搜索测试命中 A", "搜索测试命中 B"), results.map { it.title })
        assertEquals("/archives/601/", results[0].url)
        assertEquals("https://heiliao.com/archives/601/", results[0].publicUrl)
        assertEquals("https://img.example.com/search/601.jpg", results[0].coverUrl)
        assertEquals("https://heiliao.com/uploads/search-602.jpg", results[1].coverUrl)
        assertEquals(ContentParserSource.HEILIAO, results[0].source)
        assertEquals(ContentRating.ADULT, results[0].contentRating)
        assertEquals(RATING_UNKNOWN, results[0].rating, 0.001f)
        assertTrue(results[0].tags.isEmpty())
        assertNull(results[0].state)
        assertTrue(results[0].authors.isEmpty())
        assertEquals(replayParser.generateUid("/archives/601/"), results[0].id)

        val request = replay.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://heiliao.com/index/search_article", request.url.toString())
        val form = parseForm(request.body.orEmpty())
        assertEquals("测试关键词", form["word"])
        assertEquals("1", form["page"])
        assertEquals("web", form["oauth_type"])
        assertEquals("XMLHttpRequest", request.headers["X-Requested-With"])
        assertEquals("https://heiliao.com/search/", request.headers["Referer"])
        assertTrue(request.headers["Accept"].orEmpty().contains("application/json"))
        assertEquals(UserAgents.CHROME_DESKTOP, request.headers["User-Agent"])
        assertTrue(request.body.orEmpty().contains("word=%E6%B5%8B%E8%AF%95%E5%85%B3%E9%94%AE%E8%AF%8D"))

        val page2 = replayParser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(query = "测试关键词"),
        )
        assertEquals(listOf("搜索第二页命中"), page2.map { it.title })
        assertEquals("2", parseForm(replay.requests.last().body.orEmpty())["page"])

        for (garbage in GARBAGE_QUERIES) {
            val before = replay.requests.size
            val empty = replayParser.getListPage(
                page = 1,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾查询应返回空: $garbage")
            assertEquals(before + 1, replay.requests.size)
            assertEquals(garbage, parseForm(replay.requests.last().body.orEmpty())["word"])
        }

        val oob = replayParser.getListPage(
            page = 9999,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(query = "测试关键词"),
        )
        assertTrue(oob.isEmpty())
        assertEquals("9999", parseForm(replay.requests.last().body.orEmpty())["page"])

        val beforePrecedence = replay.requests.size
        val queryWithTags = replayParser.getListPage(
            page = 1,
            order = SortOrder.POPULARITY,
            filter = ContentListFilter(
                query = "  测试关键词  ",
                tags = setOf(ContentTag("最新黑料", "category:hlcg", replayParser.source)),
            ),
        )
        assertEquals(2, queryWithTags.size)
        assertEquals(beforePrecedence + 1, replay.requests.size)
        val queryRequest = replay.requests.last()
        assertEquals("POST", queryRequest.method)
        assertEquals("https://heiliao.com/index/search_article", queryRequest.url.toString())
        assertEquals("测试关键词", parseForm(queryRequest.body.orEmpty())["word"])
    }

    @Test
    fun searchProtocolErrorsBecomeParseExceptions() = runBlocking {
        fun expectParseError(reply: Reply, expectedFragment: String) {
            val replay = ReplayContext { reply }
            val replayParser = Heiliao(replay)
            val error = assertThrows(ParseException::class.java) {
                runBlocking {
                    replayParser.getListPage(
                        page = 1,
                        order = SortOrder.UPDATED,
                        filter = ContentListFilter(query = "测试"),
                    )
                }
            }
            assertEquals("https://heiliao.com/index/search_article", error.url)
            assertTrue(error.message.orEmpty().contains("黑料网"), "错误应包含站点: ${error.message}")
            assertTrue(
                error.message.orEmpty().contains(expectedFragment),
                "错误应包含 $expectedFragment: ${error.message}",
            )
        }

        expectParseError(Reply(200, JSON, readFixtureText("search_error.json")), "测试搜索错误")
        expectParseError(Reply(200, JSON, readFixtureText("search_missing_data.json")), "data")
        expectParseError(Reply(200, JSON, """{"code":0,"data":{"cur_page":1,"total_page":1}}"""), "list")
        expectParseError(Reply(200, JSON, "not-json-body"), "JSON")
    }

    @Test
    fun malformedListAndDetailStructuresThrowParseExceptions() = runBlocking {
        val missingContainerReplay = ReplayContext {
            Reply(200, HTML, "<html><body><p>缺少列表容器</p></body></html>")
        }
        val missingContainerParser = Heiliao(missingContainerReplay)
        val listError = assertThrows(ParseException::class.java) {
            runBlocking {
                missingContainerParser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
            }
        }
        assertEquals("https://heiliao.com/", listError.url)
        assertTrue(listError.message.orEmpty().contains("黑料网"))
        assertTrue(listError.message.orEmpty().contains(".video-list"))

        val emptyContainerReplay = ReplayContext {
            Reply(200, HTML, """<html><body><div class="video-list"></div></body></html>""")
        }
        val emptyContainerParser = Heiliao(emptyContainerReplay)
        assertTrue(emptyContainerParser.getListPage(1, SortOrder.UPDATED, ContentListFilter()).isEmpty())

        fun expectDetailError(detailBody: String, fragment: String) {
            val replay = ReplayContext { request ->
                if (request.url.encodedPath == "/archives/501/") {
                    Reply(200, HTML, detailBody)
                } else {
                    baseResponder(request)
                }
            }
            val replayParser = Heiliao(replay)
            val error = assertThrows(ParseException::class.java) {
                runBlocking { replayParser.getDetails(seed(replayParser, "501")) }
            }
            assertEquals("https://heiliao.com/archives/501/", error.url)
            assertTrue(error.message.orEmpty().contains("黑料网"))
            assertTrue(error.message.orEmpty().contains(fragment), "错误应包含 $fragment: ${error.message}")
        }

        expectDetailError(
            """<html><body><h1 class="detail-title">无播放器</h1></body></html>""",
            "播放器",
        )
        expectDetailError(
            """<html><body><div class="dplayer" config="{bad"></div></body></html>""",
            "config",
        )
        expectDetailError(
            """<html><body><div class="dplayer" config='{"video":{"url":""}}'></div></body></html>""",
            "播放地址",
        )
        expectDetailError(
            """<html><body><div class="tag-main-list"></div></body></html>""",
            "播放器",
        )
    }

    @Test
    fun firstPageNotFoundPropagatesButPaginationNotFoundReturnsEmpty() = runBlocking {
        val replay = ReplayContext { Reply(404, HTML, "not found") }
        val replayParser = Heiliao(replay)

        val firstPageError = assertThrows(NotFoundException::class.java) {
            runBlocking { replayParser.getListPage(1, SortOrder.UPDATED, ContentListFilter()) }
        }
        assertTrue(firstPageError.message.orEmpty().contains("https://heiliao.com/"))
        assertTrue(replayParser.getListPage(2, SortOrder.UPDATED, ContentListFilter()).isEmpty())
        assertEquals("https://heiliao.com/page/2/", replay.requests.last().url.toString())

        val category = ContentTag("最新黑料", "category:hlcg", replayParser.source)
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                replayParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(tags = setOf(category)),
                )
            }
        }
        assertTrue(
            replayParser.getListPage(
                page = 2,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(tags = setOf(category)),
            ).isEmpty(),
        )

        val tag = ContentTag("标签甲", "tag:2", replayParser.source)
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                replayParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(tags = setOf(tag)),
                )
            }
        }
        assertTrue(
            replayParser.getListPage(
                page = 2,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(tags = setOf(tag)),
            ).isEmpty(),
        )

        val detailNotFound = assertThrows(NotFoundException::class.java) {
            runBlocking { replayParser.getDetails(seed(replayParser, "9999999")) }
        }
        assertTrue(detailNotFound.message.orEmpty().contains("https://heiliao.com/archives/9999999/"))
    }

    @Test
    fun ioAndAuthorizationErrorsPropagate() = runBlocking {
        val ioReplay = ReplayContext { throw IOException("offline io") }
        val ioParser = Heiliao(ioReplay)
        for (page in listOf(1, 2)) {
            val error = assertThrows(IOException::class.java) {
                runBlocking {
                    ioParser.getListPage(page, SortOrder.UPDATED, ContentListFilter())
                }
            }
            assertFalse(error is NotFoundException)
            assertTrue(error.message.orEmpty().contains("offline io"))
        }
        val detailError = assertThrows(IOException::class.java) {
            runBlocking { ioParser.getDetails(seed(ioParser, "501")) }
        }
        assertTrue(detailError.message.orEmpty().contains("offline io"))

        val searchIoReplay = ReplayContext { throw IOException("search offline io") }
        val searchIoParser = Heiliao(searchIoReplay)
        val searchError = assertThrows(IOException::class.java) {
            runBlocking {
                searchIoParser.getListPage(
                    page = 1,
                    order = SortOrder.UPDATED,
                    filter = ContentListFilter(query = "测试"),
                )
            }
        }
        assertTrue(searchError.message.orEmpty().contains("search offline io"))

        val authReplay = ReplayContext {
            throw AuthRequiredException(ContentParserSource.HEILIAO)
        }
        val authParser = Heiliao(authReplay)
        val authError = assertThrows(AuthRequiredException::class.java) {
            runBlocking {
                authParser.getListPage(2, SortOrder.UPDATED, ContentListFilter())
            }
        }
        assertEquals(ContentParserSource.HEILIAO, authError.source)
    }

    @Test
    fun cancellationPropagatesFromPagedListRequest() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val replay = ReplayContext {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            Reply(200, HTML, readFixtureText("list_page2.html"))
        }
        val replayParser = Heiliao(replay)
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            replayParser.getListPage(2, SortOrder.UPDATED, ContentListFilter())
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS), "请求未开始")
            deferred.cancel()
            val error = runCatching { deferred.await() }.exceptionOrNull()
            assertTrue(error is CancellationException, "应传播 CancellationException，实际: $error")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun customDomainAndUserAgentApplyToAllRequestsAndIdsStayStable() = runBlocking {
        val defaultReplay = ReplayContext { baseResponder(it) }
        val defaultParser = Heiliao(defaultReplay)
        val defaultList = defaultParser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        val defaultDetails = defaultParser.getDetails(seed(defaultParser, "501"))
        val defaultIds = defaultList.map { it.id }
        val defaultChapterIds = defaultDetails.chapters.orEmpty().map { it.id }
        assertEquals(
            defaultList.first().id,
            defaultParser.generateUid("/archives/101/"),
        )

        val replay = ReplayContext { baseResponder(it) }
        val replayParser = Heiliao(replay)
        val config = replayParser.config as SourceConfigMock
        val userAgentKey = mutableListOf<ConfigKey<*>>()
            .also { replayParser.onCreateConfig(it) }
            .filterIsInstance<ConfigKey.UserAgent>()
            .single()
        config.set(replayParser.configKeyDomain, "mirror.example")
        config.set(userAgentKey, "Custom Heiliao UA/1.0")
        assertEquals("mirror.example", replayParser.domain)

        val list = replayParser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertEquals(defaultIds, list.map { it.id })
        assertEquals("https://mirror.example/archives/101/", list.first().publicUrl)
        assertEquals("Custom Heiliao UA/1.0", replay.requests.last().headers["User-Agent"])

        val details = replayParser.getDetails(seed(replayParser, "501"))
        assertEquals("https://mirror.example/archives/501/", replay.requests.last().url.toString())
        assertEquals("https://mirror.example/archives/501/", details.publicUrl)
        assertEquals(defaultChapterIds, details.chapters.orEmpty().map { it.id })

        val page = replayParser.getPages(details.chapters.orEmpty().first()).single()
        assertEquals("https://mirror.example/archives/501/", page.headers?.get("Referer"))
        assertEquals("Custom Heiliao UA/1.0", page.headers?.get("User-Agent"))
        assertEquals("https://mirror.example/archives/501/", replay.requests.last().url.toString())

        val options = replayParser.getFilterOptions()
        val optionRequests = replay.requests.takeLast(2)
        assertEquals(
            listOf("https://mirror.example/", "https://mirror.example/tags/"),
            optionRequests.map { it.url.toString() },
        )
        assertEquals(
            listOf("Custom Heiliao UA/1.0", "Custom Heiliao UA/1.0"),
            optionRequests.map { it.headers["User-Agent"] },
        )

        val cloudTag = options.availableTags.first { it.key == "tag:测试标签一" }
        replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(cloudTag)),
        )
        assertEquals(
            "https://mirror.example/tag/%E6%B5%8B%E8%AF%95%E6%A0%87%E7%AD%BE%E4%B8%80/",
            replay.requests.last().url.toString(),
        )

        val category = options.availableTags.first { it.key == "category:hlcg" }
        replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(category)),
        )
        assertEquals("https://mirror.example/hlcg/", replay.requests.last().url.toString())

        val search = replayParser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(query = "测试关键词"),
        )
        assertEquals(2, search.size)
        val searchRequest = replay.requests.last()
        assertEquals("POST", searchRequest.method)
        assertEquals("https://mirror.example/index/search_article", searchRequest.url.toString())
        assertEquals("https://mirror.example/search/", searchRequest.headers["Referer"])

        assertTrue(replay.requests.all { it.url.host == "mirror.example" })
    }

    @Test
    fun interceptDecryptsEncryptedImageAndLeavesMediaResponseUntouched() = runBlocking {
        val replay = ReplayContext { Reply(404, HTML, "not found") }
        val parser = Heiliao(replay)
        val original = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
        ) + ByteArray(24) { (it + 1).toByte() }
        val padding = 16 - (original.size % 16)
        val padded = original + ByteArray(padding) { padding.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec("f5d965df75336270".toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("97b60394abc2fbe1".toByteArray(Charsets.UTF_8)),
        )
        val encrypted = cipher.doFinal(padded)
        assertEquals(0, encrypted.size % 16)

        val imageClient = OkHttpClient.Builder()
            .addInterceptor(parser)
            .addInterceptor { chain ->
                val request = chain.request()
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(encrypted.toResponseBody("binary/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        val imageResponse = imageClient.newCall(
            Request.Builder().url("https://pic.example.com/cover.png").build(),
        ).await()
        imageResponse.use { response ->
            assertEquals("image/png", response.header("Content-Type"))
            val body = response.body ?: error("Missing image body")
            assertArrayEquals(original, body.bytes())
        }

        val mediaClient = OkHttpClient.Builder()
            .addInterceptor(parser)
            .addInterceptor { chain ->
                val request = chain.request()
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/vnd.apple.mpegurl")
                    .body("#EXTM3U\n".toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                    .build()
            }
            .build()
        val mediaResponse = mediaClient.newCall(
            Request.Builder().url("https://cdn.example.com/video/index.m3u8").build(),
        ).await()
        mediaResponse.use { response ->
            assertEquals("application/vnd.apple.mpegurl", response.header("Content-Type"))
            assertEquals("#EXTM3U\n", response.body?.string())
        }
    }

    private fun parseForm(body: String): Map<String, String> {
        if (body.isBlank()) {
            return emptyMap()
        }
        return body.split('&').associate { part ->
            val rawName = part.substringBefore('=')
            val rawValue = part.substringAfter('=', "")
            URLDecoder.decode(rawName, Charsets.UTF_8.name()) to URLDecoder.decode(rawValue, Charsets.UTF_8.name())
        }
    }

    private class ReplayContext(
        val config: SourceConfigMock = SourceConfigMock(),
        private val responder: (RecordedRequest) -> Reply,
    ) : ContentLoaderContext() {
        val requests = ArrayList<RecordedRequest>()

        override val cookieJar = ContentLoaderContextMock.cookieJar

        override val httpClient: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val requestBody = request.body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    if (buffer.size == 0L) null else buffer.readUtf8()
                }
                val recorded = RecordedRequest(
                    method = request.method,
                    url = request.url,
                    headers = request.headers,
                    body = requestBody,
                )
                requests.add(recorded)
                val reply = responder(recorded)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(reply.code)
                    .message(if (reply.code in 200..299) "OK" else "HTTP ${reply.code}")
                    .header("Content-Type", reply.contentType)
                    .body(reply.body.toResponseBody(reply.contentType.toMediaType()))
                    .build()
            }
            .build()

        @Deprecated("Deprecated in Java")
        override suspend fun evaluateJs(script: String): String? = null

        override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

        override fun getConfig(source: ContentSource): ContentSourceConfig = config

        override fun getPreferredLocales(): List<Locale> = ContentLoaderContextMock.getPreferredLocales()

        override fun getDefaultUserAgent(): String = ContentLoaderContextMock.getDefaultUserAgent()

        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

        override fun createBitmap(width: Int, height: Int): Bitmap =
            ContentLoaderContextMock.createBitmap(width, height)

        override fun newParserInstance(source: ContentSource): ContentParser =
            ContentLoaderContextMock.newParserInstance(source)

        override fun newLinkResolver(link: HttpUrl): LinkResolver = ContentLoaderContextMock.newLinkResolver(link)
    }

    private data class RecordedRequest(
        val method: String,
        val url: HttpUrl,
        val headers: okhttp3.Headers,
        val body: String?,
    )

    private class Reply(
        val code: Int,
        val contentType: String,
        val body: ByteArray,
    ) {
        constructor(code: Int, contentType: String, body: String) : this(
            code,
            contentType,
            body.toByteArray(Charsets.UTF_8),
        )
    }

    private companion object {
        const val HTML = "text/html; charset=utf-8"
        const val JSON = "application/json; charset=utf-8"
        val GARBAGE_QUERIES = setOf("垃圾词A", "垃圾词B")
    }
}
