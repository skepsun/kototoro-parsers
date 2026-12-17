package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.io.ByteArrayOutputStream
import java.util.EnumSet
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

internal class RouVideoDramaTest {

    private val base = "https://rou.video"

    private fun parser(
        extraFixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
    ): Pair<RouVideoDrama, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "$base/series" to "rouvideodrama/list_series.html",
            "$base/series?page=2" to "rouvideodrama/list_series.html",
            "$base/series?page=999" to "rouvideodrama/list_empty.html",
            "$base/series?tag=zzz" to "rouvideodrama/list_empty.html",
            "$base/series?tag=zzz&page=3" to "rouvideodrama/list_empty.html",
            "$base/series?tag=%E7%8F%BE%E4%BB%A3&f=completed&s=hot" to "rouvideodrama/list_series.html",
            "$base/search?q=%E6%B8%AC%E8%A9%A6&tab=series&sort=createdAt%3Adesc" to "rouvideodrama/list_search.html",
            "$base/search?q=zzqxjvkwp&tab=series&sort=createdAt%3Adesc" to "rouvideodrama/search_junk.html",
            "$base/search?q=qwertyuiop987654&tab=series&sort=createdAt%3Adesc" to "rouvideodrama/search_junk.html",
            "$base/broken/series" to "rouvideodrama/list_broken.html",
            "$base/s/aaaaaaaaaa0000000000001" to "rouvideodrama/detail.html",
            "$base/s/eeeeeeeeee0000000000005" to "rouvideodrama/detail_no_episodes.html",
            "$base/s/ffffffffff0000000000006" to "rouvideodrama/detail.html",
        )
        fixtures.putAll(extraFixtures)
        val context = OfflineContentLoaderContext(fixtures = fixtures, responseCodes = responseCodes)
        return RouVideoDrama(context) to context
    }

    @Test
    fun `metadata config and capabilities match site`() {
        val (parser, _) = parser()

        assertEquals(listOf("rou.video", "rouvb2.xyz"), parser.configKeyDomain.presetValues.toList())
        assertEquals("rou.video", parser.configKeyDomain.defaultValue)
        assertEquals(26, parser.pageSize)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING),
            parser.availableSortOrders,
        )
        assertTrue(parser.defaultSortOrder in parser.availableSortOrders)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val ua = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, ua.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, ua), keys.toSet())
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertTrue(!capabilities.isSearchWithFiltersSupported)
        assertTrue(!capabilities.isMultipleTagsSupported)
        assertTrue(!capabilities.isTagsExclusionSupported)
        assertTrue(!capabilities.isYearSupported)
        assertTrue(!capabilities.isAuthorSearchSupported)
    }

    @Test
    fun `list urls cover tag state sort search and paging`() {
        val (parser, _) = parser()
        fun url(page: Int = 1, order: SortOrder = SortOrder.UPDATED, filter: ContentListFilter = ContentListFilter.EMPTY) =
            parser.buildListUrl(page, order, filter)

        assertEquals("$base/series", url())
        assertEquals("$base/series?page=3", url(page = 3))
        assertEquals("$base/series?s=hot", url(order = SortOrder.POPULARITY))
        assertEquals("$base/series?s=likes", url(order = SortOrder.RATING))
        val tag = ContentTag("現代", "現代", parser.source)
        assertEquals("$base/series?tag=%E7%8F%BE%E4%BB%A3", url(filter = ContentListFilter(tags = setOf(tag))))
        assertEquals(
            "$base/series?f=completed",
            url(filter = ContentListFilter(states = setOf(ContentState.FINISHED))),
        )
        assertEquals(
            "$base/series?f=ongoing",
            url(filter = ContentListFilter(states = setOf(ContentState.ONGOING))),
        )
        assertEquals(
            "$base/series",
            url(filter = ContentListFilter(states = setOf(ContentState.ONGOING, ContentState.FINISHED))),
        )
        // 搜索走独立接口，不叠加标签/状态
        assertEquals(
            "$base/search?q=a%20b&tab=series&sort=createdAt%3Adesc&page=2",
            url(page = 2, filter = ContentListFilter(query = " a b ", tags = setOf(tag))),
        )
        assertEquals(
            "$base/search?q=x&tab=series&sort=viewCount%3Adesc",
            url(order = SortOrder.POPULARITY, filter = ContentListFilter(query = "x")),
        )
        assertEquals(
            "$base/search?q=x&tab=series&sort=likeCount%3Adesc",
            url(order = SortOrder.RATING, filter = ContentListFilter(query = "x")),
        )
    }

    @Test
    fun `illegal tag keys fail instead of silently falling back to the home list`() {
        val (parser, _) = parser()
        for (key in listOf("", "   ", "bad\ttag", "x".repeat(41))) {
            val filter = ContentListFilter(tags = setOf(ContentTag("t", key, parser.source)))
            assertThrows(ParseException::class.java) { parser.buildListUrl(1, SortOrder.UPDATED, filter) }
        }
    }

    @Test
    fun `multiple tags and excluded tags fail explicitly`() {
        val (parser, _) = parser()
        val a = ContentTag("a", "現代", parser.source)
        val b = ContentTag("b", "都市", parser.source)
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(a, b)))
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tagsExclude = setOf(a)))
        }
    }

    @Test
    fun `list parses cards once and keeps ids independent from the domain`() = runBlocking {
        val mirror = "rouvb2.xyz"
        val (parser, context) = parser(
            extraFixtures = mapOf("https://$mirror/series" to "rouvideodrama/list_series.html"),
        )
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)

        assertEquals(listOf("https://$mirror/series"), context.requests)
        assertEquals(
            listOf("測試劇一", "測試劇二", "測試劇三"),
            items.map { it.title },
        )
        val first = items.first()
        assertEquals("/s/aaaaaaaaaa0000000000001", first.url)
        assertEquals(parser.generateUid("/s/aaaaaaaaaa0000000000001"), first.id)
        assertEquals("https://$mirror/s/aaaaaaaaaa0000000000001", first.publicUrl)
        // 取带 alt 的主封面，而不是模糊底图
        assertEquals("https://img.example/m/aaaaaaaaaa0000000000001.jpg", first.coverUrl)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(ContentState.ONGOING, items[1].state)
        assertTrue(items.none { it.url.contains("hop") })
    }

    @Test
    fun `search junk queries return empty and real search returns hits`() = runBlocking {
        val (parser, _) = parser()
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = junk))
            assertTrue(result.isEmpty(), "垃圾词 $junk 不应有结果")
        }
        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "測試"))
        assertEquals(listOf("測試劇二"), hits.map { it.title })
    }

    @Test
    fun `out of range pages are empty while a broken first page fails loudly`() = runBlocking {
        val (parser, _) = parser(
            extraFixtures = mapOf(
                "$base/series?page=404" to "rouvideodrama/list_empty.html",
                "$base/series?tag=gone" to "rouvideodrama/list_empty.html",
                "$base/series?s=hot" to "rouvideodrama/list_broken.html",
            ),
            responseCodes = mapOf("$base/series?page=404" to 404, "$base/series?tag=gone" to 404),
        )
        assertTrue(parser.getListPage(999, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        // 页码越界且站点直接 404 时返回空
        assertTrue(parser.getListPage(404, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        // 未知标签：第一页显示空态文案，返回空列表而不是首页内容
        val unknown = ContentTag("zzz", "zzz", parser.source)
        assertTrue(parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknown))).isEmpty())
        assertTrue(parser.getListPage(3, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknown))).isEmpty())
        // 第一页 404 向上抛
        val gone = ContentTag("gone", "gone", parser.source)
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(gone))) }
        }
        // 没有卡片也没有空态文案：页面结构变了，第一页必须报错而不是静默空列表
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }.also { assertTrue(it.message.orEmpty().contains("肉视频短剧")) }
        Unit
    }

    @Test
    fun `details list every episode in order and ignore recommendations`() = runBlocking {
        val (parser, _) = parser()
        val summary = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(summary)

        assertEquals("測試劇一", details.title)
        assertEquals("這是一段測試簡介。", details.description)
        assertEquals("https://img.example/m/aaaaaaaaaa0000000000001-large.jpg", details.coverUrl)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(
            listOf("AI短劇" to "AI短劇", "校園" to "校園"),
            details.tags.map { it.title to it.key },
        )
        val chapters = details.chapters.orEmpty()
        assertEquals(listOf("第1集", "第2集", "第3集"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f, 3f), chapters.map { it.number })
        assertEquals(
            listOf("/v/vvvvvvvvvv0000000000001", "/v/vvvvvvvvvv0000000000002", "/v/vvvvvvvvvv0000000000003"),
            chapters.map { it.url },
        )
        assertEquals(parser.generateUid("/v/vvvvvvvvvv0000000000001"), chapters.first().id)
        // 推荐卡片与「從第 1 集開始」按钮不在選集区内
        assertTrue(chapters.none { it.url.contains("dddd") })
    }

    @Test
    fun `detail without episodes and missing series fail with context`() {
        val (parser, _) = parser(
            responseCodes = mapOf("$base/s/ffffffffff0000000000006" to 404),
        )
        val noEpisodes = parser.stub("eeeeeeeeee0000000000005")
        assertThrows(ParseException::class.java) { runBlocking { parser.getDetails(noEpisodes) } }
        val missing = parser.stub("ffffffffff0000000000006")
        assertThrows(NotFoundException::class.java) { runBlocking { parser.getDetails(missing) } }
        val bad = parser.stub("aaaaaaaaaa0000000000001").copy(url = "/unknown", publicUrl = "")
        assertThrows(ParseException::class.java) { runBlocking { parser.getDetails(bad) } }
    }

    @Test
    fun `pages return the hls endpoint with referer and user agent`() = runBlocking {
        val (parser, context) = parser()
        val chapter = chapter(parser, "/v/vvvvvvvvvv0000000000002")

        val page = parser.getPages(chapter).single()

        assertEquals("https://rou.video/api/hls/vvvvvvvvvv0000000000002", page.url)
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertEquals("https://rou.video/v/vvvvvvvvvv0000000000002", page.headers?.get("Referer"))
        // 不在解析器里抓取播放列表
        assertTrue(context.requests.isEmpty())
        assertThrows(ParseException::class.java) { runBlocking { parser.getPages(chapter(parser, "/v/!!")) } }
        Unit
    }

    @Test
    fun `filter options are parsed capped and cached per domain`() = runBlocking {
        val (parser, context) = parser(
            extraFixtures = mapOf("https://rouvb2.xyz/series" to "rouvideodrama/list_series.html"),
        )

        val options = parser.getFilterOptions()
        val again = parser.getFilterOptions()

        assertSame(options, again)
        assertEquals(1, context.requests.size)
        assertEquals(
            listOf("AI短劇", "現代", "都市"),
            options.availableTags.map { it.key },
        )
        assertEquals(listOf("AI短劇", "現代", "都市"), options.availableTags.map { it.title })
        assertEquals(EnumSet.of(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertTrue(options.availableTags.size <= 120)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "rouvb2.xyz")
        parser.getFilterOptions()
        assertEquals(2, context.requests.size, "切换域名后应重新加载筛选项")
    }

    @Test
    fun `png wrapped playlist and segments are unwrapped only on hls requests`() {
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:8,\nhttps://cdn.example/hls/x/C-000.png\n#EXT-X-ENDLIST\n"
        val ts = ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else (it % 251).toByte() }

        val wrappedPlaylist = png(playlist.toByteArray(), deflate = true)
        assertArrayEquals(playlist.toByteArray(), RouVideoPngPayload.extract(wrappedPlaylist))
        assertArrayEquals(ts, RouVideoPngPayload.extract(png(ts, deflate = false)))

        val playlistResponse = RouVideoPngPayload.decodeResponse(
            response("https://v1.cdn.example/hls/x/index.png?v=6&auth=t", wrappedPlaylist, "image/png"),
        )
        assertEquals(playlist, playlistResponse.body.string())
        assertEquals("application/vnd.apple.mpegurl", playlistResponse.header("Content-Type"))

        val segmentResponse = RouVideoPngPayload.decodeResponse(
            response("https://v2.cdn.example/hls/x/C-000.png", png(ts, deflate = false), "image/png"),
        )
        assertArrayEquals(ts, segmentResponse.body.bytes())
        assertEquals("video/mp2t", segmentResponse.header("Content-Type"))

        // 非 /hls/ 请求（例如封面）与非 PNG 响应原样透传
        val coverBytes = png(ts, deflate = false)
        val cover = RouVideoPngPayload.decodeResponse(response("https://img.example/m/a.png", coverBytes, "image/png"))
        assertArrayEquals(coverBytes, cover.body.bytes())
        val plain = RouVideoPngPayload.decodeResponse(response("https://cdn.example/hls/a.m3u8", ts, "video/mp2t"))
        assertArrayEquals(ts, plain.body.bytes())
    }

    @Test
    fun `broken png wrappers are rejected without throwing`() {
        val good = png("#EXTM3U".toByteArray(), deflate = false)
        assertNull(RouVideoPngPayload.extract(ByteArray(0)))
        assertNull(RouVideoPngPayload.extract("not a png".toByteArray()))
        // 声明长度越界
        assertNull(RouVideoPngPayload.extract(good.copyOf(good.size - 24)))
        // deflate 标志但内容不是 zlib
        val corrupt = png(byteArrayOf(1, 2, 3, 4), deflate = false).also { it[it.indexOfChunk("roUd") + 4] = 1 }
        assertNull(RouVideoPngPayload.extract(corrupt))
        // 截断的 zlib 流（EOFException）同样返回 null
        val full = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(ByteArray(4096) { i -> (i * 7).toByte() }) }
        }.toByteArray()
        val truncated = png(ByteArray(0), deflate = false)
        val patched = ByteArrayOutputStream().also { out ->
            out.write(png(ByteArray(0), deflate = false).copyOf(8))
            chunk(out, "roUd", byteArrayOf(1) + full.copyOf(full.size / 2))
            chunk(out, "IEND", ByteArray(0))
        }.toByteArray()
        assertNull(RouVideoPngPayload.extract(patched))
        assertNotNull(RouVideoPngPayload.extract(truncated))
        // 只有 IHDR、没有 roUd
        assertNull(RouVideoPngPayload.extract(pngWithoutPayload()))
        assertNotNull(RouVideoPngPayload.extract(good))
    }

    // ---- helpers ----

    private fun RouVideoDrama.stub(seriesId: String) = org.skepsun.kototoro.parsers.model.Content(
        id = generateUid("/s/$seriesId"),
        title = "stub",
        altTitles = emptySet(),
        url = "/s/$seriesId",
        publicUrl = "https://rou.video/s/$seriesId",
        rating = org.skepsun.kototoro.parsers.model.RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.ROUVIDEO_DRAMA,
    )

    private fun chapter(parser: RouVideoDrama, url: String) = ContentChapter(
        id = parser.generateUid(url),
        title = "第2集",
        number = 2f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = parser.source,
    )

    private fun response(url: String, body: ByteArray, contentType: String): Response = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .header("Content-Type", contentType)
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()

    /** 构造与站点同构的假 PNG：1x1 的 IHDR/IDAT/IEND 外加自定义 `roUd` 块（标志位 bit0 = deflate）。 */
    private fun png(payload: ByteArray, deflate: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        chunk(out, "IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0))
        chunk(out, "IDAT", byteArrayOf(0x78, 0x01, 0x01, 0x00, 0x00, 0xff.toByte(), 0xff.toByte()))
        val body = if (deflate) {
            val compressed = ByteArrayOutputStream()
            DeflaterOutputStream(compressed, Deflater()).use { it.write(payload) }
            byteArrayOf(1) + compressed.toByteArray()
        } else {
            byteArrayOf(0) + payload
        }
        chunk(out, "roUd", body)
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun pngWithoutPayload(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        chunk(out, "IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0))
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val length = data.size
        out.write(
            byteArrayOf(
                (length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(),
            ),
        )
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(data)
        out.write(byteArrayOf(0, 0, 0, 0)) // CRC 不参与解析
    }

    private fun ByteArray.indexOfChunk(type: String): Int {
        val needle = type.toByteArray(Charsets.ISO_8859_1)
        for (i in 0..size - needle.size) {
            if (needle.indices.all { this[i + it] == needle[it] }) return i
        }
        error("chunk $type not found")
    }
}
