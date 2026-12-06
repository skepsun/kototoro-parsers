package org.skepsun.kototoro.parsers.site.all

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.suspendlazy.SuspendLazy
import java.text.Normalizer
import java.util.*

/**
 * JavRanking（`javranking.cc`）—— 把「战力榜单 + 磁力/eD2k 资源索引」映射到 Kototoro。
 *
 * 站点是纯静态的 Astro 站，没有服务端接口：探索页、筛选、排序和搜索全部由浏览器在
 * 同一份 `/{locale}/filter-index.json`（约 15 MB、6.5 万条）上完成，详情来自
 * `/data/chunks/v-<id/250>.json` 分片。因此本解析器也在本地复刻这套逻辑：索引只拉一次
 * 并常驻，筛选/排序/搜索/分页都在内存里做，[PAGE_SIZE] 与站点探索页一致（20 条/页）。
 *
 * 资源形态：站点不提供任何视频流地址，只有
 * - `previewVideoUrl`（`static.javranking.cc/video/preview/<id>.mp4`，约 85% 条目有，可直接播放）；
 * - 磁力链接（`magnet:?xt=urn:btih:...`），可交给 App 的 BT 播放链路；
 * - eD2k 链接（`ed2k://|file|...|`），App 不支持该协议，只能作为文本写进简介。
 *
 * 随机推荐：站点 `/pick/` 维护 33 个精选池（全部 / 13 个题材 / 19 个年份），选中池后洗牌，
 * 这就是「随机推荐方向」。这里做成一组互斥标签（`pick:all`、`pick:cat:<slug>`、`pick:year:<年>`），
 * 选中后列表即为该池的确定性洗牌结果；每个池重新回到第一页时换一个种子，保证「再点随机又是新一批」。
 *
 * 站点没有账号体系（清单/已冲记录都在 localStorage），因此不提供登录。
 */
@ContentSourceParser("JAVRANKING", "JavRanking", "zh", type = ContentType.HENTAI_VIDEO)
internal class JavRanking(context: ContentLoaderContext) :
	PagedContentParser(context, ContentParserSource.JAVRANKING, pageSize = PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain(
		"javranking.cc",
		"www.javranking.cc",
		"javranking.top",
	)

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
	internal val localeKey = ConfigKey.PreferredLanguage(
		title = "站点语言",
		presetValues = linkedMapOf(
			"zh-hans" to "简体中文",
			"en" to "English",
		),
		defaultValue = "zh-hans",
	)

	private val locale: String
		get() = config[localeKey].takeIf { it in LOCALES } ?: DEFAULT_LOCALE

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(localeKey)
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", config[userAgentKey])
		.add("Referer", "https://$domain/")
		.add("Accept", "application/json, text/html, */*")
		.build()

	override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY, // 战力积分 score 降序，站点默认
		SortOrder.NEWEST, // 发售日新到旧
		SortOrder.NEWEST_ASC, // 发售日旧到新
	)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearSupported = true,
			isYearRangeSupported = true,
		)

	/** 15 MB 的索引只在实例内拉一次；软引用允许系统在内存紧张时回收后再拉。 */
	private val indexCache = suspendLazily { loadIndex() }

	private val pickMutex = Mutex()

	/** 详情分片按 `id / CHUNK_SIZE` 分块，最多缓存几块（每块 0.3–0.7 MB）。 */
	private val chunkCache = object : LinkedHashMap<Int, JSONObject>(4, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, JSONObject>?): Boolean = size > MAX_CACHED_CHUNKS
	}

	private val chunkMutex = Mutex()

	private var pickData: JSONObject? = null

	/** 每个随机池的洗牌种子：每次回到第一页换一个，翻页时保持不变。 */
	private val pickSeeds = HashMap<String, Long>()

	override suspend fun getFilterOptions(): ContentListFilterOptions {
		val index = getIndex()
		// 随机池的题材与年份以站点数据为准，取不到时退回内置清单，保证筛选面板始终可用。
		val pick = runCatching { getPickData() }.getOrNull()
		val pickCategories = pick?.optJSONArray("categories").orEmpty()
			.mapNotNull { item ->
				(item as? JSONObject)?.optString("slug")?.takeIf { it.isNotEmpty() }?.let { slug ->
					slug to (item.optString("name").ifEmpty { slug })
				}
			}
			.ifEmpty { PICK_CATEGORIES.entries.map { it.key to it.value } }
		val pickYears = pick?.optJSONArray("years").orEmpty()
			.mapNotNull { year -> year.toString().toIntOrNull() }
			.ifEmpty { PICK_YEARS.toList() }
			.sorted()
		val dimensions = LINKED_DIMENSIONS.filter { dimension ->
			index.categories.any { it.dimension == dimension.second }
		}
		// 随机方向的标签同时作为扁平标签暴露：App 的「随机」按钮只会从 availableTags 里挑标签，
		// 这样点随机时就能拿到站点自己的精选池，而不是空筛选下的高分配置。
		val pickTags = buildList {
			add(ContentTag("精选池（全部）", "$KEY_PICK:all", source))
			pickCategories.forEach { (slug, name) ->
				add(ContentTag(name, "$KEY_PICK:$PICK_CATEGORY:$slug", source))
			}
		}
		return ContentListFilterOptions(
			availableTags = pickTags.toCollection(LinkedHashSet()),
			availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
			tagGroups = buildList {
				add(
					ContentTagGroup(
						title = "制式",
						tags = linkedSetOf(
							ContentTag("全部", "$KEY_SCOPE:all", source),
							ContentTag("有码", "$KEY_SCOPE:${JavRankingIndex.SCOPE_CENSORED}", source),
							ContentTag("无码", "$KEY_SCOPE:${JavRankingIndex.SCOPE_UNCENSORED}", source),
							ContentTag("FC2", "$KEY_SCOPE:${JavRankingIndex.SCOPE_FC2}", source),
							ContentTag("LTX 破解", KEY_LTX, source),
						),
						isExclusive = true,
					),
				)
				add(ContentTagGroup(title = "中文字幕", tags = setOf(ContentTag("仅中文字幕", KEY_SUB, source)), isExclusive = true))
				dimensions.forEach { (title, dimension) ->
					val tags = index.categories
						.filter { it.dimension == dimension }
						.mapTo(LinkedHashSet()) { ContentTag(it.name, "$KEY_CATEGORY:${it.id}", source) }
					if (tags.isNotEmpty()) {
						add(ContentTagGroup(title = title, tags = tags))
					}
				}
				add(
					ContentTagGroup(
						title = "随机推荐方向",
						tags = buildSet {
							addAll(pickTags)
							pickYears.forEach { year ->
								add(ContentTag("$year 年", "$KEY_PICK:$PICK_YEAR:$year", source))
							}
						},
						isExclusive = true,
					),
				)
			},
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
		val index = getIndex()
		// 随机推荐是站点的独立页面，不吃搜索与常规筛选；用户一旦输入关键字就以搜索为准，
		// 否则「搜不到也照样返回一批随机内容」正是站点那种会误导人的兜底行为。
		val pickTag = filter.tags.firstOrNull { it.key.startsWith("$KEY_PICK:") }
			?.takeIf { filter.query.isNullOrBlank() }
		if (pickTag != null) {
			return getPickedPage(index, page, pickTag.key)
		}
		if (page <= 0) return emptyList()
		val matches = filterIndices(index, filter)
		val ordered = sortIndices(index, matches, order, filter)
		val from = (page - 1) * PAGE_SIZE
		if (from >= ordered.size) return emptyList()
		val to = minOf(from + PAGE_SIZE, ordered.size)
		val result = ArrayList<Content>(to - from)
		for (position in from until to) {
			result += toContent(index, ordered[position])
		}
		return result
	}

	override suspend fun getDetails(manga: Content): Content {
		val id = manga.url.trimEnd('/').substringAfterLast('/').toIntOrNull()
			?: throw IllegalArgumentException("Unexpected JavRanking url: ${manga.url}")
		val entry = findEntry(id)
			?: throw IllegalStateException("JavRanking has no data for video $id (${manga.publicUrl})")
		val title = localizedTitle(entry) ?: manga.title
		val code = entry.optString("code")
		val actors = entry.optJSONArray("actors").orEmpty().mapNotNull { actor ->
			(actor as? JSONObject)?.let { it.optString("zh").ifEmpty { it.optString("name") } }
				?.takeIf { it.isNotEmpty() }
		}
		val magnets = entry.optJSONArray("magnets").orEmpty()
		val chapters = buildList {
			entry.optString("previewVideoUrl").takeIf { it.isNotEmpty() }?.let { url ->
				add(
					ContentChapter(
						id = generateUid("preview:$id"),
						title = "在线预览（片段）",
						number = (size + 1).toFloat(),
						volume = 0,
						url = url,
						scanlator = null,
						uploadDate = 0L,
						branch = null,
						source = source,
					),
				)
			}
			magnets.forEachIndexed { position, magnet ->
				val item = magnet as? JSONObject ?: return@forEachIndexed
				if (item.optBoolean("isEd2k")) return@forEachIndexed
				val link = item.optString("magnet")
				if (!link.startsWith("magnet:")) return@forEachIndexed
				val name = item.optString("title").ifEmpty { "#${position + 1}" }
				add(
					ContentChapter(
						id = generateUid("magnet:$link"),
						title = buildString {
							append(name)
							if (item.optLong("size") > 0L) append(" · ").append(formatSize(item.optLong("size")))
							if (item.optBoolean("hasSub")) append(" · 中字")
							if (item.optBoolean("isLtx")) append(" · LTX")
						},
						number = (size + 1).toFloat(),
						volume = 0,
						url = link,
						scanlator = null,
						uploadDate = 0L,
						branch = null,
						source = source,
					),
				)
			}
		}
		val tags = buildSet {
			entry.optJSONArray("categories").orEmpty().forEach {
				val name = it.toString()
				if (name.isNotEmpty()) add(ContentTag(name, "$KEY_CATEGORY_NAME:$name", source))
			}
			entry.optJSONObject("maker")?.optString("name")?.takeIf { it.isNotEmpty() }?.let {
				add(ContentTag(it, "$KEY_MAKER:$it", source))
			}
		}
		return manga.copy(
			title = title,
			altTitles = localizedTitles(entry) - title,
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = entry.optString("coverUrl").takeIf { it.isNotEmpty() } ?: manga.coverUrl,
			largeCoverUrl = entry.optString("coverUrl").takeIf { it.isNotEmpty() } ?: manga.coverUrl,
			tags = tags,
			authors = actors.toSet(),
			state = ContentState.FINISHED,
			description = buildDescription(entry, code),
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> = listOf(
		ContentPage(
			id = generateUid(chapter.url),
			url = chapter.url,
			preview = null,
			source = source,
		),
	)

	/**
	 * 磁力链接必须原样返回：基类用 `^\\w{2,6}://` 判断绝对地址，`magnet:?xt=...` 没有 `//`，
	 * 会被拼上站点域名而失效。eD2k 同理（虽然 App 不支持该协议）。
	 */
	override suspend fun getPageUrl(page: ContentPage): String {
		val url = page.url
		return if (url.startsWith("/")) url.toAbsoluteUrl(domain) else url
	}

	override suspend fun getRelatedContent(seed: Content): List<Content> {
		val id = seed.url.trimEnd('/').substringAfterLast('/').toIntOrNull() ?: return emptyList()
		val entry = findEntry(id) ?: return emptyList()
		val related = entry.optJSONArray("related").orEmpty()
		val index = getIndex()
		val positions = index.positionsById
		return buildList(related.length()) {
			for (position in 0 until related.length()) {
				val item = related.optJSONObject(position) ?: continue
				val relatedId = item.optInt("id", -1)
				val indexPosition = positions[relatedId] ?: continue
				add(toContent(index, indexPosition))
			}
		}
	}

	// region 列表组装

	private fun filterIndices(index: JavRankingIndex, filter: ContentListFilter): IntArray {
		val query = filter.query?.trim()?.let(::normalizeSearch).orEmpty()
		val scopeTag = filter.tags.firstOrNull { it.key.startsWith("$KEY_SCOPE:") }?.key?.substringAfter(':')
		val ltxOnly = filter.tags.any { it.key == KEY_LTX }
		val subOnly = filter.tags.any { it.key == KEY_SUB }
		val requiredCategories = filter.tags.filter { it.key.startsWith("$KEY_CATEGORY:") }
			.mapNotNull { it.key.substringAfter(':').toIntOrNull() }
		val excludedCategories = filter.tagsExclude.filter { it.key.startsWith("$KEY_CATEGORY:") }
			.mapNotNull { it.key.substringAfter(':').toIntOrNull() }
		val wantedScope = scopeTag?.toIntOrNull()
		val yearFrom = when {
			filter.year != YEAR_UNKNOWN -> filter.year
			filter.yearFrom != YEAR_UNKNOWN -> filter.yearFrom
			else -> 0
		}
		val yearTo = when {
			filter.year != YEAR_UNKNOWN -> filter.year
			filter.yearTo != YEAR_UNKNOWN -> filter.yearTo
			else -> 0
		}
		val result = ArrayList<Int>(if (query.isEmpty()) 1024 else 64)
		for (position in 0 until index.size) {
			if (wantedScope != null && index.scopeAt(position) != wantedScope) continue
			if (ltxOnly && !index.hasLtx(position)) continue
			if (subOnly && !index.hasSub(position)) continue
			if (yearFrom > 0 || yearTo > 0) {
				val year = index.yearAt(position)
				if (yearFrom > 0 && year < yearFrom) continue
				if (yearTo > 0 && year > yearTo) continue
				if (year <= 0) continue
			}
			if (requiredCategories.isNotEmpty() &&
				requiredCategories.any { !index.hasCategory(position, it) }
			) {
				continue
			}
			if (excludedCategories.isNotEmpty() &&
				excludedCategories.any { index.hasCategory(position, it) }
			) {
				continue
			}
			if (query.isNotEmpty() &&
				!normalizeSearch(index.codeAt(position)).contains(query) &&
				!normalizeSearch(index.titleAt(position)).contains(query)
			) {
				continue
			}
			result += position
		}
		return result.toIntArray()
	}

	private fun sortIndices(
		index: JavRankingIndex,
		positions: IntArray,
		order: SortOrder,
		filter: ContentListFilter,
	): IntArray {
		val comparator: Comparator<Int> = when (order) {
			SortOrder.NEWEST -> compareByDescending<Int> { index.dateAt(it) }
				.thenByDescending { index.scoreAt(it) }
				.thenBy { index.idAt(it) }

			SortOrder.NEWEST_ASC -> compareBy<Int> { index.dateAt(it).takeIf { date -> date > 0 } ?: Int.MAX_VALUE }
				.thenByDescending { index.scoreAt(it) }
				.thenBy { index.idAt(it) }

			else -> compareByDescending<Int> { index.scoreAt(it) }
				.thenByDescending { index.dateAt(it) }
				.thenBy { index.idAt(it) }
		}
		val sorted = positions.sortedWith(comparator).toIntArray()
		return if (filter.query.isNullOrBlank()) sorted else dedupeByCode(index, sorted)
	}

	/** 站点搜索按番号去重（同一番号的多个版本只留最高分）。 */
	private fun dedupeByCode(index: JavRankingIndex, positions: IntArray): IntArray {
		val seen = HashSet<String>(positions.size)
		val result = IntArray(positions.size)
		var write = 0
		for (read in positions.indices) {
			val code = index.codeAt(positions[read]).uppercase(Locale.ROOT)
			if (code.isNotEmpty() && !seen.add(code)) continue
			result[write++] = positions[read]
		}
		return if (write == result.size) result else result.copyOf(write)
	}

	private fun toContent(index: JavRankingIndex, position: Int): Content {
		val id = index.idAt(position)
		val code = index.codeAt(position)
		return Content(
			id = generateUid("/videos/$id/"),
			title = index.titleAt(position).ifEmpty { code },
			altTitles = if (code.isEmpty()) emptySet() else setOf(code),
			url = "/videos/$id/",
			publicUrl = "https://$domain/$locale/videos/$id/",
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = index.coverUrlAt(position),
			tags = emptySet(),
			state = ContentState.FINISHED,
			authors = emptySet(),
			largeCoverUrl = index.coverUrlAt(position),
			description = null,
			chapters = null,
			source = source,
		)
	}

	// endregion

	// region 随机推荐

	private suspend fun getPickedPage(index: JavRankingIndex, page: Int, key: String): List<Content> {
		if (page <= 0) return emptyList()
		val data = getPickData()
		val pools = data.optJSONObject("pools") ?: return emptyList()
		val poolKey = when {
			key == "$KEY_PICK:all" -> "all"
			key.startsWith("$KEY_PICK:$PICK_CATEGORY:") -> key.substringAfterLast(':')
			key.startsWith("$KEY_PICK:$PICK_YEAR:") -> key.substringAfterLast(':')
			else -> return emptyList()
		}
		val pool = pools.optJSONArray(poolKey) ?: return emptyList()
		val ids = IntArray(pool.length()) { pool.optInt(it) }
		val seed = synchronized(pickSeeds) {
			if (page == 1) {
				pickSeeds[poolKey] = System.currentTimeMillis()
			}
			pickSeeds.getOrPut(poolKey) { System.currentTimeMillis() }
		}
		val shuffled = shuffleDeterministic(ids, seed)
		val from = (page - 1) * PAGE_SIZE
		if (from >= shuffled.size) return emptyList()
		val to = minOf(from + PAGE_SIZE, shuffled.size)
		val positions = index.positionsById
		val videos = data.optJSONObject("videos")
		val result = ArrayList<Content>(to - from)
		for (position in from until to) {
			val videoId = shuffled[position]
			val indexPosition = positions[videoId]
			if (indexPosition != null) {
				result += toContent(index, indexPosition)
				continue
			}
			val entry = videos?.optJSONObject(videoId.toString()) ?: continue
			result += Content(
				id = generateUid("/videos/$videoId/"),
				title = entry.optString("title").ifEmpty { entry.optString("code") },
				altTitles = emptySet(),
				url = "/videos/$videoId/",
				publicUrl = "https://$domain/$locale/videos/$videoId/",
				rating = RATING_UNKNOWN,
				contentRating = ContentRating.ADULT,
				coverUrl = entry.optString("coverUrl"),
				tags = emptySet(),
				state = ContentState.FINISHED,
				authors = emptySet(),
				source = source,
			)
		}
		return result
	}

	private suspend fun getPickData(): JSONObject {
		pickData?.let { return it }
		return pickMutex.withLock {
			pickData ?: run {
				val html = webClient.httpGet(pickUrl(), getRequestHeaders()).use { it.body.string() }
				val start = html.indexOf("id=\"lucky-data\"")
				require(start >= 0) { "JavRanking pick page has no lucky-data block" }
				val jsonStart = html.indexOf('>', start) + 1
				val jsonEnd = html.indexOf("</script>", jsonStart)
				require(jsonEnd > jsonStart) { "JavRanking pick page lucky-data block is truncated" }
				JSONObject(html.substring(jsonStart, jsonEnd)).also { pickData = it }
			}
		}
	}

	// endregion

	// region 索引与详情分片

	private suspend fun getIndex(): JavRankingIndex = indexCache.get()

	private suspend fun loadIndex(): JavRankingIndex {
		val json = webClient.httpGet(indexUrl(), getRequestHeaders()).use { it.body.string() }
		require(json.isNotEmpty()) { "JavRanking filter index is empty" }
		return parseJavRankingIndex(json)
	}

	private suspend fun findEntry(id: Int): JSONObject? {
		val chunkNumber = id / CHUNK_SIZE
		val chunk = synchronized(chunkCache) { chunkCache[chunkNumber] } ?: chunkMutex.withLock {
			synchronized(chunkCache) { chunkCache[chunkNumber] } ?: run {
				val url = "https://$domain/data/chunks/v-$chunkNumber.json"
				val body = webClient.httpGet(url, getRequestHeaders()).use { it.body.string() }
				if (body.isEmpty()) return null
				JSONObject(body).also { synchronized(chunkCache) { chunkCache[chunkNumber] = it } }
			}
		}
		return chunk.optJSONObject(id.toString())
	}

	private fun indexUrl(): String = "https://$domain/$locale/filter-index.json"

	private fun pickUrl(): String = "https://$domain/$locale/pick/"

	// endregion

	// region 详情文本

	private fun localizedTitle(entry: JSONObject): String? {
		val titles = entry.optJSONObject("title") ?: return null
		return titles.optString(locale).takeIf { it.isNotEmpty() }
			?: titles.optString("zh").takeIf { it.isNotEmpty() }
			?: titles.optString("ja").takeIf { it.isNotEmpty() }
			?: titles.optString("en").takeIf { it.isNotEmpty() }
	}

	private fun localizedTitles(entry: JSONObject): Set<String> {
		val titles = entry.optJSONObject("title") ?: return emptySet()
		return buildSet {
			listOf("zh", "ja", "en").forEach { key ->
				titles.optString(key).takeIf { it.isNotEmpty() }?.let(::add)
			}
		}
	}

	private fun buildDescription(entry: JSONObject, code: String): String? {
		val builder = StringBuilder()
		val rows = ArrayList<Pair<String, String>>()
		if (code.isNotEmpty()) rows += "番号" to code
		entry.optString("releaseDate").takeIf { it.isNotEmpty() }?.let { rows += "发售日" to it }
		if (entry.optInt("durationMinutes") > 0) rows += "时长" to "${entry.optInt("durationMinutes")} 分钟"
		if (entry.optInt("score") > 0) rows += "战力积分" to entry.optInt("score").toString()
		val scope = when (entry.optString("scope")) {
			"uncensored" -> "无码"
			"fc2" -> "FC2"
			else -> "有码"
		}
		rows += "制式" to scope
		if (entry.optBoolean("hasSub")) rows += "字幕" to "中文字幕"
		if (entry.optBoolean("hasLtx")) rows += "破解" to "LTX"
		entry.optJSONObject("maker")?.optString("name")?.takeIf { it.isNotEmpty() }?.let { rows += "片商" to it }
		entry.optJSONArray("directors").orEmpty().firstOrNull()?.let { director ->
			(director as? JSONObject)?.optString("name")?.takeIf { it.isNotEmpty() }?.let { rows += "导演" to it }
		}
		val actors = entry.optJSONArray("actors").orEmpty().mapNotNull { actor ->
			(actor as? JSONObject)?.let { it.optString("zh").ifEmpty { it.optString("name") } }
				?.takeIf { it.isNotEmpty() }
		}
		if (actors.isNotEmpty()) rows += "女优" to actors.joinToString("、")
		val categories = entry.optJSONArray("categories").orEmpty().map { it.toString() }.filter { it.isNotEmpty() }
		if (categories.isNotEmpty()) rows += "分类" to categories.joinToString("、")
		entry.optJSONArray("magnets").orEmpty().count { (it as? JSONObject)?.optBoolean("isEd2k") == true }
			.takeIf { it > 0 }?.let { rows += "eD2k" to "$it 条，见文末" }
		rows.forEach { (name, value) ->
			builder.append("<b>").append(name).append("</b>：").append(value.escapeHtml()).append("<br>")
		}
		val ed2kLinks = entry.optJSONArray("magnets").orEmpty().mapNotNull { magnet ->
			(magnet as? JSONObject)?.takeIf { it.optBoolean("isEd2k") }?.optString("magnet")
		}.filter { it.startsWith("ed2k:") }
		if (ed2kLinks.isNotEmpty()) {
			builder.append("<br><b>eD2k 链接</b>（App 不支持该协议，请复制后用 eD2k 下载器打开）：<br>")
			ed2kLinks.forEach { link ->
				builder.append("<code>").append(link.escapeHtml()).append("</code><br>")
			}
		}
		builder.append("<br><a href=\"https://").append(domain).append("/").append(locale)
			.append("/videos/").append(entry.optInt("id")).append("/\">在站点查看</a>")
		return builder.toString()
	}

	// endregion

	private fun String.escapeHtml(): String = this
		.replace("&", "&amp;")
		.replace("<", "&lt;")
		.replace(">", "&gt;")

	internal companion object {
		internal const val PAGE_SIZE = 20

		private const val DEFAULT_LOCALE = "zh-hans"

		private val LOCALES = setOf("zh-hans", "en")

		private const val CHUNK_SIZE = 250

		private const val MAX_CACHED_CHUNKS = 4

		internal const val KEY_SCOPE = "scope"
		internal const val KEY_LTX = "ltx:1"
		internal const val KEY_SUB = "sub:1"
		internal const val KEY_CATEGORY = "cat"
		internal const val KEY_CATEGORY_NAME = "name"
		internal const val KEY_MAKER = "maker"
		internal const val KEY_PICK = "pick"
		internal const val PICK_CATEGORY = "cat"
		internal const val PICK_YEAR = "year"

		/** 探索页的分类维度到中文标题，顺序与站点 tab 一致。 */
		private val LINKED_DIMENSIONS = listOf(
			"题材" to "theme",
			"角色" to "role",
			"行为" to "action",
			"身材" to "body",
			"穿着" to "outfit",
			"癖好" to "fetish",
			"场景" to "scene",
		)

		/** `/pick/` 的 13 个题材方向（slug 与站点一致）。 */
		private val PICK_CATEGORIES = linkedMapOf(
			"big-breasts" to "巨乳",
			"married-woman" to "人妻少妇",
			"nympho" to "痴女主动",
			"creampie" to "中出",
			"beautiful-girl" to "美少女",
			"mature-woman" to "熟女",
			"uniform-ol" to "制服·职场",
			"body-fetish" to "美乳·美腿",
			"amateur" to "素人自拍",
			"drama" to "剧情·纯爱",
			"squirt" to "潮吹",
			"cowgirl" to "女上位",
			"group-sex" to "多人群交",
		)

		private val PICK_YEARS: IntRange = 2008..2026

		/**
		 * 站点搜索的归一化规则（取自 `/search` 的前端脚本）：
		 * NFKC、小写、去掉空白与 `_`/`-`。
		 */
		internal fun normalizeSearch(value: String): String {
			val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
			val builder = StringBuilder(normalized.length)
			normalized.forEach { char ->
				if (!char.isWhitespace() && char != '_' && char != '-') builder.append(char)
			}
			return builder.toString()
		}

		/** mulberry32 + Fisher-Yates，与站点 `sort=random` 的洗牌一致，保证分页稳定。 */
		internal fun shuffleDeterministic(values: IntArray, seed: Long): IntArray {
			val result = values.copyOf()
			var state = seed.toInt()
			fun nextFloat(): Double {
				state += 0x6D2B79F5
				var t = state
				t = (t xor (t ushr 15)) * (t or 1)
				t = t xor (t + (t xor (t ushr 7)) * (t or 61))
				return ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL) / 4294967296.0
			}
			for (index in result.size - 1 downTo 1) {
				val target = (nextFloat() * (index + 1)).toInt()
				val swap = result[index]
				result[index] = result[target]
				result[target] = swap
			}
			return result
		}

		internal fun formatSize(bytes: Long): String {
			if (bytes <= 0L) return "未知大小"
			val gb = bytes / 1024.0 / 1024.0 / 1024.0
			if (gb >= 1.0) return String.format(Locale.US, "%.2f GB", gb)
			val mb = bytes / 1024.0 / 1024.0
			return String.format(Locale.US, "%.0f MB", mb)
		}
	}
}

/** 软引用缓存的 SuspendLazy，构造时不需要协程上下文。 */
private fun <T : Any> suspendLazily(initializer: suspend () -> T): SuspendLazy<T> =
	org.skepsun.kototoro.parsers.util.suspendlazy.suspendLazy(soft = true, initializer = initializer)

private fun org.json.JSONArray?.orEmpty(): org.json.JSONArray = this ?: EMPTY_JSON_ARRAY

private val EMPTY_JSON_ARRAY = org.json.JSONArray()
