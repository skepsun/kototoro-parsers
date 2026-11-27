package org.skepsun.kototoro.parsers.site.iyf

import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.md5
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * 共享引擎：爱壹帆（IYF）系视频站点。
 *
 * 站点是 Angular 单页应用，所有数据来自 m10/api8 等子域上的 JSON 接口。
 * 请求需要在 query 上追加签名参数：
 * ```
 * vv  = md5(publicKey + "&" + lowercase(query) + "&" + privateKey)
 * url = base + path + "?" + query + "&vv=" + vv + "&pub=" + publicKey
 * ```
 * 密钥对随首页 HTML 内联的 `pConfig` 下发，因此初始化时先抓一次首页。
 *
 * `cinema` 用于区分主站（1）与成人分站（2），它同时决定接口所在子域。
 */
internal abstract class IyfApiParser(
	context: ContentLoaderContext,
	source: ContentSource,
	protected val cinema: Int,
	pageSize: Int = 24,
) : PagedContentParser(context, source, pageSize) {

	override val configKeyDomain: ConfigKey.Domain
		get() = ConfigKey.Domain(defaultDomain)

	protected abstract val defaultDomain: String

	/** 首页内容分级，成人分站覆盖为 [ContentRating.ADULT] */
	protected open val contentRating: ContentRating? = ContentRating.SAFE

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED, SortOrder.NEWEST)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = false,
		)

	/** 顶级分类，key 为接口使用的 CID（形如 `0,1,4`） */
	private val categories: List<Pair<String, String>> = listOf(
		"电影" to "0,1,3",
		"电视剧" to "0,1,4",
		"综艺" to "0,1,5",
		"动漫" to "0,1,6",
		"纪录片" to "0,1,7",
		"短剧" to "0,1,8",
		"体育" to "0,1,95",
		"游戏" to "0,1,100",
	)

	override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
		availableTags = categories.mapTo(LinkedHashSet()) { (title, cid) ->
			ContentTag(title = title, key = cid, source = source)
		},
		availableContentTypes = EnumSet.of(ContentType.VIDEO),
	)

	private val rootDomain: String
		get() = domain.split('.').takeLast(2).joinToString(".")

	private val apiBase: String
		get() = "https://${if (cinema == 2) "api8" else "m10"}.$rootDomain/api"

	private val apiV3Base: String
		get() = "https://${if (cinema == 2) "api8" else "m10"}.$rootDomain/v3"

	private var signKeys: Pair<String, String>? = null

	private var cachedRegion: String? = null

	private suspend fun requestHeaders(): Headers = Headers.Builder()
		.add("Accept", "application/json, text/plain, */*")
		.add("Referer", "https://$domain/")
		.add("User-Agent", config[userAgentKey])
		.build()

	/**
	 * 从首页内联配置中取出签名密钥对。
	 * `pConfig` 形如 `{"publicKey":"...","privateKey":"..."}` 或 `"privateKey":["..."]`。
	 */
	private suspend fun signKeys(): Pair<String, String> {
		signKeys?.let { return it }
		val html = webClient.httpGet("https://$domain/", requestHeaders()).parseHtml().html()
		val publicKey = P_CONFIG_PUBLIC.find(html)?.groupValues?.get(1)
			?: throw ParseException("publicKey is missing", "https://$domain/")
		val privateKey = P_CONFIG_PRIVATE.find(html)?.groupValues?.get(1)
			?: throw ParseException("privateKey is missing", "https://$domain/")
		return (publicKey to privateKey).also { signKeys = it }
	}

	private suspend fun signedUrl(base: String, path: String, query: String): String {
		val (publicKey, privateKey) = signKeys()
		val fullQuery = if (API_VERSION_PARAM.containsMatchIn(query)) query else "$query&v=1"
		val vv = (publicKey + "&" + fullQuery.lowercase() + "&" + privateKey).md5()
		return "$base/$path?$fullQuery&vv=$vv&pub=$publicKey"
	}

	private suspend fun apiGet(base: String, path: String, query: String): JSONObject {
		val url = signedUrl(base, path, query)
		val json = webClient.httpGet(url, requestHeaders()).parseJson()
		val data = json.optJSONObject("data")
			?: throw ParseException(json.optString("msg").ifBlank { "empty response" }, url)
		val code = data.optInt("code")
		if (code != 0) {
			throw ParseException(data.optString("msg").ifBlank { "error code $code" }, url)
		}
		return data
	}

	/** 站点按 IP 匹配线路区域，部分接口必须带上它 */
	private suspend fun region(): String {
		cachedRegion?.let { return it }
		val data = apiGet(apiBase, "home/getmyregion", "cinema=$cinema")
		val info = data.optJSONArray("info")?.optJSONObject(0)
		val code = info?.optString("applyCountry").orEmpty()
			.ifBlank { info?.optString("regionCode").orEmpty() }
			.ifBlank { "US" }
		return code.also { cachedRegion = it }
	}

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: ContentListFilter,
	): List<Content> {
		val cid = filter.tags.firstOrNull()?.key.orEmpty()
		val query = filter.query
		if (!query.isNullOrBlank()) {
			val data = apiGet(
				apiBase,
				"list/Search",
				buildString {
					append("cinema=").append(cinema)
					append("&tags=").append(query.urlEncoded())
					append("&orderby=0&page=").append(page)
					append("&size=").append(pageSize)
					append("&desc=0&cid=").append(cid)
					append("&label=&year=&language=&region=&isserial=-1")
				},
			)
			val result = data.optJSONArray("info")?.optJSONObject(0)?.optJSONArray("result")
			return result.toContentList()
		}
		val data = if (order == SortOrder.NEWEST) {
			apiGet(apiBase, "list/GetLastAdd", "cinema=$cinema&page=$page&size=$pageSize")
		} else {
			apiGet(
				apiBase,
				"list/index",
				"cinema=$cinema&page=$page&cid=${cid.ifBlank { "0" }}&size=$pageSize&isn=0&isfree=-1",
			)
		}
		return data.optJSONArray("info").toContentList()
	}

	private fun JSONArray?.toContentList(): List<Content> {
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
		val key = optString("key")
		val title = optString("title")
		val cover = optString("image").ifBlank { null }
		val score = optString("score").toFloatOrNull()
		return Content(
			id = generateUid(key),
			title = title,
			altTitles = emptySet(),
			url = key,
			publicUrl = "https://$domain/play/$key",
			rating = if (score != null && score > 0f) (score / 10f).coerceAtMost(1f) else RATING_UNKNOWN,
			contentRating = contentRating,
			coverUrl = cover,
			largeCoverUrl = cover?.largeCover(),
			tags = buildTags(this),
			state = null,
			authors = setOfNotNull(optString("directed").ifBlank { null }),
			description = optString("contxt").ifBlank { null },
			source = source,
		)
	}

	private fun buildTags(json: JSONObject): Set<ContentTag> {
		val result = LinkedHashSet<ContentTag>()
		fun addTag(name: String?) {
			if (!name.isNullOrBlank()) {
				result.add(ContentTag(title = name, key = name, source = source))
			}
		}
		addTag(json.optString("atypeName"))
		addTag(json.optString("videoType"))
		addTag(json.optString("regional"))
		addTag(json.optString("language"))
		json.optJSONArray("tags")?.let { tags ->
			for (i in 0 until tags.length()) {
				val tag = tags.optJSONObject(i) ?: continue
				addTag(tag.optString("name").ifBlank { tag.optString("title") })
			}
		}
		json.optString("labels").split(',').forEach { addTag(it.trim()) }
		return result
	}

	override suspend fun getDetails(manga: Content): Content {
		val data = apiGet(
			apiV3Base,
			"video/detail",
			"cinema=$cinema&device=1&player=CkPlayer&tech=HLS&country=HU&lang=cns" +
				"&id=${manga.url}&region=${region()}",
		)
		val info = data.optJSONArray("info")?.optJSONObject(0)
			?: throw ParseException("video ${manga.url} is not found", "https://$domain/play/${manga.url}")
		val cover = info.optString("imgPath").ifBlank { manga.coverUrl.orEmpty() }
			.toAbsoluteUrlOrNull(domain)
		val score = info.optString("score").toFloatOrNull()
		return manga.copy(
			title = info.optString("title").ifBlank { manga.title },
			rating = if (score != null && score > 0f) (score / 10f).coerceAtMost(1f) else manga.rating,
			coverUrl = cover,
			largeCoverUrl = cover?.largeCover(),
			description = info.optString("contxt").ifBlank { null },
			tags = buildTags(info).ifEmpty { manga.tags } + paywallTag(info),
			authors = info.optJSONArray("directors").toStringList()
				.ifEmpty { info.optJSONArray("stars").toStringList() }
				.ifEmpty { manga.authors },
			state = null,
			chapters = loadChapters(manga.url, info.optString("cid"), info),
		)
	}

	private suspend fun loadChapters(key: String, cid: String, detail: JSONObject): List<ContentChapter> {
		// 单片视频没有剧集列表，接口会返回错误码，此时退化为单条播放源
		val episodes = try {
			apiGet(
				apiV3Base,
				"video/languagesplaylist",
				"cinema=$cinema&vid=$key&lsk=1&taxis=0&cid=$cid",
			).optJSONArray("info")?.optJSONObject(0)?.optJSONArray("playList")
		} catch (e: ParseException) {
			null
		}
		// 单片视频的「剧集」只有一条预览片段，这里统一成一条播放源；
		// 站点对未购买的内容只下发约两分钟的试看片段，标题要如实标注
		if (episodes == null || episodes.length() == 0 || episodes.isPreviewOnly()) {
			val state = paywallTitle(detail) ?: "播放"
			return listOf(
				ContentChapter(
					id = generateUid(key),
					title = state,
					number = 1f,
					volume = 0,
					url = key,
					scanlator = null,
					uploadDate = 0L,
					branch = null,
					source = source,
				),
			)
		}
		return buildList(episodes.length()) {
			for (i in 0 until episodes.length()) {
				val episode = episodes.optJSONObject(i) ?: continue
				val episodeKey = episode.optString("key")
				if (episodeKey.isBlank()) {
					continue
				}
				val name = episode.optString("name")
				add(
					ContentChapter(
						id = generateUid(episodeKey),
						title = name.ifBlank { null }?.plus(
							if (episode.optBoolean("isVip") && !episode.optBoolean("isBought")) "（VIP）" else "",
						),
						number = EPISODE_NUMBER.find(name)?.value?.toFloatOrNull() ?: (i + 1).toFloat(),
						volume = 0,
						url = episodeKey,
						scanlator = null,
						uploadDate = 0L,
						branch = null,
						source = source,
					),
				)
			}
		}
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		// a=0 用于剧集，a=1 用于单片；先按剧集请求，失败时回退
		val streams = playStreams(chapter.url, 0).ifEmpty { playStreams(chapter.url, 1) }
		if (streams.isEmpty()) {
			throw ParseException("no playable stream", "https://$domain/play/${chapter.url}")
		}
		return streams.mapIndexed { index, url ->
			ContentPage(
				id = generateUid("$url#$index"),
				url = url,
				preview = null,
				headers = mapOf("Referer" to "https://$domain/"),
				source = source,
			)
		}
	}

	private suspend fun playStreams(id: String, a: Int): List<String> {
		val data = runCatching {
			apiGet(
				apiV3Base,
				"video/play",
				"cinema=$cinema&id=$id&a=$a&usersign=1&region=${region()}&device=1&isMasterSupport=1",
			)
		}.getOrNull() ?: return emptyList()
		val list = data.optJSONArray("info")?.optJSONObject(0)?.optJSONArray("flvPathList") ?: return emptyList()
		val hls = ArrayList<String>()
		val other = ArrayList<String>()
		for (i in 0 until list.length()) {
			val item = list.optJSONObject(i) ?: continue
			val url = item.optString("result").ifBlank { item.optString("dashResult") }
			if (url.isBlank()) {
				continue
			}
			if (item.optBoolean("isHls") || url.contains(".m3u8", ignoreCase = true)) {
				hls.add(url)
			} else {
				other.add(url)
			}
		}
		return (hls + other).distinct()
	}

	/**
	 * 未解锁的付费内容只返回试看片段，返回对应的章节标题，免费内容返回 null。
	 * 这里只做标注，不尝试绕过站点的解锁流程。
	 */
	private fun paywallTag(detail: JSONObject): Set<ContentTag> = if (detail.optBoolean("isFree", true)) {
		emptySet()
	} else {
		setOf(ContentTag(title = "需付费", key = "paid", source = source))
	}

	private fun paywallTitle(detail: JSONObject): String? {
		if (detail.optBoolean("isFree", true)) {
			return null
		}
		val gold = detail.optInt("unlockGold")
		return if (gold > 0) "预览（需 $gold 金币解锁）" else "预览（需付费）"
	}

	/** 播放列表里只有预览/预告片段时，说明它不是真正的剧集列表 */
	private fun JSONArray.isPreviewOnly(): Boolean {
		for (i in 0 until length()) {
			val name = optJSONObject(i)?.optString("name").orEmpty()
			if (PREVIEW_TITLES.none { name.contains(it) }) {
				return false
			}
		}
		return true
	}

	private fun String.largeCover(): String? = takeIf { it.isNotBlank() }
		?.replace(Regex("s\\.(gif|jpg|png)$"), ".$1")

	private fun JSONArray?.toStringList(): Set<String> {
		if (this == null) {
			return emptySet()
		}
		return buildSet {
			for (i in 0 until length()) {
				val item = opt(i)
				val name = when (item) {
					is JSONObject -> item.optString("name").ifBlank { item.optString("title") }
					else -> item?.toString().orEmpty()
				}
				if (name.isNotBlank()) {
					add(name)
				}
			}
		}
	}

	private companion object {

		val P_CONFIG_PUBLIC = Regex(""""pConfig":\{"publicKey":"([^"]+)"""")
		val P_CONFIG_PRIVATE = Regex(""""privateKey":(?:\[)?"([^"]+)"""")
		val API_VERSION_PARAM = Regex("""[?&]v=""")
		val EPISODE_NUMBER = Regex("""\d+(\.\d+)?""")
		val PREVIEW_TITLES = listOf("预览", "预告", "片花", "花絮")
	}
}
