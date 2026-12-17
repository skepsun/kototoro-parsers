package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "ROUVIDEO_DRAMA_INTEGRATION_TEST", matches = "1")
class RouVideoDramaIntegrationTest {

    private val parser = RouVideoDrama(ContentLoaderContextMock)

    @Test
    fun `browses filters sorts search and paging while junk queries stay empty`() = runBlocking {
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.isNotEmpty(), "筛选项为空")
        assertTrue(options.availableTags.size <= 120, "筛选项过多: ${options.availableTags.size}")

        val home = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(home.size >= 20, "首页列表条数异常: ${home.size}")
        assertTrue(home.all { it.url.matches(Regex("""^/s/[a-z0-9]{10,40}$""")) }, "存在非剧集条目")
        assertTrue(home.all { !it.coverUrl.isNullOrBlank() }, "存在缺少封面的条目")

        // 排序切换后首位应发生变化（最新 vs 最多观看）
        val hot = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(hot.isNotEmpty() && hot.first().id != home.first().id, "热度排序与默认排序首位相同")
        val liked = parser.getList(0, SortOrder.RATING, ContentListFilter.EMPTY)
        assertTrue(liked.isNotEmpty(), "最多喜欢排序为空")

        val tag = options.availableTags.first { it.key != "AI短劇" }
        val tagged = parser.getList(0, SortOrder.UPDATED, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagged.isNotEmpty(), "标签列表为空: ${tag.title}")

        val finished = parser.getList(0, SortOrder.UPDATED, ContentListFilter(states = setOf(ContentState.FINISHED)))
        assertTrue(finished.isNotEmpty() && finished.all { it.state == ContentState.FINISHED }, "完结筛选异常")

        // 详情页里的标签（不在分类栏里）同样可点选路由
        val detailTag = parser.getDetails(home.first()).tags.firstOrNull()
        if (detailTag != null) {
            val routed = parser.getList(0, SortOrder.UPDATED, ContentListFilter(tags = setOf(detailTag)))
            assertTrue(routed.isNotEmpty(), "详情标签 ${detailTag.title} 点选无结果")
        }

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
        assertTrue(
            parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(unknownTag))).isEmpty(),
            "未知标签不应回退成首页内容",
        )

        // 真实标题里取一段关键词，应能命中自身
        val target = home.first()
        val keyword = target.title.take(4)
        val searched = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = keyword))
        assertTrue(searched.any { it.id == target.id }, "搜索「$keyword」未命中 ${target.title}")

        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getList(0, SortOrder.UPDATED, ContentListFilter(query = junk))
            assertTrue(empty.isEmpty(), "垃圾查询 '$junk' 返回了 ${empty.size} 条推荐内容")
        }
    }

    @Test
    fun `plays first and last episodes through the unwrapped playlist and segment`() = runBlocking {
        val home = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val details = parser.getDetails(home.first { it.title.isNotBlank() })
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "分集为空")
        assertEquals(chapters.indices.map { (it + 1).toFloat() }, chapters.map { it.number }, "分集编号不连续")
        assertTrue(!details.description.isNullOrBlank(), "简介为空")
        assertTrue(!details.coverUrl.isNullOrBlank(), "封面为空")

        for (chapter in listOf(chapters.first(), chapters.last()).distinct()) {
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
