package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid

/** 91短剧离线测试：夹具位于 `fixtures/drama91/`，均由最小化、脱敏的占位数据构成。 */
class Drama91Test {

    private val host = "https://91crdjai.com"

    private fun parser(
        fixtures: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
    ): Pair<Drama91, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = codes,
            responseTypes = fixtures.filterValues { it.endsWith(".json") }
                .mapValues { "application/json; charset=utf-8" },
        )
        return Drama91(context) to context
    }

    private fun tag(key: String, p: Drama91) = ContentTag(title = key, key = key, source = p.source)

    private fun frag(channel: String, sort: String, page: Int) =
        "$host/api/list/fragment?scope=category&key=$channel&sort=$sort&page=$page"

    private fun search(q: String, page: Int = 1) = "$host/api/search?q=$q&page=$page&size=22"

    @Test
    fun `registers source config and capabilities`() {
        val (p, _) = parser()
        assertEquals("91短剧", ContentParserSource.DRAMA91.title)
        assertEquals("zh", ContentParserSource.DRAMA91.locale)
        assertEquals(ContentType.HENTAI_VIDEO, ContentParserSource.DRAMA91.contentType)
        assertEquals(setOf(SortOrder.POPULARITY, SortOrder.UPDATED), p.availableSortOrders)
        assertEquals(SortOrder.POPULARITY, p.defaultSortOrder)
        assertTrue(p.filterCapabilities.isSearchSupported)
        assertEquals(false, p.filterCapabilities.isMultipleTagsSupported)
    }

    @Test
    fun `builds list urls and rejects invalid keys`() {
        val (p, _) = parser()
        assertEquals("$host/paihang/", p.buildListUrl(1, SortOrder.POPULARITY, null))
        assertEquals("$host/paihang/page/3/", p.buildListUrl(3, SortOrder.POPULARITY, null))
        assertEquals(frag("duanju", "new", 2), p.buildListUrl(2, SortOrder.UPDATED, null))
        assertEquals(frag("dongman-sm", "hot", 1), p.buildListUrl(1, SortOrder.POPULARITY, tag("cat:manju", p)))
        assertEquals(frag("videos", "new", 1), p.buildListUrl(1, SortOrder.UPDATED, tag("cat:shipin", p)))
        assertEquals("$host/biaoqian/doushi/", p.buildListUrl(1, SortOrder.POPULARITY, tag("tag:doushi", p)))
        assertEquals("$host/biaoqian/doushi/page/2/", p.buildListUrl(2, SortOrder.UPDATED, tag("tag:doushi", p)))
        listOf("cat:bogus", "tag:../x", "tag:", "doushi", "").forEach { key ->
            assertThrows(ParseException::class.java) { p.buildListUrl(1, SortOrder.POPULARITY, tag(key, p)) }
        }
    }

    @Test
    fun `parses category cards and skips non video and duplicates`() = runBlocking {
        val (p, _) = parser(mapOf(frag("duanju", "hot", 1) to "drama91/category_page1.html"))
        val list = p.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY.copy(tags = setOf(tag("cat:duanju", p))))
        assertEquals(listOf("测试剧一", "测试剧二"), list.map { it.title })
        val first = list.first()
        assertEquals("/duanju/101/", first.url)
        assertEquals("$host/duanju/101/", first.publicUrl)
        assertEquals(p.generateUid("/duanju/101/"), first.id)
        assertEquals("https://pic.example.test/upload/101.jpeg", first.coverUrl)
        assertEquals(0.8f, first.rating, 0.001f)
        assertEquals(ContentState.ONGOING, first.state)
        assertEquals("/duanju/102/", list[1].url)
        assertEquals(ContentState.FINISHED, list[1].state)
    }

    @Test
    fun `rank and tag pages parse and out of range handling`() = runBlocking {
        val (p, _) = parser(
            mapOf(
                "$host/paihang/" to "drama91/rank_page1.html",
                "$host/biaoqian/doushi/" to "drama91/tag_page1.html",
                "$host/biaoqian/doushi/page/99/" to "drama91/tag_page1.html",
                "$host/biaoqian/nope/" to "drama91/tag_page1.html",
                "$host/biaoqian/nope/page/2/" to "drama91/tag_page1.html",
                frag("duanju", "hot", 9) to "drama91/category_empty.html",
            ),
            codes = mapOf(
                "$host/biaoqian/doushi/page/99/" to 404,
                "$host/biaoqian/nope/" to 404,
                "$host/biaoqian/nope/page/2/" to 404,
            ),
        )
        assertEquals(2, p.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).size)
        val doushi = ContentListFilter.EMPTY.copy(tags = setOf(tag("tag:doushi", p)))
        assertEquals(1, p.getListPage(1, SortOrder.POPULARITY, doushi).size)
        assertTrue(p.getListPage(99, SortOrder.POPULARITY, doushi).isEmpty())
        val nope = ContentListFilter.EMPTY.copy(tags = setOf(tag("tag:nope", p)))
        assertThrows(NotFoundException::class.java) { runBlocking { p.getListPage(1, SortOrder.POPULARITY, nope) } }
        assertTrue(p.getListPage(2, SortOrder.POPULARITY, nope).isEmpty())
        // 分类页越界站点返回 200 + 空态
        val cat = ContentListFilter.EMPTY.copy(tags = setOf(tag("cat:duanju", p)))
        assertTrue(p.getListPage(9, SortOrder.POPULARITY, cat).isEmpty())
    }

    @Test
    fun `filter options are bounded cached and grouped`() = runBlocking {
        val (p, ctx) = parser(mapOf("$host/biaoqian/" to "drama91/tag_index.html"))
        val options = p.getFilterOptions()
        assertEquals(4, options.tagGroups.first { it.title == "分类" }.tags.size)
        val tags = options.tagGroups.first { it.title == "标签" }.tags
        assertEquals(listOf("tag:doushi", "tag:guzhuang", "tag:jinji"), tags.map { it.key })
        assertEquals("都市", tags.first().title)
        assertTrue(options.availableTags.size <= 120)
        p.getFilterOptions()
        assertEquals(1, ctx.requests.count { it == "$host/biaoqian/" })
    }

    @Test
    fun `search keeps only literal hits and garbage keywords return nothing`() = runBlocking {
        val (p, _) = parser(
            mapOf(
                search("%E5%A4%AB%E4%BA%BA") to "drama91/search_hit.json",
                search("zzqxjvkwp") to "drama91/search_garbage.json",
                search("qwertyuiop987654") to "drama91/search_garbage.json",
                search("%E5%A4%AB%E4%BA%BA", 2) to "drama91/search_empty.json",
            ),
        )
        val hit = p.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "夫人"))
        assertEquals(listOf("夫人的秘密"), hit.map { it.title })
        assertEquals("/duanju/101/", hit.single().url)
        assertEquals(setOf("作者甲"), hit.single().authors)
        listOf("zzqxjvkwp", "qwertyuiop987654").forEach { junk ->
            assertTrue(p.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = junk)).isEmpty(), junk)
        }
        assertTrue(p.getListPage(2, SortOrder.POPULARITY, ContentListFilter(query = "夫人")).isEmpty())
    }

    @Test
    fun `parses details and episodes`() = runBlocking {
        val (p, _) = parser(mapOf("$host/duanju/101/" to "drama91/detail.html"))
        val seed = p.getListPageSeed()
        val details = p.getDetails(seed)
        assertEquals("测试剧一", details.title)
        assertEquals("占位简介。", details.description)
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals(0.68f, details.rating, 0.001f)
        assertEquals("https://pic.example.test/upload/101.jpeg", details.coverUrl)
        assertEquals(listOf("cat:duanju", "tag:doushi", "tag:guzhuang"), details.tags.map { it.key })
        val chapters = requireNotNull(details.chapters)
        assertEquals(listOf("第1集", "第2集", "第3集"), chapters.map { it.title })
        assertEquals("/api/videos/101/episodes/1/playback", chapters.first().url)
        assertEquals(p.generateUid(chapters.first().url), chapters.first().id)
    }

    @Test
    fun `episode count mismatch is a parse error`() {
        val (p, _) = parser(mapOf("$host/duanju/101/" to "drama91/detail_bad_count.html"))
        assertThrows(ParseException::class.java) { runBlocking { p.getDetails(p.getListPageSeed()) } }
    }

    @Test
    fun `detail 404 throws not found`() {
        val (p, _) = parser(mapOf("$host/duanju/101/" to "drama91/detail.html"), mapOf("$host/duanju/101/" to 404))
        assertThrows(NotFoundException::class.java) { runBlocking { p.getDetails(p.getListPageSeed()) } }
    }

    private fun chapter(p: Drama91) = ContentChapter(
        id = 1L, title = "第1集", number = 1f, volume = 0,
        url = "/api/videos/101/episodes/1/playback", scanlator = null, uploadDate = 0L, branch = null,
        source = p.source,
    )

    @Test
    fun `playback returns stream with referer and optional cdn headers`() = runBlocking {
        val url = "$host/api/videos/101/episodes/1/playback"
        val (p, _) = parser(mapOf(url to "drama91/playback.json"))
        val page = p.getPages(chapter(p)).single()
        assertEquals("https://hls.example.test/videos/abc/abc.m3u8?auth_key=1-0&v=3", page.url)
        assertEquals("$host/", page.headers?.get("Referer"))
        assertTrue(page.headers?.containsKey("User-Agent") == true)
        assertNull(page.headers?.get("x-cdn-auth"))

        val (p2, _) = parser(mapOf(url to "drama91/playback_cdn.json"))
        val cdn = p2.getPages(chapter(p2)).single()
        assertEquals("tok123", cdn.headers?.get("x-cdn-auth"))
        assertEquals("158", cdn.headers?.get("x-cdn-app"))
    }

    @Test
    fun `playback failures map to typed exceptions`() {
        val url = "$host/api/videos/101/episodes/1/playback"
        val (missing, _) = parser(mapOf(url to "drama91/playback_missing.json"))
        assertThrows(NotFoundException::class.java) { runBlocking { missing.getPages(chapter(missing)) } }
        val (vip, _) = parser(mapOf(url to "drama91/playback_vip.json"))
        assertThrows(AuthRequiredException::class.java) { runBlocking { vip.getPages(chapter(vip)) } }
        val (p, _) = parser()
        val bad = chapter(p).copy(url = "/api/videos/x/play")
        assertThrows(ParseException::class.java) { runBlocking { p.getPages(bad) } }
    }

    @Test
    fun `cover decryption is wired through intercept`() {
        val payload = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
        val encrypted = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding").run {
            init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec("f5d965df75336270".toByteArray(), "AES"),
                javax.crypto.spec.IvParameterSpec("97b60394abc2fbe1".toByteArray()),
            )
            doFinal(payload + ByteArray(16 - payload.size) { (16 - payload.size).toByte() })
        }
        assertTrue(HuangguoImageDecoder.decrypt(encrypted)!!.contentEquals(payload))
    }

    private fun Drama91.getListPageSeed() = org.skepsun.kototoro.parsers.model.Content(
        id = generateUid("/duanju/101/"), title = "x", altTitles = emptySet(), url = "/duanju/101/",
        publicUrl = "", rating = -1f, contentRating = null, coverUrl = null, tags = emptySet(), state = null,
        authors = emptySet(), source = source,
    )
}
