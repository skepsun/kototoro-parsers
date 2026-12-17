package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "HUANGDOU_INTEGRATION_TEST", matches = "1")
class HuangdouDramaIntegrationTest {

    private val parser = HuangdouDrama(ContentLoaderContextMock)

    @Test
    fun `browses default channel and plays the first episode`() = runBlocking {
        val list = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "默认频道列表为空")
        assertTrue(list.all { it.url.startsWith("/drama/") }, "列表条目地址异常")
        assertTrue(
            list.mapNotNull { it.coverUrl }.all { it.startsWith("https://") && !it.contains("auth_key") },
            "封面地址未归一化",
        )

        val details = parser.getDetails(list.first())
        val chapters = requireNotNull(details.chapters).takeIf { it.isNotEmpty() } ?: error("章节列表为空")
        assertTrue(chapters.all { it.url.startsWith("/video/") }, "章节地址异常")
        assertTrue(chapters.all { parser.episodeRefOf(it.url) != null }, "章节地址无法解析出集号")

        val pages = parser.getPages(chapters.first())
        assertEquals(1, pages.size)
        val page = pages.single()
        val headers = requireNotNull(page.headers)
        assertTrue(page.url.contains(".m3u8"), "播放地址不是 m3u8: ${page.url}")
        assertTrue(headers["Referer"] == "https://${parser.domain}/", "播放页缺少 Referer")
        assertNotNull(headers["User-Agent"])

        val (playlistUrl, playlist) = fetchMediaPlaylist(page.url, headers)
        assertTrue(playlist.contains("#EXTM3U"), "播放列表非法")
        val segmentLine = playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: error("播放列表没有分片")
        val segmentUrl = playlistUrl.toHttpUrl().resolve(segmentLine)?.toString()
            ?: error("无法解析分片地址: $segmentLine")
        val segmentSize = fetchBytes(segmentUrl, headers)
        assertTrue(segmentSize > 1_024, "分片体积异常: $segmentSize")
    }

    @Test
    fun `supports all sort orders and channels`() = runBlocking {
        parser.availableSortOrders.forEach { order ->
            val list = parser.getList(0, order, ContentListFilter.EMPTY)
            assertTrue(list.isNotEmpty(), "排序 $order 返回空列表")
        }
        val options = parser.getFilterOptions()
        val channelGroup = options.tagGroups.first { it.title == "频道" }
        assertEquals(4, channelGroup.tags.size)
        channelGroup.tags.forEach { channel ->
            val list = parser.getList(0, SortOrder.UPDATED, ContentListFilter(tags = setOf(channel)))
            assertTrue(list.isNotEmpty(), "频道 ${channel.title} 返回空列表")
            assertTrue(list.all { it.url.startsWith("/drama/") }, "频道 ${channel.title} 条目地址异常")
        }
    }

    @Test
    fun `filters search garbage and supports tags`() = runBlocking {
        val options = parser.getFilterOptions()
        assertTrue(options.tagGroups.size > 1, "标签页没有分组")
        assertTrue(options.availableTags.size > 4, "标签页没有解析到标签")

        listOf("zzqxjvkwp", "qwertyuiop987654").forEach { garbage ->
            val result = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = garbage))
            assertTrue(result.isEmpty(), "垃圾查询 $garbage 不应返回推荐卡: ${result.map { it.title }}")
        }
        val searched = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = "剑道学姐"))
        assertTrue(searched.isNotEmpty(), "真实关键词搜索为空")
        assertTrue(
            searched.any { it.title.contains("剑道学姐") },
            "搜索结果未命中真实标题: ${searched.map { it.title }}",
        )

        val tag = options.availableTags.firstOrNull { it.key == "dushi" } ?: error("标签页缺少 dushi")
        val tagged = parser.getList(0, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagged.isNotEmpty(), "标签 ${tag.title} 列表为空")
    }

    @Test
    fun `decrypts live cover bytes`() = runBlocking {
        val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        val cover = requireNotNull(list.firstOrNull { it.coverUrl != null }?.coverUrl)
        assertFalse(cover.contains("auth_key"))
        val requestHeaders = parser.getRequestHeaders()
        val request = Request.Builder()
            .url(cover)
            .apply {
                requestHeaders.names().forEach { name ->
                    header(name, requestHeaders[name].orEmpty())
                }
            }
            .build()
        ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
            assertEquals(200, response.code)
            val decoded = HuangguoImageDecoder.decodeResponse(response)
            assertTrue(
                decoded.body?.contentType()?.type == "image",
                "封面未被解密: ${decoded.body?.contentType()}",
            )
            assertTrue(requireNotNull(decoded.body).bytes().size > 4_096, "封面体积异常")
        }
    }

    private suspend fun fetchMediaPlaylist(url: String, headers: Map<String, String>): Pair<String, String> {
        val text = fetchText(url, headers)
        if (!text.contains("#EXT-X-STREAM-INF")) return url to text
        val variantLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: error("主播放列表没有清晰度地址")
        val variantUrl = url.toHttpUrl().resolve(variantLine)?.toString()
            ?: error("无法解析清晰度地址: $variantLine")
        return variantUrl to fetchText(variantUrl, headers)
    }

    private suspend fun fetchText(url: String, headers: Map<String, String>): String {
        val request = Request.Builder()
            .url(url)
            .apply {
                headers.forEach { (name, value) -> header(name, value) }
            }
            .build()
        ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
            assertEquals(200, response.code, "请求失败: $url")
            return response.body.string()
        }
    }

    private suspend fun fetchBytes(url: String, headers: Map<String, String>): Long {
        val request = Request.Builder()
            .url(url)
            .apply {
                headers.forEach { (name, value) -> header(name, value) }
            }
            .build()
        ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
            assertEquals(200, response.code, "分片请求失败: $url")
            return response.body.bytes().size.toLong()
        }
    }
}
