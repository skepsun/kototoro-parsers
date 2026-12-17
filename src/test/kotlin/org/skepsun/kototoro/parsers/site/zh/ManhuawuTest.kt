package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.io.IOException

class ManhuawuTest {

    private val host = "www.mhua5.com"
    private val baseUrl = "https://$host"

    private fun seed(path: String): Content = Content(
        id = 4242L,
        title = "seed title",
        altTitles = emptySet(),
        url = path,
        publicUrl = "$baseUrl$path",
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.MANHUAWU,
    )

    private fun chapter(path: String = "/index.php/chapter/196437"): ContentChapter = ContentChapter(
        id = 100L,
        title = "01",
        number = 1f,
        volume = 0,
        url = path,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = ContentParserSource.MANHUAWU,
    )

    private fun tag(key: String, title: String): ContentTag = ContentTag(
        title = title,
        key = key,
        source = ContentParserSource.MANHUAWU,
    )

    private fun filter(
        query: String? = null,
        author: String? = null,
        tags: Set<ContentTag> = emptySet(),
    ): ContentListFilter = ContentListFilter(
        query = query,
        author = author,
        tags = tags,
    )

    @Test
    fun `exposes source metadata, domain presets, user agent and request headers`() {
        val parser = Manhuawu(OfflineContentLoaderContext())
        val source = parser.source as ContentParserSource

        assertEquals("MANHUAWU", source.name)
        assertEquals("漫画屋", source.title)
        assertEquals("zh", source.locale)
        assertEquals(ContentType.MANGA, source.contentType)
        assertFalse(source.isBroken)

        assertEquals(listOf("www.mhua5.com", "mhua5.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.mhua5.com", parser.configKeyDomain.defaultValue)
        assertEquals("www.mhua5.com", parser.domain)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentKey), keys.toSet())

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"].orEmpty().contains("text/html"))
        assertTrue(headers["Accept"].orEmpty().contains("image/webp"))
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])
        assertEquals("$baseUrl/", headers["Referer"])

        (parser.config as SourceConfigMock).set(userAgentKey, "ManhuawuCustomUA/1.0")
        assertEquals("ManhuawuCustomUA/1.0", parser.getRequestHeaders()["User-Agent"])
        assertEquals("ManhuawuCustomUA/1.0", parser.config[userAgentKey])
    }

    @Test
    fun `exposes real sort orders, filter capabilities and grouped filter options`() = runBlocking {
        val parser = Manhuawu(OfflineContentLoaderContext())

        assertEquals(
            setOf(
                SortOrder.UPDATED,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_MONTH,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_TODAY,
                SortOrder.RATING,
            ),
            parser.availableSortOrders,
        )
        assertEquals(6, parser.availableSortOrders.size)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)

        val capabilities = parser.filterCapabilities
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertTrue(capabilities.isAuthorSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(listOf("首页栏目", "榜单"), options.tagGroups.map { it.title })
        assertEquals(4, options.tagGroups[0].tags.size)
        assertEquals(9, options.tagGroups[1].tags.size)
        assertEquals(13, options.availableTags.size)
        assertEquals(
            listOf("home:featured", "home:rising", "home:completed", "home:recent"),
            options.tagGroups[0].tags.map { it.key },
        )
        assertEquals(
            listOf(
                "rank:hot",
                "rank:month",
                "rank:week",
                "rank:day",
                "rank:ascension",
                "rank:score",
                "rank:fav",
                "rank:reward",
                "rank:ticket",
            ),
            options.tagGroups[1].tags.map { it.key },
        )
        assertEquals(
            listOf(
                "首页精选",
                "上升最快",
                "完结大作",
                "最近更新",
                "年度榜",
                "本月榜",
                "本周榜",
                "今日榜",
                "上升榜",
                "评分榜",
                "收藏榜",
                "打赏榜",
                "月票榜",
            ),
            options.availableTags.map { it.title },
        )
        assertEquals(
            options.tagGroups[0].tags.map { it.key } + options.tagGroups[1].tags.map { it.key },
            options.availableTags.map { it.key },
        )
        assertTrue(options.availableTags.all { it.source == ContentParserSource.MANHUAWU })
        assertTrue(options.availableTags.none { it.key.startsWith("tag:") })
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `builds browse, filter, search and author urls with documented precedence`() {
        val parser = Manhuawu(OfflineContentLoaderContext())

        assertEquals(
            "$baseUrl/index.php/custom/update",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/hot",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/month",
            parser.buildListUrl(1, SortOrder.POPULARITY_MONTH, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/week",
            parser.buildListUrl(1, SortOrder.POPULARITY_WEEK, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/day",
            parser.buildListUrl(1, SortOrder.POPULARITY_TODAY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/score",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/update",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/index.php/custom/update",
            parser.buildListUrl(1, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY),
        )

        assertEquals(
            "$baseUrl/",
            parser.buildListUrl(1, SortOrder.POPULARITY, filter(tags = setOf(tag("home:featured", "首页精选")))),
        )
        assertEquals(
            "$baseUrl/",
            parser.buildListUrl(1, SortOrder.POPULARITY, filter(tags = setOf(tag("home:rising", "上升最快")))),
        )
        assertEquals(
            "$baseUrl/",
            parser.buildListUrl(1, SortOrder.POPULARITY, filter(tags = setOf(tag("home:completed", "完结大作")))),
        )
        assertEquals(
            "$baseUrl/",
            parser.buildListUrl(1, SortOrder.POPULARITY, filter(tags = setOf(tag("home:recent", "最近更新")))),
        )

        val rankPaths = linkedMapOf(
            "rank:hot" to "/index.php/custom/hot",
            "rank:month" to "/index.php/custom/month",
            "rank:week" to "/index.php/custom/week",
            "rank:day" to "/index.php/custom/day",
            "rank:ascension" to "/index.php/custom/ascension",
            "rank:score" to "/index.php/custom/score",
            "rank:fav" to "/index.php/custom/fav",
            "rank:reward" to "/index.php/custom/reward",
            "rank:ticket" to "/index.php/custom/ticket",
        )
        for ((key, path) in rankPaths) {
            assertEquals(
                "$baseUrl$path",
                parser.buildListUrl(1, SortOrder.UPDATED, filter(tags = setOf(tag(key, key)))),
                "Unexpected url for $key",
            )
        }

        assertEquals(
            "$baseUrl/index.php/custom/month",
            parser.buildListUrl(1, SortOrder.POPULARITY, filter(tags = setOf(tag("rank:month", "本月榜")))),
        )
        assertNull(
            parser.buildListUrl(2, SortOrder.UPDATED, filter(tags = setOf(tag("home:featured", "首页精选")))),
        )
        assertNull(
            parser.buildListUrl(2, SortOrder.UPDATED, filter(tags = setOf(tag("rank:hot", "年度榜")))),
        )
        assertNull(parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY))

        assertEquals(
            "$baseUrl/",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                filter(tags = linkedSetOf(tag("rank:hot", "年度榜"), tag("home:recent", "最近更新"))),
            ),
        )
        val unknownTagError = assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                filter(tags = setOf(tag("tag:999", "未知"))),
            )
        }
        assertEquals(baseUrl, unknownTagError.url)
        assertTrue(unknownTagError.message.orEmpty().contains("漫画屋"))
        assertTrue(unknownTagError.message.orEmpty().contains("tag:999"))

        val mixedUnknownError = assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                filter(
                    tags = linkedSetOf(
                        tag("rank:hot", "年度榜"),
                        tag("tag:999", "未知"),
                        tag("bad-key", "非法"),
                    ),
                ),
            )
        }
        val mixedMessage = mixedUnknownError.message.orEmpty()
        assertTrue(mixedMessage.contains("bad-key"))
        assertTrue(mixedMessage.contains("tag:999"))

        val queryWithUnknownTagError = assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                filter(query = "斗", tags = setOf(tag("tag:999", "未知"))),
            )
        }
        assertTrue(queryWithUnknownTagError.message.orEmpty().contains("tag:999"))

        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                2,
                SortOrder.UPDATED,
                filter(tags = setOf(tag("tag:999", "未知"))),
            )
        }

        val context = OfflineContentLoaderContext()
        val guardedParser = Manhuawu(context)
        val requestBlockedError = assertThrows(ParseException::class.java) {
            runBlocking {
                guardedParser.getListPage(
                    1,
                    SortOrder.UPDATED,
                    filter(tags = setOf(tag("tag:999", "未知"))),
                )
            }
        }
        assertEquals(baseUrl, requestBlockedError.url)
        assertTrue(requestBlockedError.message.orEmpty().contains("tag:999"))
        assertTrue(context.requests.isEmpty())

        val searchHitUrl = "$baseUrl/index.php/search/%E6%96%97%E7%A0%B4%E8%8B%8D%E7%A9%B9"
        assertEquals(
            searchHitUrl,
            parser.buildListUrl(1, SortOrder.UPDATED, filter(query = "  斗破苍穹  ")),
        )
        assertEquals(
            "$searchHitUrl/2",
            parser.buildListUrl(2, SortOrder.POPULARITY, filter(query = "斗破苍穹", tags = setOf(tag("rank:hot", "年度榜")))),
        )
        assertEquals(
            "$baseUrl/index.php/search/Fate%2Fstay",
            parser.buildListUrl(1, SortOrder.UPDATED, filter(query = "Fate/stay")),
        )
        assertEquals(
            "$baseUrl/index.php/search/A%20B%26C",
            parser.buildListUrl(1, SortOrder.UPDATED, filter(query = " A B&C ")),
        )
        assertEquals(
            "$baseUrl/index.php/search/%E7%9F%A5%E9%9F%B3%E6%BC%AB%E5%AE%A2%20%E4%BB%BB%E7%BF%94",
            parser.buildListUrl(1, SortOrder.UPDATED, filter(author = " 知音漫客 任翔 ")),
        )
        assertEquals(
            "$baseUrl/index.php/search/%E7%9F%A5%E9%9F%B3%E6%BC%AB%E5%AE%A2%20%E4%BB%BB%E7%BF%94/2",
            parser.buildListUrl(2, SortOrder.UPDATED, filter(author = "知音漫客 任翔")),
        )
        assertEquals(
            "$baseUrl/index.php/search/%E6%96%97",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                filter(
                    query = " 斗 ",
                    author = "知音漫客 任翔",
                    tags = setOf(tag("rank:hot", "年度榜")),
                ),
            ),
        )
        assertEquals(
            "$baseUrl/index.php/custom/hot",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                filter(query = "   ", author = "   ", tags = setOf(tag("rank:hot", "年度榜"))),
            ),
        )
    }

    @Test
    fun `parses home sections and rejects missing section markers`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf("$baseUrl/" to "manhuawu/home.html"),
        )
        val parser = Manhuawu(context)

        val featured = parser.getListPage(1, SortOrder.UPDATED, filter(tags = setOf(tag("home:featured", "首页精选"))))
        assertEquals(listOf("无尽吞噬", "逆天邪神", "妖神记"), featured.map { it.title })
        assertEquals("$baseUrl/", context.requests.last())

        val big = featured[0]
        assertEquals("/index.php/comic/wujintunshi", big.url)
        assertEquals("$baseUrl/index.php/comic/wujintunshi", big.publicUrl)
        assertEquals(parser.generateUid("/index.php/comic/wujintunshi"), big.id)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20231023/65360b73c9116-750x999.jpg!cover-400",
            big.coverUrl,
        )
        assertEquals(setOf("火星动漫"), big.authors)
        assertEquals(
            "连续考核成绩全院最差的杨尘，被所有人嘲笑排挤，直到他觉醒上古魔龙血脉。",
            big.description,
        )
        assertEquals(RATING_UNKNOWN, big.rating)
        assertEquals(ContentRating.SAFE, big.contentRating)
        assertTrue(big.tags.isEmpty())
        assertNull(big.state)
        assertTrue(big.altTitles.isEmpty())
        assertEquals(ContentParserSource.MANHUAWU, big.source)

        val second = featured[1]
        assertEquals("逆天邪神", second.title)
        assertEquals("http://oss.mkzcdn.com/comic/cover/20200717/5f111b00973b7-750x999.jpg!cover-400", second.coverUrl)
        assertTrue(second.authors.isEmpty())
        assertEquals("一代邪神陨落，转世重生，逆天改命。", second.description)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20230106/63b78ffa50572-750x999.jpg!cover-400",
            featured[2].coverUrl,
        )
        assertEquals("妖神一出，谁与争锋。", featured[2].description)

        val rising = parser.getListPage(1, SortOrder.UPDATED, filter(tags = setOf(tag("home:rising", "上升最快"))))
        assertEquals(listOf("逆天邪神", "非人哉"), rising.map { it.title })
        assertEquals("一汪空气笔下的神仙妖怪现代日常。", rising[1].description)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20191220/5dfc828aa67e2-420x560.jpg!cover-400",
            rising[1].coverUrl,
        )

        val completed = parser.getListPage(
            1,
            SortOrder.UPDATED,
            filter(tags = setOf(tag("home:completed", "完结大作"))),
        )
        assertEquals(listOf("快穿系统：反派大佬不好惹", "编号1314"), completed.map { it.title })
        assertEquals("/index.php/comic/bianhao1314", completed[1].url)
        assertEquals(
            "https://static-tw.baozimh.com/cover/bianhao1314-manyouyouxjiudu.jpg?w=285&h=375&q=100",
            completed[1].coverUrl,
        )

        val recent = parser.getListPage(1, SortOrder.UPDATED, filter(tags = setOf(tag("home:recent", "最近更新"))))
        assertEquals(listOf("灵世英雄", "末世收割者"), recent.map { it.title })
        assertNull(recent[0].description)
        assertNull(recent[1].description)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20250922/68d0b7f2ca380-750x999.jpg!cover-400",
            recent[0].coverUrl,
        )
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20260710/6a505d542d2b9-750x999.jpg!cover-400",
            recent[1].coverUrl,
        )
        assertTrue((featured + rising + completed + recent).none { it.title.contains("干扰") })

        val brokenContext = OfflineContentLoaderContext(
            fixtures = mapOf("$baseUrl/" to "manhuawu/home_broken.html"),
        )
        val brokenParser = Manhuawu(brokenContext)
        val error = assertThrows(ParseException::class.java) {
            runBlocking {
                brokenParser.getListPage(1, SortOrder.UPDATED, filter(tags = setOf(tag("home:featured", "首页精选"))))
            }
        }
        assertEquals("$baseUrl/", error.url)
        assertTrue(error.message.orEmpty().contains("首页缺少栏目"))
    }

    @Test
    fun `parses list cards, deduplicates, skips invalid cards and keeps fixed lists single page`() = runBlocking {
        val fixtures = mapOf(
            "$baseUrl/index.php/custom/update" to "manhuawu/list_update.html",
            "$baseUrl/index.php/custom/hot" to "manhuawu/ranking.html",
            "$baseUrl/index.php/custom/month" to "manhuawu/ranking.html",
            "$baseUrl/index.php/custom/week" to "manhuawu/ranking.html",
            "$baseUrl/index.php/custom/day" to "manhuawu/ranking.html",
            "$baseUrl/index.php/custom/ascension" to "manhuawu/ranking.html",
            "$baseUrl/index.php/custom/score" to "manhuawu/ranking.html",
        )
        val context = OfflineContentLoaderContext(fixtures = fixtures)
        val parser = Manhuawu(context)

        val updated = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("灵世英雄", "斗破苍穹", "一人之下"), updated.map { it.title })
        assertEquals("$baseUrl/index.php/custom/update", context.requests.last())
        assertEquals(parser.generateUid("/index.php/comic/lingshiyingxiong"), updated[0].id)
        assertEquals("/index.php/comic/lingshiyingxiong", updated[0].url)
        assertEquals("$baseUrl/index.php/comic/lingshiyingxiong", updated[0].publicUrl)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20250922/68d0b7f2ca380-750x999.jpg!cover-400",
            updated[0].coverUrl,
        )
        assertTrue(updated[0].authors.isEmpty())
        assertNull(updated[0].description)
        assertEquals(RATING_UNKNOWN, updated[0].rating)
        assertEquals(ContentRating.SAFE, updated[0].contentRating)
        assertTrue(updated[0].tags.isEmpty())
        assertNull(updated[0].state)
        assertTrue(updated.all { it.coverUrl?.contains("bg_loadimg") == false })
        assertEquals(
            "https://static-tw.baozimh.com/cover/doupocangqiong-zhiyinmankerenxiang.jpg?w=285&h=375&q=100",
            updated[1].coverUrl,
        )

        val ranking = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf("斗破苍穹", "一人之下", "非人哉"), ranking.map { it.title })
        assertEquals("$baseUrl/index.php/custom/hot", context.requests.last())
        assertEquals(listOf(setOf("知音漫客 任翔"), setOf("动漫堂"), setOf("一汪空气")), ranking.map { it.authors })
        assertEquals(
            listOf(
                "正所谓三十年河东三十年河...",
                "一人之下漫画：他，在爷爷的坟前遇到了奇怪的少女。",
                "一汪空气笔下的神仙妖怪现代日常。",
            ),
            ranking.map { it.description },
        )
        assertEquals(parser.generateUid("/index.php/comic/doupocangkong"), ranking[0].id)
        assertEquals(
            "https://static-tw.baozimh.com/cover/yirenzhixia-dongmantang.jpg?w=285&h=375&q=100",
            ranking[1].coverUrl,
        )
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20191220/5dfc828aa67e2-420x560.jpg!cover-400",
            ranking[2].coverUrl,
        )

        val expectedSortPaths = linkedMapOf(
            SortOrder.POPULARITY_MONTH to "/index.php/custom/month",
            SortOrder.POPULARITY_WEEK to "/index.php/custom/week",
            SortOrder.POPULARITY_TODAY to "/index.php/custom/day",
            SortOrder.RATING to "/index.php/custom/score",
        )
        for ((order, path) in expectedSortPaths) {
            val items = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertTrue(items.isNotEmpty(), "Expected items for $order")
            assertEquals("$baseUrl$path", context.requests.last())
        }
        val ascension = parser.getListPage(
            1,
            SortOrder.UPDATED,
            filter(tags = setOf(tag("rank:ascension", "上升榜"))),
        )
        assertTrue(ascension.isNotEmpty())
        assertEquals("$baseUrl/index.php/custom/ascension", context.requests.last())

        val requestCountBeforePageTwo = context.requests.size
        assertTrue(parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertEquals(requestCountBeforePageTwo, context.requests.size)
    }

    @Test
    fun `parses list empty states and reports malformed list structures`() {
        val parser = Manhuawu(OfflineContentLoaderContext())
        val listUrl = "$baseUrl/index.php/custom/update"

        val emptyUpdate = Jsoup.parse("<div class=\"update-list\"></div>", listUrl)
        assertTrue(parser.parseList(emptyUpdate, listUrl).isEmpty())

        val emptyRanking = Jsoup.parse(
            "<div class=\"top-list__wr\"><div class=\"top-list__box\"></div></div>",
            listUrl,
        )
        assertTrue(parser.parseList(emptyRanking, listUrl).isEmpty())

        val emptyText = Jsoup.parse("<p>今天更新了 0 本漫画</p>", listUrl)
        assertTrue(parser.parseList(emptyText, listUrl).isEmpty())

        val broken = Jsoup.parse("<footer>没有列表</footer>", listUrl)
        val brokenError = assertThrows(ParseException::class.java) {
            parser.parseList(broken, listUrl)
        }
        assertEquals(listUrl, brokenError.url)
        assertTrue(brokenError.message.orEmpty().contains("列表页面结构无法识别"))

        val malformedCard = Jsoup.parse(
            """
            <div class="top-list__wr">
                <div class="top-list__box">
                    <div class="top-list__box-item">
                        <p class="comic__title"><a href="/index.php/tag/1">坏条目</a></p>
                    </div>
                </div>
            </div>
            """.trimIndent(),
            listUrl,
        )
        val malformedError = assertThrows(ParseException::class.java) {
            parser.parseList(malformedCard, listUrl)
        }
        assertEquals(listUrl, malformedError.url)
        assertTrue(malformedError.message.orEmpty().contains("列表作品条目无法解析"))
    }

    @Test
    fun `searches real keywords, handles pagination bounds, authors and junk queries`() = runBlocking {
        val hitQueryUrl = "$baseUrl/index.php/search/%E6%96%97%E7%A0%B4%E8%8B%8D%E7%A9%B9"
        val douUrl = "$baseUrl/index.php/search/%E6%96%97"
        val authorUrl = "$baseUrl/index.php/search/%E7%9F%A5%E9%9F%B3%E6%BC%AB%E5%AE%A2%20%E4%BB%BB%E7%BF%94"
        val junkQueryUrl = "$baseUrl/index.php/search/zzqxjvkwp"
        val junkQueryTwoUrl = "$baseUrl/index.php/search/qwertyuiop987654"
        val fixtures = mapOf(
            hitQueryUrl to "manhuawu/search_hit.html",
            "$hitQueryUrl/2" to "manhuawu/search_hit.html",
            douUrl to "manhuawu/search_paged.html",
            "$douUrl/2" to "manhuawu/search_paged.html",
            "$douUrl/20" to "manhuawu/search_paged.html",
            "$douUrl/21" to "manhuawu/search_paged.html",
            "$douUrl/99" to "manhuawu/search_oob.html",
            authorUrl to "manhuawu/search_author.html",
            junkQueryUrl to "manhuawu/search_empty.html",
            "$junkQueryUrl/2" to "manhuawu/search_empty.html",
            junkQueryTwoUrl to "manhuawu/search_empty.html",
            "$junkQueryTwoUrl/2" to "manhuawu/search_empty.html",
        )
        val context = OfflineContentLoaderContext(fixtures = fixtures)
        val parser = Manhuawu(context)

        val hit = parser.getListPage(1, SortOrder.UPDATED, filter(query = "斗破苍穹"))
        assertEquals(listOf("斗破苍穹", "斗破苍穹·药老传奇", "斗破苍穹(旧)"), hit.map { it.title })
        assertEquals(hitQueryUrl, context.requests.last())
        assertEquals("/index.php/comic/doupocangkong", hit[0].url)
        assertEquals("$baseUrl/index.php/comic/doupocangkong", hit[0].publicUrl)
        assertEquals(parser.generateUid("/index.php/comic/doupocangkong"), hit[0].id)
        assertEquals(
            "https://static-tw.baozimh.com/cover/doupocangqiong-zhiyinmankerenxiang.jpg?w=285&h=375&q=100",
            hit[0].coverUrl,
        )

        val hitPageTwo = parser.getListPage(2, SortOrder.UPDATED, filter(query = "斗破苍穹"))
        assertTrue(hitPageTwo.isEmpty())
        assertEquals("$hitQueryUrl/2", context.requests.last())

        val douPageOne = parser.getListPage(1, SortOrder.UPDATED, filter(query = "斗"))
        assertEquals(listOf("宫斗不如跑江湖", "斗轉星移", "圣斗士星矢DESTINY"), douPageOne.map { it.title })
        assertEquals(douUrl, context.requests.last())
        val douPageTwo = parser.getListPage(2, SortOrder.UPDATED, filter(query = "斗"))
        assertEquals(listOf("宫斗不如跑江湖", "斗轉星移", "圣斗士星矢DESTINY"), douPageTwo.map { it.title })
        assertEquals("$douUrl/2", context.requests.last())

        val douPageTwenty = parser.getListPage(20, SortOrder.UPDATED, filter(query = "斗"))
        assertEquals(3, douPageTwenty.size)
        assertEquals("$douUrl/20", context.requests.last())
        val douPageTwentyOne = parser.getListPage(21, SortOrder.UPDATED, filter(query = "斗"))
        assertTrue(douPageTwentyOne.isEmpty())
        assertEquals("$douUrl/21", context.requests.last())
        val douPageNinetyNine = parser.getListPage(99, SortOrder.UPDATED, filter(query = "斗"))
        assertTrue(douPageNinetyNine.isEmpty())
        assertEquals("$douUrl/99", context.requests.last())

        val viaGetList = parser.getList(30, SortOrder.UPDATED, filter(query = "斗"))
        assertEquals(3, viaGetList.size)
        assertEquals("$douUrl/2", context.requests.last())

        val authorItems = parser.getListPage(1, SortOrder.UPDATED, filter(author = "知音漫客 任翔"))
        assertEquals(listOf("龙族Ⅰ", "GOGO美术生"), authorItems.map { it.title })
        assertEquals(authorUrl, context.requests.last())

        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            assertTrue(parser.getListPage(1, SortOrder.UPDATED, filter(query = junk)).isEmpty(), "Junk query $junk")
            assertTrue(
                parser.getListPage(2, SortOrder.UPDATED, filter(query = junk)).isEmpty(),
                "Junk query $junk page 2",
            )
        }
        assertEquals(junkQueryUrl, context.requests[context.requests.size - 4])
        assertEquals("$junkQueryUrl/2", context.requests[context.requests.size - 3])
        assertEquals(junkQueryTwoUrl, context.requests[context.requests.size - 2])
        assertEquals("$junkQueryTwoUrl/2", context.requests.last())
    }

    @Test
    fun `parses search edge cases, verification pages and pagination fallback`() {
        val parser = Manhuawu(OfflineContentLoaderContext())
        val searchUrl = "$baseUrl/index.php/search/test"

        val verified = Jsoup.parse("<div id=\"code-div\">请完成验证</div>", searchUrl)
        val verifiedError = assertThrows(ParseException::class.java) {
            parser.parseSearchPage(verified, searchUrl, 1)
        }
        assertEquals(searchUrl, verifiedError.url)
        assertTrue(verifiedError.message.orEmpty().contains("验证"))

        val missingHead = Jsoup.parse("<div class=\"search-page-wr\"></div>", searchUrl)
        val missingHeadError = assertThrows(ParseException::class.java) {
            parser.parseSearchPage(missingHead, searchUrl, 1)
        }
        assertEquals(searchUrl, missingHeadError.url)
        assertTrue(missingHeadError.message.orEmpty().contains("缺少结果信息"))

        val missingList = Jsoup.parse(
            "<div class=\"search-page-wr\"><div class=\"search_head\">“test”搜索结果（5）</div></div>",
            searchUrl,
        )
        val missingListError = assertThrows(ParseException::class.java) {
            parser.parseSearchPage(missingList, searchUrl, 1)
        }
        assertEquals(searchUrl, missingListError.url)
        assertTrue(missingListError.message.orEmpty().contains("缺少结果列表"))

        val zeroTotal = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果（0）</div>
                <div class="cate-comic-list"></div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        assertTrue(parser.parseSearchPage(zeroTotal, searchUrl, 1).isEmpty())

        val emptyContainerPositiveTotal = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果（5）</div>
                <div class="cate-comic-list"></div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        assertTrue(parser.parseSearchPage(emptyContainerPositiveTotal, searchUrl, 1).isEmpty())

        val malformedSearchCard = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果（5）</div>
                <div class="cate-comic-list">
                    <div class="common-comic-item"><p class="comic__title"><a href="/index.php/tag/1">坏条目</a></p></div>
                </div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        val malformedSearchError = assertThrows(ParseException::class.java) {
            parser.parseSearchPage(malformedSearchCard, searchUrl, 1)
        }
        assertEquals(searchUrl, malformedSearchError.url)
        assertTrue(malformedSearchError.message.orEmpty().contains("搜索结果条目无法解析"))

        val pagerFallback = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果</div>
                <div class="cate-comic-list">
                    <div class="common-comic-item">
                        <p class="comic__title"><a href="/index.php/comic/alpha">Alpha</a></p>
                    </div>
                </div>
                <div id="Pagination">
                    <a class="end" href="/index.php/search/test/3?foo=bar#top">尾页</a>
                </div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        assertEquals(listOf("Alpha"), parser.parseSearchPage(pagerFallback, searchUrl, 1).map { it.title })
        assertEquals(listOf("Alpha"), parser.parseSearchPage(pagerFallback, searchUrl, 3).map { it.title })
        assertTrue(parser.parseSearchPage(pagerFallback, searchUrl, 4).isEmpty())

        val singlePageFallback = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果</div>
                <div class="cate-comic-list">
                    <div class="common-comic-item">
                        <p class="comic__title"><a href="/index.php/comic/beta">Beta</a></p>
                    </div>
                </div>
                <div id="Pagination">
                    <a class="end" href="/index.php/search/test">尾页</a>
                </div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        assertEquals(listOf("Beta"), parser.parseSearchPage(singlePageFallback, searchUrl, 1).map { it.title })
        assertTrue(parser.parseSearchPage(singlePageFallback, searchUrl, 2).isEmpty())

        val noPagerFallback = Jsoup.parse(
            """
            <div class="search-page-wr">
                <div class="search_head">“test”搜索结果</div>
                <div class="cate-comic-list">
                    <div class="common-comic-item">
                        <p class="comic__title"><a href="/index.php/comic/gamma">Gamma</a></p>
                    </div>
                </div>
            </div>
            """.trimIndent(),
            searchUrl,
        )
        assertEquals(listOf("Gamma"), parser.parseSearchPage(noPagerFallback, searchUrl, 1).map { it.title })
        assertTrue(parser.parseSearchPage(noPagerFallback, searchUrl, 2).isEmpty())
    }

    @Test
    fun `parses detail fields, state and chapter list without non-routable tags`() = runBlocking {
        val detailUrl = "$baseUrl/index.php/comic/doupocangkong"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "manhuawu/detail.html"),
        )
        val parser = Manhuawu(context)

        val details = parser.getDetails(seed("/index.php/comic/doupocangkong"))
        assertEquals("斗破苍穹", details.title)
        assertEquals(4242L, details.id)
        assertEquals("/index.php/comic/doupocangkong", details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals(detailUrl, context.requests.last())
        assertEquals(
            "https://static-tw.baozimh.com/cover/doupocangqiong-zhiyinmankerenxiang.jpg?w=285&h=375&q=100",
            details.coverUrl,
        )
        assertNull(details.largeCoverUrl)
        assertEquals(setOf("知音漫客 任翔"), details.authors)
        assertEquals(
            "正所谓三十年河东三十年河西，天才少年因忽然失去了天生的灵力，被所有人嘲笑排挤，为了一雪前耻他亲手毁掉婚约，一心进修、打怪、升级！重登人生巅峰的他让人们知道莫欺少年穷真的很重要！",
            details.description,
        )
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.tags.isEmpty(), "详情页不应暴露不可路由的 tag 标签")
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertTrue(details.altTitles.isEmpty())
        assertEquals(ContentParserSource.MANHUAWU, details.source)

        val chapters = requireNotNull(details.chapters)
        assertEquals(4, chapters.size)
        assertEquals(listOf("01", "02", "第519回 帝戰終局", "番外篇"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f, 519f, 0f), chapters.map { it.number })
        val chapterPaths = listOf(
            "/index.php/chapter/196437",
            "/index.php/chapter/196438",
            "/index.php/chapter/3385184",
            "/index.php/chapter/196439",
        )
        assertEquals(chapterPaths, chapters.map { it.url })
        assertEquals(chapterPaths.map { parser.generateUid(it) }, chapters.map { it.id })
        assertTrue(
            chapters.all { chapter ->
                chapter.volume == 0 &&
                    chapter.scanlator == null &&
                    chapter.uploadDate == 0L &&
                    chapter.branch == null &&
                    chapter.source == ContentParserSource.MANHUAWU
            },
        )
    }

    @Test
    fun `handles detail fallbacks and rejects missing structural fields`() {
        val parser = Manhuawu(OfflineContentLoaderContext())
        val detailUrl = "$baseUrl/index.php/comic/test"

        val finishedFallback = Jsoup.parse(
            """
            <div class="de-info-wr" data-price="99" data-is_vip="1">
                <div class="de-info__box">
                    <div class="de-info__cover"><img src="https://img.example.com/cover.jpg"></div>
                    <p class="comic-title j-comic-title">测试作品</p>
                    <div class="comic-author"><span class="name">测试作者</span></div>
                    <div class="comic-status">
                        <a href="/index.php/category/tags/12">热血</a>
                        <a href="/index.php/category/tags/12">热血重复</a>
                        <a href="/index.php/category/tags/bad">无效题材</a>
                    </div>
                    <div class="comic-intro"><p class="intro">回退简介</p></div>
                </div>
            </div>
            <div class="de-chapter">
                <div class="de-chapter__title"><span>完结</span></div>
                <ul class="chapter__list-box"></ul>
            </div>
            """.trimIndent(),
            detailUrl,
        )
        val fallback = parser.parseDetails(finishedFallback, seed("/index.php/comic/test"), detailUrl)
        assertEquals("测试作品", fallback.title)
        assertEquals("https://img.example.com/cover.jpg", fallback.coverUrl)
        assertEquals(setOf("测试作者"), fallback.authors)
        assertEquals("回退简介", fallback.description)
        assertEquals(ContentState.FINISHED, fallback.state)
        assertTrue(fallback.tags.isEmpty())
        assertTrue(requireNotNull(fallback.chapters).isEmpty())

        val missingTitle = Jsoup.parse(
            """
            <div class="de-info__cover"><img src="https://img.example.com/cover.jpg"></div>
            <p class="comic-title">缺少正式标题</p>
            <ul class="chapter__list-box"></ul>
            """.trimIndent(),
            detailUrl,
        )
        val missingTitleError = assertThrows(ParseException::class.java) {
            parser.parseDetails(missingTitle, seed("/index.php/comic/test"), detailUrl)
        }
        assertEquals(detailUrl, missingTitleError.url)
        assertTrue(missingTitleError.message.orEmpty().contains("缺少作品标题"))

        val missingCover = Jsoup.parse(
            """
            <p class="comic-title j-comic-title">测试作品</p>
            <img src="https://img.example.com/outside.jpg">
            <ul class="chapter__list-box"></ul>
            """.trimIndent(),
            detailUrl,
        )
        val missingCoverError = assertThrows(ParseException::class.java) {
            parser.parseDetails(missingCover, seed("/index.php/comic/test"), detailUrl)
        }
        assertEquals(detailUrl, missingCoverError.url)
        assertTrue(missingCoverError.message.orEmpty().contains("缺少封面"))

        val missingChapters = Jsoup.parse(
            """
            <p class="comic-title j-comic-title">测试作品</p>
            <div class="de-info__cover"><img src="https://img.example.com/cover.jpg"></div>
            <div class="chapter__list"></div>
            """.trimIndent(),
            detailUrl,
        )
        val missingChaptersError = assertThrows(ParseException::class.java) {
            parser.parseDetails(missingChapters, seed("/index.php/comic/test"), detailUrl)
        }
        assertEquals(detailUrl, missingChaptersError.url)
        assertTrue(missingChaptersError.message.orEmpty().contains("缺少章节列表"))

        val malformedChapter = Jsoup.parse(
            """
            <p class="comic-title j-comic-title">测试作品</p>
            <div class="de-info__cover"><img src="https://img.example.com/cover.jpg"></div>
            <ul class="chapter__list-box">
                <li class="j-chapter-item"><span>没有链接</span></li>
            </ul>
            """.trimIndent(),
            detailUrl,
        )
        val malformedChapterError = assertThrows(ParseException::class.java) {
            parser.parseDetails(malformedChapter, seed("/index.php/comic/test"), detailUrl)
        }
        assertEquals(detailUrl, malformedChapterError.url)
        assertTrue(malformedChapterError.message.orEmpty().contains("章节条目缺少链接"))

        val invalidChapterLink = Jsoup.parse(
            """
            <p class="comic-title j-comic-title">测试作品</p>
            <div class="de-info__cover"><img src="https://img.example.com/cover.jpg"></div>
            <ul class="chapter__list-box">
                <li class="j-chapter-item"><a class="j-chapter-link" href="/index.php/tag/1">错误链接</a></li>
            </ul>
            """.trimIndent(),
            detailUrl,
        )
        val invalidChapterLinkError = assertThrows(ParseException::class.java) {
            parser.parseDetails(invalidChapterLink, seed("/index.php/comic/test"), detailUrl)
        }
        assertEquals(detailUrl, invalidChapterLinkError.url)
        assertTrue(invalidChapterLinkError.message.orEmpty().contains("章节链接无法识别"))
    }

    @Test
    fun `parses free chapter pages, headers and rejects locked or broken chapters`() = runBlocking {
        val chapterUrl = "$baseUrl/index.php/chapter/196437"
        val lockedUrl = "$baseUrl/index.php/chapter/3385184"
        val brokenUrl = "$baseUrl/index.php/chapter/999999"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                chapterUrl to "manhuawu/chapter.html",
                lockedUrl to "manhuawu/chapter_locked.html",
                brokenUrl to "manhuawu/chapter_broken.html",
            ),
        )
        val parser = Manhuawu(context)

        val pages = parser.getPages(chapter("/index.php/chapter/196437"))
        assertEquals(3, pages.size)
        assertEquals(
            listOf(
                "https://s1.baozimh.com/scomic/doupocangqiong-zhiyinmankerenxiang/0/0-8is0/1.jpg",
                "https://s1.baozimh.com/scomic/doupocangqiong-zhiyinmankerenxiang/0/0-8is0/2.jpg",
                "https://s1.baozimh.com/scomic/doupocangqiong-zhiyinmankerenxiang/0/0-8is0/36.jpg",
            ),
            pages.map { it.url },
        )
        assertTrue(pages.all { it.preview == it.url })
        assertEquals(
            listOf(
                parser.generateUid("/index.php/chapter/196437#0"),
                parser.generateUid("/index.php/chapter/196437#1"),
                parser.generateUid("/index.php/chapter/196437#2"),
            ),
            pages.map { it.id },
        )
        assertTrue(pages.all { it.source == ContentParserSource.MANHUAWU })
        val headers = pages.first().headers.orEmpty()
        assertEquals(chapterUrl, headers["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals(chapterUrl, context.requests.last())

        val locked = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter("/index.php/chapter/3385184")) }
        }
        assertEquals(lockedUrl, locked.url)
        assertTrue(locked.message.orEmpty().contains("付费"))
        assertTrue(locked.message.orEmpty().contains("VIP"))
        assertEquals(lockedUrl, context.requests.last())

        val broken = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter("/index.php/chapter/999999")) }
        }
        assertEquals(brokenUrl, broken.url)
        assertTrue(broken.message.orEmpty().contains("解锁状态"))
    }

    @Test
    fun `handles chapter image url variants and malformed access markers`() {
        val parser = Manhuawu(OfflineContentLoaderContext())
        val chapterUrl = "$baseUrl/index.php/chapter/196437"

        val variants = Jsoup.parse(
            """
            <div class="rd-article">
                <img class="lazy-read"
                    data-original="//cdn.example.com/a.jpg"
                    src="/template/pc/default/images/lazyload_img.png">
                <img class="lazy-read" data-original="/images/b.jpg" src="/template/pc/default/images/lazyload_img.png">
                <img class="lazy-read"
                    data-original="http://img.example.com/c.jpg"
                    src="/template/pc/default/images/lazyload_img.png">
                <img class="lazy-read" data-original="" src="https://cdn.example.com/fallback.jpg">
                <img class="lazy-read"
                    data-original="/template/pc/default/images/lazyload_img.png"
                    src="/upload/real.jpg">
            </div>
            <img class="lazy" data-original="https://cdn.example.com/not-body.jpg">
            <script>readPic(43429, 196437, 0, 0);</script>
            """.trimIndent(),
            chapterUrl,
        )
        val pages = parser.parsePages(variants, chapter("/index.php/chapter/196437"), chapterUrl)
        assertEquals(
            listOf(
                "https://cdn.example.com/a.jpg",
                "$baseUrl/images/b.jpg",
                "http://img.example.com/c.jpg",
                "https://cdn.example.com/fallback.jpg",
                "$baseUrl/upload/real.jpg",
            ),
            pages.map { it.url },
        )
        assertEquals((0 until 5).map { parser.generateUid("/index.php/chapter/196437#$it") }, pages.map { it.id })
        assertTrue(pages.all { it.preview == it.url })
        assertTrue(pages.all { it.headers.orEmpty()["Referer"] == chapterUrl })

        val coinLocked = Jsoup.parse(
            """
            <div class="rd-article">
                <img class="lazy-read" data-original="https://cdn.example.com/locked.jpg">
            </div>
            <script>readPic(43429, 3385184, 0, 1);</script>
            """.trimIndent(),
            chapterUrl,
        )
        val coinLockedError = assertThrows(ParseException::class.java) {
            parser.parsePages(coinLocked, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertEquals(chapterUrl, coinLockedError.url)
        assertTrue(coinLockedError.message.orEmpty().contains("付费/VIP"))

        val vipLocked = Jsoup.parse(
            "<script>readPic(43429, 3385184, 2, 0);</script>",
            chapterUrl,
        )
        val vipLockedError = assertThrows(ParseException::class.java) {
            parser.parsePages(vipLocked, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertTrue(vipLockedError.message.orEmpty().contains("付费/VIP"))

        val noMarker = Jsoup.parse(
            "<div class=\"rd-article\"><img class=\"lazy-read\" data-original=\"/1.jpg\"></div>",
            chapterUrl,
        )
        val noMarkerError = assertThrows(ParseException::class.java) {
            parser.parsePages(noMarker, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertEquals(chapterUrl, noMarkerError.url)
        assertTrue(noMarkerError.message.orEmpty().contains("解锁状态"))

        val noImages = Jsoup.parse("<div class=\"rd-article\"></div><script>readPic(1, 2, 0, 0);</script>", chapterUrl)
        val noImagesError = assertThrows(ParseException::class.java) {
            parser.parsePages(noImages, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertEquals(chapterUrl, noImagesError.url)
        assertTrue(noImagesError.message.orEmpty().contains("未找到正文图片"))

        val missingImageUrl = Jsoup.parse(
            """
            <div class="rd-article">
                <img class="lazy-read"
                    data-original="/template/pc/default/images/lazyload_img.png"
                    src="/template/pc/default/images/bg_loadimg_3x4.png">
            </div>
            <script>readPic(1, 2, 0, 0);</script>
            """.trimIndent(),
            chapterUrl,
        )
        val missingImageError = assertThrows(ParseException::class.java) {
            parser.parsePages(missingImageUrl, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertEquals(chapterUrl, missingImageError.url)
        assertTrue(missingImageError.message.orEmpty().contains("图片地址缺失"))

        val verified = Jsoup.parse(
            "<div id=\"code-div\">请完成验证</div><script>readPic(1, 2, 0, 0);</script>",
            chapterUrl,
        )
        val verifiedError = assertThrows(ParseException::class.java) {
            parser.parsePages(verified, chapter("/index.php/chapter/196437"), chapterUrl)
        }
        assertTrue(verifiedError.message.orEmpty().contains("验证"))
    }

    @Test
    fun `propagates http, not found and authorization exceptions`() {
        val forbiddenUrl = "$baseUrl/index.php/custom/hot"
        val notFoundUrl = "$baseUrl/index.php/comic/not-found"
        val authUrl = "$baseUrl/index.php/chapter/401"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                forbiddenUrl to "manhuawu/ranking.html",
                notFoundUrl to "manhuawu/detail.html",
                authUrl to "manhuawu/chapter.html",
            ),
            responseCodes = mapOf(
                forbiddenUrl to 403,
                notFoundUrl to 404,
                authUrl to 401,
            ),
        )
        val parser = Manhuawu(context)

        val forbidden = assertThrows(HttpStatusException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(403, forbidden.statusCode)

        val notFound = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed("/index.php/comic/not-found")) }
        }
        assertEquals(404, notFound.statusCode)

        val authRequired = assertThrows(AuthRequiredException::class.java) {
            runBlocking { parser.getPages(chapter("/index.php/chapter/401")) }
        }
        assertEquals(parser.source, authRequired.source)
    }

    @Test
    fun `custom domain and user agent drive requests while content ids stay stable`() = runBlocking {
        val mirror = "mirror.example"
        val mirrorBase = "https://$mirror"
        val listUrl = "$mirrorBase/index.php/custom/update"
        val detailUrl = "$mirrorBase/index.php/comic/doupocangkong"
        val chapterUrl = "$mirrorBase/index.php/chapter/196437"
        val capturedRequests = mutableListOf<Request>()
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listUrl to "manhuawu/list_update.html",
                detailUrl to "manhuawu/detail.html",
                chapterUrl to "manhuawu/chapter.html",
            ),
            transformBody = { request, body ->
                capturedRequests += request
                body
            },
        )
        val parser = Manhuawu(context)
        val config = parser.config as SourceConfigMock
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        config.set(parser.configKeyDomain, mirror)
        config.set(userAgentKey, "MirrorTestAgent/2.0")
        assertEquals(mirror, parser.domain)

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("灵世英雄", "斗破苍穹", "一人之下"), items.map { it.title })
        assertEquals(listUrl, context.requests[0])
        assertEquals(parser.generateUid("/index.php/comic/lingshiyingxiong"), items[0].id)
        assertEquals("$mirrorBase/index.php/comic/lingshiyingxiong", items[0].publicUrl)
        assertEquals(
            "http://oss.mkzcdn.com/comic/cover/20250922/68d0b7f2ca380-750x999.jpg!cover-400",
            items[0].coverUrl,
        )
        assertEquals(
            "https://static-tw.baozimh.com/cover/doupocangqiong-zhiyinmankerenxiang.jpg?w=285&h=375&q=100",
            items[1].coverUrl,
        )

        val details = parser.getDetails(seed("/index.php/comic/doupocangkong"))
        assertEquals(detailUrl, context.requests[1])
        assertEquals(detailUrl, details.publicUrl)
        assertEquals(
            "https://static-tw.baozimh.com/cover/doupocangqiong-zhiyinmankerenxiang.jpg?w=285&h=375&q=100",
            details.coverUrl,
        )
        val chapters = requireNotNull(details.chapters)
        assertEquals("/index.php/chapter/196437", chapters[0].url)
        assertEquals(parser.generateUid("/index.php/chapter/196437"), chapters[0].id)

        val pages = parser.getPages(chapter("/index.php/chapter/196437"))
        assertEquals(chapterUrl, context.requests[2])
        assertTrue(
            pages.all {
                it.url.startsWith("https://s1.baozimh.com/scomic/doupocangqiong-zhiyinmankerenxiang/")
            },
        )
        assertEquals(parser.generateUid("/index.php/chapter/196437#0"), pages[0].id)
        val pageHeaders = pages[0].headers.orEmpty()
        assertEquals(chapterUrl, pageHeaders["Referer"])
        assertEquals("MirrorTestAgent/2.0", pageHeaders["User-Agent"])

        assertEquals(listOf(listUrl, detailUrl, chapterUrl), context.requests)
        assertEquals(3, capturedRequests.size)
        for (request in capturedRequests) {
            assertEquals("MirrorTestAgent/2.0", request.header("User-Agent"), "UA for ${request.url}")
            assertEquals("$mirrorBase/", request.header("Referer"), "Referer for ${request.url}")
            assertEquals("zh-CN,zh;q=0.9", request.header("Accept-Language"))
            assertTrue(request.header("Accept").orEmpty().contains("text/html"))
        }
    }

    @Test
    fun `offline context rejects unregistered request urls`() {
        val context = OfflineContentLoaderContext()
        val parser = Manhuawu(context)
        val error = assertThrows(IOException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        val messages = buildList {
            var current: Throwable? = error
            while (current != null) {
                add(current.message.orEmpty())
                current.suppressed.forEach { add(it.message.orEmpty()) }
                current = current.cause
            }
        }
        assertTrue(messages.any { it.contains("Unexpected offline request") }, "Unexpected messages: $messages")
        assertNotNull(context.requests.single())
        assertTrue(context.requests.single().contains("/index.php/custom/update"))
    }
}
