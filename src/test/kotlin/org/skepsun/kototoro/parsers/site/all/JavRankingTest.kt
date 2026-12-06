package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents

/**
 * JavRanking 的离线回归覆盖。
 *
 * 夹具按线上结构裁剪：`filter-index.json` 只留 4 个分类与 7 条视频（其中两条番号重复），
 * `chunk_v0.json` 只留 2 条详情（含磁力、eD2k 与已下架的 related），`pick.html` 保留
 * `lucky-data` 的池结构与一条索引外视频。夹具不含真实网络地址。
 */
class JavRankingTest {

	private companion object {
		const val INDEX = "https://javranking.cc/zh-hans/filter-index.json"
		const val CHUNK_V0 = "https://javranking.cc/data/chunks/v-0.json"
		const val PICK = "https://javranking.cc/zh-hans/pick/"
	}

	private fun newContext() = OfflineContentLoaderContext(
		fixtures = mapOf(
			INDEX to "javranking/filter_index.json",
			CHUNK_V0 to "javranking/chunk_v0.json",
			PICK to "javranking/pick.html",
		),
		responseTypes = mapOf(
			INDEX to "application/json; charset=utf-8",
			CHUNK_V0 to "application/json; charset=utf-8",
			PICK to "text/html; charset=utf-8",
		),
	)

	private val context = newContext()

	private val parser = JavRanking(context)

	private fun tag(key: String) = ContentTag(key, key, parser.source)

	private suspend fun detailsOf(url: String): Content = parser.getDetails(
		parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).first { it.url == url },
	)

	@Test
	fun `config exposes mirror domains desktop user agent and locale`() {
		val domains = parser.configKeyDomain.presetValues.toList()
		assertTrue(domains.contains("javranking.cc"), "默认域名: $domains")
		assertTrue(domains.contains("www.javranking.cc"), "镜像域名: $domains")
		assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
		assertTrue(
			parser.availableSortOrders.containsAll(
				setOf(SortOrder.POPULARITY, SortOrder.NEWEST, SortOrder.NEWEST_ASC),
			),
		)
		assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
		assertTrue(parser.filterCapabilities.isSearchSupported)
		assertTrue(parser.filterCapabilities.isYearSupported)
	}

	@Test
	fun `filter options split categories by dimension and offer pick directions`() = runBlocking {
		val options = parser.getFilterOptions()
		val titles = options.tagGroups.map { it.title }
		assertTrue(titles.containsAll(listOf("制式", "中文字幕", "行为", "身材", "角色", "题材", "随机推荐方向")), "分组: $titles")
		val pick = options.tagGroups.first { it.title == "随机推荐方向" }
		val pickKeys = pick.tags.map { it.key }
		assertTrue(pickKeys.contains("pick:all"))
		assertTrue(pickKeys.contains("pick:cat:big-breasts"))
		assertTrue(pickKeys.contains("pick:year:2020"))
		assertTrue(pick.isExclusive)
		val actions = options.tagGroups.first { it.title == "行为" }
		assertEquals(setOf("cat:0"), actions.tags.map { it.key }.toSet())
	}

	@Test
	fun `default order sorts by score and pages by twenty`() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		assertEquals(7, list.size)
		assertEquals(
			listOf(
				"/videos/103/", "/videos/100/", "/videos/101/", "/videos/102/",
				"/videos/105/", "/videos/104/", "/videos/106/",
			),
			list.map { it.url },
			"默认按战力积分降序",
		)
		assertEquals("ABC-001", list.first().altTitles.first(), "最高分那条（950）应排第一")
		assertEquals("https://javranking.cc/zh-hans/videos/103/", list.first().publicUrl)
		assertEquals(INDEX, context.requests.first())
	}

	@Test
	fun `newest and oldest follow release date`() = runBlocking {
		val newest = parser.getList(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
		assertEquals("/videos/105/", newest.first().url, "2026 新片应排第一")
		assertEquals("/videos/106/", newest.last().url, "无日期条目排在最后")
		val oldest = parser.getList(0, SortOrder.NEWEST_ASC, ContentListFilter.EMPTY)
		assertEquals("/videos/104/", oldest.first().url, "2008 老片应排第一")
		assertEquals("/videos/106/", oldest.last().url, "无日期条目仍排在最后")
	}

	@Test
	fun `scope tags filter censored uncensored fc2 and ltx`() = runBlocking {
		val uncensored = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("scope:1"))))
		assertEquals(listOf("/videos/101/"), uncensored.map { it.url })
		val fc2 = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("scope:2"))))
		assertEquals(listOf("/videos/102/"), fc2.map { it.url })
		val ltx = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("ltx:1"))))
		assertEquals(setOf("/videos/102/", "/videos/103/"), ltx.map { it.url }.toSet())
		val sub = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("sub:1"))))
		assertEquals(setOf("/videos/100/", "/videos/103/"), sub.map { it.url }.toSet())
	}

	@Test
	fun `category tags combine as intersection and support exclusion`() = runBlocking {
		val both = parser.getList(
			0,
			SortOrder.POPULARITY,
			ContentListFilter(tags = setOf(tag("cat:1"), tag("cat:0"))),
		)
		assertEquals(setOf("/videos/100/", "/videos/103/"), both.map { it.url }.toSet())
		val excludeBigBreasts = parser.getList(
			0,
			SortOrder.POPULARITY,
			ContentListFilter(tagsExclude = setOf(tag("cat:1"))),
		)
		assertFalse(excludeBigBreasts.any { it.url in setOf("/videos/100/", "/videos/101/", "/videos/103/") })
	}

	@Test
	fun `year filter accepts single year and range`() = runBlocking {
		val year2020 = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(year = 2020))
		assertEquals(setOf("/videos/100/", "/videos/103/"), year2020.map { it.url }.toSet())
		val range = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(yearFrom = 2019, yearTo = 2020))
		assertEquals(setOf("/videos/100/", "/videos/101/", "/videos/103/"), range.map { it.url }.toSet())
	}

	@Test
	fun `search normalizes case punctuation and deduplicates codes`() = runBlocking {
		val byCode = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "abc 001"))
		assertEquals("/videos/103/", byCode.single().url, "同番号只留最高分那条")
		val byTitle = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "巨乳"))
		assertEquals(2, byTitle.size, "同番号的两条只留一条: ${byTitle.map { it.url }}")
		assertEquals("ABC-001", byTitle.first().altTitles.first())
	}

	@Test
	fun `unknown query returns empty list instead of site-wide fallback`() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "qzxvbnmkjhgfdsprt"))
		assertTrue(list.isEmpty(), "垃圾查询必须返回空列表: ${list.map { it.title }}")
	}

	@Test
	fun `pick category and year pools are shuffled but stable across pages`() = runBlocking {
		val pool = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("pick:cat:big-breasts"))))
		assertEquals(setOf("/videos/100/", "/videos/1234/"), pool.map { it.url }.toSet(), "池内索引外条目也应可展示")
		assertEquals(PICK, context.requests.last())

		val pageOne = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("pick:all"))))
		val pageTwo = parser.getList(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag("pick:all"))))
		assertEquals(7, pageOne.size)
		assertEquals(pageOne.map { it.url }.toSet() + pageTwo.map { it.url }.toSet(), pageOne.map { it.url }.toSet())
	}

	@Test
	fun `query overrides pick tag so search never falls back to random picks`() = runBlocking {
		val mixed = parser.getList(
			0,
			SortOrder.POPULARITY,
			ContentListFilter(
				query = "qzxvbnmkjhgfdsprt",
				tags = setOf(tag("pick:cat:big-breasts")),
			),
		)
		assertTrue(mixed.isEmpty(), "带关键字时必须走搜索，不能回退成随机推荐: ${mixed.map { it.url }}")
		val hit = parser.getList(
			0,
			SortOrder.POPULARITY,
			ContentListFilter(query = "ABC-001", tags = setOf(tag("pick:all"))),
		)
		assertEquals(listOf("/videos/103/"), hit.map { it.url })
	}

	@Test
	fun `details expose preview chapter magnets and ed2k text`() = runBlocking {
		val details = detailsOf("/videos/100/")

		assertEquals("巨乳教师的中出课程", details.title)
		assertTrue(details.altTitles.contains("巨乳教師の中出し授業"))
		assertEquals("https://static.javranking.cc/video/cover/100.webp", details.coverUrl)
		assertEquals(setOf("大桥未久"), details.authors)
		assertTrue(details.tags.any { it.key == "name:中出" })
		assertTrue(details.tags.any { it.key == "maker:サンプル片商" })

		val chapters = details.chapters.orEmpty()
		assertEquals(3, chapters.size, "预览 + 两条磁力（eD2k 不进章节）: ${chapters.map { it.title }}")
		assertEquals("https://static.javranking.cc/video/preview/100.mp4", chapters.first().url)
		assertTrue(chapters[1].title.orEmpty().startsWith("abc-001-C.mp4"), "标题含文件名: ${chapters[1].title}")
		assertTrue(chapters[1].title.orEmpty().contains("4.00 GB"), "标题含体积: ${chapters[1].title}")
		assertTrue(chapters[1].title.orEmpty().contains("中字"))
		assertTrue(chapters[1].url.orEmpty().startsWith("magnet:?xt=urn:btih:aaaa"))
		assertTrue(chapters.none { it.url.orEmpty().startsWith("ed2k:") }, "eD2k 不进章节")

		val description = details.description.orEmpty()
		assertTrue(description.contains("番号"), "简介应含番号行")
		assertTrue(description.contains("サンプル片商"))
		assertTrue(description.contains("ed2k://|file|www.98T.la@ABC-001.mp4"), "eD2k 链接应写进简介")
	}

	@Test
	fun `magnet pass through untransformed and preview resolved verbatim`() = runBlocking {
		val details = detailsOf("/videos/100/")
		val chapters = details.chapters.orEmpty()
		val magnetPage = parser.getPages(chapters[1]).single()
		assertEquals(chapters[1].url, parser.getPageUrl(magnetPage), "magnet 不能被拼上站点域名")
		val previewPage = parser.getPages(chapters.first()).single()
		assertEquals(previewPage.url, parser.getPageUrl(previewPage))
	}

	@Test
	fun `related content maps known ids and drops missing ones`() = runBlocking {
		val details = detailsOf("/videos/100/")
		val related = parser.getRelatedContent(details)
		assertEquals(listOf("/videos/101/"), related.map { it.url })
	}

	@Test
	fun `details without chunk data fail with context`() = runBlocking {
		val broken = Content(
			id = 0,
			title = "missing",
			altTitles = emptySet(),
			url = "/videos/200/",
			publicUrl = "https://javranking.cc/zh-hans/videos/200/",
			rating = -1f,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = parser.source,
		)
		val error = runCatching { parser.getDetails(broken) }.exceptionOrNull()
		assertTrue(error is IllegalStateException, "应抛出带上下文的错误: $error")
		assertTrue(error!!.message!!.contains("200"))
	}

	@Test
	fun `index parser keeps columns aligned and tolerates short rows`() {
		val index = parseJavRankingIndex(
			"""
			{"categories":[{"id":7,"name":"测试","dimension":"theme"}],
			 "cols":["id","code","title","score","scope","cover","date","sub","ltx","cats","actors"],
			 "videos":[[11,"AAA-111","标题 \"quoted\"",42,1,1,"2021-02-03",1,1,[7],[]],
			           [12,"BBB-222",null,0,0,"https://x/y.jpg","bad",0,0,[],[]]]}
			""".trimIndent(),
		)
		assertEquals(2, index.size)
		assertEquals(11, index.idAt(0))
		assertEquals("标题 \"quoted\"", index.titleAt(0))
		assertEquals(20210203, index.dateAt(0))
		assertEquals(2021, index.yearAt(0))
		assertTrue(index.hasCategory(0, 7))
		assertTrue(index.hasSub(0))
		assertEquals("https://static.javranking.cc/video/cover/11.webp", index.coverUrlAt(0))
		assertEquals("", index.titleAt(1), "null 标题退化为空串")
		assertEquals(0, index.dateAt(1), "非法日期记为 0")
		assertEquals("https://x/y.jpg", index.coverUrlAt(1))
		assertNull(index.coverAt(0))
	}

	@Test
	fun `shuffle is deterministic for the same seed and differs across seeds`() {
		val values = IntArray(60) { it }
		val first = JavRanking.shuffleDeterministic(values, 2026L)
		val same = JavRanking.shuffleDeterministic(values, 2026L)
		val other = JavRanking.shuffleDeterministic(values, 2027L)
		assertTrue(first.contentEquals(same))
		assertFalse(first.contentEquals(other))
		assertEquals(values.toSet(), first.toSet(), "洗牌不能丢条目")
	}

	@Test
	fun `search normalization strips whitespace dashes and case`() {
		assertEquals("abc001", JavRanking.normalizeSearch("ABC-001"))
		assertEquals("abc001", JavRanking.normalizeSearch(" ＡＢＣ 001 "))
		assertEquals("巨乳", JavRanking.normalizeSearch("巨 乳"))
	}

	@Test
	fun `locale setting switches index and pick urls`() = runBlocking {
		val englishContext = newContext()
		val english = JavRanking(englishContext)
		@Suppress("UNCHECKED_CAST")
		(english.config as SourceConfigMock).set(english.localeKey, "en")
		runCatching { english.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
		assertTrue(
			englishContext.requests.first().contains("/en/"),
			"英文配置应请求 /en/ 索引: ${englishContext.requests}",
		)
	}

	@Test
	fun `formatSize prints gigabytes and megabytes`() {
		assertEquals("4.00 GB", JavRanking.formatSize(4294967296L))
		assertEquals("512 MB", JavRanking.formatSize(536870912L))
		assertEquals("未知大小", JavRanking.formatSize(0L))
	}
}
