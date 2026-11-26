package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * Yelive 直播（Stripchat 白标站）。
 *
 * - 列表：`/api/front/v2/models` 按 `primaryTag` 返回若干推荐分组，接口不支持分页游标，
 *   因此只有第一页（把各分组去重后合并）。
 * - 搜索：`/api/front/v4/models/search/suggestion`，同样只支持首页结果。
 * - 播放：直播流地址由 `streamName` 拼接站点模板
 *   `https://edge-hls.doppiocdn.net/hls/{streamName}/master/{streamName}.m3u8`。
 */
@ContentSourceParser("YELIVE", "Yelive直播", "zh", type = ContentType.VIDEO)
internal class Yelive(context: ContentLoaderContext) : PagedContentParser(
	context = context,
	source = ContentParserSource.YELIVE,
	pageSize = 60,
) {

	override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain("zh.yelive.tv")

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.POPULARITY)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
		availableTags = setOf(
			ContentTag(title = "女主", key = "girls", source = source),
			ContentTag(title = "情侣", key = "couples", source = source),
			ContentTag(title = "跨性别", key = "trans", source = source),
		),
		availableContentTypes = EnumSet.of(ContentType.VIDEO),
		availableContentRating = EnumSet.of(ContentRating.ADULT),
	)

	private val apiHeaders: Headers by lazy {
		Headers.Builder()
			.add("Accept", "application/json, text/plain, */*")
			.add("Referer", "https://$domain/")
			.add("User-Agent", config[userAgentKey])
			.build()
	}

	/** 列表接口返回的完整模型信息，详情页直接复用 */
	private val modelCache = HashMap<String, JSONObject>()

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: ContentListFilter,
	): List<Content> {
		if (!filter.query.isNullOrBlank()) {
			// 搜索接口只提供首页结果（offset 不生效）
			if (page > 1) {
				return emptyList()
			}
			val json = webClient.httpGet(
				"https://$domain/api/front/v4/models/search/suggestion" +
					"?query=${filter.query.urlEncoded()}&limit=$pageSize&primaryTag=${tagOf(filter)}",
				apiHeaders,
			).parseJson()
			return json.optJSONArray("models").toContentList()
		}
		// 列表接口不提供真实分页，只加载一次
		if (page > 1) {
			return emptyList()
		}
		val json = webClient.httpGet(
			"https://$domain/api/front/v2/models?primaryTag=${tagOf(filter)}" +
				"&limit=${pageSize}&offset=0&msBlock=false&favoritesLimit=0&topLimit=0" +
				"&byw=false&flags=0&ctryTop=false&dmr=false&mb=false",
			apiHeaders,
		).parseJson()
		val blocks = json.optJSONArray("blocks") ?: return emptyList()
		val seen = HashSet<String>()
		val result = ArrayList<Content>(pageSize)
		for (i in 0 until blocks.length()) {
			val block = blocks.optJSONObject(i) ?: continue
			val models = block.optJSONArray("models") ?: continue
			for (j in 0 until models.length()) {
				val model = models.optJSONObject(j) ?: continue
				val username = model.optString("username")
				if (username.isBlank() || !seen.add(username)) {
					continue
				}
				result.add(model.toContent())
			}
		}
		return result
	}

	private fun tagOf(filter: ContentListFilter): String = filter.tags.firstOrNull()?.key ?: "girls"

	private fun org.json.JSONArray?.toContentList(): List<Content> {
		if (this == null) {
			return emptyList()
		}
		return buildList(length()) {
			for (i in 0 until length()) {
				optJSONObject(i)?.let { add(it.toContent()) }
			}
		}
	}

	private fun JSONObject.toContent(): Content {
		val username = optString("username")
		val id = optString("id")
		modelCache[username] = this
		val avatar = optString("avatarUrl").ifBlank { optString("avatarUrlPath") }.absoluteImage()
		val preview = optString("previewUrlThumbBig").ifBlank { optString("previewUrlThumbSmall") }
			.ifBlank { optString("previewUrlThumbBigPath") }
			.ifBlank { optString("previewUrlThumbSmallPath") }
			.absoluteImage()
		val tags = LinkedHashSet<ContentTag>()
		optString("broadcastGender").ifBlank { optString("gender") }.takeIf { it.isNotBlank() }?.let {
			tags.add(ContentTag(title = it, key = it, source = source))
		}
		optString("topic").takeIf { it.isNotBlank() }?.let {
			tags.add(ContentTag(title = it, key = it.take(24), source = source))
		}
		return Content(
			id = generateUid(username),
			title = username,
			altTitles = emptySet(),
			url = username,
			publicUrl = "https://$domain/$username",
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = preview ?: avatar,
			largeCoverUrl = avatar,
			tags = tags,
			state = null,
			authors = emptySet(),
			description = null,
			source = source,
		)
	}

	override suspend fun getDetails(manga: Content): Content {
		val cached = modelCache[manga.url]
		val model = cached ?: run {
			val json = webClient.httpGet(
				"https://$domain/api/front/v4/models/search/suggestion" +
					"?query=${manga.url.urlEncoded()}&limit=24&primaryTag=girls",
				apiHeaders,
			).parseJson()
			json.optJSONArray("models").findById(manga.url)
		} ?: throw ParseException("model ${manga.url} is not found", "https://$domain/${manga.url}")
		val viewers = model.optInt("viewersCount")
		val chapter = ContentChapter(
			id = generateUid("${manga.url}/live"),
			title = if (model.optBoolean("isLive")) "直播中" else "离线",
			number = 1f,
			volume = 0,
			url = model.optString("streamName").ifBlank { model.optString("id") },
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = source,
		)
		val details = manga.copy(
			title = model.optString("username").ifBlank { manga.title },
			description = model.optString("topic").ifBlank { null },
			chapters = listOf(chapter),
		)
		return if (viewers > 0) {
			details.copy(
				tags = details.tags + ContentTag("观众 $viewers", "viewers", source),
			)
		} else {
			details
		}
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		val streamName = chapter.url
		if (streamName.isBlank()) {
			throw ParseException("empty stream name", "https://$domain/")
		}
		val url = "https://edge-hls.doppiocdn.net/hls/$streamName/master/$streamName.m3u8"
		return listOf(
			ContentPage(
				id = generateUid(url),
				url = url,
				preview = null,
				headers = mapOf("Referer" to "https://$domain/"),
				source = source,
			),
		)
	}

	private fun org.json.JSONArray?.findById(username: String): JSONObject? {
		if (this == null) {
			return null
		}
		for (i in 0 until length()) {
			val item = optJSONObject(i) ?: continue
			if (item.optString("username").equals(username, ignoreCase = true)) {
				return item
			}
		}
		return null
	}

	private fun String.absoluteImage(): String? {
		if (isBlank()) {
			return null
		}
		return if (startsWith("http")) this else "https://static-proxy.strpst.com$this"
	}
}
