package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents

/**
 * Thumbzilla 在线验证（默认跳过）：`THUMBZILLA_INTEGRATION_TEST=1`，站点需要通过环境代理访问。
 * 异常信息中不输出带签名的播放地址。
 */
@EnabledIfEnvironmentVariable(named = "THUMBZILLA_INTEGRATION_TEST", matches = "1")
class ThumbzillaIntegrationTest {

    private val parser = Thumbzilla(ContentLoaderContextMock)

    private suspend fun pause() = delay(800)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AssertionError("[THUMBZILLA] $label 失败: ${e.javaClass.simpleName}: ${e.message?.substringBefore('?')}")
    }

    @Test
    fun `browse sort filters search and junk queries`() = runBlocking {
        val popular = attempt("热门列表") { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(popular.isNotEmpty(), "热门列表为空")
        assertTrue(popular.first().title.isNotBlank(), "标题为空")
        assertTrue(popular.first().coverUrl?.startsWith("https://") == true, "封面不是 https")
        pause()
        val page2 = attempt("第 2 页") { parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(page2.isNotEmpty() && page2.first().id != popular.first().id, "第 2 页为空或与首页重复")
        pause()
        assertTrue(
            attempt("越界页") {
                parser.getListPage(99999, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }.isEmpty(),
            "越界页应为空",
        )
        pause()
        for (order in listOf(SortOrder.RATING, SortOrder.NEWEST, SortOrder.RELEVANCE)) {
            assertTrue(
                attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }.isNotEmpty(),
                "排序 $order 无结果",
            )
            pause()
        }
        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 1..120, "分类数量异常: ${options.availableTags.size}")
        assertTrue(options.availableTags.all { it.key.startsWith("cat:") && it.title.isNotBlank() }, "分类键或标题异常")
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        pause()
        val category = options.availableTags.first()
        val byCategory = attempt("分类筛选 $category") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(byCategory.isNotEmpty(), "分类筛选无结果")
        pause()
        val tag = ContentTag("panties", "tag:panties", parser.source)
        val byTag = attempt("标签筛选 panties") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(tag)))
        }
        assertTrue(byTag.isNotEmpty(), "标签筛选无结果")
        pause()
        val hits = attempt("真实搜索 panties") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "panties"))
        }
        assertTrue(hits.isNotEmpty(), "真实搜索无结果")
        pause()
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $junk") {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk))
            }
            assertEquals(0, result.size, "垃圾词 $junk 应返回 0 条")
            pause()
        }
        assertTrue(
            attempt("越界搜索页") {
                parser.getListPage(99999, SortOrder.RELEVANCE, ContentListFilter(query = "panties"))
            }.isEmpty(),
            "越界搜索页应为空",
        )
        println(
            "[THUMBZILLA] popular=${popular.size} sort_requests=4 categories=${options.availableTags.size} " +
                "search=${hits.size}",
        )
    }

    @Test
    fun `details pages and media headers require Referer`() = runBlocking {
        val item = attempt("取样本") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()
        }
        pause()
        val details = attempt("详情") { parser.getDetails(item) }
        assertTrue(details.title.isNotBlank(), "详情标题为空")
        assertTrue(details.coverUrl?.startsWith("https://") == true, "详情封面不是 https")
        assertTrue(details.tags.isNotEmpty(), "详情标签为空")
        val chapter = requireNotNull(details.chapters).single()
        assertEquals(1f, chapter.number)
        pause()
        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertTrue(pages.isNotEmpty(), "播放页为空")
        val page = pages.first()
        val headers = requireNotNull(page.headers)
        val videoId = item.url.substringAfter("/watch/").substringBefore("/")
        assertEquals("https://www.thumbzilla.com/watch/$videoId/", headers["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertNotNull(page.preview)

        fun fetchWithHeaders(url: String, extraHeaders: Map<String, String>): Pair<Int, String?> {
            val builder = Request.Builder().get().url(url)
            extraHeaders.forEach { (key, value) -> builder.header(key, value) }
            return ContentLoaderContextMock.httpClient.newCall(builder.build()).execute().use { response ->
                response.code to response.header("Content-Type")
            }
        }

        fun fetchBody(url: String, extraHeaders: Map<String, String>): Pair<Int, String> {
            val builder = Request.Builder().get().url(url)
            extraHeaders.forEach { (key, value) -> builder.header(key, value) }
            return ContentLoaderContextMock.httpClient.newCall(builder.build()).execute().use { response ->
                response.code to response.body.string()
            }
        }

        if (page.url.contains(".m3u8", ignoreCase = true)) {
            val (code, body) = attempt("HLS master（带 Referer）") {
                fetchBody(page.url, headers + ("Range" to "bytes=0-2047"))
            }
            assertEquals(200, code, "带 Referer 的 HLS master 应为 200")
            assertTrue(body.startsWith("#EXTM3U"), "HLS master 缺少 #EXTM3U")
            println("[THUMBZILLA] pages=${pages.size} kind=hls withReferer=$code")
        } else {
            val (code, contentType) = attempt("MP4 直链（带 Referer）") {
                fetchWithHeaders(page.url, headers + ("Range" to "bytes=0-2047"))
            }
            assertEquals(206, code, "带 Referer 的 MP4 直链应返回 206")
            assertTrue(contentType.orEmpty().startsWith("video/mp4"), "MP4 直链 Content-Type 异常: $contentType")
            val noRefHeaders = mapOf(
                "User-Agent" to headers["User-Agent"].orEmpty(),
                "Range" to "bytes=0-2047",
            )
            val (noRefCode, noRefType) = attempt("MP4 直链（无 Referer）") {
                fetchWithHeaders(page.url, noRefHeaders)
            }
            assertTrue(
                noRefCode != 206 && !noRefType.orEmpty().startsWith("video/mp4"),
                "无 Referer 的 MP4 直链不应可播放: code=$noRefCode type=$noRefType",
            )
            println(
                "[THUMBZILLA] pages=${pages.size} kind=mp4 withReferer=$code type=$contentType " +
                    "noReferer=$noRefCode type=$noRefType",
            )
        }
        pause()
        val coverUrl = requireNotNull(details.coverUrl)
        val (coverCode, coverType) = attempt("封面") {
            fetchWithHeaders(
                coverUrl,
                mapOf(
                    "User-Agent" to UserAgents.CHROME_DESKTOP,
                    "Referer" to "https://www.thumbzilla.com/",
                    "Range" to "bytes=0-2047",
                ),
            )
        }
        assertTrue(coverCode in 200..299, "封面请求失败: $coverCode")
        assertTrue(coverType.orEmpty().startsWith("image/"), "封面 Content-Type 异常: $coverType")
        println("[THUMBZILLA] cover=$coverCode type=$coverType")
    }
}
