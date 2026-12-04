package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * TwiClip - X (Twitter) 成人视频聚合榜
 *
 * 网站: https://twiclip.app/?view=heat&sort=rank&duration=15
 * 最后验证: 2026-12-04
 *
 * 站点特性:
 * - 纯前端 SPA，首页只是外壳，列表全部来自 `GET /api/clips`（JSON），没有可解析的 HTML 列表。
 * - 榜单 `board`：heat(热榜) / 1d / 7d / 30d / realtime(入库顺序) / all(全库)。
 * - 排序 `sort`：rank(榜单名次) / likes(点赞) / views(播放) / duration(时长) / recent(最新)。
 * - 时长 `duration`：5(0–5 分) / 15(5–15 分) / 30(15–30 分) / 60(30–60 分) / over60(1 小时以上)。
 * - 点赞下限 `likes`：0 / 1000 / 10000。
 * - 每页固定 40 条，用 `offset`(条数) 翻页；`total` 为全站过滤后的总数。
 * - 搜索 `q` 只按条目编号前缀匹配（`languages.js` 文案为 “Search item ID”），不是标题/标签搜索；
 *   无结果时站点返回 `total: 0`，不会用随机推荐兜底，但解析时仍按前缀再过滤一次以防站点改动。
 * - 封面 `https://twiclip.app/media/cover/<id>` 会 302 到 pbs.twimg.com；视频
 *   `https://twiclip.app/media/video/<id>` 会 302 到 video.twimg.com 的 mp4。
 * - 出处 `https://twiclip.app/tweet/<id>` 会 302 到 x.com/<user>/status/<tweetId>。
 * - 站点没有账号体系（收藏与点赞存在浏览器 localStorage，点赞仅用随机 visitor UUID），
 *   因此不实现 ContentParserAuthProvider。
 *
 * 条目的标题/标签/作者只有第三方来源页（pektino / twihub / twixive）才有，列表 API 只给
 * 编号、名次、点赞、播放与时长，所以列表标题由来源域名 + 时长组成，详情页再补上 X 的作者。
 */
@ContentSourceParser("TWICLIP", "TwiClip", "en", type = ContentType.HENTAI_VIDEO)
internal class TwiClip(context: ContentLoaderContext) : PagedContentParser(
	context = context,
	source = ContentParserSource.TWICLIP,
	pageSize = PAGE_SIZE,
) {

	override val configKeyDomain = ConfigKey.Domain(
		"twiclip.app",
	)

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Accept", "application/json, text/plain, */*")
		.add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
		.build()

	/**
	 * `/media/video/<id>` 会 302 到 video.twimg.com，而 OkHttp 会把首个请求的 Referer 带到跳转后的请求上，
	 * twimg 收到 Referer 就回 403。跳转后的请求我们拦不到，所以只能在起点 /media 路径上就不带 Referer
	 * （无 Referer 的 Range 请求返回 206）。API 与 /tweet/ 不依赖 Referer，保持默认即可。
	 */
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val url = request.url
		val needsNoReferer = url.host.endsWith("twimg.com") || url.encodedPath.startsWith("/media/")
		if (needsNoReferer && request.header("Referer") != null) {
			return chain.proceed(request.newBuilder().removeHeader("Referer").build())
		}
		return chain.proceed(request)
	}

	override val defaultSortOrder: SortOrder
		get() = SortOrder.POPULARITY

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.RATING,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = false,
			isYearSupported = false,
			isYearRangeSupported = false,
			isAuthorSearchSupported = false,
			isOriginalLocaleSupported = false,
		)

	override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
		availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
		tagGroups = listOf(
			ContentTagGroup(
				title = "榜单",
				tags = listOf(
					"heat" to "热榜",
					"1d" to "24 小时",
					"7d" to "7 天",
					"30d" to "30 天",
					"realtime" to "最新入库",
					"all" to "全库",
				).mapTo(LinkedHashSet()) { (key, title) -> ContentTag(title, "$BOARD_PREFIX$key", source) },
				isExclusive = true,
			),
			ContentTagGroup(
				title = "时长",
				tags = listOf(
					"" to "不限",
					"5" to "0–5 分钟",
					"15" to "5–15 分钟",
					"30" to "15–30 分钟",
					"60" to "30–60 分钟",
					"over60" to "1 小时以上",
				).mapTo(LinkedHashSet()) { (key, title) -> ContentTag(title, "$DURATION_PREFIX$key", source) },
				isExclusive = true,
			),
			ContentTagGroup(
				title = "点赞",
				tags = listOf(
					"0" to "不限",
					"1000" to "1000+",
					"10000" to "10000+",
				).mapTo(LinkedHashSet()) { (key, title) -> ContentTag(title, "$LIKES_PREFIX$key", source) },
				isExclusive = true,
			),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
		val url = buildListUrl(page, order, filter)
		val json = webClient.httpGet(url, getRequestHeaders()).parseJson()
		val items = json.optJSONArray("items") ?: return emptyList()
		val query = filter.query?.trim().orEmpty()
		val contents = ArrayList<Content>(items.length())
		for (index in 0 until items.length()) {
			val item = items.optJSONObject(index) ?: continue
			val clipId = item.optString("id").takeIf { it.isNotEmpty() } ?: continue
			// 站点的 q 是编号前缀匹配；万一将来退化成随机推荐，这里保证垃圾查询返回空列表
			if (query.isNotEmpty() && !clipId.startsWith(query, ignoreCase = true)) {
				continue
			}
			contents += item.toContent(clipId)
		}
		return contents
	}

	override suspend fun getDetails(manga: Content): Content {
		val clipId = manga.url.substringAfterLast('/')
		val item = findItem(clipId)
		val tweetUrl = resolveTweetUrl(clipId)
		val handle = tweetUrl
			?.substringAfter("x.com/", "")
			?.substringBefore("/status/")
			?.takeIf { it.isNotBlank() }
		val duration = formatDuration(item?.optDouble("duration_seconds", 0.0) ?: 0.0)
		val title = when {
			!handle.isNullOrBlank() -> "@$handle · $duration"
			else -> manga.title
		}
		val description = buildString {
			appendLine("时长: ").append(duration)
			item?.optInt("likes", -1)?.takeIf { it >= 0 }?.let { appendLine().append("点赞: ").append(it) }
			item?.optInt("views", -1)?.takeIf { it >= 0 }?.let { appendLine().append("播放: ").append(it) }
			item?.optInt("rank", 0)?.takeIf { it > 0 }?.let { appendLine().append("榜单名次: #").append(it) }
			tweetUrl?.let { appendLine().append("原推文: ").append(it) }
			item?.optString("page")?.takeIf { it.isNotEmpty() }?.let {
				appendLine().append("来源页: ").append(it)
			}
		}.trim().takeIf { it.isNotEmpty() }
		val cover = "https://$domain/media/cover/$clipId"
		return manga.copy(
			title = title,
			altTitles = emptySet(),
			description = description,
			coverUrl = manga.coverUrl ?: cover,
			largeCoverUrl = cover,
			contentRating = ContentRating.ADULT,
			authors = handle?.takeIf { it.isNotBlank() }?.let(::setOf) ?: manga.authors,
			tags = manga.tags,
			chapters = listOf(
				ContentChapter(
					id = generateUid("$clipId|video"),
					title = duration,
					number = 1f,
					volume = 0,
					url = manga.url,
					scanlator = null,
					uploadDate = 0L,
					branch = null,
					source = source,
				),
			),
		)
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		val clipId = chapter.url.substringAfterLast('/')
		val proxyUrl = "https://$domain/media/video/$clipId"
		// /media/video/<id> 只是一个 302 跳板；播放器对直链更稳，所以这里解析出 twimg 的 mp4。
		// 解析失败（限流、跳板抽风）时退回跳板地址，它本身也能播。
		val directUrl = runCatching {
			webClient.httpGet(proxyUrl, getRequestHeaders().newBuilder()
				.add("Range", "bytes=0-0")
				.build(),
			).use { it.request.url.toString() }
		}.getOrNull()?.takeIf { it.startsWith("http") && it != proxyUrl } ?: proxyUrl
		return listOf(
			ContentPage(
				id = generateUid(directUrl),
				url = directUrl,
				preview = "https://$domain/media/cover/$clipId",
				source = source,
			),
		)
	}

	/**
	 * 列表/搜索 URL。`page` 从 1 开始，站点用条数 `offset` 翻页。
	 */
	internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
		val board = filter.tags.firstOrNull { it.key.startsWith(BOARD_PREFIX) }
			?.key?.substringAfter(BOARD_PREFIX)
			?.takeIf { it in BOARDS }
			?: boardForOrder(order)
		val duration = filter.tags.firstOrNull { it.key.startsWith(DURATION_PREFIX) }
			?.key?.substringAfter(DURATION_PREFIX)
			?.takeIf { it in DURATIONS }
			.orEmpty()
		val likes = filter.tags.firstOrNull { it.key.startsWith(LIKES_PREFIX) }
			?.key?.substringAfter(LIKES_PREFIX)
			?.takeIf { it in LIKES }
			?: "0"
		val query = filter.query?.trim().orEmpty()
		val offset = (page - 1).coerceAtLeast(0) * PAGE_SIZE
		return buildString {
			append("https://").append(domain).append("/api/clips?")
			append("board=").append(board)
			append("&q=").append(query.urlEncoded())
			append("&duration=").append(duration)
			append("&likes=").append(likes)
			append("&sort=").append(sortForOrder(order))
			append("&offset=").append(offset)
		}
	}

	private suspend fun findItem(clipId: String): JSONObject? {
		// 站点不接受完整编号查询（pektino-<id> 这类会返回 0），但前缀唯一，取前 12 个字符。
		val prefix = clipId.take(ID_QUERY_LENGTH)
		val json = runCatching {
			webClient.httpGet(
				"https://$domain/api/clips?board=all&q=${prefix.urlEncoded()}&offset=0",
				getRequestHeaders(),
			).parseJson()
		}.getOrNull() ?: return null
		val items = json.optJSONArray("items") ?: return null
		for (index in 0 until items.length()) {
			val item = items.optJSONObject(index) ?: continue
			if (item.optString("id") == clipId) {
				return item
			}
		}
		return null
	}

	private suspend fun resolveTweetUrl(clipId: String): String? = runCatching {
		webClient.httpGet("https://$domain/tweet/$clipId", getRequestHeaders())
			.use { it.request.url.toString() }
	}.getOrNull()?.takeIf { it.contains("x.com/") }

	private fun JSONObject.toContent(clipId: String): Content {
		val durationSeconds = optDouble("duration_seconds", 0.0)
		val sourceHost = optString("page").substringAfter("://", "").substringBefore('/')
		val sourceName = sourceHost.removePrefix("www.")
			.substringBefore('.')
			.replaceFirstChar { it.uppercase() }
			.takeIf { it.isNotEmpty() } ?: "TwiClip"
		return Content(
			id = generateUid("twi:$clipId"),
			title = "$sourceName · ${formatDuration(durationSeconds)}",
			altTitles = emptySet(),
			url = "/tweet/$clipId",
			publicUrl = "https://$domain/tweet/$clipId",
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = "https://$domain/media/cover/$clipId",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = source,
		)
	}

	private fun sortForOrder(order: SortOrder): String = when (order) {
		SortOrder.RATING -> "likes"
		SortOrder.UPDATED, SortOrder.NEWEST -> "recent"
		else -> "rank"
	}

	private fun boardForOrder(order: SortOrder): String = when (order) {
		SortOrder.POPULARITY_TODAY -> "1d"
		SortOrder.POPULARITY_WEEK -> "7d"
		SortOrder.POPULARITY_MONTH -> "30d"
		SortOrder.NEWEST -> "realtime"
		SortOrder.UPDATED -> "all"
		else -> "heat"
	}

	private fun formatDuration(seconds: Double): String {
		if (seconds <= 0) return "—"
		val total = seconds.toLong()
		val hours = total / 3600
		val minutes = (total % 3600) / 60
		val secs = total % 60
		return if (hours > 0) {
			"%d:%02d:%02d".format(hours, minutes, secs)
		} else {
			"%d:%02d".format(minutes, secs)
		}
	}

	private companion object {
		const val PAGE_SIZE = 40
		const val ID_QUERY_LENGTH = 12
		const val BOARD_PREFIX = "board:"
		const val DURATION_PREFIX = "duration:"
		const val LIKES_PREFIX = "likes:"
		val BOARDS = setOf("heat", "1d", "7d", "30d", "realtime", "all")
		val DURATIONS = setOf("5", "15", "30", "60", "over60")
		val LIKES = setOf("0", "1000", "10000")
	}
}
