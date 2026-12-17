package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "DRAMA91_INTEGRATION_TEST", matches = "1")
class Drama91IntegrationTest {

    private val parser = Drama91(ContentLoaderContextMock)

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36"

    @Test
    fun `lists all sorts categories and tags`() = runBlocking {
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.size in 5..120, "筛选项规模异常: ${options.availableTags.size}")

        val popular = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(popular.size >= 10, "排行榜条目异常: ${popular.size}")
        assertTrue(popular.all { it.url.startsWith("/duanju/") })
        val second = parser.getList(popular.size, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(second.isNotEmpty() && second.map { it.id }.intersect(popular.map { it.id }.toSet()).isEmpty())

        val updated = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(updated.isNotEmpty(), "最新列表为空")

        options.tagGroups.flatMap { it.tags }.filter { it.key.startsWith("cat:") || it.key == "tag:doushi" }
            .forEach { tag ->
                val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
                assertTrue(list.isNotEmpty(), "${tag.key} 列表为空")
            }
    }

    @Test
    fun `search rejects junk keywords and finds real titles`() = runBlocking {
        listOf("zzqxjvkwp", "qwertyuiop987654").forEach { junk ->
            val result = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = junk))
            assertEquals(0, result.size, "垃圾词 $junk 不应有结果")
        }
        val hits = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "夫人"))
        assertTrue(hits.isNotEmpty(), "真实关键词无结果")
    }

    @Test
    fun `details episodes and playback are reachable`() = runBlocking {
        val first = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(first)
        val chapters = requireNotNull(details.chapters).takeIf { it.isNotEmpty() } ?: error("章节为空")
        assertTrue(details.tags.any { it.key.startsWith("tag:") }, "详情缺少可路由标签")

        val page = parser.getPages(chapters.first()).single()
        assertTrue(page.url.contains(".m3u8"), "播放地址不是 m3u8: ${page.url}")
        val playlist = get(page.url, page.headers.orEmpty()) { it.body.string() }
        assertTrue(playlist.contains("#EXTM3U"), "播放列表非法")
        val segment = playlist.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }.trim()
        val size = get(segment, page.headers.orEmpty()) { it.body.bytes().size }
        assertTrue(size > 1_024, "分片体积异常: $size")
    }

    @Test
    fun `decrypts live cover bytes`() = runBlocking {
        val cover = requireNotNull(parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).first().coverUrl)
        val request = Request.Builder().url(cover).header("User-Agent", ua).header("Referer", "https://${parser.domain}/")
            .build()
        ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
            assertEquals(200, response.code)
            val decoded = HuangguoImageDecoder.decodeResponse(response)
            assertEquals("image", decoded.body.contentType()?.type, "封面未被解密")
            assertTrue(decoded.body.bytes().size > 4_096)
        }
    }

    private suspend fun <T> get(url: String, headers: Map<String, String>, read: (okhttp3.Response) -> T): T {
        val builder = Request.Builder().url(url).header("User-Agent", ua)
        headers.forEach { (k, v) -> builder.header(k, v) }
        ContentLoaderContextMock.httpClient.newCall(builder.build()).await().use { response ->
            assertEquals(200, response.code, "请求失败: $url")
            return read(response)
        }
    }
}
