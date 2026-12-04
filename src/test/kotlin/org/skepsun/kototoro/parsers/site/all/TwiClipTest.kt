package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * TwiClip 的离线回归覆盖。
 *
 * 夹具是 2026-12-04 的 `/api/clips` 线上快照（条目裁剪到 6 份，字段保持原样）。
 * 线上连通性冒烟见 [TwiClipIntegrationTest]；本类不发真实网络请求，
 * 未登记的 URL 会直接抛 "Unexpected offline request"。
 */
class TwiClipTest {

	private companion object {
		const val LIST_HEAT_15 =
			"https://twiclip.app/api/clips?board=heat&q=&duration=15&likes=0&sort=rank&offset=0"
		const val DETAILS_PREFIX =
			"https://twiclip.app/api/clips?board=all&q=pektino-dw5i&offset=0"
		const val TWEET_REDIRECT =
			"https://twiclip.app/tweet/pektino-dw5ixkHhItYsBx4T"
		const val SEARCH_EMPTY =
			"https://twiclip.app/api/clips?board=heat&q=qzxvbnmkjhgfdsprt&duration=&likes=0&sort=rank&offset=0"
		const val SEARCH_IGNORED =
			"https://twiclip.app/api/clips?board=heat&q=zhizhang&duration=&likes=0&sort=rank&offset=0"
		const val VIDEO_PROXY =
			"https://twiclip.app/media/video/pektino-dw5ixkHhItYsBx4T"
	}

	private val context = OfflineContentLoaderContext(
		fixtures = mapOf(
			LIST_HEAT_15 to "twiclip/list_heat_15.json",
			DETAILS_PREFIX to "twiclip/details_prefix.json",
			SEARCH_EMPTY to "twiclip/search_empty.json",
			SEARCH_IGNORED to "twiclip/list_heat_15.json",
			VIDEO_PROXY to "twiclip/search_empty.json",
			TWEET_REDIRECT to "twiclip/search_empty.json",
		),
		responseTypes = mapOf(
			LIST_HEAT_15 to "application/json; charset=utf-8",
			DETAILS_PREFIX to "application/json; charset=utf-8",
			SEARCH_EMPTY to "application/json; charset=utf-8",
			SEARCH_IGNORED to "application/json; charset=utf-8",
			VIDEO_PROXY to "video/mp4",
			TWEET_REDIRECT to "text/html; charset=utf-8",
		),
	)

	private val parser = TwiClip(context)

	@Test
	fun `list maps heat board with duration filter`() = runBlocking {
		val filter = ContentListFilter(tags = setOf(ContentTag("5–15 分钟", "duration:15", parser.source)))
		val list = parser.getList(0, SortOrder.POPULARITY, filter)

		assertEquals(6, list.size)
		val first = list.first()
		assertEquals("/tweet/pektino-dw5ixkHhItYsBx4T", first.url)
		assertEquals("https://twiclip.app/tweet/pektino-dw5ixkHhItYsBx4T", first.publicUrl)
		assertEquals("https://twiclip.app/media/cover/pektino-dw5ixkHhItYsBx4T", first.coverUrl)
		assertTrue(first.title.contains("Pektino"), "标题应带来源站点: ${first.title}")
		assertTrue(first.title.contains("9:10"), "标题应带时长: ${first.title}")
		assertTrue(list.all { it.source == parser.source }, "条目来源应统一")
		assertEquals(
			LIST_HEAT_15,
			context.requests.last(),
			"榜单与时长标签应映射成 API 参数",
		)
	}

	@Test
	fun `sort order and board tag build expected api url`() {
		assertEquals(
			"https://twiclip.app/api/clips?board=7d&q=&duration=over60&likes=1000&sort=likes&offset=80",
			parser.buildListUrl(
				3,
				SortOrder.RATING,
				ContentListFilter(
					tags = setOf(
						ContentTag("7 天", "board:7d", parser.source),
						ContentTag("1 小时以上", "duration:over60", parser.source),
						ContentTag("1000+", "likes:1000", parser.source),
					),
				),
			),
		)
		// 没有榜单标签时按排序推断榜单，offset 也按 pageSize=40 换算
		assertEquals(
			"https://twiclip.app/api/clips?board=1d&q=&duration=&likes=0&sort=rank&offset=40",
			parser.buildListUrl(2, SortOrder.POPULARITY_TODAY, ContentListFilter.EMPTY),
		)
		assertEquals(
			"https://twiclip.app/api/clips?board=all&q=&duration=&likes=0&sort=recent&offset=0",
			parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
		)
	}

	@Test
	fun `garbage search returns empty list instead of recommendations`() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "qzxvbnmkjhgfdsprt"))
		assertTrue(list.isEmpty(), "查不到时必须返回空列表，不能把推荐内容当搜索结果: ${list.map { it.title }}")
	}

	@Test
	fun `search filters out items that do not match the query prefix`() = runBlocking {
		// 站点若忽略查询直接返回榜单（这里用真实榜单夹具模拟），解析器必须按编号前缀把结果丢掉
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "zhizhang"))
		assertTrue(list.isEmpty(), "查询未命中时必须过滤掉榜单内容: ${list.map { it.title }}")
	}

	@Test
	fun `details resolve author cover and single chapter`() = runBlocking {
		val filter = ContentListFilter(tags = setOf(ContentTag("5–15 分钟", "duration:15", parser.source)))
		val list = parser.getList(0, SortOrder.POPULARITY, filter)
		val item = list.first { it.url.endsWith("pektino-dw5ixkHhItYsBx4T") }

		val details = parser.getDetails(item)
		val chapters = details.chapters.orEmpty()

		assertEquals(1, chapters.size, "视频源每部作品只有一章")
		assertEquals(item.url, chapters.first().url)
		assertTrue(chapters.first().title?.contains("9:10") == true, "章节标题应为时长: ${chapters.first().title}")
		assertTrue(details.description.orEmpty().contains("点赞: 10"), "描述应包含点赞数: ${details.description}")
		assertTrue(details.description.orEmpty().contains("pektino.com"), "描述应包含来源页: ${details.description}")
	}

	@Test
	fun `pages fall back to proxy url when redirect cannot be resolved`() = runBlocking {
		val item = Content(
			id = 1L,
			title = "test",
			altTitles = emptySet(),
			url = "/tweet/pektino-dw5ixkHhItYsBx4T",
			publicUrl = "https://twiclip.app/tweet/pektino-dw5ixkHhItYsBx4T",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = parser.source,
		)
		val chapter = parser.getDetails(item).chapters!!.first()
		val pages = parser.getPages(chapter)

		assertEquals(1, pages.size)
		// 离线夹具不会跟随 302，request.url 仍是跳板地址，此时必须回退成跳板
		assertEquals("https://twiclip.app/media/video/pektino-dw5ixkHhItYsBx4T", pages.first().url)
		assertEquals("https://twiclip.app/media/cover/pektino-dw5ixkHhItYsBx4T", pages.first().preview)
	}
}
