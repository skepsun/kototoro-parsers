package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * SOOP（原 AfreecaTV）直播解析器。
 *
 * - 列表：`main_broad_list_api.php`，每页 60 条，按 `total_cnt` 校验越界页。
 * - 分类：`sch.sooplive.co.kr` 的 `categoryList` / `categoryContentsList`，单选分类。
 * - 搜索：`liveSearch`，只取 `REAL_BROAD`，丢弃 `EXTRA_BROAD`/`SCRAP_BROAD` 推荐兜底。
 * - 播放：`player_live_api.php`（`live` + `aid`）→ `RMD` 返回的 `broad_stream_assign` → HLS。
 *
 * 密码房、成人限制、订阅专享房一律过滤或拒绝，不绕过权限；公开直播匿名即可观看，
 * 因此没有实现需要凭据的登录流程。
 */
@ContentSourceParser(
	name = "SOOPLIVE",
	title = "SOOP直播",
	locale = "",
	type = ContentType.VIDEO,
)
internal class SoopLive(context: ContentLoaderContext) : PagedContentParser(
	context,
	ContentParserSource.SOOPLIVE,
	pageSize = PAGE_SIZE,
	searchPageSize = SEARCH_PAGE_SIZE,
) {

	override val configKeyDomain = ConfigKey.Domain("www.sooplive.co.kr", "sooplive.co.kr")

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	/** API 域名跟随用户选择的主域名（去掉 `www.`），不写死镜像。 */
	private val baseDomain: String
		get() = domain.removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')

	/** 分类编号 → 显示名缓存，分类内容接口本身不返回分类名。 */
	private val categoryNames = ConcurrentHashMap<String, String>()

	/** 分类内容接口没有总数时，记录无更多页的页码与最近成功页码，防止保留条目的越界页。 */
	private val categoryTerminalPages = ConcurrentHashMap<String, Int>()
	private val categoryLastPages = ConcurrentHashMap<String, Int>()

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", config[userAgentKey])
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.add("Accept", "application/json, text/plain, */*")
		.build()

	override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY, // 主列表 view_cnt / 分类 view_cnt_desc / 搜索 view_cnt desc
		SortOrder.POPULARITY_ASC, // view_cnt_asc / 搜索 view_cnt asc
		SortOrder.NEWEST, // broad_start（最近开始）
		SortOrder.RELEVANCE, // 搜索 score（相关性）；主列表无对应参数时退回最近开始
	)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
			isTagsExclusionSupported = false,
			isYearSupported = false,
			isYearRangeSupported = false,
			isAuthorSearchSupported = false,
			isOriginalLocaleSupported = false,
		)

	override suspend fun getFilterOptions(): ContentListFilterOptions {
		val tags = loadCategories()
		return ContentListFilterOptions(
			availableTags = tags,
			tagGroups = if (tags.isEmpty()) {
				emptyList()
			} else {
				listOf(
					ContentTagGroup(
						title = "直播分类",
						tags = tags,
						isExclusive = true,
					),
				)
			},
			availableContentTypes = EnumSet.of(ContentType.VIDEO),
			availableContentRating = EnumSet.of(ContentRating.SAFE),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
		if (page < 1) {
			return emptyList()
		}
		val query = filter.query?.trim().orEmpty()
		return when {
			query.isNotEmpty() -> loadSearch(page, order, query)
			filter.tagsExclude.isNotEmpty() -> emptyList()
			filter.tags.isNotEmpty() -> {
				if (filter.tags.size > 1) {
					emptyList()
				} else {
					val tag = filter.tags.first()
					val categoryNo = normalizeCategoryNo(tag.key)
					if (categoryNo == null) {
						emptyList()
					} else {
						loadCategory(page, order, categoryNo, tag.title)
					}
				}
			}
			else -> loadMainList(page, order)
		}
	}

	override suspend fun getDetails(manga: Content): Content {
		val userId = parseBroadKey(manga.url)
			?: throw ParseException("SOOP：无法解析直播地址", manga.url)
		val playerUrl = playerLiveApiUrl()
		val json = postLiveApi(playerUrl, userId, type = "live", broadNo = "")
		val channel = channelOf(json)
			?: throw ParseException("SOOP：player_live_api 响应缺少 CHANNEL", playerUrl)

		val rawTitle = channel.stringOrNull("TITLE")
		val translatedTitle = channel.stringOrNull("TITLE_TRANSLATE")
		val title = translatedTitle ?: rawTitle ?: manga.title
		val altTitles = LinkedHashSet(manga.altTitles)
		if (!rawTitle.isNullOrBlank() && rawTitle != title) {
			altTitles += rawTitle
		}
		if (!translatedTitle.isNullOrBlank() && translatedTitle != title) {
			altTitles += translatedTitle
		}
		altTitles.remove(title)
		altTitles.removeIf { it.isBlank() }

		val nick = channel.stringOrNull("BJNICK")
		val broadcasterId = channel.stringOrNull("BJID")
		val authors = when {
			!nick.isNullOrBlank() -> setOf(nick)
			!broadcasterId.isNullOrBlank() -> setOf(broadcasterId)
			else -> manga.authors
		}

		val channelCover = channel.stringOrNull("BROAD_THUMB", "broad_thumb", "thumbnail", "THUMB")
			?.toAbsoluteUrl(domain)
		val coverUrl = channelCover ?: manga.coverUrl ?: channel.stringOrNull("BNO")?.let(::defaultThumbUrl)

		val cateKey = normalizeCategoryNo(channel.stringOrNull("CATE", "broad_cate_no").orEmpty())
		val cateTitle = channel.stringOrNull("CATE_NAME", "category_name", "broad_cate_name", "CATEGORY_NAME")
		if (cateKey != null && !cateTitle.isNullOrBlank()) {
			categoryNames[cateKey] = cateTitle
		}
		val existingTag = cateKey?.let { keyNo -> manga.tags.firstOrNull { it.key == keyNo } }
		val tags = when {
			cateKey == null -> manga.tags
			!cateTitle.isNullOrBlank() -> setOf(ContentTag(cateTitle, cateKey, source))
			existingTag != null -> setOf(existingTag)
			categoryNames[cateKey] != null -> setOf(ContentTag(categoryNames.getValue(cateKey), cateKey, source))
			else -> setOf(ContentTag(cateKey, cateKey, source))
		}

		val result = channel.intOrNull("RESULT")
		val status = channel.stringOrNull("BSTATUS")
		val restrictedReason = liveResultRestriction(result) ?: restrictionReason(channel)
		val isBroadcasting = result == 1 &&
			(status.isNullOrBlank() || status.equals(STATUS_BROADING, ignoreCase = true))
		val isLive = isBroadcasting && restrictedReason == null
		val chapterTitle = when {
			isLive -> "直播中"
			restrictedReason != null -> "受限直播"
			else -> "未开播"
		}
		val state = when {
			isLive -> ContentState.ONGOING
			restrictedReason != null -> ContentState.PAUSED
			else -> ContentState.FINISHED
		}
		val chapter = ContentChapter(
			id = generateUid("$userId/live"),
			title = chapterTitle,
			number = 1f,
			volume = 0,
			url = userId,
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = source,
		)
		return manga.copy(
			title = title,
			altTitles = altTitles,
			coverUrl = coverUrl,
			largeCoverUrl = coverUrl,
			authors = authors,
			tags = tags,
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.SAFE,
			state = state,
			chapters = listOf(chapter),
			source = source,
		)
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		val userId = parseBroadKey(chapter.url)
			?: throw ParseException("SOOP：无法解析直播章节地址", chapter.url)
		val playerUrl = playerLiveApiUrl()

		// broad_no 是每场直播都会变化的场次号；先以空场次号查询当前开播场次。
		val liveJson = postLiveApi(playerUrl, userId, type = "live", broadNo = "")
		val liveChannel = channelOf(liveJson)
			?: throw ParseException("SOOP：player_live_api 响应缺少 CHANNEL", playerUrl)
		checkLiveResult(liveChannel, playerUrl)
		checkRestrictions(liveChannel, playerUrl)
		val status = liveChannel.stringOrNull("BSTATUS")
		if (!status.equals(STATUS_BROADING, ignoreCase = true)) {
			throw ParseException(
				"SOOP：直播未开播（BSTATUS=${status ?: "unknown"}）",
				playerUrl,
			)
		}
		val currentBno = liveChannel.stringOrNull("BNO")
			?: throw ParseException("SOOP：player_live_api 响应缺少当前场次 BNO", playerUrl)

		val aidJson = postLiveApi(playerUrl, userId, type = "aid", broadNo = currentBno, quality = "master")
		val aidChannel = channelOf(aidJson)
			?: throw ParseException("SOOP：AID 响应缺少 CHANNEL", playerUrl)
		checkAidResult(aidChannel, playerUrl)
		val aid = aidChannel.stringOrNull("AID")
			?: throw ParseException("SOOP：AID 响应缺少 AID", playerUrl)

		val rmd = liveChannel.stringOrNull("RMD")
			?: throw ParseException("SOOP：直播响应缺少 RMD", playerUrl)
		val rmdUrl = rmd.toHttpUrlOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }
			?: throw ParseException("SOOP：RMD 地址无效：$rmd", playerUrl)
		val cdn = liveChannel.stringOrNull("CDN")
			?: throw ParseException("SOOP：直播响应缺少 CDN", playerUrl)
		val returnType = when (cdn) {
			"gs_cdn" -> "gs_cdn_pc_web"
			"lg_cdn" -> "lg_cdn_pc_web"
			else -> cdn
		}
		val assignUrl = buildString {
			append(rmdUrl.toString().trimEnd('/'))
			append("/broad_stream_assign.html?return_type=")
			append(returnType.urlEncoded())
			append("&broad_key=")
			append("$currentBno-common-master-hls".urlEncoded())
		}
		val assignJson = fetchJson(assignUrl)
		val assignResult = assignJson.intOrNull("result", "RESULT")
		if (assignResult != 1) {
			val error = assignJson.stringOrNull("error", "message", "msg")
			val suffix = if (error.isNullOrBlank()) "" else "，$error"
			throw ParseException(
				"SOOP：直播流分配失败（result=${assignResult ?: "unknown"}$suffix）",
				assignUrl,
			)
		}
		val rawViewUrl = assignJson.stringOrNull("view_url", "viewUrl")
			?: throw ParseException("SOOP：直播流分配响应缺少 view_url", assignUrl)
		val viewUrl = if (rawViewUrl.startsWith("//")) "https:$rawViewUrl" else rawViewUrl
		val validated = viewUrl.toHttpUrlOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }
			?: throw ParseException("SOOP：播放地址无效：$rawViewUrl", assignUrl)
		val streamUrl = appendAid(validated.toString(), aid)
		if (streamUrl.toHttpUrlOrNull() == null) {
			throw ParseException("SOOP：播放地址无效：$streamUrl", assignUrl)
		}

		val pageHeaders = mapOf(
			"User-Agent" to config[userAgentKey],
			"Referer" to "https://$domain/",
			"Origin" to "https://$domain",
		)
		return listOf(
			ContentPage(
				id = generateUid(userId),
				url = streamUrl,
				preview = null,
				headers = pageHeaders,
				source = source,
			),
		)
	}

	private suspend fun loadMainList(page: Int, order: SortOrder): List<Content> {
		val url = buildString {
			append("https://live.")
			append(baseDomain)
			append("/api/main_broad_list_api.php?selectType=action&selectValue=all&orderType=")
			append(mainListOrder(order))
			append("&pageNo=")
			append(page)
			append("&lang=ko_KR")
		}
		val json = fetchJson(url)
		val items = json.optJSONArray("broad")
			?: json.optJSONObject("data")?.optJSONArray("broad")
			?: throw ParseException("SOOP：主列表响应缺少 broad 字段", url)
		val total = json.longOrZero("total_cnt", "totalCnt")
		val totalPages = if (total > 0) ((total + PAGE_SIZE - 1) / PAGE_SIZE).toInt() else 0
		if (page > 1 && (total <= 0 || page > totalPages)) {
			return emptyList()
		}
		return items.toContents(thumbnailKeys = MAIN_THUMB_KEYS)
	}

	private suspend fun loadCategory(
		page: Int,
		order: SortOrder,
		categoryNo: String,
		filterTagTitle: String,
	): List<Content> {
		val terminalPage = categoryTerminalPages[categoryNo]
		if (terminalPage != null && page > terminalPage) {
			return emptyList()
		}
		val url = buildString {
			append("https://sch.")
			append(baseDomain)
			append("/api.php?m=categoryContentsList&szType=live&nPageNo=")
			append(page)
			append("&nListCnt=")
			append(pageSize)
			append("&szPlatform=pc&szOrder=")
			append(categoryOrder(order))
			append("&szCateNo=")
			append(categoryNo)
		}
		val json = fetchJson(url)
		val result = json.intOrDefault(-1, "result", "RESULT")
		if (result != 1) {
			throw ParseException("SOOP：分类接口返回错误（result=$result）", url)
		}
		val data = json.optJSONObject("data")
			?: throw ParseException("SOOP：分类响应缺少 data", url)
		val items = data.optJSONArray("list")
			?: throw ParseException("SOOP：分类响应缺少 list", url)
		val total = data.longOrZero("total_cnt", "totalCount", "total").takeIf { it > 0 }
			?: json.longOrZero("total_cnt", "totalCount", "total")
		if (total > 0) {
			val totalPages = ((total + pageSize - 1) / pageSize).toInt()
			if (page > totalPages) {
				categoryTerminalPages[categoryNo] = totalPages
				return emptyList()
			}
			categoryTerminalPages[categoryNo] = totalPages
		} else {
			val isMore = data.booleanOrNull("is_more") ?: json.booleanOrNull("is_more")
			if (isMore == false) {
				val previousPage = categoryLastPages[categoryNo]
				if (page > 1 && previousPage != page - 1) {
					categoryTerminalPages[categoryNo] = page - 1
					return emptyList()
				}
				categoryTerminalPages[categoryNo] = page
			} else if (isMore == true) {
				categoryLastPages[categoryNo] = page
			}
		}
		return items.toContents(
			fallbackTagTitle = filterTagTitle,
			fallbackTagKey = categoryNo,
			thumbnailKeys = CATEGORY_THUMB_KEYS,
		)
	}

	private suspend fun loadCategories(): Set<ContentTag> {
		val url = buildString {
			append("https://sch.")
			append(baseDomain)
			append("/api.php?m=categoryList&szKeyword=&szOrder=view_cnt&nPageNo=1&nListCnt=120&nOffset=0&szPlatform=pc")
		}
		val json = fetchJson(url)
		val data = json.optJSONObject("data")
			?: throw ParseException("SOOP：分类列表响应缺少 data", url)
		val items = data.optJSONArray("list")
			?: throw ParseException("SOOP：分类列表响应缺少 list", url)
		val tags = LinkedHashMap<String, ContentTag>()
		for (index in 0 until items.length()) {
			val item = items.optJSONObject(index) ?: continue
			val categoryNo = normalizeCategoryNo(item.stringOrNull("category_no").orEmpty()) ?: continue
			val title = item.stringOrNull("category_name") ?: categoryNo
			categoryNames[categoryNo] = title
			tags.putIfAbsent(categoryNo, ContentTag(title = title, key = categoryNo, source = source))
		}
		return LinkedHashSet(tags.values)
	}

	private suspend fun loadSearch(page: Int, order: SortOrder, keyword: String): List<Content> {
		val orderPart = when (order) {
			SortOrder.POPULARITY -> "szOrder=view_cnt&szOrderType=desc"
			SortOrder.POPULARITY_ASC -> "szOrder=view_cnt&szOrderType=asc"
			SortOrder.NEWEST -> "szOrder=broad_start"
			else -> "szOrder=score"
		}
		val url = buildString {
			append("https://sch.")
			append(baseDomain)
			append("/api.php?l=DF&m=liveSearch&c=UTF-8&w=webk&isMobile=0&onlyParent=1&szType=json&")
			append(orderPart)
			append("&szKeyword=")
			append(keyword.urlEncoded())
			append("&nPageNo=")
			append(page)
			append("&nListCnt=")
			append(SEARCH_PAGE_SIZE)
			append("&tab=live&location=total_search&isHashSearch=0&v=2.0")
		}
		val json = fetchJson(url)
		val result = json.intOrDefault(-1, "RESULT")
		if (result != 1) {
			throw ParseException("SOOP：搜索接口返回错误（RESULT=$result）", url)
		}
		val realBroad = json.optJSONArray("REAL_BROAD") ?: return emptyList()
		if (realBroad.length() == 0) {
			return emptyList()
		}
		val total = json.longOrZero("TOTAL_CNT", "total_cnt", "totalCnt")
		val totalPages = if (total > 0) ((total + SEARCH_PAGE_SIZE - 1) / SEARCH_PAGE_SIZE).toInt() else 0
		if (page > 1 && (total <= 0 || page > totalPages)) {
			return emptyList()
		}
		return realBroad.toContents(thumbnailKeys = SEARCH_THUMB_KEYS)
	}

	private fun JSONArray.toContents(
		fallbackTagTitle: String? = null,
		fallbackTagKey: String? = null,
		thumbnailKeys: Array<String>,
	): List<Content> {
		val result = ArrayList<Content>(length())
		for (index in 0 until length()) {
			val item = optJSONObject(index) ?: continue
			if (item.isRestricted()) {
				continue
			}
			val userId = item.stringOrNull("user_id", "bid", "BJID") ?: continue
			val broadNo = item.stringOrNull("broad_no", "bno", "BNO")
			result += item.toContent(
				broadNo = broadNo,
				userId = userId,
				fallbackTagTitle = fallbackTagTitle,
				fallbackTagKey = fallbackTagKey,
				thumbnailKeys = thumbnailKeys,
			)
		}
		return result
	}

	private fun JSONObject.toContent(
		broadNo: String?,
		userId: String,
		fallbackTagTitle: String?,
		fallbackTagKey: String?,
		thumbnailKeys: Array<String>,
	): Content {
		val rawTitle = stringOrNull("broad_title", "TITLE").orEmpty()
		val translatedTitle = stringOrNull("broad_title_translate", "TITLE_TRANSLATE")
		val title = translatedTitle ?: rawTitle.takeIf { it.isNotBlank() } ?: "SOOP Live ${broadNo ?: userId}"
		val altTitles = LinkedHashSet<String>()
		if (rawTitle.isNotBlank() && rawTitle != title) {
			altTitles += rawTitle
		}
		if (!translatedTitle.isNullOrBlank() && translatedTitle != title) {
			altTitles += translatedTitle
		}
		val nick = stringOrNull("user_nick", "BJNICK")
		val authors = setOf(nick ?: userId)
		val coverUrl = thumbnailKeys.firstNotNullOfOrNull { key -> stringOrNull(key) }?.toAbsoluteUrl(domain)
		val categoryNo = normalizeCategoryNo(stringOrNull("broad_cate_no", "CATE").orEmpty())
		val categoryName = stringOrNull("category_name", "broad_cate_name", "CATE_NAME")
		if (categoryNo != null && !categoryName.isNullOrBlank()) {
			categoryNames[categoryNo] = categoryName
		}
		val tags = buildSet {
			if (categoryNo != null) {
				val tagTitle = categoryName?.takeIf { it.isNotBlank() }
					?: categoryNames[categoryNo]?.takeIf { it.isNotBlank() }
					?: fallbackTagTitle?.takeIf { it.isNotBlank() && categoryNo == fallbackTagKey }
					?: categoryNo
				add(ContentTag(title = tagTitle, key = categoryNo, source = source))
			}
		}
		// broad_no 每次开播都会变化，内容和章节标识只使用稳定主播 ID。
		val relativeUrl = userId
		return Content(
			id = generateUid(relativeUrl),
			title = title,
			altTitles = altTitles,
			url = relativeUrl,
			publicUrl = "https://$domain/$userId",
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.SAFE,
			coverUrl = coverUrl,
			tags = tags,
			state = ContentState.ONGOING,
			authors = authors,
			largeCoverUrl = coverUrl,
			chapters = null,
			source = source,
		)
	}

	private suspend fun fetchJson(url: String): JSONObject = try {
		webClient.httpGet(url, getRequestHeaders()).parseJson()
	} catch (e: JSONException) {
		throw ParseException("SOOP：接口返回无效 JSON", url, e)
	}

	private suspend fun postFormJson(url: String, form: Map<String, String>): JSONObject = try {
		webClient.httpPost(url.toHttpUrl(), form, getRequestHeaders()).parseJson()
	} catch (e: JSONException) {
		throw ParseException("SOOP：接口返回无效 JSON", url, e)
	}

	private suspend fun postLiveApi(
		playerUrl: String,
		userId: String,
		type: String,
		broadNo: String,
		quality: String? = null,
	): JSONObject {
		val form = linkedMapOf(
			"from_api" to "0",
			"mode" to "landing",
			"player_type" to "html5",
			"stream_type" to "common",
			"type" to type,
		)
		if (quality != null) {
			form["quality"] = quality
		}
		form["bid"] = userId
		form["bno"] = broadNo
		form["pwd"] = ""
		return postFormJson(playerUrl, form)
	}

	private fun playerLiveApiUrl(): String = "https://live.$baseDomain/afreeca/player_live_api.php"

	private fun defaultThumbUrl(broadNo: String): String = "https://liveimg.$baseDomain/m/$broadNo"

	private fun checkLiveResult(channel: JSONObject, url: String) {
		when (val result = channel.intOrNull("RESULT")) {
			null -> throw ParseException("SOOP：player_live_api 响应缺少 RESULT", url)
			-6, -8, -14 -> throw restrictedException(liveResultRestriction(result).orEmpty(), url)
			0 -> throw ParseException("SOOP：直播未开播（RESULT=0）", url)
			1 -> Unit
			else -> throw ParseException("SOOP：player_live_api 返回错误（RESULT=$result）", url)
		}
	}

	private fun checkAidResult(channel: JSONObject, url: String) {
		when (val result = channel.intOrNull("RESULT")) {
			null -> throw ParseException("SOOP：AID 响应缺少 RESULT", url)
			-6, -8, -14 -> throw restrictedException("AID ${liveResultRestriction(result).orEmpty()}", url)
			0 -> throw ParseException("SOOP：无法获取直播流（AID RESULT=0）", url)
			1 -> Unit
			else -> throw ParseException("SOOP：AID 接口返回错误（RESULT=$result）", url)
		}
	}

	private fun checkRestrictions(channel: JSONObject, url: String) {
		restrictionReason(channel)?.let { throw restrictedException(it, url) }
	}

	private fun restrictionReason(channel: JSONObject): String? {
		val password = channel.stringOrNull("BPWD") ?: "N"
		if (!password.equals("N", ignoreCase = true)) {
			return "密码房（BPWD=$password）"
		}
		val grade = channel.intOrNull("GRADE") ?: 0
		if (grade > 0) {
			return "年龄限制（GRADE=$grade）"
		}
		val minTier = channel.intOrNull("P_MIN_TIER") ?: 0
		if (minTier > 0) {
			return "订阅专享（P_MIN_TIER=$minTier）"
		}
		if (channel.boolLike("subscription_only", "subscriptionOnly")) {
			return "订阅专享"
		}
		return null
	}

	private fun liveResultRestriction(result: Int?): String? = when (result) {
		-6 -> "成人限制（RESULT=-6）"
		-8 -> "密码房（RESULT=-8）"
		-14 -> "订阅专享（RESULT=-14）"
		else -> null
	}

	private fun restrictedException(reason: String, url: String): ParseException =
		ParseException("SOOP：$reason，不绕过权限限制", url)

	private fun channelOf(json: JSONObject): JSONObject? = json.optJSONObject("CHANNEL")
		?: json.takeIf { it.has("RESULT") || it.has("BSTATUS") || it.has("BPWD") || it.has("AID") }

	private fun parseBroadKey(raw: String): String? {
		val value = raw.trim()
		if (value.isEmpty()) {
			return null
		}
		if (value.startsWith("http://") || value.startsWith("https://")) {
			val url = value.toHttpUrlOrNull() ?: return null
			return url.pathSegments.lastOrNull { it.isNotBlank() }
		}
		// 兼容旧版 user:broadNo 章节 URL，但标识始终只保留稳定 userId。
		val separator = value.indexOf(':')
		if (separator > 0 && separator < value.length - 1) {
			return value.substring(0, separator).trim().takeIf { it.isNotEmpty() }
		}
		return value.takeIf { candidate ->
			candidate.none { it.isWhitespace() || it == '/' }
		}
	}

	private fun normalizeCategoryNo(raw: String): String? {
		val value = raw.trim().removePrefix("category:").trim()
		if (value.isEmpty()) {
			return null
		}
		val digits = value.trimStart('0')
		if (digits.isEmpty() || digits.length > 8 || digits.any { !it.isDigit() }) {
			return null
		}
		return digits.padStart(8, '0')
	}

	private fun mainListOrder(order: SortOrder): String = when (order) {
		SortOrder.POPULARITY -> "view_cnt"
		SortOrder.POPULARITY_ASC -> "view_cnt_asc"
		SortOrder.NEWEST, SortOrder.RELEVANCE -> "broad_start"
		else -> "view_cnt"
	}

	private fun categoryOrder(order: SortOrder): String = when (order) {
		SortOrder.POPULARITY -> "view_cnt_desc"
		SortOrder.POPULARITY_ASC -> "view_cnt_asc"
		SortOrder.NEWEST -> "broad_start"
		else -> "view_cnt_desc"
	}

	private fun appendAid(url: String, aid: String): String {
		val separator = when {
			url.endsWith("?") || url.endsWith("&") -> ""
			'?' in url -> "&"
			else -> "?"
		}
		return "$url${separator}aid=${aid.urlEncoded()}"
	}

	private fun JSONObject.stringOrNull(vararg keys: String): String? {
		for (key in keys) {
			if (!has(key) || isNull(key)) {
				continue
			}
			val value = opt(key)
			val string = when (value) {
				is String -> value.trim()
				is Number -> value.toString()
				is Boolean -> value.toString()
				else -> null
			}
			if (!string.isNullOrBlank()) {
				return string
			}
		}
		return null
	}

	private fun JSONObject.intOrNull(vararg keys: String): Int? {
		for (key in keys) {
			if (!has(key) || isNull(key)) {
				continue
			}
			when (val value = opt(key)) {
				is Number -> return value.toInt()
				is String -> value.trim().toIntOrNull()?.let { return it }
				is Boolean -> return if (value) 1 else 0
			}
		}
		return null
	}

	private fun JSONObject.intOrDefault(default: Int, vararg keys: String): Int = intOrNull(*keys) ?: default

	private fun JSONObject.longOrZero(vararg keys: String): Long {
		for (key in keys) {
			if (!has(key) || isNull(key)) {
				continue
			}
			when (val value = opt(key)) {
				is Number -> return value.toLong()
				is String -> {
					val trimmed = value.trim()
					trimmed.toLongOrNull()?.let { return it }
					trimmed.toDoubleOrNull()?.let { return it.toLong() }
				}
			}
		}
		return 0L
	}

	private fun JSONObject.boolLike(vararg keys: String): Boolean {
		for (key in keys) {
			if (!has(key) || isNull(key)) {
				continue
			}
			when (val value = opt(key)) {
				is Boolean -> if (value) return true
				is Number -> if (value.toInt() != 0) return true
				is String -> {
					val normalized = value.trim().lowercase()
					if (normalized == "1" || normalized == "y" || normalized == "yes" || normalized == "true") {
						return true
					}
				}
			}
		}
		return false
	}

	private fun JSONObject.booleanOrNull(vararg keys: String): Boolean? {
		for (key in keys) {
			if (!has(key) || isNull(key)) {
				continue
			}
			when (val value = opt(key)) {
				is Boolean -> return value
				is Number -> return value.toInt() != 0
				is String -> when (value.trim().lowercase()) {
					"1", "y", "yes", "true" -> return true
					"0", "n", "no", "false" -> return false
				}
			}
		}
		return null
	}

	private fun JSONObject.isRestricted(): Boolean {
		if (boolLike("is_password", "isPassword", "bpwd", "BPWD")) {
			return true
		}
		if ((intOrNull("broad_grade", "grade", "GRADE") ?: 0) > 0) {
			return true
		}
		if (boolLike("subscription_only", "subscriptionOnly")) {
			return true
		}
		return false
	}

	private companion object {
		const val PAGE_SIZE = 60
		const val SEARCH_PAGE_SIZE = 30
		const val STATUS_BROADING = "BROADING"
		val MAIN_THUMB_KEYS = arrayOf("broad_thumb", "thumbnail", "broad_img")
		val CATEGORY_THUMB_KEYS = arrayOf("thumbnail", "broad_thumb", "broad_img")
		val SEARCH_THUMB_KEYS = arrayOf("broad_img", "sn_url", "thumbnail", "broad_thumb")
	}
}
