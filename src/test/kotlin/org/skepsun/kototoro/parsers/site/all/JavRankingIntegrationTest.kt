package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * JavRanking 线上冒烟（默认关闭）。
 *
 * ```
 * JAVRANKING_INTEGRATION_TEST=1 ./gradlew test --tests "*JavRankingIntegrationTest"
 * ```
 * 会下载约 15 MB 的 `filter-index.json`，请给测试 JVM 留足内存。只验证索引可解析、
 * 排序/筛选/搜索可用、详情能拿到磁力与预览，不锁定易变的榜单条数与标题。
 */
@EnabledIfEnvironmentVariable(named = "JAVRANKING_INTEGRATION_TEST", matches = "1")
class JavRankingIntegrationTest {

	private val context = ContentLoaderContextMock
	private val parser = JavRanking(context)

	@Test
	fun listAndFilters() = runBlocking {
		val popular = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		println("popular: ${popular.size}, first=${popular.firstOrNull()?.title}")
		assertEquals(JavRanking.PAGE_SIZE, popular.size)
		assertTrue(popular.all { it.url.startsWith("/videos/") })
		assertTrue(popular.zipWithNext().all { (a, b) -> a != b })

		val ltx = parser.getList(
			0,
			SortOrder.NEWEST,
			ContentListFilter(tags = setOf(ContentTag("LTX", "ltx:1", parser.source))),
		)
		println("ltx: ${ltx.size}")
		assertTrue(ltx.isNotEmpty(), "站点有 5000+ 条 LTX，应按标签筛出结果")

		val year = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(year = 2020))
		println("year 2020: ${year.size}")
		assertTrue(year.isNotEmpty(), "按年份筛选应有结果")
	}

	@Test
	fun garbageSearchReturnsNothing() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "qzxvbnmkjhgfdsprt"))
		assertTrue(list.isEmpty(), "垃圾查询必须返回空列表: ${list.map { it.title }}")
	}

	@Test
	fun codeSearchFindsExactCode() = runBlocking {
		val found = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "SSNI-497"))
		println("SSNI-497: ${found.map { it.title }}")
		assertTrue(found.isNotEmpty(), "站内存在的番号应能搜到")
		assertEquals("SSNI-497", found.first().altTitles.first())
	}

	@Test
	fun pickPoolReturnsItems() = runBlocking {
		val pool = parser.getList(
			0,
			SortOrder.POPULARITY,
			ContentListFilter(tags = setOf(ContentTag("巨乳", "pick:cat:big-breasts", parser.source))),
		)
		println("pick big-breasts: ${pool.size}")
		assertTrue(pool.isNotEmpty(), "随机池应有条目")
	}

	@Test
	fun detailsHaveMagnetOrPreview() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "SSNI-497"))
		val details = parser.getDetails(list.first())
		println("details: ${details.title}, chapters=${details.chapters?.size}")
		val chapters = details.chapters.orEmpty()
		assertTrue(chapters.isNotEmpty(), "至少应有预览或磁力章节")
		assertTrue(chapters.any { it.url.orEmpty().startsWith("magnet:") }, "应包含磁力章节")
		chapters.forEach { chapter ->
			val page = parser.getPages(chapter).single()
			assertEquals(chapter.url, parser.getPageUrl(page), "章节地址必须原样返回: ${chapter.url}")
		}
	}
}
