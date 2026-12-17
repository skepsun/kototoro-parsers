package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.net.URLEncoder
import java.util.EnumSet

class SoopShortVideoTest {

    private val searchHost = "https://sch.sooplive.co.kr/api.php"
    private val viewUrl = "https://api.m.sooplive.co.kr/station/video/a/view"

    private fun uid(parser: SoopShortVideo, value: String) = with(parser) { generateUid(value) }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun searchUrl(keyword: String, raw: Int, order: String = "view_cnt") =
        "$searchHost?l=DF&m=vodSearch&w=webk&isMobile=0&szType=json&c=UTF-8&v=5.0&tab=vod" +
            "&isHashSearch=0&szKeyword=${enc(keyword)}&szFileType=CATCH" +
            "&szTerm=1year&nPageNo=$raw&nListCnt=30&location=total_search&szOrder=$order"

    private val viewBodies: Map<String, String> = mapOf(
        "100000001" to "soopshortvideo/view_single.json",
        "100000002" to "soopshortvideo/view_multi.json",
        "100000003" to "soopshortvideo/view_adult.json",
        "100000004" to "soopshortvideo/view_subscription.json",
        "100000005" to "soopshortvideo/view_bad_media.json",
        "100000006" to "soopshortvideo/view_out_of_scope.json",
        "999999999" to "soopshortvideo/view_missing.json",
    ).mapValues { (_, name) ->
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")).bufferedReader().use { it.readText() }
    }

    private fun parser(freshUt: Boolean = false): Pair<SoopShortVideo, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            searchUrl("섹시댄스", 1) to "soopshortvideo/search_p1.json",
            searchUrl("섹시댄스", 2) to "soopshortvideo/search_p2.json",
            searchUrl("섹시댄스", 3) to "soopshortvideo/search_p3.json",
            searchUrl("섹시댄스", 1, order = "reg_date") to "soopshortvideo/search_sorted.json",
            searchUrl("섹시댄스", 1, order = "score") to "soopshortvideo/search_sorted.json",
            searchUrl("비키니", 1) to "soopshortvideo/search_sorted.json",
            searchUrl("섹시댄스", 2998) to "soopshortvideo/search_empty.json",
            searchUrl("zzqxjvkwp", 1) to "soopshortvideo/search_empty.json",
            searchUrl("qwertyuiop987654", 1) to "soopshortvideo/search_empty.json",
            searchUrl("malformed", 1) to "soopshortvideo/search_invalid.json",
            viewUrl to "soopshortvideo/view_single.json",
        )
        var viewCalls = 0
        // 详情是同一个 POST 地址，按表单里的 nTitleNo 选择夹具；freshUt 模拟短期签名每次变化。
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            transformBody = { request, original ->
                val form = request.body?.let { body -> okio.Buffer().also { body.writeTo(it) }.readUtf8() }.orEmpty()
                val id = Regex("""nTitleNo=(\d+)""").find(form)?.groupValues?.get(1)
                val selected = id?.let(viewBodies::get) ?: original
                if (freshUt && id != null) {
                    selected.replace(Regex("""ut=\d+"""), "ut=${1795360400 + viewCalls++}")
                } else {
                    selected
                }
            },
        )
        return SoopShortVideo(context) to context
    }

    private fun ref(parser: SoopShortVideo, id: String) = runBlocking {
        parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            .firstOrNull { it.url == "/player/$id" }
            ?: error("missing $id")
    }

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(ContentParserSource.SOOP_SHORTVIDEO, parser.source)
        assertEquals(ContentType.VIDEO, parser.source.contentType)
        assertEquals("ko", parser.source.locale)
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(SortOrder.POPULARITY, SortOrder.NEWEST, SortOrder.RELEVANCE),
            parser.availableSortOrders,
        )
        assertEquals(listOf("vod.sooplive.co.kr", "vod.sooplive.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(parser.configKeyDomain in keys)
        assertEquals(UserAgents.CHROME_DESKTOP, keys.filterIsInstance<ConfigKey.UserAgent>().single().defaultValue)
        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://vod.sooplive.co.kr/", headers["Referer"])
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        val options = runBlocking { parser.getFilterOptions() }
        assertEquals(listOf("섹시댄스", "비키니", "란제리"), options.availableTags.map { it.key })
        assertEquals(listOf("性感舞蹈", "比基尼", "内衣"), options.availableTags.map { it.title })
        assertEquals(1, options.tagGroups.size)
        assertTrue(options.availableTags.size <= 120)
        assertEquals(EnumSet.of(ContentType.VIDEO), options.availableContentTypes)
        assertEquals(EnumSet.of(ContentRating.SUGGESTIVE), options.availableContentRating)
    }

    @Test
    fun `list keeps only in-scope public shorts and merges raw pages`() {
        val (parser, context) = parser()
        val items = runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertEquals(
            listOf("100000001", "100000002", "100000013", "100000020", "100000030"),
            items.map { it.url.substringAfterLast('/') },
        )
        assertEquals(3, context.requests.size)
        val first = items.first()
        assertEquals("/player/100000001", first.url)
        assertEquals("https://vod.sooplive.co.kr/player/100000001", first.publicUrl)
        assertEquals(uid(parser, "soop_shortvideo:100000001"), first.id)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertNull(first.state)
        assertEquals(ContentRating.SUGGESTIVE, first.contentRating)
        assertEquals(ContentType.VIDEO, parser.source.contentType)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.coverUrl.orEmpty().startsWith("https://videoimg.sooplive.com/"))
        assertEquals(setOf("BJ示例"), first.authors)
        assertTrue(first.description.orEmpty().contains("时长: 0:30"))
        assertTrue(first.description.orEmpty().contains("播放: 24821"))
        // 竖版缩略图优先，并升级为 HTTPS。
        val vertical = items[2]
        assertTrue(vertical.coverUrl.orEmpty().startsWith("https://videoimg.sooplive.com/"))
        assertTrue(vertical.coverUrl.orEmpty().contains("vertical_100000013"))
        assertEquals(setOf("BJ示例三"), vertical.authors)
    }

    @Test
    fun `sort tag and search map to site parameters`() {
        val (parserNewest, newestContext) = parser()
        val newest = runBlocking { parserNewest.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertEquals(listOf("100000040"), newest.map { it.url.substringAfterLast('/') })
        assertEquals(1, newestContext.requests.size)
        assertTrue(newestContext.requests.single().contains("szOrder=reg_date"))

        val (parserRelevant, relevantContext) = parser()
        val relevant = runBlocking {
            parserRelevant.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "섹시댄스"))
        }
        assertEquals(listOf("100000040"), relevant.map { it.url.substringAfterLast('/') })
        assertTrue(relevantContext.requests.single().contains("szOrder=score"))
        assertTrue(relevantContext.requests.single().contains("szKeyword=${enc("섹시댄스")}"))

        val (parserTag, tagContext) = parser()
        val bikini = ContentTag("比基尼", "비키니", parserTag.source)
        val byTag = runBlocking {
            parserTag.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bikini)))
        }
        assertEquals(listOf("100000040"), byTag.map { it.url.substringAfterLast('/') })
        val tagRequest = tagContext.requests.single()
        assertTrue(tagRequest.contains("isHashSearch=0"))
        assertTrue(tagRequest.contains("szKeyword=${enc("비키니")}"))
        assertTrue(tagRequest.contains("szOrder=view_cnt"))
    }

    @Test
    fun `junk queries out of range and empty pages return empty without recommendations`() {
        val (parser, context) = parser()
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = runBlocking {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query))
            }
            assertTrue(result.isEmpty(), query)
        }
        assertTrue(runBlocking { parser.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
        val requestsBefore = context.requests.size
        assertTrue(runBlocking { parser.getListPage(1000, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
        assertEquals(requestsBefore + 1, context.requests.size)
        assertTrue(context.requests.last().contains("nPageNo=2998"))
        assertTrue(runBlocking { parser.getListPage(1001, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "malformed")) }
        }
    }

    @Test
    fun `invalid and unsupported filters fail loudly`() {
        val (parser, context) = parser()
        val bad = ContentTag("x", "섹시&댄스=1", parser.source)
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bad))) }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.POPULARITY,
                    ContentListFilter(tags = setOf(ContentTag("x", "일상", parser.source))),
                )
            }
        }
        val two = setOf(ContentTag("a", "비키니", parser.source), ContentTag("b", "란제리", parser.source))
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = two)) }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.POPULARITY,
                    ContentListFilter(tagsExclude = setOf(ContentTag("a", "비키니", parser.source))),
                )
            }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.POPULARITY,
                    ContentListFilter(query = "섹시댄스", tags = setOf(ContentTag("a", "비키니", parser.source))),
                )
            }
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `details expose single chapter clickable tags and metadata`() {
        val (parser, _) = parser()
        val seed = ref(parser, "100000001")
        val details = runBlocking { parser.getDetails(seed) }
        assertEquals("短视频示例 A", details.title)
        assertEquals(setOf("BJ示例"), details.authors)
        assertEquals(ContentRating.SUGGESTIVE, details.contentRating)
        assertEquals(setOf("섹시댄스"), details.tags.map { it.key }.toSet())
        assertTrue(details.coverUrl.orEmpty().startsWith("https://videoimg.sooplive.com/"))
        assertTrue(details.description.orEmpty().contains("时长: 0:30"))
        assertTrue(details.description.orEmpty().contains("播放: 24821"))
        val chapter = details.chapters.orEmpty().single()
        assertEquals("正片", chapter.title)
        assertEquals("100000001/clip_20261122_AAAA_1_1", chapter.url)
        assertEquals(uid(parser, "soop_shortvideo:100000001/clip_20261122_AAAA_1_1"), chapter.id)
        assertTrue(chapter.uploadDate > 0)
        assertEquals(1.0f, chapter.number)
    }

    @Test
    fun `pages refresh signed m3u8 with referer and do not fetch media`() {
        val (parser, context) = parser(freshUt = true)
        val seed = ref(parser, "100000001")
        val chapter = runBlocking { parser.getDetails(seed) }.chapters.orEmpty().single()
        val first = runBlocking { parser.getPages(chapter) }.single()
        val second = runBlocking { parser.getPages(chapter) }.single()
        assertTrue(first.url.contains(".smil/manifest.m3u8?rp=o00&ut="), first.url)
        assertNotEquals(first.url, second.url)
        assertEquals(uid(parser, "soop_shortvideo:100000001/clip_20261122_AAAA_1_1"), first.id)
        assertEquals(uid(parser, "soop_shortvideo:100000001/clip_20261122_AAAA_1_1"), second.id)
        assertEquals(chapter.id, first.id)
        assertEquals("https://vod.sooplive.co.kr/player/100000001", first.headers!!["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, first.headers!!["User-Agent"])
        assertNull(first.preview)
        assertEquals(3, context.requests.count { it == viewUrl })
        assertTrue(context.requests.none { it.contains("vod-normal-global-cdn") })
    }

    @Test
    fun `restricted missing and malformed videos are rejected`() {
        val (parser, _) = parser()
        val seed = ref(parser, "100000001")
        // 19+、订阅、范围外、多分片、非法播放地址都必须拒绝。
        for (id in listOf("100000002", "100000003", "100000004", "100000005", "100000006")) {
            assertThrows(
                ParseException::class.java,
                { runBlocking { parser.getDetails(seed.copy(url = "/player/$id")) } },
                id,
            )
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed.copy(url = "/player/999999999")) }
        }
        assertThrows(ParseException::class.java) { runBlocking { parser.getDetails(seed.copy(url = "/watch/abc")) } }
        val chapter = runBlocking { parser.getDetails(seed) }.chapters.orEmpty().single()
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter.copy(url = "100000001/bad key")) }
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getPages(chapter.copy(url = "100000001/clip_20261122_ZZZZ_1_99")) }
        }
    }
}
