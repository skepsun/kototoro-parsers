package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Lush Stories 在线验证（默认跳过）：LUSHSTORIES_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "LUSHSTORIES_INTEGRATION_TEST", matches = "1")
class LushStoriesIntegrationTest {

	private val parser = LushStories(ContentLoaderContextMock)

	private val storyPathRegex = Regex("^/stories/[a-z0-9-]+/[a-z0-9-]+$")
	private val excludedCategories = setOf(
		"audio",
		"erotic-poems",
		"love-poems",
		"create",
		"recommended",
		"editors-picks",
		"famous",
		"legendary",
		"competition-winners",
	)

	@Test
	fun listDetailsChapterContentAndPages() = runBlocking {
		val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
		assertTrue(list.isNotEmpty(), "Lush Stories 列表为空")
		assertTrue(list.size <= parser.pageSize, "列表超过 pageSize: ${list.size}")
		for (item in list) {
			assertTrue(storyPathRegex.matches(item.url), "非法内容路径: ${item.url}")
			val category = item.url.split('/')[2]
			assertFalse(category in excludedCategories, "列表包含排除分类: ${item.url}")
			assertTrue(item.title.isNotBlank())
			assertTrue(item.publicUrl.startsWith("https://${parser.domain}/"))
			assertFalse(item.url.startsWith("/stories/audio/"))
		}

		val details = parser.getDetails(list.first())
		assertTrue(details.title.isNotBlank())
		assertEquals(storyPathRegex.matches(details.url), true)
		assertFalse(details.url.contains("?category=audio"))
		val chapters = details.chapters.orEmpty()
		assertEquals(1, chapters.size, "单篇应只有一个章节")
		val chapter = chapters.single()
		assertTrue(chapter.title.orEmpty().isNotBlank())
		assertEquals(details.url, chapter.url)

		val content = parser.getChapterContent(chapter)
		assertNotNull(content)
		val html = content?.html.orEmpty()
		assertTrue(html.startsWith("<!DOCTYPE html>"), "正文不是完整 HTML 文档")
		assertTrue(html.contains("<body>"))
		assertTrue(html.contains("</body>"))
		assertTrue(html.contains("<p>"), "正文没有段落")
		assertFalse(html.contains("<script", ignoreCase = true))

		val pages = parser.getPages(chapter)
		assertEquals(1, pages.size)
		val page = pages.single()
		assertTrue(page.url.startsWith("data:text/html;charset=utf-8;base64,"))
		assertEquals(page.url, parser.getPageUrl(page))
		val decoded = String(
			Base64.getDecoder().decode(page.url.substringAfter(',')),
			StandardCharsets.UTF_8,
		)
		assertTrue(decoded.startsWith("<!DOCTYPE html>"))
		assertTrue(decoded.contains("<p>"), "解码后的正文为空")
		assertNotNull(page.id)
	}

	@Test
	fun serverSideSearchHitsAndGarbageQueries() = runBlocking {
		for (query in listOf("nurse", "Ben Wa Nurse")) {
			val hits = parser.getListPage(
				1,
				SortOrder.RELEVANCE,
				ContentListFilter(query = query),
			)
			assertTrue(hits.isNotEmpty(), "搜索 $query 应返回结果")
			assertTrue(hits.all { storyPathRegex.matches(it.url) }, "搜索结果包含非法路径")
		}
		for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
			val empty = parser.getListPage(
				1,
				SortOrder.RELEVANCE,
				ContentListFilter(query = garbage),
			)
			assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
		}
	}

	@Test
	fun filterOptionsRouteToListsAndDetailTags() = runBlocking {
		val options = parser.getFilterOptions()
		assertTrue(options.availableTags.isNotEmpty(), "筛选项为空")
		assertTrue(options.availableTags.size <= 120, "筛选项超过 120: ${options.availableTags.size}")
		val categories = options.availableTags.filter { it.key.startsWith("category:") }
		assertTrue(categories.isNotEmpty(), "分类为空")
		for (category in categories) {
			val slug = category.key.removePrefix("category:")
			assertFalse(slug in excludedCategories, "筛选项包含排除分类: ${category.key}")
		}
		assertTrue(categories.all { it.title.isNotBlank() })

		val category = categories.first()
		val categoryList = parser.getListPage(
			1,
			SortOrder.NEWEST,
			ContentListFilter(tags = setOf(category)),
		)
		assertTrue(categoryList.isNotEmpty(), "分类 ${category.key} 列表为空")
		assertTrue(
			categoryList.all { it.url.startsWith("/stories/${category.key.removePrefix("category:")}/") },
			"分类列表包含其他分类内容",
		)

		val details = parser.getDetails(categoryList.first())
		assertTrue(details.tags.isNotEmpty(), "详情标签为空")
		val detailTag = details.tags.firstOrNull { it.key.startsWith("tag:") } ?: details.tags.first()
		val tagList = parser.getListPage(
			1,
			SortOrder.NEWEST,
			ContentListFilter(tags = setOf(detailTag)),
		)
		assertTrue(tagList.isNotEmpty(), "详情标签 ${detailTag.key} 无法路由到列表")
		assertTrue(tagList.all { storyPathRegex.matches(it.url) })
	}

	@Test
	fun allDeclaredSortOrdersAreRequestable() = runBlocking {
		assertTrue(parser.availableSortOrders.isNotEmpty())
		for (order in parser.availableSortOrders) {
			val list = parser.getListPage(1, order, ContentListFilter.EMPTY)
			assertTrue(list.size <= parser.pageSize, "排序 $order 返回数量异常: ${list.size}")
			assertTrue(list.all { storyPathRegex.matches(it.url) }, "排序 $order 结果路径非法")
		}
	}
}
