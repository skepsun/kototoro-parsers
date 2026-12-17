package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * XVideos 在线验证（默认跳过）：`XVIDEOS_INTEGRATION_TEST=1`，网络经 `ContentLoaderContextMock` 的环境代理。
 * 签名 URL 含过期时间与令牌，失败信息里不输出完整播放地址。
 */
@EnabledIfEnvironmentVariable(named = "XVIDEOS_INTEGRATION_TEST", matches = "1")
class XVideosIntegrationTest {

    private val parser = XVideos(ContentLoaderContextMock)

    private suspend fun pause() = delay(600)

    private fun mediaRequest(url: String, headers: Map<String, String>, range: Boolean): Request =
        Request.Builder().get().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (range) header("Range", "bytes=0-2047")
        }.build()

    @Test
    fun `browse sorts tags and filter options return items`() = runBlocking {
        val newest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(newest.isNotEmpty(), "newest list empty")
        assertTrue(newest.all { it.title.isNotBlank() && it.url.startsWith("/video.") })
        assertTrue(newest.first().coverUrl!!.startsWith("https://"))
        pause()
        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(page2.isNotEmpty(), "newest page 2 empty")
        assertTrue(page2.none { p -> newest.any { it.id == p.id } }, "page 2 repeats page 1")
        pause()
        val best = parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        assertTrue(best.isNotEmpty(), "best list empty")
        pause()
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.size in 1..120, "tag count ${options.availableTags.size}")
        // 个别热门标签会被站点重定向到频道主页（解析器返回空列表），挑一个稳定的列表标签验证。
        val tag = options.availableTags.firstOrNull { it.key == "hentai" } ?: ContentTag("hentai", "hentai", parser.source)
        val tagged = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagged.isNotEmpty(), "tag ${tag.key} list empty")
        pause()
        val far = parser.getListPage(99999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(far.isEmpty(), "out-of-range page should be empty")
    }

    @Test
    fun `real search hits and junk queries return nothing`() = runBlocking {
        val hits = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "hentai"))
        assertTrue(hits.size >= 10, "real search too few: ${hits.size}")
        pause()
        val page2 = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter(query = "hentai"))
        assertTrue(page2.isNotEmpty(), "search page 2 empty")
        pause()
        val far = parser.getListPage(99999, SortOrder.RELEVANCE, ContentListFilter(query = "hentai"))
        assertTrue(far.isEmpty(), "search out-of-range should be empty")
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            pause()
            val result = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk))
            assertEquals(0, result.size, "junk query $junk returned ${result.size} items")
        }
    }

    @Test
    fun `details and playable sources are reachable`() = runBlocking {
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "hentai")).first()
        pause()
        val details = parser.getDetails(item)
        assertTrue(details.title.isNotBlank())
        assertTrue(details.tags.isNotEmpty(), "detail tags empty")
        val chapter = details.chapters!!.single()
        // 详情标签点击会用 key 过滤列表：必须可路由
        val tag = details.tags.first()
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(ContentTag(tag.title, tag.key, parser.source)))).isNotEmpty())
        pause()
        val pages = parser.getPages(chapter)
        assertTrue(pages.isNotEmpty(), "no playable pages")
        var checkedHls = false
        var checkedMp4 = false
        for (page in pages) {
            val isHls = page.url.substringBefore('?').endsWith(".m3u8")
            val request = mediaRequest(page.url, page.headers.orEmpty(), range = !isHls)
            ContentLoaderContextMock.httpClient.newCall(request).execute().use { resp ->
                if (isHls) {
                    assertEquals(200, resp.code, "HLS HTTP ${resp.code}")
                    assertTrue(resp.body.string().trimStart().startsWith("#EXTM3U"), "HLS body is not a playlist")
                    checkedHls = true
                } else {
                    assertEquals(206, resp.code, "MP4 HTTP ${resp.code}")
                    assertTrue(resp.header("Content-Type").orEmpty().startsWith("video/mp4"), "MP4 type")
                    checkedMp4 = true
                }
            }
        }
        assertTrue(checkedHls || checkedMp4)
    }
}
