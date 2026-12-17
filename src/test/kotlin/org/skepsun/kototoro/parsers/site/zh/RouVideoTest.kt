package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime
import java.util.EnumSet

internal class RouVideoTest {

    private val base = "https://rou.video"

    private fun parser(
        extraFixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<RouVideo, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "$base/v" to "rouvideo/list.html",
            "$base/v?page=2" to "rouvideo/list.html",
            "$base/v?page=99999" to "rouvideo/list_broken.html",
            "$base/v?order=viewCount" to "rouvideo/list.html",
            "$base/v?order=viewCount&page=2" to "rouvideo/list.html",
            "$base/v?order=likeCount" to "rouvideo/list.html",
            "$base/t/%E6%97%A5%E6%9C%AC" to "rouvideo/list.html",
            "$base/t/%E6%97%A5%E6%9C%AC?page=2" to "rouvideo/list.html",
            "$base/t/%E6%97%A5%E6%9C%AC?order=viewCount&page=2" to "rouvideo/list.html",
            "$base/t/fc2%20ppv" to "rouvideo/list.html",
            "$base/t/zzqxjvkwp" to "rouvideo/list_empty.html",
            "$base/t/zzqxjvkwp?page=2" to "rouvideo/list_empty.html",
            "$base/search?q=%E6%B8%AC%E8%A9%A6&sort=createdAt%3Adesc" to "rouvideo/search_result.html",
            "$base/search?q=%E6%B8%AC%E8%A9%A6&t=%E6%97%A5%E6%9C%AC&sort=viewCount%3Adesc&page=2" to
                "rouvideo/search_result.html",
            "$base/search?q=zzqxjvkwp&sort=createdAt%3Adesc" to "rouvideo/search_junk.html",
            "$base/search?q=qwertyuiop987654&sort=createdAt%3Adesc" to "rouvideo/search_junk.html",
            "$base/v/aaaaaaaaaaaaaaaaaaaaaaaa" to "rouvideo/detail.html",
            "$base/v/bbbbbbbbbbbbbbbbbbbbbbbb" to "rouvideo/detail_no_description.html",
            "$base/v/cccccccccccccccccccccccc" to "rouvideo/detail_broken.html",
            "$base/v/dddddddddddddddddddddddd" to "rouvideo/detail.html",
            "$base/cat" to "rouvideo/cat.html",
        )
        fixtures.putAll(extraFixtures)
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return RouVideo(context) to context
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
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(!capabilities.isMultipleTagsSupported)
        assertTrue(!capabilities.isTagsExclusionSupported)
        assertTrue(!capabilities.isYearSupported)
        assertTrue(!capabilities.isYearRangeSupported)
        assertTrue(!capabilities.isOriginalLocaleSupported)
        assertTrue(!capabilities.isAuthorSearchSupported)
    }

    @Test
    fun `list urls cover tag sort search and paging`() {
        val (parser, _) = parser()
        val tag = ContentTag("日本", "日本", parser.source)

        assertEquals("$base/v", parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY))
        assertEquals(
            "$base/v?order=viewCount",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/v?order=likeCount",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/v?order=viewCount&page=2",
            parser.buildListUrl(2, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/v?page=2",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/t/%E6%97%A5%E6%9C%AC",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag))),
        )
        assertEquals(
            "$base/t/%E6%97%A5%E6%9C%AC?page=3",
            parser.buildListUrl(3, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag))),
        )
        assertEquals(
            "$base/t/%E6%97%A5%E6%9C%AC?order=viewCount&page=2",
            parser.buildListUrl(2, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag))),
        )
        val fc2 = ContentTag("fc2 ppv", "fc2 ppv", parser.source)
        assertEquals(
            "$base/t/fc2%20ppv",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(fc2))),
        )

        assertEquals(
            "$base/search?q=a%20b&sort=createdAt%3Adesc",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = " a b ")),
        )
        assertEquals(
            "$base/search?q=%E6%B8%AC%E8%A9%A6&sort=createdAt%3Adesc&page=2",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(query = "測試")),
        )
        assertEquals(
            "$base/search?q=x&sort=viewCount%3Adesc",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter(query = "x")),
        )
        assertEquals(
            "$base/search?q=x&sort=likeCount%3Adesc",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter(query = "x")),
        )
        assertEquals(
            "$base/search?q=x&t=OnlyFans&sort=viewCount%3Adesc&page=2",
            parser.buildListUrl(
                2,
                SortOrder.POPULARITY,
                ContentListFilter(query = "x", tags = setOf(ContentTag("OnlyFans", "OnlyFans", parser.source))),
            ),
        )
        // 空白关键字回落到列表/标签页面，而不是搜索
        assertEquals(
            "$base/v",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "   ")),
        )
        assertEquals(
            "$base/t/%E6%97%A5%E6%9C%AC",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = " ", tags = setOf(tag)),
            ),
        )

        for (badKey in listOf("", "   ", "x".repeat(41), "bad\u0007tag")) {
            val bad = ContentTag("bad", badKey, parser.source)
            assertThrows(ParseException::class.java) {
                parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(bad)))
            }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        }
        val multiTag = setOf(tag, ContentTag("OnlyFans", "OnlyFans", parser.source))
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = multiTag))
        }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tagsExclude = setOf(tag)))
        }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "x", tags = multiTag),
            )
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "x", tagsExclude = setOf(tag)),
            )
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "x", tags = setOf(ContentTag("bad", "", parser.source))),
            )
        }
    }

    @Test
    fun `list and tag pages parse cards while skipping ads and duplicates`() = runBlocking {
        val (parser, context) = parser()

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)

        assertEquals(listOf("https://rou.video/v"), context.requests)
        assertEquals(listOf("測試影片一", "測試影片二", "測試影片三"), items.map { it.title })
        val first = items.first()
        assertEquals("/v/aaaaaaaaaaaaaaaaaaaaaaaa", first.url)
        assertEquals(parser.generateUid("/v/aaaaaaaaaaaaaaaaaaaaaaaa"), first.id)
        assertEquals("https://rou.video/v/aaaaaaaaaaaaaaaaaaaaaaaa", first.publicUrl)
        assertEquals("https://img.example/cover-a.jpg", first.coverUrl)
        assertEquals(setOf("测试影片一"), first.altTitles)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertNull(first.state)
        assertTrue(first.tags.isEmpty())
        assertNull(first.chapters)
        assertTrue(items.none { it.url.contains("hop") })
        assertEquals(listOf("測試影片一", "測試影片二", "測試影片三"), items.distinctBy { it.id }.map { it.title })

        val tag = ContentTag("日本", "日本", parser.source)
        val tagItems = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag)))
        assertEquals("$base/t/%E6%97%A5%E6%9C%AC", context.requests.last())
        assertEquals(items.map { it.id }, tagItems.map { it.id })
    }

    @Test
    fun `search junk queries return empty and real search returns hits`() = runBlocking {
        val (parser, context) = parser()
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = junk))
            assertTrue(result.isEmpty(), "垃圾词 $junk 不应有结果")
        }

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "測試"))
        assertEquals(listOf("測試搜尋結果", "第二條結果"), hits.map { it.title })

        val tag = ContentTag("日本", "日本", parser.source)
        val combined = parser.getListPage(
            2,
            SortOrder.POPULARITY,
            ContentListFilter(query = "測試", tags = setOf(tag)),
        )
        assertEquals(
            "$base/search?q=%E6%B8%AC%E8%A9%A6&t=%E6%97%A5%E6%9C%AC&sort=viewCount%3Adesc&page=2",
            context.requests.last(),
        )
        assertEquals(2, combined.size)
    }

    @Test
    fun `out of range pages are empty while a broken first page fails loudly`() = runBlocking {
        val (parser, _) = parser(
            extraFixtures = mapOf(
                "$base/v?order=likeCount" to "rouvideo/list_broken.html",
                "$base/t/zzqxjvkwp?page=2" to "rouvideo/list_empty.html",
            ),
            responseCodes = mapOf("$base/t/zzqxjvkwp" to 404),
        )
        assertTrue(parser.getListPage(99999, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertEquals(3, parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY).size)
        assertEquals(
            3,
            parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY).size,
        )

        val unknown = ContentTag("zzqxjvkwp", "zzqxjvkwp", parser.source)
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknown))) }
        }
        assertTrue(
            parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknown))).isEmpty(),
        )

        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY) }
        }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        Unit
    }

    @Test
    fun `broken list responses fail with site and field context`() {
        val (parser, _) = parser(
            transformBody = { request, body ->
                if (request.url.toString().endsWith("order=likeCount")) {
                    body.replace("<main>", "<section>").replace("</main>", "</section>")
                } else {
                    body
                }
            },
        )
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY) }
        }.also {
            assertTrue(it.message.orEmpty().contains("肉视频"))
            assertTrue(it.message.orEmpty().contains("主内容区"))
        }

        val (cardsParser, _) = parser(
            extraFixtures = mapOf(
                "$base/v?order=likeCount" to "rouvideo/list_broken.html",
            ),
        )
        assertThrows(ParseException::class.java) {
            runBlocking { cardsParser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY) }
        }.also {
            assertTrue(it.message.orEmpty().contains("肉视频"))
            assertTrue(it.message.orEmpty().contains("没有视频卡片"))
        }
    }

    @Test
    fun `details parse metadata tags description and single chapter`() = runBlocking {
        val (parser, _) = parser()
        val summary = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(summary)

        assertEquals("苗條黑長直美女測試標題", details.title)
        assertEquals(setOf("苗条黑长直美女测试标题"), details.altTitles)
        assertEquals("這是一段測試簡介。", details.description)
        assertEquals("https://img.example/detail-cover.jpg", details.coverUrl)
        assertEquals("https://img.example/detail-cover.jpg", details.largeCoverUrl)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertNull(details.state)
        assertEquals("/v/aaaaaaaaaaaaaaaaaaaaaaaa", details.url)
        assertEquals("$base/v/aaaaaaaaaaaaaaaaaaaaaaaa", details.publicUrl)
        assertEquals(
            listOf("日本" to "日本", "fc2 ppv" to "fc2 ppv"),
            details.tags.map { it.title to it.key },
        )
        assertTrue(details.tags.none { it.title == "推薦" || it.key == "推薦" })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals("正片", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("/v/aaaaaaaaaaaaaaaaaaaaaaaa", chapter.url)
        assertEquals(parser.generateUid("/v/aaaaaaaaaaaaaaaaaaaaaaaa"), chapter.id)
        assertEquals(ContentParserSource.ROUVIDEO, chapter.source)
        assertNull(chapter.branch)
        assertEquals(
            OffsetDateTime.parse("2026-12-17T08:00:00+08:00").toInstant().toEpochMilli(),
            chapter.uploadDate,
        )
        assertTrue(chapters.none { it.url.contains("eeeeeeeeeeeeeeeeeeeeeeee") })
    }

    @Test
    fun `detail without description falls back to ld cover and genres`() = runBlocking {
        val (parser, _) = parser()

        val details = parser.getDetails(stub(parser, "bbbbbbbbbbbbbbbbbbbbbbbb"))

        assertEquals("無簡介測試影片", details.title)
        assertEquals(setOf("无简介测试影片"), details.altTitles)
        assertNull(details.description)
        assertEquals("https://img.example/ld-cover.jpg", details.coverUrl)
        assertEquals(
            listOf("日本" to "日本", "無碼" to "無碼"),
            details.tags.map { it.title to it.key },
        )
        assertEquals(1, details.chapters.orEmpty().size)
        assertEquals(
            OffsetDateTime.parse("2026-12-16T07:30:00+08:00").toInstant().toEpochMilli(),
            details.chapters.orEmpty().single().uploadDate,
        )
    }

    @Test
    fun `detail failures surface not found and parse errors`() {
        val (parser, _) = parser(
            responseCodes = mapOf("$base/v/dddddddddddddddddddddddd" to 404),
        )
        val broken = stub(parser, "cccccccccccccccccccccccc")
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(broken) }
        }.also {
            assertTrue(it.message.orEmpty().contains("肉视频"))
            assertTrue(it.message.orEmpty().contains("標題") || it.message.orEmpty().contains("标题"))
        }
        val missing = stub(parser, "dddddddddddddddddddddddd")
        assertThrows(NotFoundException::class.java) { runBlocking { parser.getDetails(missing) } }
        val bad = stub(parser, "aaaaaaaaaaaaaaaaaaaaaaaa").copy(url = "/unknown", publicUrl = "")
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(bad) }
        }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        Unit
    }

    @Test
    fun `pages return the hls endpoint with referer and user agent`() = runBlocking {
        val (parser, context) = parser()
        val chapter = chapter(parser, "/v/aaaaaaaaaaaaaaaaaaaaaaaa")

        val page = parser.getPages(chapter).single()

        assertEquals("$base/api/hls/aaaaaaaaaaaaaaaaaaaaaaaa", page.url)
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertEquals("$base/v/aaaaaaaaaaaaaaaaaaaaaaaa", page.headers?.get("Referer"))
        assertEquals(parser.generateUid("/v/aaaaaaaaaaaaaaaaaaaaaaaa|stream"), page.id)
        assertNull(page.preview)
        assertEquals(ContentParserSource.ROUVIDEO, page.source)
        // 不在解析器里抓取播放列表
        assertTrue(context.requests.isEmpty())
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter(parser, "/v/!!")) }
        }.also { assertTrue(it.message.orEmpty().contains("肉视频")) }
        Unit
    }

    @Test
    fun `filter options are parsed capped cached per domain and fallback when empty`() = runBlocking {
        val (parser, context) = parser(
            extraFixtures = mapOf(
                "https://rouvb2.xyz/cat" to "rouvideo/cat.html",
            ),
        )

        val options = parser.getFilterOptions()
        val again = parser.getFilterOptions()

        assertSame(options, again)
        assertEquals(listOf("$base/cat"), context.requests)
        assertEquals(
            listOf("自拍流出", "國產AV", "探花", "OnlyFans", "日本", "麻豆傳媒", "fc2 ppv"),
            options.availableTags.map { it.key },
        )
        assertEquals(options.availableTags.map { it.key }, options.availableTags.map { it.title })
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableTags.size <= 120)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "rouvb2.xyz")
        val mirrorOptions = parser.getFilterOptions()
        assertEquals(2, context.requests.size, "切换域名后应重新加载筛选项")
        assertEquals("https://rouvb2.xyz/cat", context.requests.last())
        assertEquals(options.availableTags, mirrorOptions.availableTags)

        val (overflowParser, _) = parser(
            transformBody = { _, body ->
                val links = (0 until 130).joinToString("") { i -> "<a href=\"/t/tag$i\">tag$i</a>" }
                body.replace("</main>", "$links</main>")
            },
        )
        val overflow = overflowParser.getFilterOptions()
        assertEquals(120, overflow.availableTags.size)
        assertEquals("tag0", overflow.availableTags.elementAt(7).key)
        assertEquals("tag112", overflow.availableTags.last().key)
        assertTrue(overflow.availableTags.all { it.key == it.title })

        val (emptyParser, _) = parser(
            extraFixtures = mapOf("$base/cat" to "rouvideo/cat_empty.html"),
        )
        val fallback = emptyParser.getFilterOptions()
        assertEquals(
            listOf("自拍流出", "國產AV", "探花", "日本", "麻豆傳媒", "OnlyFans"),
            fallback.availableTags.map { it.key },
        )
    }

    @Test
    fun `parser intercepts and unwraps png wrapped hls responses only`() {
        val (parser, _) = parser()
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:8,\nhttps://cdn.example/hls/x/C-000.png\n#EXT-X-ENDLIST\n"
        val wrappedPlaylist = png(playlist.toByteArray(), deflate = false)
        val wrappedCover = png(ByteArray(64) { (it % 251).toByte() }, deflate = false)

        val client = OkHttpClient.Builder()
            .addInterceptor(parser)
            .addInterceptor { chain ->
                val requestUrl = chain.request().url.toString()
                val (body, contentType) = if (requestUrl.contains("/api/hls/")) {
                    wrappedPlaylist to "image/png"
                } else {
                    wrappedCover to "image/png"
                }
                response(requestUrl, body, contentType)
            }
            .build()

        val playlistResponse = client.newCall(
            Request.Builder().url("$base/api/hls/aaaaaaaaaaaaaaaaaaaaaaaa").build(),
        ).execute()
        val playlistBody = playlistResponse.body ?: error("playlist response body is missing")
        assertEquals(playlist, playlistBody.string())
        assertEquals("application/vnd.apple.mpegurl", playlistResponse.header("Content-Type"))

        val coverResponse = client.newCall(
            Request.Builder().url("https://img.example/cover.png").build(),
        ).execute()
        val coverBody = coverResponse.body ?: error("cover response body is missing")
        assertArrayEquals(wrappedCover, coverBody.bytes())
        assertEquals("image/png", coverResponse.header("Content-Type"))
    }

    // ---- helpers ----

    private fun stub(parser: RouVideo, videoId: String) = Content(
        id = parser.generateUid("/v/$videoId"),
        title = "stub",
        altTitles = emptySet(),
        url = "/v/$videoId",
        publicUrl = "$base/v/$videoId",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.ROUVIDEO,
    )

    private fun chapter(parser: RouVideo, url: String) = ContentChapter(
        id = parser.generateUid(url),
        title = "正片",
        number = 1f,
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
            java.util.zip.DeflaterOutputStream(compressed, java.util.zip.Deflater()).use { it.write(payload) }
            byteArrayOf(1) + compressed.toByteArray()
        } else {
            byteArrayOf(0) + payload
        }
        chunk(out, "roUd", body)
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
}
