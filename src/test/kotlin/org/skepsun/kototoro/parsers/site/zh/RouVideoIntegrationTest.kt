package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "ROUVIDEO_INTEGRATION_TEST", matches = "1")
class RouVideoIntegrationTest {

    private val parser = RouVideo(ContentLoaderContextMock)

    @Test
    fun `browses filters sorts search and paging while junk queries stay empty`() = runBlocking {
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.isNotEmpty(), "筛选项为空")
        assertTrue(options.availableTags.size <= 120, "筛选项过多: ${options.availableTags.size}")

        val home = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(home.size >= 20, "首页列表条数异常: ${home.size}")
        assertTrue(home.all { it.url.matches(Regex("""^/v/[a-z0-9]{10,40}$""")) }, "存在非视频条目")
        assertTrue(home.all { !it.coverUrl.isNullOrBlank() }, "存在缺少封面的条目")

        // 排序切换后首位应发生变化（最新 vs 最多观看）
        val popular = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(popular.isNotEmpty() && popular.first().id != home.first().id, "热度排序与默认排序首位相同")
        val liked = parser.getList(0, SortOrder.RATING, ContentListFilter.EMPTY)
        assertTrue(liked.isNotEmpty(), "最多喜欢排序为空")

        val tag = options.availableTags.first()
        val tagged = parser.getList(0, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagged.isNotEmpty(), "标签列表为空: ${tag.title}")

        val page2 = parser.getList(26, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(page2.isNotEmpty(), "第二页为空")
        assertTrue(
            page2.map { it.id }.toSet().intersect(home.map { it.id }.toSet()).size <= 3,
            "翻页内容几乎重复",
        )
        assertTrue(
            parser.getListPage(99999, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty(),
            "越界分页应为空",
        )
        val unknownTag = ContentTag("x", "zzqxjvkwp", parser.source)
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknownTag)))
            }
        }
        assertTrue(
            parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknownTag))).isEmpty(),
            "未知标签第二页应为空",
        )

        val target = home.first { it.title.length >= 4 }
        val details = parser.getDetails(target)
        val keyword = target.title.take(4)
        val searched = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = keyword))
        assertTrue(searched.any { it.id == target.id }, "搜索「$keyword」未命中 ${target.title}")

        val detailTag = details.tags.firstOrNull()
        if (detailTag != null) {
            val combined = parser.getList(
                0,
                SortOrder.POPULARITY,
                ContentListFilter(query = keyword, tags = setOf(detailTag)),
            )
            assertTrue(
                combined.any { it.id == target.id },
                "搜索「$keyword」+ 标签「${detailTag.title}」未命中 ${target.title}",
            )
        }

        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = junk))
            assertTrue(empty.isEmpty(), "垃圾查询 '$junk' 返回了 ${empty.size} 条推荐内容")
        }
    }

    @Test
    fun `plays single chapter through the unwrapped playlist and segment`() = runBlocking {
        val home = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val details = parser.getDetails(home.first { it.title.isNotBlank() })
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "单视频应只有一个章节")
        val chapter = chapters.single()
        assertEquals(1f, chapter.number)
        assertTrue(chapter.url.matches(Regex("""^/v/[a-z0-9]{10,40}$""")), "章节地址异常: ${chapter.url}")
        assertTrue(details.title.isNotBlank(), "标题为空")
        assertTrue(!details.coverUrl.isNullOrBlank(), "封面为空")

        val page = parser.getPages(chapter).single()
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertTrue(page.url.contains("/api/hls/"), "播放地址异常: ${page.url}")

        val playlist = request(page.url, page.headers.orEmpty()).use { response ->
            assertEquals(200, response.code, "播放列表请求失败")
            response.body.string()
        }
        assertTrue(playlist.startsWith("#EXTM3U"), "播放列表未被还原: ${playlist.take(40)}")
        val segmentUrl = playlist.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        assertTrue(segmentUrl != null && segmentUrl.startsWith("http"), "播放列表没有分片")

        request(requireNotNull(segmentUrl), page.headers.orEmpty()).use { response ->
            assertEquals(200, response.code, "分片请求失败")
            val bytes = response.body.bytes()
            assertTrue(bytes.size > 188 * 10, "分片体积异常: ${bytes.size}")
            assertEquals(0x47.toByte(), bytes[0], "分片不是 MPEG-TS")
        }

        val cover = requireNotNull(details.coverUrl)
        request(cover, emptyMap()).use { response ->
            assertEquals(200, response.code, "封面请求失败")
            assertEquals("image", response.body.contentType()?.type, "封面类型异常")
            assertTrue(response.body.bytes().size > 1024, "封面体积异常")
        }
    }

    private suspend fun request(url: String, headers: Map<String, String>) = ContentLoaderContextMock.httpClient
        .newCall(
            Request.Builder()
                .url(url)
                .tag(ContentSource::class.java, parser.source)
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build(),
        )
        .await()
}
