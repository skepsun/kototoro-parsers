package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.lang.reflect.Proxy
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class HuangdouDramaTest {

    private val jsonUrls = setOf(
        "https://aihuangdou.com/api/videos/12345/episodes/2/playback",
        "https://aihuangdou.com/api/videos/12345/episodes/3/playback",
        "https://aihuangdou.com/api/videos/12345/episodes/4/playback",
        "https://aihuangdou.com/api/videos/12345/episodes/99/playback",
        "https://aihuangdou.com/api/account/loginByPassword",
    )

    private fun fixtures(): Map<String, String> = mapOf(
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=new&page=1" to
            "huangdou/list_fragment.html",
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=dongman-sm&sort=hot&page=1" to
            "huangdou/list_fragment.html",
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=videos&sort=score&page=1" to
            "huangdou/list_fragment.html",
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=zhibo-huifang&sort=collect&page=1" to
            "huangdou/list_fragment.html",
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=new&page=2" to
            "huangdou/list_fragment.html",
        "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=new&page=999" to
            "huangdou/list_empty.html",
        "https://aihuangdou.com/tag/dushi/" to "huangdou/tag_page.html",
        "https://aihuangdou.com/tag/dushi/2/" to "huangdou/tag_page.html",
        "https://aihuangdou.com/search/video/%E6%B5%8B%E8%AF%95%E5%89%A7%E9%9B%86%E7%94%B2/" to
            "huangdou/search_real.html",
        "https://aihuangdou.com/search/video/zzqxjvkwp/" to "huangdou/search_garbage.html",
        "https://aihuangdou.com/search/video/qwertyuiop987654/" to "huangdou/search_garbage.html",
        "https://aihuangdou.com/tags/" to "huangdou/tags.html",
        "https://a0de7.sezbfidww.cc/tags/" to "huangdou/tags.html",
        "https://aihuangdou.com/drama/12345/" to "huangdou/detail_multi.html",
        "https://aihuangdou.com/drama/21103/" to "huangdou/detail_single.html",
        "https://aihuangdou.com/drama/99999/" to "huangdou/detail_invalid.html",
        "https://aihuangdou.com/api/videos/12345/episodes/2/playback" to "huangdou/play_ok.json",
        "https://aihuangdou.com/api/videos/12345/episodes/3/playback" to "huangdou/play_no_cdn_auth.json",
        "https://aihuangdou.com/api/videos/12345/episodes/4/playback" to "huangdou/play_bad_cdn.json",
        "https://aihuangdou.com/api/videos/12345/episodes/99/playback" to "huangdou/play_failed.json",
        "https://aihuangdou.com/api/account/loginByPassword" to "huangdou/login_failure.json",
    )

    private fun offlineContext(
        transform: (Request, String) -> String = { _, body -> body },
    ) = OfflineContentLoaderContext(
        fixtures = fixtures(),
        responseTypes = jsonUrls.associateWith { "application/json; charset=utf-8" },
        transformBody = transform,
    )

    private fun parser(context: OfflineContentLoaderContext = offlineContext()) = HuangdouDrama(context)

    private fun seed(url: String, title: String, parser: HuangdouDrama) = Content(
        id = parser.generateUid(url.trimEnd('/')),
        title = title,
        altTitles = emptySet(),
        url = url.trimEnd('/'),
        publicUrl = "https://aihuangdou.com${url.trimEnd('/')}/",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        largeCoverUrl = null,
        description = null,
        chapters = null,
        source = parser.source,
    )

    @Test
    fun `exposes domain, user agent and config keys`() {
        val p = parser()
        assertEquals(
            listOf("aihuangdou.com", "a0de7.sezbfidww.cc"),
            p.configKeyDomain.presetValues.toList(),
        )
        assertEquals("aihuangdou.com", p.configKeyDomain.defaultValue)
        val keys = mutableListOf<ConfigKey<*>>()
        p.onCreateConfig(keys)
        assertTrue(keys.contains(p.configKeyDomain))
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals("https://aihuangdou.com/login/", p.authUrl)
        val headers = p.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://aihuangdou.com/", headers["Referer"])
        assertEquals("zh-CN,zh;q=0.9,en;q=0.8", headers["Accept-Language"])
    }

    @Test
    fun `builds channel tag search urls and maps sort orders`() {
        val p = parser()
        assertEquals(SortOrder.UPDATED, p.defaultSortOrder)
        assertEquals(
            setOf(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING, SortOrder.ADDED),
            p.availableSortOrders,
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=new&page=1",
            p.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=hot&page=2",
            p.buildListUrl(2, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=score&page=1",
            p.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=collect&page=1",
            p.buildListUrl(1, SortOrder.ADDED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=duanju&sort=new&page=1",
            p.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=dongman-sm&sort=new&page=1",
            p.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(ContentTag("AI漫剧", "dongman-sm", p.source))),
            ),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=videos&sort=score&page=1",
            p.buildListUrl(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(ContentTag("AI 魔改", "ai-mogai", p.source))),
            ),
        )
        assertEquals(
            "https://aihuangdou.com/api/list/fragment?scope=ninechannel&key=zhibo-huifang&sort=collect&page=1",
            p.buildListUrl(
                1,
                SortOrder.ADDED,
                ContentListFilter(tags = setOf(ContentTag("AI 美女", "AI美女", p.source))),
            ),
        )
        // 标签页不支持排序，不能把被站点忽略的 sort 参数带上去
        assertEquals(
            "https://aihuangdou.com/tag/dushi/",
            p.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("都市", "dushi", p.source))),
            ),
        )
        assertEquals(
            "https://aihuangdou.com/tag/dushi/2/",
            p.buildListUrl(
                2,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(ContentTag("都市", "dushi", p.source))),
            ),
        )
        assertEquals(
            "https://aihuangdou.com/search/video/%E6%B5%8B%E8%AF%95%E5%89%A7%E9%9B%86%E7%94%B2/",
            p.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "测试剧集甲")),
        )
        assertEquals(
            "https://aihuangdou.com/search/video/%E6%B5%8B%E8%AF%95%E5%89%A7%E9%9B%86%E7%94%B2/2/",
            p.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(query = "测试剧集甲")),
        )
        assertEquals(
            "https://aihuangdou.com/search/video/%E5%89%91%E9%81%93%20%E5%AD%A6%E5%A7%90/",
            p.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "剑道 学姐")),
        )
        val capabilities = p.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isYearSupported)

        val invalidTag = ContentTag("怪标签", "bad/key", p.source)
        val invalidTagError = assertThrows<ParseException> {
            p.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(invalidTag)),
            )
        }
        assertTrue(invalidTagError.message.orEmpty().contains("黄豆短剧"))
        assertTrue(invalidTagError.message.orEmpty().contains("bad/key"))
    }

    @Test
    fun `parses channel list without ads and normalizes card fields`() = runBlocking {
        val p = parser()
        val list = p.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(2, list.size)
        val first = list[0]
        assertEquals("测试剧集甲", first.title)
        assertEquals("/drama/12345", first.url)
        assertEquals("https://aihuangdou.com/drama/12345/", first.publicUrl)
        assertEquals(p.generateUid("/drama/12345"), first.id)
        assertEquals("https://pic.hfdqcn.cn/test/cover_a.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(0.96f, first.rating, 0.0001f)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentState.ONGOING, first.state)
        assertEquals("测试剧集甲的合成简介。", first.description)
        assertEquals(setOf(ContentTag("AI短剧", "duanju", p.source)), first.tags)

        val second = list[1]
        assertEquals("测试剧集乙", second.title)
        assertEquals("/drama/12346", second.url)
        assertEquals("https://pic.hfdqcn.cn/test/cover_b.jpg", second.coverUrl)
        assertEquals(RATING_UNKNOWN, second.rating)
        assertEquals(ContentState.FINISHED, second.state)
        assertEquals(setOf(ContentTag("AI漫剧", "dongman-sm", p.source)), second.tags)
        assertTrue(list.none { it.title.contains("推广") || it.title.contains("没有有效") })
        // UID 与域名无关，站点换镜像后条目身份保持稳定
        assertEquals(first.id, p.generateUid("/drama/12345"))
    }

    @Test
    fun `handles empty channel page and tag list`() = runBlocking {
        val p = parser()
        val empty = p.getList(22 * 998, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(empty.isEmpty())
        val tagList = p.getList(
            0,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("都市", "dushi", p.source))),
        )
        assertEquals(1, tagList.size)
        assertEquals("标签剧集", tagList.single().title)
        assertEquals("/drama/12347", tagList.single().url)
        assertEquals(0.84f, tagList.single().rating, 0.0001f)
        val tagPage2 = p.getList(
            22,
            SortOrder.RATING,
            ContentListFilter(tags = setOf(ContentTag("都市", "dushi", p.source))),
        )
        assertEquals("标签剧集", tagPage2.single().title)
    }

    @Test
    fun `parses grouped filter options and ignores hotline duplicates`() = runBlocking {
        val p = parser()
        val options = p.getFilterOptions()
        assertEquals(listOf("频道", "风格", "剧情", "题材"), options.tagGroups.map { it.title })
        val channelGroup = options.tagGroups.first()
        assertEquals(listOf("duanju", "dongman-sm", "videos", "zhibo-huifang"), channelGroup.tags.map { it.key })
        assertEquals(listOf("AI短剧", "AI漫剧", "AI魔改", "AI美女"), channelGroup.tags.map { it.title })
        val style = options.tagGroups[1]
        assertEquals(setOf("anhei", "tianchong"), style.tags.map { it.key }.toSet())
        assertEquals(setOf("逆袭", "系统"), options.tagGroups[2].tags.map { it.title }.toSet())
        assertEquals(setOf("都市"), options.tagGroups[3].tags.map { it.title }.toSet())
        assertEquals(9, options.availableTags.size)
        assertTrue(options.availableTags.any { it.key == "dushi" && it.title == "都市" })
        // 顶部热榜tag不在board中，不重复纳入
        assertFalse(options.availableTags.any { it.key == "remen-only" })
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
    }

    @Test
    fun `caches filter options per domain and refreshes on domain switch`() = runBlocking {
        val context = offlineContext()
        val p = HuangdouDrama(context)
        val first = p.getFilterOptions()
        val second = p.getFilterOptions()
        assertEquals(1, context.requests.count { it.endsWith("/tags/") })
        assertEquals(first, second)

        val config = p.config as SourceConfigMock
        config.set(p.configKeyDomain, "a0de7.sezbfidww.cc")
        val third = p.getFilterOptions()
        assertEquals(2, context.requests.count { it.endsWith("/tags/") })
        assertEquals("https://a0de7.sezbfidww.cc/tags/", context.requests.last())
        assertEquals(first, third)

        val fourth = p.getFilterOptions()
        assertEquals(2, context.requests.count { it.endsWith("/tags/") })
        assertEquals(third, fourth)
    }

    @Test
    fun `caps filter tags at 120 including channels`() {
        val p = parser()
        val html = buildString {
            append("""<section class="tag-board"><header><h2>大量</h2></header><ol class="tag-board-list">""")
            repeat(150) { index ->
                append("""<li><a href="/tag/tag-$index/"><span class="tag-board-name">标签$index</span></a></li>""")
            }
            append("</ol></section>")
        }
        val options = p.parseFilterOptions(Jsoup.parse(html), "https://aihuangdou.com/tags/")
        assertEquals(120, options.availableTags.size)
        assertEquals(120, options.tagGroups.sumOf { it.tags.size })
        assertEquals(4, options.tagGroups.first().tags.size)
    }

    @Test
    fun `search filters recommendations using visible card text`() = runBlocking {
        val p = parser()
        listOf("zzqxjvkwp", "qwertyuiop987654").forEach { query ->
            val garbage = p.getList(0, SortOrder.UPDATED, ContentListFilter(query = query))
            assertTrue(garbage.isEmpty(), "垃圾查询不应返回随机推荐卡: ${garbage.map { it.title }}")
        }
        val real = p.getList(0, SortOrder.UPDATED, ContentListFilter(query = "测试剧集甲"))
        assertEquals(1, real.size)
        assertEquals("测试剧集甲", real.single().title)
        // data-keyword 也等于查询词、但可见文本无关的推荐卡必须被过滤
        assertTrue(real.none { it.title == "无关推荐" })
    }

    @Test
    fun `parses multi episode details only from episode grid`() = runBlocking {
        val p = parser()
        val listed = p.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY).first()
        val details = p.getDetails(listed)
        assertEquals("测试剧集甲", details.title)
        assertEquals("/drama/12345", details.url)
        assertEquals("https://aihuangdou.com/drama/12345/", details.publicUrl)
        assertEquals("测试剧集甲的合成简介。", details.description)
        assertEquals(0.96f, details.rating, 0.0001f)
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals("https://pic.hfdqcn.cn/test/cover_a.jpg", details.coverUrl)
        assertEquals(
            listOf("dushi", "tianchong", "duanju"),
            details.tags.map { it.key },
        )
        assertEquals("都市", details.tags.first { it.key == "dushi" }.title)
        assertEquals("甜宠", details.tags.first { it.key == "tianchong" }.title)
        assertEquals("AI短剧", details.tags.first { it.key == "duanju" }.title)
        val chapters = requireNotNull(details.chapters)
        assertEquals(listOf("第1集", "第2集", "第3集"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f, 3f), chapters.map { it.number })
        assertEquals(
            listOf("/video/12345/", "/video/12345/2/", "/video/12345/3/"),
            chapters.map { it.url },
        )
        assertTrue(chapters.all { it.volume == 0 && it.uploadDate == 0L })
        assertTrue(chapters.all { it.scanlator == null && it.branch == null })
        assertEquals(chapters.map { p.generateUid(it.url) }, chapters.map { it.id })
        assertEquals(3, chapters.map { it.id }.toSet().size)
    }

    @Test
    fun `builds one chapter for single film and rejects missing episode grid`() = runBlocking {
        val p = parser()
        val single = p.getDetails(seed("/drama/21103", "占位", p))
        assertEquals("测试单片", single.title)
        assertEquals(1.0f, single.rating, 0.0001f)
        assertEquals(ContentState.FINISHED, single.state)
        assertEquals("https://pic.hfdqcn.cn/test/cover_single.jpg", single.coverUrl)
        assertEquals(setOf("dongman", "zhibo-huifang"), single.tags.map { it.key }.toSet())
        assertEquals("AI美女", single.tags.first { it.key == "zhibo-huifang" }.title)
        val chapter = requireNotNull(single.chapters).single()
        assertEquals("第1集", chapter.title)
        assertEquals("/video/21103/", chapter.url)
        assertEquals(1f, chapter.number)

        val invalid = assertThrows<ParseException> {
            p.getDetails(seed("/drama/99999", "占位", p))
        }
        assertTrue(invalid.message.orEmpty().contains("黄豆短剧"))
        assertTrue(invalid.message.orEmpty().contains("分集列表"))
        assertTrue(invalid.message.orEmpty().contains("https://aihuangdou.com/drama/99999/"))
    }

    @Test
    fun `not found detail response is propagated`() = runBlocking {
        val url = "https://aihuangdou.com/drama/404/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "huangdou/detail_invalid.html"),
            responseCodes = mapOf(url to 404),
        )
        val p = HuangdouDrama(context)
        assertThrows<NotFoundException> {
            p.getDetails(seed("/drama/404", "占位", p))
        }
    }

    @Test
    fun `playback posts json and adds cdn auth headers`() = runBlocking {
        var captured: Request? = null
        val p = parser(offlineContext { request, body ->
            captured = request
            body
        })
        val chapter = ContentChapter(
            id = p.generateUid("/video/12345/2/"),
            title = "第2集",
            number = 2f,
            volume = 0,
            url = "/video/12345/2/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = p.source,
        )
        val pages = p.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals("https://cdn.example.test/hls/test.m3u8?token=fake-token", page.url)
        assertEquals(p.generateUid("${chapter.id}:stream"), page.id)
        val headers = requireNotNull(page.headers)
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://aihuangdou.com/", headers["Referer"])
        assertEquals("fake-cdn-auth-value-123", headers["x-cdn-auth"])
        assertEquals("162", headers["x-cdn-app"])

        val request = requireNotNull(captured)
        assertEquals("POST", request.method)
        assertEquals("https://aihuangdou.com/api/videos/12345/episodes/2/playback", request.url.toString())
        assertEquals("https://aihuangdou.com/", request.header("Referer"))
        assertEquals("https://aihuangdou.com", request.header("Origin"))
        assertEquals("application/json, text/plain, */*", request.header("Accept"))
        assertTrue(request.header("User-Agent")?.contains("Chrome") == true)
        assertEquals("application/json; charset=utf-8", request.body?.contentType()?.toString())
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        assertEquals("{}", buffer.readUtf8())
    }

    @Test
    fun `playback omits cdn headers when disabled`() = runBlocking {
        val p = parser()
        val chapter = ContentChapter(
            id = p.generateUid("/video/12345/3/"),
            title = "第3集",
            number = 3f,
            volume = 0,
            url = "/video/12345/3/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = p.source,
        )
        val page = p.getPages(chapter).single()
        assertEquals("https://cdn.example.test/hls/no-auth.m3u8?token=fake-token", page.url)
        val headers = requireNotNull(page.headers)
        assertEquals("https://aihuangdou.com/", headers["Referer"])
        assertFalse(headers.containsKey("x-cdn-auth"))
        assertFalse(headers.containsKey("x-cdn-app"))
        assertNotNull(headers["User-Agent"])
    }

    @Test
    fun `playback failure and invalid cdn fields are rejected`() = runBlocking {
        val p = parser()
        val failed = ContentChapter(
            id = p.generateUid("/video/12345/99/"),
            title = "第99集",
            number = 99f,
            volume = 0,
            url = "/video/12345/99/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = p.source,
        )
        val notFound = assertThrows<NotFoundException> { p.getPages(failed) }
        assertTrue(notFound.message.orEmpty().contains("视频不存在或不可播放"))

        val invalidCdn = ContentChapter(
            id = p.generateUid("/video/12345/4/"),
            title = "第4集",
            number = 4f,
            volume = 0,
            url = "/video/12345/4/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = p.source,
        )
        val cdnError = assertThrows<ParseException> { p.getPages(invalidCdn) }
        assertTrue(cdnError.message.orEmpty().contains("黄豆短剧"))
        assertTrue(cdnError.message.orEmpty().contains("cdn.authKey"))

        val url = "https://aihuangdou.com/api/videos/12345/episodes/2/playback"
        val validJson = JSONObject(
            """
            {
              "status": 1,
              "data": {
                "id": "12345",
                "n": 2,
                "manifest_method": "GET",
                "streams": {"main": "https://cdn.example.test/hls/test.m3u8"},
                "cdn": {"m3u8Enabled": true, "authKey": "x-cdn-auth", "authValue": "fake", "app": "162"}
              }
            }
            """.trimIndent(),
        )
        val goodChapter = ContentChapter(
            id = p.generateUid("/video/12345/2/"),
            title = "第2集",
            number = 2f,
            volume = 0,
            url = "/video/12345/2/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = p.source,
        )
        // 正常基线可解析，随后逐字段破坏验证上下文错误
        assertNotNull(p.parsePlaybackResponse(validJson, goodChapter, 12345, 2, url))
        val missingStatus = JSONObject(validJson.toString()).apply { remove("status") }
        val statusError = assertThrows<ParseException> {
            p.parsePlaybackResponse(missingStatus, goodChapter, 12345, 2, url)
        }
        assertTrue(statusError.message.orEmpty().contains("status"))
        val mismatchedEpisode = JSONObject(validJson.toString()).apply {
            getJSONObject("data").put("n", 3)
        }
        assertThrows<ParseException> {
            p.parsePlaybackResponse(mismatchedEpisode, goodChapter, 12345, 2, url)
        }
        val badMethod = JSONObject(validJson.toString()).apply {
            getJSONObject("data").put("manifest_method", "POST")
        }
        assertThrows<ParseException> {
            p.parsePlaybackResponse(badMethod, goodChapter, 12345, 2, url)
        }
        val badApp = JSONObject(validJson.toString()).apply {
            getJSONObject("data").getJSONObject("cdn").put("app", "abc")
        }
        assertThrows<ParseException> {
            p.parsePlaybackResponse(badApp, goodChapter, 12345, 2, url)
        }
        val badStream = JSONObject(validJson.toString()).apply {
            getJSONObject("data").getJSONObject("streams").put("main", "/relative.m3u8")
        }
        assertThrows<ParseException> {
            p.parsePlaybackResponse(badStream, goodChapter, 12345, 2, url)
        }
        val badAuthValue = JSONObject(validJson.toString()).apply {
            getJSONObject("data").getJSONObject("cdn").put("authValue", "fake\r\nX-Injected: yes")
        }
        assertThrows<ParseException> {
            p.parsePlaybackResponse(badAuthValue, goodChapter, 12345, 2, url)
        }
    }

    @Test
    fun `decrypts encrypted cover through response interceptor`() {
        val p = parser()
        val jpeg = byteArrayOf(
            0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(),
            0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00,
        )
        val encrypted = encryptPkcs7(jpeg)
        val request = Request.Builder()
            .url("https://pic.hfdqcn.cn/test/cover_a.jpg?auth_key=fake-token-a")
            .build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "binary/octet-stream")
            .body(encrypted.toResponseBody("binary/octet-stream".toMediaType()))
            .build()
        val chain = Proxy.newProxyInstance(
            Interceptor.Chain::class.java.classLoader,
            arrayOf(Interceptor.Chain::class.java),
        ) { _, method, args ->
            when (method.name) {
                "request" -> request
                "proceed" -> response
                else -> error("Unexpected chain call: ${method.name}")
            }
        } as Interceptor.Chain
        p.intercept(chain).use { decoded ->
            assertEquals("image", decoded.body?.contentType()?.type)
            assertEquals("jpeg", decoded.body?.contentType()?.subtype)
            assertTrue(requireNotNull(decoded.body).bytes().contentEquals(jpeg))
        }
    }

    @Test
    fun `normalizes covers and parses url shapes`() {
        val p = parser()
        assertEquals(
            "https://pic.hfdqcn.cn/test/cover_a.jpg",
            p.normalizeCover("https://pic.hfdqcn.cn/test/cover_a.jpg?auth_key=fake-token#frag"),
        )
        assertEquals(
            "https://pic.hfdqcn.cn/test/cover_b.jpg",
            p.normalizeCover("//pic.hfdqcn.cn/test/cover_b.jpg?auth_key=fake"),
        )
        assertNull(p.normalizeCover(""))
        assertNull(p.normalizeCover("   "))
        assertNull(p.normalizeCover("data:image/png;base64,AAAA"))
        assertNull(p.normalizeCover("/static/web/images/drama-loading.png?v=1"))
        assertNull(p.normalizeCover("https://aihuangdou.com/static/web/images/drama-loading.png"))
        assertNull(p.normalizeCover("/relative/cover.jpg"))
        assertEquals("/drama/12345", p.detailPath("https://aihuangdou.com/drama/12345/?from=list"))
        assertEquals("/drama/12345", p.detailPath("/drama/12345/"))
        assertEquals(12345, p.dramaIdOf("/drama/12345/"))
        assertNull(p.dramaIdOf("/video/12345/"))
        assertEquals("/video/12345/", p.chapterPath(12345, 1))
        assertEquals("/video/12345/2/", p.chapterPath(12345, 2))
        assertEquals("/api/videos/12345/episodes/2/playback", p.playPath(12345, 2))
        assertEquals(12345 to 1, p.episodeRefOf("/video/12345/"))
        assertEquals(12345 to 3, p.episodeRefOf("/video/12345/3/"))
        assertEquals(12345 to 2, p.episodeRefOf("https://aihuangdou.com/api/videos/12345/episodes/2/playback"))
        assertEquals(12345 to 2, p.episodeRefOf("https://aihuangdou.com/video/12345/2/?from=history"))
        assertNull(p.episodeRefOf("/drama/12345/"))
    }

    @Test
    fun `auth requires cookie and login failure returns false`() = runBlocking {
        val p = parser()
        assertFalse(p.isAuthorized())
        assertThrows<AuthRequiredException> { p.getUsername() }
        assertFalse(p.login("demo_user", "wrong-password"))
    }

    @Test
    fun `login success accepts status one with token`() = runBlocking {
        val url = "https://aihuangdou.com/api/account/loginByPassword"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "huangdou/login_success.json"),
            responseTypes = mapOf(url to "application/json; charset=utf-8"),
        )
        val p = HuangdouDrama(context)
        assertTrue(p.login("demo_user", "demo_pass"))
        // 离线上下文不保存 Cookie，因此无法在本地验证登录态
        assertFalse(p.isAuthorized())
    }

    private fun encryptPkcs7(plain: ByteArray): ByteArray {
        val blockSize = 16
        val padding = blockSize - (plain.size % blockSize)
        val padded = plain + ByteArray(padding) { padding.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec("f5d965df75336270".toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("97b60394abc2fbe1".toByteArray(Charsets.UTF_8)),
        )
        return cipher.doFinal(padded)
    }
}
