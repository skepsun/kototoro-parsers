package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid
import java.net.URLEncoder
import java.util.EnumSet

class SoopRecordingTest {

    private val searchHost = "https://sch.sooplive.co.kr/api.php"
    private val viewUrl = "https://api.m.sooplive.co.kr/station/video/a/view"

    private fun uid(parser: SoopRecording, value: String) = with(parser) { generateUid(value) }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun searchUrl(keyword: String, raw: Int, hash: Boolean = true, order: String = "view_cnt") =
        "$searchHost?l=DF&m=vodSearch&w=webk&isMobile=0&szType=json&c=UTF-8&v=5.0&tab=vod" +
            "&isHashSearch=${if (hash) 1 else 0}&szKeyword=${enc(keyword)}&szFileType=REVIEW" +
            "&szTerm=1year&nPageNo=$raw&nListCnt=30&location=total_search&szOrder=$order"

    private val viewBodies: Map<String, String> = mapOf(
        "100000001" to "sooprecording/view_single.json",
        "100000002" to "sooprecording/view_multi.json",
        "100000003" to "sooprecording/view_adult.json",
        "100000004" to "sooprecording/view_subscription.json",
        "100000006" to "sooprecording/view_out_of_scope.json",
        "999999999" to "sooprecording/view_missing.json",
    ).mapValues { (_, name) ->
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")).bufferedReader().use { it.readText() }
    }

    private fun parser(): Pair<SoopRecording, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            searchUrl("섹시댄스", 1) to "sooprecording/search_p1.json",
            searchUrl("섹시댄스", 2) to "sooprecording/search_p2.json",
            searchUrl("섹시댄스", 3) to "sooprecording/search_p3.json",
            searchUrl("섹시댄스", 1, order = "reg_date") to "sooprecording/search_p3.json",
            searchUrl("비키니", 1) to "sooprecording/search_p2.json",
            searchUrl("비키니", 2) to "sooprecording/search_empty.json",
            searchUrl("섹시댄스", 2998) to "sooprecording/search_empty.json",
            searchUrl("비키니", 1, hash = false, order = "score") to "sooprecording/search_p3.json",
            searchUrl("zzqxjvkwp", 1, hash = false) to "sooprecording/search_empty.json",
            searchUrl("qwertyuiop987654", 1, hash = false) to "sooprecording/search_empty.json",
            viewUrl to "sooprecording/view_single.json",
        )
        // 详情是同一个 POST 地址，按表单里的 nTitleNo 选择夹具。
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            transformBody = { request, original ->
                val form = request.body?.let { body -> okio.Buffer().also { body.writeTo(it) }.readUtf8() }.orEmpty()
                Regex("""nTitleNo=(\d+)""").find(form)?.groupValues?.get(1)?.let(viewBodies::get) ?: original
            },
        )
        return SoopRecording(context) to context
    }

    private fun ref(parser: SoopRecording, id: String) = runBlocking {
        parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            .firstOrNull { it.url.endsWith(id) }
            ?: error("missing $id")
    }

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(EnumSet.of(SortOrder.POPULARITY, SortOrder.NEWEST, SortOrder.RELEVANCE), parser.availableSortOrders)
        assertEquals(listOf("vod.sooplive.co.kr", "vod.sooplive.com"), parser.configKeyDomain.presetValues.toList())
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        val options = runBlocking { parser.getFilterOptions() }
        assertEquals(listOf("섹시댄스", "비키니", "란제리"), options.availableTags.map { it.key })
        assertTrue(options.availableTags.size <= 120)
    }

    @Test
    fun `list keeps only in-scope public recordings and merges raw pages`() {
        val (parser, context) = parser()
        val items = runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertEquals(listOf("100000001", "100000002", "100000010"), items.map { it.url.substringAfterLast('/') })
        assertEquals(3, context.requests.size)
        val first = items.first()
        assertEquals("/player/100000001", first.url)
        assertEquals("https://vod.sooplive.co.kr/player/100000001", first.publicUrl)
        assertEquals(uid(parser, "soop_recording:100000001"), first.id)
        assertTrue(first.coverUrl.orEmpty().startsWith("https://videoimg.sooplive.com/"))
        assertEquals(setOf("BJ示例"), first.authors)
        assertEquals(ContentRating.SUGGESTIVE, first.contentRating)
        assertEquals(ContentType.VIDEO, parser.source.contentType)
        assertTrue(first.description.orEmpty().contains("14:39"))
    }

    @Test
    fun `sort tag and search map to site parameters`() {
        val (parser, _) = parser()
        val newest = runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertEquals(listOf("100000001"), newest.map { it.url.substringAfterLast('/') })
        val bikini = ContentTag("比基尼", "비키니", parser.source)
        val byTag = runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bikini))) }
        assertEquals(listOf("100000010"), byTag.map { it.url.substringAfterLast('/') })
        val search = runBlocking {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "비키니"))
        }
        assertEquals(listOf("100000001"), search.map { it.url.substringAfterLast('/') })
    }

    @Test
    fun `junk queries and out of range pages return empty`() {
        val (parser, _) = parser()
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = runBlocking {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query))
            }
            assertTrue(result.isEmpty(), query)
        }
        assertTrue(runBlocking { parser.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
        assertTrue(runBlocking { parser.getListPage(1000, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
        assertTrue(runBlocking { parser.getListPage(1001, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty())
    }

    @Test
    fun `invalid and unsupported filters fail loudly`() {
        val (parser, _) = parser()
        val bad = ContentTag("x", "섹시&댄스=1", parser.source)
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bad))) }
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
    }

    @Test
    fun `details expose parts as chapters and clickable tags only`() {
        val parser = parser().first
        val seed = ref(parser, "100000002")
        val multi = runBlocking { parser.getDetails(seed) }
        assertEquals(listOf("Part 1", "Part 2", "Part 3"), multi.chapters.orEmpty().map { it.title })
        assertEquals(
            listOf("100000002/20261122_BBBB_2_12", "100000002/20261122_BBBB_2_13", "100000002/20261122_BBBB_2_14"),
            multi.chapters.orEmpty().map { it.url },
        )
        assertEquals(uid(parser, "soop_recording:100000002/20261122_BBBB_2_12"), multi.chapters!!.first().id)
        assertTrue(multi.chapters!!.first().uploadDate > 0)
        // 泛标签单独搜索会被范围过滤为空，不作为可点击标签。
        assertTrue(multi.tags.isEmpty())

        val single = runBlocking { parser.getDetails(ref(parser, "100000001")) }
        assertEquals(listOf("正片"), single.chapters.orEmpty().map { it.title })
        assertEquals(setOf("섹시댄스"), single.tags.map { it.key }.toSet())
    }

    @Test
    fun `pages return fresh signed m3u8 with referer`() {
        val parser = parser().first
        val details = runBlocking { parser.getDetails(ref(parser, "100000002")) }
        val chapter = details.chapters!![1]
        val pages = runBlocking { parser.getPages(chapter) }
        assertEquals(1, pages.size)
        val page = pages.single()
        assertTrue(page.url.contains("_13.smil/manifest.m3u8?rp=p03&ut="), page.url)
        assertEquals("https://vod.sooplive.co.kr/player/100000002", page.headers!!["Referer"])
        // 页面 id 与临时 ut 签名无关。
        assertEquals(uid(parser, "soop_recording:100000002/20261122_BBBB_2_13"), page.id)
    }

    @Test
    fun `restricted missing and malformed videos are rejected`() {
        val parser = parser().first
        val seed = ref(parser, "100000001")
        for (id in listOf("100000003", "100000004", "100000006")) {
            assertThrows(ParseException::class.java, { runBlocking { parser.getDetails(seed.copy(url = "/player/$id")) } }, id)
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed.copy(url = "/player/999999999")) }
        }
        assertThrows(ParseException::class.java) { runBlocking { parser.getDetails(seed.copy(url = "/watch/abc")) } }
        val chapter = runBlocking { parser.getDetails(seed) }.chapters!!.single()
        assertThrows(ParseException::class.java) { runBlocking { parser.getPages(chapter.copy(url = "100000001/bad key")) } }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getPages(chapter.copy(url = "100000001/20261122_ZZZZ_1_99")) }
        }
    }
}
