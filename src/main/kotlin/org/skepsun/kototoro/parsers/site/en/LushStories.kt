package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.NovelChapterContent
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.addBrowserClientHints
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * Lush Stories 解析器。
 *
 * 站点协议要点：
 * - 列表和搜索共用 `/stories` 服务端页面；分类筛选走 `/stories/{category}` 路径，标签走 `tag` 查询参数。
 * - 列表卡片只有文字信息，没有可用封面；轮播推荐区的 `article` 父级带 `relative` 类，需要跳过。
 * - 音频故事不一定有独立的 `audio` 路径，部分卡片通过 footer 的 `?category=audio` 徽标标记，同样需要跳过。
 * - 每篇故事在站点上就是单章内容，详情页的 `#story-body` 同时兼容 `<p>` 与 `<br>` 排版。
 * - 站点匿名即可阅读全部公开故事，登录只用于收藏、评论和投稿，因此不实现登录认证。
 */
@ContentSourceParser("LUSHSTORIES", "Lush Stories", "en", type = ContentType.HENTAI_NOVEL)
internal class LushStories(context: ContentLoaderContext) : PagedContentParser(
	context = context,
	source = ContentParserSource.LUSHSTORIES,
	pageSize = PAGE_SIZE,
) {

	override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(DEFAULT_DOMAIN)

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.NEWEST,
		SortOrder.RELEVANCE,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val defaultSortOrder: SortOrder = SortOrder.NEWEST

	override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
		isMultipleTagsSupported = false,
		isTagsExclusionSupported = false,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isYearSupported = false,
		isYearRangeSupported = false,
		isOriginalLocaleSupported = false,
		isAuthorSearchSupported = false,
	)

	private val filterOptionsMutex = Mutex()

	@Volatile
	private var cachedFilterOptions: FilterOptionsCache? = null

	internal var cacheClock: () -> Long = System::currentTimeMillis

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", config[userAgentKey])
		.add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
		.add("Accept-Language", "en-US,en;q=0.9")
		.add("Upgrade-Insecure-Requests", "1")
		.addBrowserClientHints(config[userAgentKey])
		.build()

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: ContentListFilter,
	): List<Content> {
		if (page < 1) {
			return emptyList()
		}
		val url = buildListUrl(page, order, filter)
		val response = try {
			webClient.httpGet(url, getRequestHeaders())
		} catch (e: NotFoundException) {
			if (page > 1) {
				return emptyList()
			}
			throw e
		}
		response.use { res ->
			if (page > 1) {
				val finalPage = res.request.url.queryParameter("page")?.toIntOrNull()
				if (finalPage != page) {
					return emptyList()
				}
			}
			val doc = res.parseHtml()
			if (page > 1) {
				val activePage = parseActivePage(doc)
				val maxPage = parseMaxPage(doc)
				if (activePage != null && activePage != page) {
					return emptyList()
				}
				if (maxPage != null && page > maxPage) {
					return emptyList()
				}
			}
			val list = parseList(doc)
			if (page == 1 && list.isEmpty() && !isNoResultsPage(doc) && !hasListStructure(doc)) {
				throw ParseException("LushStories: story list is missing", url)
			}
			return list
		}
	}

	override suspend fun getDetails(manga: Content): Content {
		val path = resolveDetailPath(manga)
		val url = "https://$domain$path"
		val doc = fetchDocument(url)
		val title = cleanText(doc.selectFirst("h1")?.text()).ifEmpty { manga.title }
		val description = cleanText(doc.selectFirst("meta[name=description]")?.attr("content"))
			.ifEmpty { manga.description.orEmpty() }
			.takeIf { it.isNotEmpty() }
		val authors = LinkedHashSet<String>()
		for (anchor in doc.select("a[href]")) {
			val profilePath = toSitePath(anchor.attr("href")) ?: continue
			if (!PROFILE_PATH_REGEX.matches(profilePath)) {
				continue
			}
			extractProfileName(anchor, preferAriaLabel = true)?.let { authors += it }
		}
		val resolvedAuthors = authors.ifEmpty { manga.authors }
		val tags = parseDetailTags(doc, path)
		val chapter = ContentChapter(
			id = generateUid(path),
			title = title,
			number = 1f,
			volume = 0,
			url = path,
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = source,
		)
		return manga.copy(
			title = title,
			description = description ?: manga.description,
			coverUrl = null,
			largeCoverUrl = null,
			authors = resolvedAuthors,
			tags = tags.ifEmpty { manga.tags },
			contentRating = ContentRating.ADULT,
			chapters = listOf(chapter),
			source = source,
		)
	}

	override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
		val path = resolveContentPath(chapter.url, chapter.url)
		val url = "https://$domain$path"
		val doc = fetchDocument(url)
		val title = cleanText(chapter.title).ifEmpty {
			cleanText(doc.selectFirst("h1")?.text()).ifEmpty { "Lush Stories" }
		}
		val root = doc.getElementById("story-body")
			?: doc.selectFirst("#story-body")
			?: throw ParseException("LushStories: story body is missing", url)
		val scopes = root.select("div.story-body").ifEmpty { listOf(root) }
		val builder = ParagraphBuilder()
		for (scope in scopes) {
			val preLine = scope.hasClass("whitespace-pre-line")
			for (child in scope.childNodes()) {
				collectParagraphs(child, preLine, builder)
			}
			builder.breakParagraph()
		}
		if (builder.paragraphs.isEmpty()) {
			throw ParseException("LushStories: story body is empty", url)
		}
		val html = buildChapterHtml(title, builder.paragraphs)
		return NovelChapterContent(html = html)
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		val content = getChapterContent(chapter)
			?: throw ParseException("LushStories: chapter content is missing", chapter.url)
		return listOf(
			ContentPage(
				id = generateUid(chapter.url),
				url = content.html.toDataUrl(),
				preview = null,
				source = source,
			),
		)
	}

	override suspend fun getPageUrl(page: ContentPage): String = page.url

	override suspend fun getFilterOptions(): ContentListFilterOptions {
		val now = cacheClock()
		val currentDomain = domain
		cachedFilterOptions?.let { cache ->
			if (cache.domain == currentDomain && now - cache.loadedAt <= FILTER_OPTIONS_TTL_MS) {
				return cache.options
			}
		}
		return filterOptionsMutex.withLock {
			val lockedNow = cacheClock()
			val lockedDomain = domain
			cachedFilterOptions?.let { cache ->
				if (cache.domain == lockedDomain && lockedNow - cache.loadedAt <= FILTER_OPTIONS_TTL_MS) {
					return@withLock cache.options
				}
			}
			val options = loadFilterOptions(lockedDomain)
			cachedFilterOptions = FilterOptionsCache(
				domain = lockedDomain,
				loadedAt = cacheClock(),
				options = options,
			)
			options
		}
	}

	private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
		val route = resolveRoute(filter)
		val keyword = filter.query?.trim().orEmpty()
		val path = if (route.categorySlug == null) {
			BASE_PATH
		} else {
			"$BASE_PATH/${route.categorySlug}"
		}
		val params = ArrayList<String>()
		if (keyword.isNotEmpty()) {
			params += "keywords=${encodeQueryValue(keyword)}"
		}
		if (route.tag != null) {
			params += "tag=${encodeQueryValue(route.tag)}"
		}
		params += "sort=${sortSlug(order)}"
		params += "per_page=$pageSize"
		params += "page=$page"
		return "https://$domain$path?${params.joinToString("&")}"
	}

	private fun resolveRoute(filter: ContentListFilter): ListRoute {
		val contextUrl = "https://$domain$BASE_PATH"
		if (filter.tagsExclude.isNotEmpty()) {
			throw ParseException("LushStories: tag exclusion is not supported", contextUrl)
		}
		if (filter.tags.size > 1) {
			throw ParseException("LushStories: only one category or tag is supported", contextUrl)
		}
		val tag = filter.tags.firstOrNull() ?: return ListRoute()
		val key = tag.key
		val separator = key.indexOf(':')
		if (separator <= 0) {
			throw ParseException("LushStories: invalid filter key: $key", contextUrl)
		}
		val prefix = key.substring(0, separator)
		val rawValue = key.substring(separator + 1)
		return when (prefix) {
			CATEGORY_PREFIX_WITHOUT_COLON -> {
				if (!SLUG_REGEX.matches(rawValue) || rawValue !in GENRE_CATEGORY_TITLES) {
					throw ParseException("LushStories: unsupported category filter: $rawValue", contextUrl)
				}
				ListRoute(categorySlug = rawValue)
			}
			TAG_PREFIX_WITHOUT_COLON -> {
				val tagValue = rawValue.trim()
				if (tagValue.isEmpty() || tagValue.any { it.isISOControl() }) {
					throw ParseException("LushStories: invalid tag filter: $rawValue", contextUrl)
				}
				ListRoute(tag = tagValue)
			}
			else -> throw ParseException("LushStories: unknown filter key: $key", contextUrl)
		}
	}

	private fun parseList(doc: Document): List<Content> {
		val result = ArrayList<Content>()
		val seen = HashSet<String>()
		for (article in mainListArticles(doc)) {
			if (isAudioBadgeArticle(article)) {
				continue
			}
			val content = parseListItem(article) ?: continue
			if (seen.add(content.url)) {
				result += content
			}
		}
		return result
	}

	private fun parseListItem(article: Element): Content? {
		var path: String? = null
		var title = ""
		for (anchor in article.select("a[href]")) {
			val candidatePath = normalizeStoryPath(anchor.attr("href")) ?: continue
			val candidateTitle = cleanText(anchor.attr("title"))
				.ifEmpty { cleanText(anchor.text()) }
				.ifEmpty { cleanText(anchor.attr("aria-label")) }
			if (candidateTitle.isEmpty()) {
				continue
			}
			path = candidatePath
			title = candidateTitle
			break
		}
		val storyPath = path ?: return null
		val category = categoryFromContentPath(storyPath) ?: return null
		val author = parseCardAuthor(article)
		return Content(
			id = generateUid(storyPath),
			title = title,
			altTitles = emptySet(),
			url = storyPath,
			publicUrl = storyPath.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = null,
			tags = parseCardTags(article, category),
			state = null,
			authors = author?.let { setOf(it) } ?: emptySet(),
			description = parseCardDescription(article),
			source = source,
		)
	}

	private fun parseCardAuthor(article: Element): String? {
		val anchors = ArrayList<Element>()
		anchors.addAll(article.select("header a[href^=\"/profile/\"]"))
		for (anchor in article.select("a[href]")) {
			val path = toSitePath(anchor.attr("href")) ?: continue
			if (PROFILE_PATH_REGEX.matches(path)) {
				anchors.add(anchor)
			}
		}
		val distinctAnchors = anchors.distinct()
		return distinctAnchors.firstNotNullOfOrNull(::extractProfileText)
			?: distinctAnchors.firstNotNullOfOrNull(::extractProfileAria)
			?: distinctAnchors.firstNotNullOfOrNull(::extractProfilePath)
	}

	private fun extractProfileName(anchor: Element, preferAriaLabel: Boolean): String? {
		val aria = extractProfileAria(anchor)
		val text = extractProfileText(anchor)
		val path = extractProfilePath(anchor)
		return if (preferAriaLabel) {
			aria ?: text ?: path
		} else {
			text ?: aria ?: path
		}
	}

	private fun extractProfileText(anchor: Element): String? = cleanText(anchor.text())
		.replace(WRITTEN_BY_REGEX, "")
		.trim()
		.takeIf { it.isNotEmpty() }

	private fun extractProfileAria(anchor: Element): String? = cleanText(anchor.attr("aria-label"))
		.takeIf { it.isNotEmpty() }

	private fun extractProfilePath(anchor: Element): String? = toSitePath(anchor.attr("href"))
		?.let { PROFILE_PATH_REGEX.matchEntire(it)?.groupValues?.get(1) }
		?.let(::decodePathSegment)
		?.takeIf { it.isNotEmpty() }

	private fun parseCardDescription(article: Element): String? {
		val excerpt = cleanText(article.selectFirst("p")?.text())
		if (excerpt.isNotEmpty() && !PLACEHOLDER_REGEX.containsMatchIn(excerpt)) {
			return excerpt
		}
		val subtitle = cleanText(article.selectFirst("em")?.text())
		if (subtitle.isNotEmpty() && !PLACEHOLDER_REGEX.containsMatchIn(subtitle)) {
			return subtitle
		}
		return null
	}

	private fun parseCardTags(article: Element, category: String): Set<ContentTag> {
		val tags = LinkedHashSet<ContentTag>()
		val keys = HashSet<String>()
		val categoryTitle = findCardCategoryTitle(article, category)
		val categoryKey = "$CATEGORY_PREFIX$category"
		if (keys.add(categoryKey)) {
			tags += ContentTag(categoryTitle, categoryKey, source)
		}
		for (anchor in article.select("a[href]")) {
			val tagValue = parseTagValue(anchor.attr("href")) ?: continue
			val key = "$TAG_PREFIX$tagValue"
			if (!keys.add(key)) {
				continue
			}
			val title = cleanText(anchor.text()).trimStart('#').trim().ifEmpty { tagValue }
			tags += ContentTag(title, key, source)
		}
		return tags
	}

	private fun findCardCategoryTitle(article: Element, category: String): String {
		for (anchor in article.select("footer a[href]")) {
			if (parseStoryCategorySlug(anchor.attr("href")) == category) {
				val title = cleanText(anchor.text())
				if (title.isNotEmpty()) {
					return title
				}
			}
		}
		for (anchor in article.select("a[href]")) {
			if (parseStoryCategorySlug(anchor.attr("href")) == category) {
				val title = cleanText(anchor.text())
				if (title.isNotEmpty()) {
					return title
				}
			}
		}
		return GENRE_CATEGORY_TITLES[category] ?: titleCaseSlug(category)
	}

	private fun parseDetailTags(doc: Document, path: String): Set<ContentTag> {
		val category = categoryFromContentPath(path) ?: return emptySet()
		val tags = LinkedHashSet<ContentTag>()
		val keys = HashSet<String>()
		val categoryTitle = findDetailCategoryTitle(doc, category)
		val categoryKey = "$CATEGORY_PREFIX$category"
		if (keys.add(categoryKey)) {
			tags += ContentTag(categoryTitle, categoryKey, source)
		}
		for (anchor in doc.select("a[href]")) {
			val tagValue = parseTagValue(anchor.attr("href")) ?: continue
			val key = "$TAG_PREFIX$tagValue"
			if (!keys.add(key)) {
				continue
			}
			val title = cleanText(anchor.text()).trimStart('#').trim().ifEmpty { tagValue }
			tags += ContentTag(title, key, source)
		}
		return tags
	}

	private fun findDetailCategoryTitle(doc: Document, category: String): String {
		for (anchor in doc.select("a[href]")) {
			if (parseStoryCategorySlug(anchor.attr("href")) == category) {
				val title = cleanText(anchor.text())
				if (title.isNotEmpty()) {
					return title
				}
			}
		}
		return GENRE_CATEGORY_TITLES[category] ?: titleCaseSlug(category)
	}

	private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
		val url = "https://$currentDomain$BASE_PATH"
		val doc = fetchDocument(url)
		val categories = LinkedHashSet<ContentTag>()
		for (anchor in doc.select("a[href]")) {
			val slug = parseStoryCategorySlug(anchor.attr("href")) ?: continue
			if (slug !in GENRE_CATEGORY_TITLES) {
				continue
			}
			if (categories.size >= MAX_FILTER_CATEGORIES) {
				break
			}
			val title = cleanText(anchor.text()).ifEmpty { GENRE_CATEGORY_TITLES[slug] ?: slug }
			categories += ContentTag(title, "$CATEGORY_PREFIX$slug", source)
		}
		if (categories.isEmpty()) {
			throw ParseException("LushStories: filter categories are missing", url)
		}
		val tags = LinkedHashSet<ContentTag>()
		val seenTagKeys = HashSet<String>()
		for (article in mainListArticles(doc)) {
			if (isAudioBadgeArticle(article)) {
				continue
			}
			for (anchor in article.select("a[href]")) {
				if (categories.size + tags.size >= MAX_FILTER_OPTIONS) {
					break
				}
				val tagValue = parseTagValue(anchor.attr("href")) ?: continue
				val key = "$TAG_PREFIX$tagValue"
				if (!seenTagKeys.add(key)) {
					continue
				}
				val title = cleanText(anchor.text()).trimStart('#').trim().ifEmpty { tagValue }
				tags += ContentTag(title, key, source)
			}
			if (categories.size + tags.size >= MAX_FILTER_OPTIONS) {
				break
			}
		}
		val allTags = LinkedHashSet<ContentTag>()
		allTags += categories
		allTags += tags
		val groups = buildList {
			add(ContentTagGroup("Categories", categories, isExclusive = true))
			if (tags.isNotEmpty()) {
				add(ContentTagGroup("Tags", tags, isExclusive = true))
			}
		}
		return ContentListFilterOptions(
			availableTags = allTags,
			tagGroups = groups,
			availableContentRating = EnumSet.of(ContentRating.ADULT),
			availableContentTypes = EnumSet.of(ContentType.HENTAI_NOVEL),
		)
	}

	private suspend fun fetchDocument(url: String): Document =
		webClient.httpGet(url, getRequestHeaders()).parseHtml()

	private fun resolveDetailPath(manga: Content): String {
		val contextUrl = manga.publicUrl.ifBlank { "https://$domain$BASE_PATH" }
		val candidates = listOf(manga.url, manga.publicUrl)
			.map { it.trim() }
			.filter { it.isNotEmpty() }
		for (candidate in candidates) {
			val sitePath = toSitePath(candidate) ?: continue
			val match = CONTENT_PATH_REGEX.matchEntire(sitePath) ?: continue
			return validateContentPath(match, contextUrl)
		}
		throw ParseException("LushStories: invalid story url: ${manga.url}", contextUrl)
	}

	private fun resolveContentPath(rawUrl: String, contextUrl: String): String {
		val sitePath = toSitePath(rawUrl)
			?: throw ParseException("LushStories: invalid chapter url: $rawUrl", contextUrl)
		val match = CONTENT_PATH_REGEX.matchEntire(sitePath)
			?: throw ParseException("LushStories: invalid chapter url: $rawUrl", contextUrl)
		return validateContentPath(match, contextUrl)
	}

	private fun validateContentPath(match: MatchResult, contextUrl: String): String {
		val category = match.groupValues[1].lowercase()
		if (category !in GENRE_CATEGORY_TITLES) {
			throw ParseException("LushStories: unsupported story category: $category", contextUrl)
		}
		return "$BASE_PATH/$category/${match.groupValues[2].lowercase()}"
	}

	private fun normalizeStoryPath(rawHref: String?): String? {
		val path = parseContentPath(toSitePath(rawHref)) ?: return null
		val match = CONTENT_PATH_REGEX.matchEntire(path) ?: return null
		val category = match.groupValues[1].lowercase()
		if (category !in GENRE_CATEGORY_TITLES) {
			return null
		}
		return "$BASE_PATH/$category/${match.groupValues[2].lowercase()}"
	}

	private fun parseContentPath(path: String?): String? {
		val value = path?.trim().orEmpty()
		if (value.isEmpty()) {
			return null
		}
		val match = CONTENT_PATH_REGEX.matchEntire(value) ?: return null
		return "$BASE_PATH/${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
	}

	private fun categoryFromContentPath(path: String): String? =
		CONTENT_PATH_REGEX.matchEntire(path)?.groupValues?.get(1)

	private fun toSitePath(rawUrl: String?): String? {
		val href = rawUrl?.trim().orEmpty()
		if (href.isEmpty()) {
			return null
		}
		return when {
			href.startsWith("/") && !href.startsWith("//") -> {
				href.substringBefore('?').substringBefore('#')
			}
			href.startsWith("//") || href.startsWith("http://") || href.startsWith("https://") -> {
				val absolute = if (href.startsWith("//")) "https:$href" else href
				val parsed = absolute.toHttpUrlOrNull() ?: return null
				if (parsed.scheme != "http" && parsed.scheme != "https") {
					return null
				}
				if (!isSiteHost(parsed.host)) {
					return null
				}
				parsed.encodedPath
			}
			else -> null
		}
	}

	private fun parseStoryCategorySlug(rawUrl: String?): String? {
		val path = toSitePath(rawUrl) ?: return null
		return CATEGORY_PATH_REGEX.matchEntire(path)?.groupValues?.get(1)?.lowercase()
	}

	private fun parseTagValue(rawUrl: String?): String? {
		val value = queryParameter(rawUrl, "tag") ?: return null
		return value.trim().takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
	}

	private fun queryParameter(rawUrl: String?, name: String): String? {
		val query = rawUrl?.trim()
			?.substringAfter('?', "")
			?.substringBefore('#')
			?: return null
		if (query.isEmpty()) {
			return null
		}
		for (part in query.split('&')) {
			val separator = part.indexOf('=')
			val key = if (separator >= 0) part.substring(0, separator) else part
			if (key != name) {
				continue
			}
			val rawValue = if (separator >= 0) part.substring(separator + 1) else ""
			return decodeQueryValue(rawValue)
		}
		return null
	}

	private fun isAudioBadgeArticle(article: Element): Boolean = article.select("a[href]").any { anchor ->
		queryParameter(anchor.attr("href"), "category")?.equals("audio", ignoreCase = true) == true
	}

	private fun mainListArticles(doc: Document): List<Element> = doc.select("article").filter { article ->
		article.parent()?.hasClass("relative") != true
	}

	private fun parseActivePage(doc: Document): Int? {
		val inputValue = doc.selectFirst("input[aria-label=\"Page Number\"]")
			?.attr("value")
			?.trim()
			?.toIntOrNull()
		if (inputValue != null) {
			return inputValue
		}
		return doc.selectFirst("nav [aria-current=page]")
			?.text()
			?.trim()
			?.toIntOrNull()
	}

	private fun parseMaxPage(doc: Document): Int? {
		for (span in doc.select("nav span")) {
			val match = PAGE_OF_REGEX.find(span.text()) ?: continue
			match.groupValues[1].toIntOrNull()?.let { return it }
		}
		for (span in doc.select("span")) {
			val match = PAGE_OF_REGEX.find(span.text()) ?: continue
			match.groupValues[1].toIntOrNull()?.let { return it }
		}
		return null
	}

	private fun isNoResultsPage(doc: Document): Boolean = doc
		.select("span, p, div, section")
		.any { element -> cleanText(element.ownText()).contains(NO_RESULTS_TEXT, ignoreCase = true) }

	private fun hasListStructure(doc: Document): Boolean =
		doc.select("article").isNotEmpty() ||
			doc.select("div").any { it.hasClass("-mt-4") } ||
			doc.selectFirst("nav input[aria-label=\"Page Number\"]") != null ||
			doc.selectFirst("main") != null

	private fun collectParagraphs(node: Node, preLine: Boolean, builder: ParagraphBuilder) {
		when (node) {
			is TextNode -> {
				if (preLine) {
					val normalized = node.wholeText
						.replace("\r\n", "\n")
						.replace('\r', '\n')
					val lines = normalized.split('\n')
					for ((index, line) in lines.withIndex()) {
						if (index > 0) {
							builder.breakParagraph()
						}
						builder.appendNormalized(line)
					}
				} else {
					builder.appendNormalized(node.wholeText)
				}
			}
			is Element -> {
				val tag = node.normalName()
				if (tag in SKIP_TAGS || isHiddenElement(node) || isAdAnchor(node)) {
					return
				}
				if (tag == "br") {
					builder.breakParagraph()
					return
				}
				val isBlock = tag in BLOCK_TAGS
				if (isBlock) {
					builder.breakParagraph()
				}
				val childPreLine = preLine || node.hasClass("whitespace-pre-line") || tag == "pre"
				for (child in node.childNodes()) {
					collectParagraphs(child, childPreLine, builder)
				}
				if (isBlock) {
					builder.breakParagraph()
				}
			}
		}
	}

	private fun isHiddenElement(element: Element): Boolean {
		if (element.hasAttr("hidden")) {
			return true
		}
		if (element.attr("aria-hidden").equals("true", ignoreCase = true)) {
			return true
		}
		val style = WHITESPACE_REGEX.replace(element.attr("style"), "").lowercase()
		if ("display:none" in style || "visibility:hidden" in style) {
			return true
		}
		return "hidden" in element.classNames() || "sr-only" in element.classNames()
	}

	private fun isAdAnchor(element: Element): Boolean {
		if (element.normalName() != "a") {
			return false
		}
		val markers = "${element.className()} ${element.id()}".lowercase()
		if (AD_MARKER_REGEX.containsMatchIn(markers)) {
			return true
		}
		val href = element.attr("href").trim()
		if (href.isEmpty() || href.startsWith("#")) {
			return false
		}
		if (href.startsWith("/") && !href.startsWith("//")) {
			val path = href.substringBefore('?').substringBefore('#')
			return AD_PATH_REGEX.containsMatchIn(path)
		}
		val absolute = if (href.startsWith("//")) "https:$href" else href
		val parsed = absolute.toHttpUrlOrNull() ?: return false
		if (!isSiteHost(parsed.host)) {
			return true
		}
		return AD_PATH_REGEX.containsMatchIn(parsed.encodedPath)
	}

	private fun isSiteHost(host: String): Boolean {
		val normalizedHost = host.lowercase().removePrefix("www.")
		val normalizedDomain = domain.lowercase().removePrefix("www.")
		return host.equals(domain, ignoreCase = true) ||
			normalizedHost == normalizedDomain ||
			normalizedHost == "lushstories.com"
	}

	private fun buildChapterHtml(title: String, paragraphs: List<String>): String = buildString {
		append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>")
		append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"/>")
		append("<title>").append(escapeHtml(title)).append("</title>")
		append("<style>")
		append("body{font-family:sans-serif;line-height:1.6;margin:0 auto;padding:16px;max-width:720px;}")
		append("h1{font-size:1.4em;margin:0 0 1em;}p{margin:0 0 1em;}")
		append("</style></head><body><h1>").append(escapeHtml(title)).append("</h1>")
		for (paragraph in paragraphs) {
			append("<p>").append(escapeHtml(paragraph)).append("</p>")
		}
		append("</body></html>")
	}

	private fun String.toDataUrl(): String {
		val encoded = context.encodeBase64(toByteArray(StandardCharsets.UTF_8))
		return "data:text/html;charset=utf-8;base64,$encoded"
	}

	private fun encodeQueryValue(value: String): String = value.urlEncoded().replace("+", "%20")

	private fun sortSlug(order: SortOrder): String = when (order) {
		SortOrder.NEWEST -> "added"
		SortOrder.RELEVANCE -> "relevance"
		SortOrder.POPULARITY -> "views"
		SortOrder.POPULARITY_WEEK -> "trending"
		SortOrder.RATING -> "score"
		SortOrder.ALPHABETICAL -> "title"
		else -> "added"
	}

	private fun decodeQueryValue(value: String): String? = try {
		URLDecoder.decode(value, StandardCharsets.UTF_8.name())
	} catch (_: IllegalArgumentException) {
		null
	}

	private fun decodePathSegment(value: String): String? = try {
		URLDecoder.decode(value, StandardCharsets.UTF_8.name()).trim()
	} catch (_: IllegalArgumentException) {
		null
	}

	private fun cleanText(value: String?): String = value
		?.replace('\u00A0', ' ')
		?.replace(WHITESPACE_REGEX, " ")
		?.trim()
		.orEmpty()

	private fun escapeHtml(value: String): String = buildString(value.length) {
		for (char in value) {
			when (char) {
				'&' -> append("&amp;")
				'<' -> append("&lt;")
				'>' -> append("&gt;")
				'"' -> append("&quot;")
				else -> append(char)
			}
		}
	}

	private fun titleCaseSlug(slug: String): String = slug
		.split('-')
		.joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }

	private data class ListRoute(
		val categorySlug: String? = null,
		val tag: String? = null,
	)

	private data class FilterOptionsCache(
		val domain: String,
		val loadedAt: Long,
		val options: ContentListFilterOptions,
	)

	private class ParagraphBuilder {
		val paragraphs = ArrayList<String>()
		private val current = StringBuilder()

		fun appendNormalized(raw: String) {
			if (raw.isEmpty()) {
				return
			}
			val normalized = WHITESPACE_REGEX.replace(raw.replace('\u00A0', ' '), " ")
			current.append(normalized)
		}

		fun breakParagraph() {
			val text = WHITESPACE_REGEX.replace(current.toString().replace('\u00A0', ' '), " ").trim()
			if (text.isNotEmpty()) {
				paragraphs += text
			}
			current.setLength(0)
		}
	}

	private companion object {
		const val PAGE_SIZE = 15
		const val DEFAULT_DOMAIN = "www.lushstories.com"
		const val BASE_PATH = "/stories"
		const val CATEGORY_PREFIX = "category:"
		const val TAG_PREFIX = "tag:"
		const val CATEGORY_PREFIX_WITHOUT_COLON = "category"
		const val TAG_PREFIX_WITHOUT_COLON = "tag"
		const val MAX_FILTER_OPTIONS = 120
		const val MAX_FILTER_CATEGORIES = 80
		const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
		const val NO_RESULTS_TEXT = "Sorry, there are no stories that matched the criteria."

		val CONTENT_PATH_REGEX = Regex("""^/stories/([a-z0-9-]+)/([a-z0-9-]+)/?$""")
		val CATEGORY_PATH_REGEX = Regex("""^/stories/([a-z0-9-]+)/?$""")
		val PROFILE_PATH_REGEX = Regex("""^/profile/([^/?#]+)/?$""")
		val SLUG_REGEX = Regex("""^[a-z0-9]+(?:-[a-z0-9]+)*$""")
		val WHITESPACE_REGEX = Regex("""\s+""")
		val PAGE_OF_REGEX = Regex("""\bof\s+(\d{1,9})\b""")
		val WRITTEN_BY_REGEX = Regex("""^written\s+by\s+""", RegexOption.IGNORE_CASE)
		val PLACEHOLDER_REGEX = Regex("""lorem ipsum|sed ut perspiciatis""", RegexOption.IGNORE_CASE)
		val AD_MARKER_REGEX = Regex(
			"""(?:^|[\s_-])(?:ad|ads|advert|advertisement|sponsor|sponsored|promo)(?:$|[\s_-])""",
			RegexOption.IGNORE_CASE,
		)
		val AD_PATH_REGEX = Regex(
			"""(?:^|/)(?:ads?|advert|advertisement|promo|sponsor)(?:/|$)""",
			RegexOption.IGNORE_CASE,
		)

		val SKIP_TAGS = setOf(
			"script",
			"style",
			"iframe",
			"object",
			"embed",
			"form",
			"svg",
			"nav",
			"noscript",
			"template",
			"canvas",
			"video",
			"audio",
			"button",
			"input",
			"select",
			"textarea",
			"ins",
		)

		val BLOCK_TAGS = setOf(
			"p",
			"div",
			"section",
			"article",
			"blockquote",
			"li",
			"ul",
			"ol",
			"h1",
			"h2",
			"h3",
			"h4",
			"h5",
			"h6",
			"tr",
			"table",
			"pre",
		)

		val GENRE_CATEGORY_TITLES: Map<String, String> = linkedMapOf(
			"anal" to "Anal",
			"bdsm" to "BDSM",
			"bisexual" to "Bisexual",
			"cheating" to "Cheating",
			"college-sex" to "College Sex",
			"cross-dressing" to "Cross-dressing",
			"cuckold" to "Cuckold",
			"exhibitionism" to "Exhibitionism",
			"facesitting" to "Facesitting",
			"fantasy-sci-fi" to "Fantasy & Sci-Fi",
			"femdom" to "Femdom",
			"fetish" to "Fetish",
			"first-time" to "First Time",
			"flash-erotica" to "Flash Erotica",
			"gay-male" to "Gay Male",
			"group-sex" to "Group Sex",
			"hardcore" to "Hardcore",
			"historical" to "Historical",
			"horror" to "Horror",
			"humor" to "Humor",
			"incest-fantasy" to "Incest Fantasy",
			"interracial" to "Interracial",
			"lesbian" to "Lesbian",
			"love-stories" to "Love Stories",
			"masturbation" to "Masturbation",
			"mature" to "Mature",
			"medical" to "Medical",
			"microfiction" to "Microfiction",
			"milf" to "MILF",
			"mind-control" to "Mind Control",
			"money" to "Money",
			"monster-sex" to "Monster Sex",
			"novels" to "Novels",
			"occupations" to "Occupations",
			"office-sex" to "Office Sex",
			"oral-sex" to "Oral Sex",
			"outdoor" to "Outdoor",
			"quickie-sex" to "Quickie Sex",
			"reluctance" to "Reluctance",
			"seduction" to "Seduction",
			"spanking" to "Spanking",
			"steampunk" to "Steampunk",
			"straight-sex" to "Straight Sex",
			"strap-on-sex" to "Strap-On Sex",
			"supernatural" to "Supernatural",
			"swingers" to "Swingers",
			"taboo" to "Taboo",
			"teen" to "Teen",
			"threesomes" to "Threesomes",
			"toys" to "Toys",
			"trans" to "Trans",
			"true" to "True",
			"uniform" to "Uniform",
			"voyeur" to "Voyeur",
			"watersports" to "Watersports",
			"wife-lovers" to "Wife Lovers",
		)
	}
}
