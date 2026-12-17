package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * SOOP 直播解析器的离线回归测试。
 *
 * 夹具为最小化、脱敏后的接口响应，只包含解析器实际使用的字段；所有请求由
 * [OfflineContentLoaderContext] 精确匹配并回放，未登记的 URL 会立即失败。
 */
class SoopLiveTest {

	private companion object {
		const val JSON_TYPE = "application/json; charset=utf-8"
		const val MAIN_API = "https://live.sooplive.co.kr/api/main_broad_list_api.php"
		const val SCH_API = "https://sch.sooplive.co.kr/api.php"
		const val PLAYER_API = "https://live.sooplive.co.kr/afreeca/player_live_api.php"
		const val RMD = "https://livestream-manager.sooplive.com"
		const val ASSIGN_API = "$RMD/broad_stream_assign.html"

		fun mainUrl(orderType: String, page: Int = 1): String =
			"$MAIN_API?selectType=action&selectValue=all&orderType=$orderType&pageNo=$page&lang=ko_KR"

		const val MAIN_POPULAR = "$MAIN_API?selectType=action&selectValue=all&orderType=view_cnt&pageNo=1&lang=ko_KR"
		const val MAIN_ASC = "$MAIN_API?selectType=action&selectValue=all&orderType=view_cnt_asc&pageNo=1&lang=ko_KR"
		const val MAIN_NEWEST = "$MAIN_API?selectType=action&selectValue=all&orderType=broad_start&pageNo=1&lang=ko_KR"
		const val MAIN_OUT_OF_RANGE = "$MAIN_API?selectType=action&selectValue=all&orderType=view_cnt&pageNo=3&lang=ko_KR"

		const val CATEGORIES =
			"$SCH_API?m=categoryList&szKeyword=&szOrder=view_cnt&nPageNo=1&nListCnt=120&nOffset=0&szPlatform=pc"

		fun categoryUrl(categoryNo: String, order: String, page: Int = 1): String =
			"$SCH_API?m=categoryContentsList&szType=live&nPageNo=$page&nListCnt=60&szPlatform=pc&szOrder=$order&szCateNo=$categoryNo"

		fun searchUrl(keyword: String, orderQuery: String, page: Int = 1): String {
			val encoded = URLEncoder.encode(keyword, "UTF-8")
			return "$SCH_API?l=DF&m=liveSearch&c=UTF-8&w=webk&isMobile=0&onlyParent=1&szType=json&$orderQuery" +
				"&szKeyword=$encoded&nPageNo=$page&nListCnt=30&tab=live&location=total_search&isHashSearch=0&v=2.0"
		}

		const val ASSIGN_NORMAL =
			"$ASSIGN_API?return_type=gcp_cdn&broad_key=100001-common-master-hls"
	}

	private fun offline(vararg fixtures: Pair<String, String>): OfflineContentLoaderContext =
		OfflineContentLoaderContext(
			fixtures = fixtures.toMap(),
			responseTypes = fixtures.associate { it.first to JSON_TYPE },
		)

	private fun SoopLive.chapter(url: String): ContentChapter = ContentChapter(
		id = generateUid("$url/live"),
		title = "直播中",
		number = 1f,
		volume = 0,
		url = url,
		scanlator = null,
		uploadDate = 0L,
		branch = null,
		source = source,
	)

	private fun parseForm(encoded: String): Map<String, String> = encoded
		.split('&')
		.filter { it.isNotEmpty() }
		.associate { part ->
			val name = URLDecoder.decode(part.substringBefore('='), "UTF-8")
			val value = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
			name to value
		}

	private fun seedContent(parser: SoopLive, url: String = "fixture_user"): Content = Content(
		id = parser.generateUid(url),
		title = "Seed Title",
		altTitles = emptySet(),
		url = url,
		publicUrl = "https://www.sooplive.co.kr/fixture_user",
		rating = RATING_UNKNOWN,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = parser.source,
	)

	@Test
	fun `config exposes domain presets user agent and sorting capabilities`() {
		val parser = SoopLive(offline())

		assertEquals("www.sooplive.co.kr", parser.domain)
		assertEquals(listOf("www.sooplive.co.kr", "sooplive.co.kr"), parser.configKeyDomain.presetValues.toList())
		assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
		assertEquals(
			setOf(SortOrder.POPULARITY, SortOrder.POPULARITY_ASC, SortOrder.NEWEST, SortOrder.RELEVANCE),
			parser.availableSortOrders,
		)

		val headers = parser.getRequestHeaders()
		assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
		assertEquals("https://www.sooplive.co.kr/", headers["Referer"])
		assertEquals("https://www.sooplive.co.kr", headers["Origin"])

		val keys = mutableListOf<ConfigKey<*>>()
		parser.onCreateConfig(keys)
		assertTrue(keys.contains(parser.configKeyDomain))
		assertTrue(
			keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP },
			"自定义 UA key 必须注册",
		)

		val capabilities = parser.filterCapabilities
		assertTrue(capabilities.isSearchSupported)
		assertFalse(capabilities.isSearchWithFiltersSupported)
		assertFalse(capabilities.isMultipleTagsSupported)
		assertFalse(capabilities.isTagsExclusionSupported)
		assertFalse(capabilities.isYearSupported)
		assertFalse(capabilities.isYearRangeSupported)
		assertFalse(capabilities.isAuthorSearchSupported)
		assertFalse(capabilities.isOriginalLocaleSupported)
	}

	@Test
	fun `filter options load categories from the real category list endpoint`() = runBlocking {
		val context = offline(CATEGORIES to "sooplive/categories.json")
		val parser = SoopLive(context)

		val options = parser.getFilterOptions()

		assertEquals(4, options.availableTags.size)
		val talk = options.availableTags.first { it.key == "00130000" }
		assertEquals("토크/캠방", talk.title)
		assertEquals(parser.source, talk.source)
		val group: ContentTagGroup = options.tagGroups.single()
		assertEquals("直播分类", group.title)
		assertTrue(group.isExclusive)
		assertEquals(options.availableTags, group.tags)
		assertEquals(setOf(ContentType.VIDEO), options.availableContentTypes)
		assertEquals(setOf(ContentRating.SAFE), options.availableContentRating)
		assertEquals(listOf(CATEGORIES), context.requests)
	}

	@Test
	fun `main list parses fields and filters restricted rooms`() = runBlocking {
		val context = offline(MAIN_POPULAR to "sooplive/list_popular.json")
		val parser = SoopLive(context)

		val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)

		assertEquals(3, list.size, "密码、成人、订阅房必须被过滤: ${list.map { it.url }}")
		assertEquals(listOf("fixture_user", "fixture_partner", "fixture_music"), list.map { it.url })
		assertTrue(list.none { it.url.contains("fixture_locked") || it.url.contains("fixture_adult") || it.url.contains("fixture_subs") })

		val first = list.first()
		assertEquals(parser.generateUid("fixture_user"), first.id)
		assertEquals("夹具直播：聊天", first.title)
		assertEquals(setOf("Fixture Live: Chat"), first.altTitles)
		assertEquals("fixture_user", first.url)
		assertEquals("https://www.sooplive.co.kr/fixture_user", first.publicUrl)
		assertEquals("https://liveimg.sooplive.com/m/100001?890", first.coverUrl)
		assertEquals(first.coverUrl, first.largeCoverUrl)
		assertEquals(setOf("Fixture BJ 1"), first.authors)
		assertEquals(setOf(ContentTag("토크/캠방", "00130000", parser.source)), first.tags)
		assertEquals(ContentState.ONGOING, first.state)
		assertEquals(ContentRating.SAFE, first.contentRating)
		assertEquals(RATING_UNKNOWN, first.rating)
		assertEquals(parser.source, first.source)
		assertNull(first.chapters)
		assertEquals(listOf(MAIN_POPULAR), context.requests)
	}

	@Test
	fun `main list maps sort orders to supported api parameters`() = runBlocking {
		val context = offline(
			MAIN_POPULAR to "sooplive/list_popular.json",
			MAIN_ASC to "sooplive/list_popular.json",
			MAIN_NEWEST to "sooplive/list_popular.json",
		)
		val parser = SoopLive(context)

		parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		parser.getListPage(1, SortOrder.POPULARITY_ASC, ContentListFilter.EMPTY)
		parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
		parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)

		assertEquals(
			listOf(MAIN_POPULAR, MAIN_ASC, MAIN_NEWEST, MAIN_NEWEST),
			context.requests,
			"RELEVANCE 在主列表没有对应参数，回退到最近开始",
		)
	}

	@Test
	fun `main list rejects out of range page even when payload retains items`() = runBlocking {
		val context = offline(MAIN_OUT_OF_RANGE to "sooplive/list_out_of_range.json")
		val parser = SoopLive(context)

		val list = parser.getListPage(3, SortOrder.POPULARITY, ContentListFilter.EMPTY)

		assertTrue(list.isEmpty(), "pageNo 超过 total_cnt 推导出的总页数时必须返回空列表")
		assertEquals(listOf(MAIN_OUT_OF_RANGE), context.requests)
		assertTrue(parser.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
		assertEquals(1, context.requests.size, "非法页码不应发请求")
	}

	@Test
	fun `category tag loads category contents and normalizes category keys`() = runBlocking {
		val context = offline(
			CATEGORIES to "sooplive/categories.json",
			categoryUrl("00130000", "view_cnt_desc") to "sooplive/category_live.json",
			categoryUrl("00040019", "view_cnt_asc") to "sooplive/category_live.json",
			categoryUrl("00040019", "broad_start") to "sooplive/category_live.json",
		)
		val parser = SoopLive(context)
		val options = parser.getFilterOptions()
		val talk = options.availableTags.first { it.key == "00130000" }

		val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(talk)))

		assertEquals(2, list.size, "分类列表中的受限条目也要过滤")
		val first = list.first()
		assertEquals("cat_talk_one", first.url)
		assertEquals(parser.generateUid("cat_talk_one"), first.id)
		assertEquals("分类直播一", first.title)
		assertEquals(setOf("Category Live One"), first.altTitles)
		assertEquals("https://liveimg.sooplive.com/m/200001?890", first.coverUrl)
		assertEquals(setOf("Category BJ 1"), first.authors)
		assertEquals(setOf(ContentTag("게임", "00040019", parser.source)), first.tags)
		assertEquals(
			setOf(ContentTag("토크/캠방", "00130000", parser.source)),
			list[1].tags,
			"分类内容接口不返回分类名，应从已加载的分类缓存补齐",
		)
		assertEquals(listOf(CATEGORIES, categoryUrl("00130000", "view_cnt_desc")), context.requests)

		val requestsBefore = context.requests.size
		assertTrue(parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(talk, options.availableTags.last()))).isEmpty())
		assertTrue(parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tagsExclude = setOf(talk))).isEmpty())
		assertTrue(parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(ContentTag("bad", "not-a-number", parser.source)))).isEmpty())
		assertEquals(requestsBefore, context.requests.size, "不支持的标签组合不应发请求")

		val unprefixed = ContentTag("게임", "category:40019", parser.source)
		val byAsc = parser.getListPage(1, SortOrder.POPULARITY_ASC, ContentListFilter(tags = setOf(unprefixed)))
		assertEquals(2, byAsc.size)
		assertEquals(categoryUrl("00040019", "view_cnt_asc"), context.requests.last())

		val byNewest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(unprefixed)))
		assertEquals(2, byNewest.size)
		assertEquals(categoryUrl("00040019", "broad_start"), context.requests.last())

		val outOfRangeContext = offline(
			categoryUrl("00130000", "view_cnt_desc", page = 2) to "sooplive/category_live.json",
		)
		val outOfRangeParser = SoopLive(outOfRangeContext)
		assertTrue(
			outOfRangeParser.getListPage(
				2,
				SortOrder.POPULARITY,
				ContentListFilter(tags = setOf(talk)),
			).isEmpty(),
			"is_more=false 且无前置页上下文时，保留条目的非首页必须按越界拦截",
		)
		assertEquals(listOf(categoryUrl("00130000", "view_cnt_desc", page = 2)), outOfRangeContext.requests)

		val sequentialContext = OfflineContentLoaderContext(
			fixtures = mapOf(
				categoryUrl("00040019", "view_cnt_desc", page = 1) to "sooplive/category_live.json",
				categoryUrl("00040019", "view_cnt_desc", page = 2) to "sooplive/category_live.json",
			),
			responseTypes = mapOf(
				categoryUrl("00040019", "view_cnt_desc", page = 1) to JSON_TYPE,
				categoryUrl("00040019", "view_cnt_desc", page = 2) to JSON_TYPE,
			),
			transformBody = { request, body ->
				if (request.url.queryParameter("nPageNo") == "1") {
					body.replace("\"is_more\": false", "\"is_more\": true")
				} else {
					body
				}
			},
		)
		val sequentialParser = SoopLive(sequentialContext)
		val gameTag = options.availableTags.first { it.key == "00040019" }
		assertEquals(
			2,
			sequentialParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(gameTag))).size,
		)
		assertEquals(
			2,
			sequentialParser.getListPage(2, SortOrder.POPULARITY, ContentListFilter(tags = setOf(gameTag))).size,
			"前一页 is_more=true 时，最后一页即使 is_more=false 也应保留其条目",
		)
		assertTrue(
			sequentialParser.getListPage(3, SortOrder.POPULARITY, ContentListFilter(tags = setOf(gameTag))).isEmpty(),
		)
		assertEquals(2, sequentialContext.requests.size, "已确认无更多页后不应继续请求越界页")
	}

	@Test
	fun `search parses only REAL_BROAD and maps search sort orders`() = runBlocking {
		val context = offline(
			searchUrl("게임", "szOrder=score") to "sooplive/search_game.json",
			searchUrl("게임", "szOrder=view_cnt&szOrderType=desc") to "sooplive/search_game.json",
			searchUrl("게임", "szOrder=view_cnt&szOrderType=asc") to "sooplive/search_game.json",
			searchUrl("게임", "szOrder=broad_start") to "sooplive/search_game.json",
		)
		val parser = SoopLive(context)

		val list = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "게임"))

		assertEquals(2, list.size, "只解析 REAL_BROAD，SCRAP/EXTRA 推荐和密码房都应丢弃")
		assertEquals(listOf("search_game_one", "search_game_two"), list.map { it.url })
		assertTrue(list.none { it.title.contains("DECOY") })
		val first = list.first()
		assertEquals("搜索游戏直播", first.title)
		assertEquals(setOf("Search Game Live"), first.altTitles)
		assertEquals("https://liveimg.sooplive.com/m/300001?890", first.coverUrl)
		assertEquals("https://www.sooplive.co.kr/search_game_one", first.publicUrl)
		assertEquals(setOf("Search BJ 1"), first.authors)
		assertEquals(setOf(ContentTag("게임", "00040019", parser.source)), first.tags)
		assertEquals("https://liveimg.sooplive.com/m/300002?890", list[1].coverUrl, "应从 sn_url 兜底取封面")

		parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "게임"))
		parser.getListPage(1, SortOrder.POPULARITY_ASC, ContentListFilter(query = "게임"))
		parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "게임"))
		assertEquals(
			listOf(
				searchUrl("게임", "szOrder=score"),
				searchUrl("게임", "szOrder=view_cnt&szOrderType=desc"),
				searchUrl("게임", "szOrder=view_cnt&szOrderType=asc"),
				searchUrl("게임", "szOrder=broad_start"),
			),
			context.requests,
		)
	}

	@Test
	fun `garbage searches return empty despite inflated total and HAS_MORE_LIST`() = runBlocking {
		val junk1 = "zzqxjvkwp"
		val junk2 = "qwertyuiop987654"
		val context = offline(
			searchUrl(junk1, "szOrder=score") to "sooplive/search_empty.json",
			searchUrl(junk2, "szOrder=score") to "sooplive/search_empty.json",
		)
		val parser = SoopLive(context)

		assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk1)).isEmpty())
		assertTrue(parser.getList(0, SortOrder.RELEVANCE, ContentListFilter(query = junk2)).isEmpty())

		assertEquals(
			listOf(searchUrl(junk1, "szOrder=score"), searchUrl(junk2, "szOrder=score")),
			context.requests,
		)
	}

	@Test
	fun `search rejects out of range page with retained entries`() = runBlocking {
		val context = offline(
			searchUrl("game", "szOrder=score", page = 1) to "sooplive/search_out_of_range.json",
			searchUrl("game", "szOrder=score", page = 2) to "sooplive/search_out_of_range.json",
		)
		val parser = SoopLive(context)

		val page1 = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "game"))
		assertEquals(1, page1.size)
		val page2 = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter(query = "game"))
		assertTrue(page2.isEmpty(), "页面超过 TOTAL_CNT 推导的总页数时，即使保留条目也必须拦截")
		assertEquals(
			listOf(
				searchUrl("game", "szOrder=score", page = 1),
				searchUrl("game", "szOrder=score", page = 2),
			),
			context.requests,
		)
	}

	@Test
	fun `details refresh fields and create one live chapter`() = runBlocking {
		val context = offline(
			MAIN_POPULAR to "sooplive/list_popular.json",
			PLAYER_API to "sooplive/player_live.json",
		)
		val parser = SoopLive(context)
		val item = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()

		val details = parser.getDetails(item)

		assertEquals(item.id, details.id)
		assertEquals(item.url, details.url)
		assertEquals(item.publicUrl, details.publicUrl)
		assertEquals("夹具直播：聊天", details.title)
		assertEquals(setOf("Fixture Live: Chat"), details.altTitles)
		assertEquals(setOf("Fixture BJ 1"), details.authors)
		assertEquals(item.coverUrl, details.coverUrl)
		assertEquals(item.coverUrl, details.largeCoverUrl)
		assertEquals(setOf(ContentTag("토크/캠방", "00130000", parser.source)), details.tags)
		assertEquals(ContentState.ONGOING, details.state)
		val chapter = details.chapters.orEmpty().single()
		assertEquals("直播中", chapter.title)
		assertEquals(1f, chapter.number)
		assertEquals(0, chapter.volume)
		assertEquals("fixture_user", chapter.url)
		assertEquals(parser.generateUid("fixture_user/live"), chapter.id)
		assertNull(chapter.scanlator)
		assertEquals(parser.source, chapter.source)
		assertEquals(listOf(MAIN_POPULAR, PLAYER_API), context.requests)
	}

	@Test
	fun `details work from cold start content without cover or tags`() = runBlocking {
		val context = offline(PLAYER_API to "sooplive/player_live.json")
		val parser = SoopLive(context)
		val seed = seedContent(parser)

		val details = parser.getDetails(seed)

		assertEquals(seed.id, details.id)
		assertEquals("夹具直播：聊天", details.title)
		assertEquals("https://liveimg.sooplive.co.kr/m/100001", details.coverUrl)
		assertEquals("https://liveimg.sooplive.co.kr/m/100001", details.largeCoverUrl)
		assertEquals(setOf("Fixture BJ 1"), details.authors)
		assertEquals(setOf("00130000"), details.tags.map { it.key }.toSet())
		assertEquals(ContentState.ONGOING, details.state)
		assertEquals(1, details.chapters.orEmpty().size)
		assertEquals(listOf(PLAYER_API), context.requests)
	}

	@Test
	fun `details mark offline and restricted rooms without claiming live`() = runBlocking {
		val offlineContext = offline(PLAYER_API to "sooplive/player_offline.json")
		val offlineParser = SoopLive(offlineContext)
		val offlineDetails = offlineParser.getDetails(seedContent(offlineParser, "fixture_partner"))
		assertEquals(ContentState.FINISHED, offlineDetails.state)
		assertEquals("未开播", offlineDetails.chapters.orEmpty().single().title)

		val restrictedFixtures = listOf(
			"sooplive/player_password.json",
			"sooplive/player_adult.json",
			"sooplive/player_subscription.json",
		)
		for (fixture in restrictedFixtures) {
			val context = offline(PLAYER_API to fixture)
			val parser = SoopLive(context)
			val details = parser.getDetails(seedContent(parser))
			assertEquals(ContentState.PAUSED, details.state, "受限房不应标为直播中: $fixture")
			assertEquals("受限直播", details.chapters.orEmpty().single().title, "受限房不应标为直播中: $fixture")
			assertEquals(listOf(PLAYER_API), context.requests)
		}

		for (code in listOf("-6", "-8", "-14")) {
			val context = OfflineContentLoaderContext(
				fixtures = mapOf(PLAYER_API to "sooplive/player_live.json"),
				responseTypes = mapOf(PLAYER_API to JSON_TYPE),
				transformBody = { _, body -> body.replace("\"RESULT\": 1", "\"RESULT\": $code") },
			)
			val parser = SoopLive(context)
			val details = parser.getDetails(seedContent(parser))
			assertEquals(ContentState.PAUSED, details.state, "RESULT=$code 不应标为直播中")
			assertEquals("受限直播", details.chapters.orEmpty().single().title, "RESULT=$code 不应标为直播中")
		}
	}

	@Test
	fun `pages follow live aid assign chain and expose playback headers`() = runBlocking {
		val playerForms = mutableListOf<Map<String, String>>()
		val context = OfflineContentLoaderContext(
			fixtures = mapOf(
				PLAYER_API to "sooplive/player_live.json",
				ASSIGN_NORMAL to "sooplive/stream_assign.json",
			),
			responseTypes = mapOf(
				PLAYER_API to JSON_TYPE,
				ASSIGN_NORMAL to JSON_TYPE,
			),
			transformBody = { request, body ->
				if (request.url.toString() == PLAYER_API) {
					val buffer = Buffer()
					request.body?.writeTo(buffer)
					playerForms += parseForm(buffer.readUtf8())
				}
				body
			},
		)
		val parser = SoopLive(context)
		val chapter = parser.chapter("fixture_user")

		val pages = parser.getPages(chapter)

		val page = pages.single()
		assertEquals(
			"https://live.sooplive.co.kr/live/fixture_master.m3u8?token=fixture&aid=fixture.aid.123",
			page.url,
		)
		assertEquals(parser.generateUid("fixture_user"), page.id)
		assertNull(page.preview)
		assertEquals(parser.source, page.source)
		assertNotNull(page.headers)
		assertEquals("https://www.sooplive.co.kr/", page.headers?.get("Referer"))
		assertEquals("https://www.sooplive.co.kr", page.headers?.get("Origin"))
		assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
		assertEquals(page.url, parser.getPageUrl(page))
		assertEquals(listOf(PLAYER_API, PLAYER_API, ASSIGN_NORMAL), context.requests)

		assertEquals(2, playerForms.size, "播放链路应依次请求 live 与 aid 场次信息")
		val liveForm = playerForms[0]
		assertEquals("live", liveForm["type"])
		assertEquals("fixture_user", liveForm["bid"])
		assertNull(liveForm["quality"])
		assertEquals("", liveForm["pwd"])
		assertEquals("", liveForm["bno"], "查询当前场次时不应携带过期 broad_no")

		val aidForm = playerForms[1]
		assertEquals("aid", aidForm["type"])
		assertEquals("fixture_user", aidForm["bid"])
		assertEquals("master", aidForm["quality"])
		assertEquals("", aidForm["pwd"])
		assertEquals("100001", aidForm["bno"], "AID 请求应使用 live 响应返回的当前场次号")
	}

	@Test
	fun `password adult and subscription rooms raise ParseException without bypassing`() {
		val cases = listOf(
			"sooplive/player_password.json" to "密码",
			"sooplive/player_adult.json" to "年龄",
			"sooplive/player_subscription.json" to "订阅",
		)
		for ((fixture, expectedReason) in cases) {
			val context = offline(PLAYER_API to fixture)
			val parser = SoopLive(context)
			val error = assertThrows(ParseException::class.java) {
				runBlocking { parser.getPages(parser.chapter("fixture_user")) }
			}
			assertTrue(
				error.message.orEmpty().contains(expectedReason),
				"异常消息应说明受限原因: ${error.message}",
			)
			assertEquals(listOf(PLAYER_API), context.requests, "受限房不能继续请求流地址")
		}
	}

	@Test
	fun `negative result codes raise contextual parse errors`() {
		val cases = listOf(
			"-6" to "成人",
			"-8" to "密码",
			"-14" to "订阅",
		)
		for ((code, expectedReason) in cases) {
			val context = OfflineContentLoaderContext(
				fixtures = mapOf(PLAYER_API to "sooplive/player_live.json"),
				responseTypes = mapOf(PLAYER_API to JSON_TYPE),
				transformBody = { _, body -> body.replace("\"RESULT\": 1", "\"RESULT\": $code") },
			)
			val parser = SoopLive(context)
			val error = assertThrows(ParseException::class.java) {
				runBlocking { parser.getPages(parser.chapter("fixture_user")) }
			}
			assertTrue(
				error.message.orEmpty().contains(expectedReason),
				"RESULT=$code 应映射为受限异常: ${error.message}",
			)
		}
	}

	@Test
	fun `offline room yields detail chapter but refuses playback`() = runBlocking {
		val context = offline(
			MAIN_POPULAR to "sooplive/list_popular.json",
			PLAYER_API to "sooplive/player_offline.json",
		)
		val parser = SoopLive(context)
		val item = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
			.first { it.url == "fixture_partner" }

		val details = parser.getDetails(item)
		val chapter = details.chapters.orEmpty().single()
		assertEquals(ContentState.FINISHED, details.state)
		assertEquals("未开播", chapter.title)
		assertEquals("fixture_partner", chapter.url)

		val error = assertThrows(ParseException::class.java) {
			runBlocking { parser.getPages(chapter) }
		}
		assertTrue(error.message.orEmpty().contains("未开播"), "错误信息应说明未开播: ${error.message}")
	}

	@Test
	fun `malformed chapter url and failed stream assignment provide contextual errors`() {
		val badChapterContext = offline()
		val badChapterParser = SoopLive(badChapterContext)
		val invalidError = assertThrows(ParseException::class.java) {
			runBlocking {
				badChapterParser.getPages(
					badChapterParser.chapter("https://www.sooplive.co.kr/"),
				)
			}
		}
		assertTrue(invalidError.message.orEmpty().contains("SOOP"))
		assertTrue(badChapterContext.requests.isEmpty())

		val context = offline(
			PLAYER_API to "sooplive/player_live.json",
			ASSIGN_NORMAL to "sooplive/stream_assign_error.json",
		)
		val parser = SoopLive(context)
		val assignError = assertThrows(ParseException::class.java) {
			runBlocking { parser.getPages(parser.chapter("fixture_user")) }
		}
		assertTrue(assignError.message.orEmpty().contains("SOOP"))
		assertTrue(assignError.message.orEmpty().contains("result=0"))
		assertEquals(listOf(PLAYER_API, PLAYER_API, ASSIGN_NORMAL), context.requests)
	}
}
