package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * CamwhoresBay 录播解析器。
 *
 * 站点结构（KVS）：
 * - 地区录播与关键字搜索共用 `/search/<keyword>/`，异步分页使用 `list_videos_videos_list_search_result`；
 * - 分类、标签和模特使用 `/categories/<slug>/`、`/tags/<slug>/`、`/models/<slug>/`，
 *   每页 35 条，异步分页使用 `list_videos_common_videos_list`；
 * - 详情页把播放地址放在内联 `var flashvars = {...}` 中，包含 360p / 480p 两档 MP4；
 * - 站内搜索侧栏只提供分类（`category_ids`）筛选，可与关键字组合。
 *
 * 登录：公开视频无需登录即可完整播放；私有视频需要站点账号且只对会员开放。
 * 未验证到稳定的登录态判定方式与真实账号，因此不实现登录，也不绕过私有视频权限限制。
 */
@ContentSourceParser("CAMWHORESBAY", "CamwhoresBay", type = ContentType.HENTAI_VIDEO)
internal class CamwhoresBay(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.CAMWHORESBAY, pageSize = PAGE_SIZE, searchPageSize = SEARCH_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.camwhoresbay.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    // 地区录播/关键字搜索默认按 Most Relevant 排序。
    override val defaultSortOrder: SortOrder = SortOrder.RELEVANCE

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
    private var filterOptionsCache: CachedFilterOptions? = null

    private val categoryIdsMutex = Mutex()

    @Volatile
    private var categoryIdsCache: CategoryIdsCache? = null

    private val paginationCache = ConcurrentHashMap<String, CachedPagination>()

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "https://$domain/")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val cached = filterOptionsCache
        if (cached != null && cached.domain == currentDomain &&
            System.currentTimeMillis() - cached.loadedAt <= FILTER_OPTIONS_TTL_MS
        ) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val lockedCache = filterOptionsCache
            if (lockedCache != null && lockedCache.domain == currentDomain &&
                System.currentTimeMillis() - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val feedUrl = "https://$domain/search/$DEFAULT_FEED/"
        val feedDoc = webClient.httpGet(feedUrl, getRequestHeaders()).parseHtml()
        val categories = parseCategories(feedDoc)
        if (categories.isEmpty()) {
            throw ParseException("CamwhoresBay: category filters not found", feedUrl)
        }
        val categoryIds = parseCategoryIds(feedDoc).filterValues { it.isNotEmpty() }
        if (categoryIds.isNotEmpty()) {
            categoryIdsCache = CategoryIdsCache(domain, categoryIds, System.currentTimeMillis())
        }
        val modelsUrl = "https://$domain/models/"
        val modelsDoc = webClient.httpGet(modelsUrl, getRequestHeaders()).parseHtml()
        val models = parseModels(modelsDoc)
        if (models.isEmpty()) {
            throw ParseException("CamwhoresBay: model filters not found", modelsUrl)
        }

        val feedTags = FEED_SLUGS.map { slug ->
            ContentTag(feedTitle(slug), "feed:$slug", source)
        }
        val categoryTags = categories.map { (slug, title) ->
            ContentTag(title, "category:$slug", source)
        }
        val modelTags = models
        val availableTags = LinkedHashSet<ContentTag>()
        availableTags.addAll(feedTags)
        availableTags.addAll(categoryTags)
        availableTags.addAll(modelTags)

        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = listOf(
                ContentTagGroup("Regional feeds", feedTags.toSet()),
                ContentTagGroup("Categories", categoryTags.toSet()),
                ContentTagGroup("Models", modelTags.toSet()),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    private fun parseCategories(doc: Document): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        doc.select("input[type=checkbox][name*=category_ids]").forEach { input ->
            val id = input.attr("value").trim()
            val name = input.attr("id").removePrefix("category_filter_")
            val label = input.nextElementSibling()?.text()?.trim().orEmpty()
            val text = label.ifEmpty { doc.selectFirst("label[for=${name}]")?.text()?.trim().orEmpty() }
            if (text.isNotEmpty()) {
                val slug = slugify(text)
                if (slug.isNotEmpty() && id.isNotEmpty()) {
                    result.putIfAbsent(slug, text)
                }
            }
        }
        if (result.isNotEmpty()) {
            return result
        }
        doc.select("#list_categories_categories_list_items a.item[href*=/categories/]").forEach { link ->
            val slug = extractPathSlug(link.attr("href"), "/categories/") ?: return@forEach
            val title = link.selectFirst("p.title")?.text()?.trim().orEmpty()
                .ifEmpty { link.attr("title").trim() }
                .ifEmpty { slug.replace('-', ' ') }
            result.putIfAbsent(slug, title)
        }
        return result
    }

    private fun parseModels(doc: Document): List<ContentTag> {
        val result = ArrayList<ContentTag>()
        val seen = HashSet<String>()
        doc.select("#list_models_models_list_items a.item[href*=/models/]").forEach { link ->
            val slug = extractPathSlug(link.attr("href"), "/models/") ?: return@forEach
            if (!seen.add(slug)) {
                return@forEach
            }
            val title = link.selectFirst("strong.title")?.text()?.trim().orEmpty()
                .ifEmpty { link.selectFirst("p.title")?.text()?.trim().orEmpty() }
                .ifEmpty { link.attr("title").trim() }
                .ifEmpty { slug.replace('-', ' ') }
            result += ContentTag(title, "model:$slug", source)
        }
        return result
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) {
            return emptyList()
        }
        val resolvedFilter = resolveFilter(filter)
        val route = buildRoute(page, order, resolvedFilter)
        val cached = paginationCache[route.cacheKey]
        if (cached != null && isPaginationFresh(cached) && page > cached.lastPage) {
            return emptyList()
        }
        val doc = webClient.httpGet(route.url, getRequestHeaders()).parseHtml()
        return parseListPage(doc, route.url, page, route.cacheKey)
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        return buildRoute(page, order, filter).url
    }

    private suspend fun resolveFilter(filter: ContentListFilter): ContentListFilter {
        val query = filter.query?.trim().orEmpty()
        val tag = parseSingleFilterTag(filter)
        if (tag != null && tag.kind == FilterKind.CATEGORY && query.isNotEmpty() && tag.id == null) {
            val id = resolveCategoryId(tag.slug)
            val resolvedTag = ContentTag(tag.title ?: tag.slug, "category:${tag.slug}", source)
            // 通过 FilterTag 传递解析后的 ID，不修改调用方传入的 filter。
            return filter.copy(tags = setOf(resolvedTag), query = query)
        }
        return if (query != filter.query) filter.copy(query = query) else filter
    }

    private fun buildRoute(page: Int, order: SortOrder, filter: ContentListFilter): ListRoute {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        val tag = parseSingleFilterTag(filter)
        validateOrder(order)

        if (query.isNotEmpty()) {
            if (tag != null && tag.kind != FilterKind.CATEGORY) {
                throw ParseException(
                    "CamwhoresBay: keyword search only supports category filters, not ${tag.kind.name.lowercase()} '${tag.slug}'",
                    "https://$domain/search/${encodeSearchQuery(query)}/",
                )
            }
            if (tag != null && tag.id == null) {
                throw ParseException(
                    "CamwhoresBay: failed to resolve category filter ID '${tag.slug}'",
                    "https://$domain/search/${encodeSearchQuery(query)}/",
                )
            }
            return buildSearchRoute(
                page = safePage,
                query = query,
                categoryId = tag?.id,
                sort = searchSort(order),
            )
        }

        if (tag == null) {
            return buildSearchRoute(
                page = safePage,
                query = DEFAULT_FEED,
                categoryId = null,
                sort = searchSort(order),
            )
        }
        return when (tag.kind) {
            FilterKind.FEED -> buildSearchRoute(
                page = safePage,
                query = tag.slug,
                categoryId = null,
                sort = searchSort(order),
            )
            FilterKind.CATEGORY, FilterKind.MODEL, FilterKind.TAG -> {
                val basePath = when (tag.kind) {
                    FilterKind.CATEGORY -> "/categories/${tag.slug}/"
                    FilterKind.MODEL -> "/models/${tag.slug}/"
                    FilterKind.TAG -> "/tags/${tag.slug}/"
                    FilterKind.FEED -> error("unreachable")
                }
                val commonSort = commonSort(order)
                val baseUrl = "https://$domain$basePath"
                val sortParam = commonSort.ifEmpty { DEFAULT_COMMON_SORT }
                val cacheKey = "$domain|common|$basePath|sort=$sortParam"
                if (safePage <= 1) {
                    val url = if (commonSort.isEmpty()) baseUrl else "$baseUrl?sort_by=$commonSort"
                    ListRoute(url, cacheKey)
                } else {
                    val pageText = safePage.toString().padStart(2, '0')
                    val url = "$baseUrl?mode=async&function=get_block&block_id=$COMMON_BLOCK_ID" +
                        "&sort_by=$sortParam&from=$pageText"
                    ListRoute(url, cacheKey)
                }
            }
        }
    }

    private fun buildSearchRoute(
        page: Int,
        query: String,
        categoryId: String?,
        sort: String,
    ): ListRoute {
        val basePath = "/search/${encodeSearchQuery(query)}/"
        val baseUrl = "https://$domain$basePath"
        val cacheKey = "$domain|search|$basePath|q=$query|category=${categoryId.orEmpty()}|sort=$sort"
        if (page > 1) {
            val from = page.toString().padStart(2, '0')
            val url = "$baseUrl?mode=async&function=get_block&block_id=$SEARCH_BLOCK_ID" +
                "&q=${query.urlEncoded()}" +
                "&category_ids=${categoryId.orEmpty()}" +
                "&sort_by=$sort" +
                "&from_videos=$from&from_albums=$from"
            return ListRoute(url, cacheKey)
        }
        val params = ArrayList<String>()
        if (!categoryId.isNullOrEmpty()) {
            params += "category_ids=$categoryId"
        }
        if (sort.isNotEmpty()) {
            params += "sort_by=$sort"
        }
        val url = if (params.isEmpty()) baseUrl else "$baseUrl?${params.joinToString("&")}"
        return ListRoute(url, cacheKey)
    }

    private fun searchSort(order: SortOrder): String = when (order) {
        SortOrder.RELEVANCE -> ""
        SortOrder.NEWEST -> "post_date"
        SortOrder.POPULARITY -> "video_viewed"
        SortOrder.RATING -> "rating"
        else -> throw ParseException("CamwhoresBay: unsupported sort order $order", "https://$domain/")
    }

    private fun commonSort(order: SortOrder): String = when (order) {
        SortOrder.RELEVANCE -> ""
        SortOrder.NEWEST -> "post_date"
        SortOrder.POPULARITY -> "video_viewed"
        SortOrder.RATING -> "rating"
        else -> throw ParseException("CamwhoresBay: unsupported sort order $order", "https://$domain/")
    }

    private fun validateOrder(order: SortOrder) {
        if (order !in availableSortOrders) {
            throw ParseException("CamwhoresBay: unsupported sort order $order", "https://$domain/")
        }
    }

    private fun parseSingleFilterTag(filter: ContentListFilter): FilterTag? {
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException(
                "CamwhoresBay: tag exclusion is not supported",
                "https://$domain/",
            )
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "CamwhoresBay: multiple tags are not supported",
                "https://$domain/",
            )
        }
        val tag = filter.tags.firstOrNull() ?: return null
        return parseFilterTag(tag)
    }

    private fun parseFilterTag(tag: ContentTag): FilterTag {
        val key = tag.key.trim()
        val separator = key.indexOf(':')
        if (separator <= 0 || separator == key.lastIndex) {
            throw invalidTagException(key)
        }
        val prefix = key.substring(0, separator)
        val slug = key.substring(separator + 1)
        val kind = when (prefix) {
            "feed" -> FilterKind.FEED
            "category" -> FilterKind.CATEGORY
            "model" -> FilterKind.MODEL
            "tag" -> FilterKind.TAG
            else -> throw invalidTagException(key)
        }
        if (kind == FilterKind.FEED) {
            if (slug !in FEED_SLUGS) {
                throw invalidTagException(key)
            }
        } else if (!SLUG_REGEX.matches(slug)) {
            throw invalidTagException(key)
        }
        val id = if (kind == FilterKind.CATEGORY) lookupCategoryId(slug) else null
        return FilterTag(kind, slug, id, tag.title)
    }

    private fun invalidTagException(key: String) = ParseException(
        "CamwhoresBay: invalid filter tag '$key'",
        "https://$domain/",
    )

    private fun lookupCategoryId(slug: String): String? {
        val cache = categoryIdsCache ?: return null
        if (cache.domain != domain || System.currentTimeMillis() - cache.loadedAt > FILTER_OPTIONS_TTL_MS) {
            return null
        }
        return cache.ids[slug]?.takeIf { it.isNotEmpty() }
    }

    private suspend fun resolveCategoryId(slug: String): String {
        lookupCategoryId(slug)?.let { return it }
        categoryIdsMutex.withLock {
            lookupCategoryId(slug)?.let { return it }
            val feedUrl = "https://$domain/search/$DEFAULT_FEED/"
            val doc = webClient.httpGet(feedUrl, getRequestHeaders()).parseHtml()
            val ids = parseCategoryIds(doc).filterValues { it.isNotEmpty() }
            if (ids.isEmpty()) {
                throw ParseException("CamwhoresBay: category IDs not found", feedUrl)
            }
            categoryIdsCache = CategoryIdsCache(domain, ids, System.currentTimeMillis())
            return ids[slug] ?: throw ParseException(
                "CamwhoresBay: category filter ID for '$slug' not found",
                feedUrl,
            )
        }
    }

    private fun parseCategoryIds(doc: Document): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        doc.select("input[type=checkbox][name*=category_ids]").forEach { input ->
            val id = input.attr("value").trim()
            if (id.isEmpty()) {
                return@forEach
            }
            val forId = input.attr("id")
            val label = if (forId.isNotEmpty()) {
                doc.selectFirst("label[for=$forId]")?.text()?.trim().orEmpty()
            } else {
                ""
            }
            val slug = slugify(label)
            if (slug.isNotEmpty()) {
                result.putIfAbsent(slug, id)
            }
        }
        // 即使分类目录页没有复选框，也从页面里的分类链接补全可稳定路由的 slug。
        doc.select("#list_categories_categories_list_items a.item[href*=/categories/]").forEach { link ->
            val slug = extractPathSlug(link.attr("href"), "/categories/") ?: return@forEach
            if (!result.containsKey(slug)) {
                val title = link.selectFirst("p.title")?.text()?.trim().orEmpty()
                    .ifEmpty { link.attr("title").trim() }
                if (title.isNotEmpty()) {
                    result.putIfAbsent(slug, "")
                }
            }
        }
        return result
    }

    private fun parseListPage(
        doc: Document,
        requestUrl: String,
        page: Int,
        cacheKey: String,
    ): List<Content> {
        val container = doc.selectFirst("#$SEARCH_BLOCK_ID")
            ?: doc.selectFirst("#$COMMON_BLOCK_ID")
            ?: throw ParseException("CamwhoresBay: list container not found", requestUrl)

        val cards = container.select("div.video-item")
        val pagination = parsePagination(doc, page)
        if (pagination != null) {
            updatePaginationCache(cacheKey, pagination.lastPage)
            if (page > pagination.lastPage) {
                return emptyList()
            }
        } else if (page > 1) {
            if (container.selectFirst(".empty-content") != null || cards.isEmpty()) {
                return emptyList()
            }
            throw ParseException("CamwhoresBay: pagination metadata not found", requestUrl)
        }

        if (cards.isEmpty()) {
            return emptyList()
        }
        val result = ArrayList<Content>(cards.size)
        val seenIds = HashSet<Long>()
        for (card in cards) {
            val content = parseListCard(card) ?: continue
            if (seenIds.add(content.id)) {
                result += content
            }
        }
        if (pagination == null && page == 1 && result.isNotEmpty()) {
            // 单页结果没有分页控件时记录末页，后续滚动请求直接短路，避免误报解析失败。
            updatePaginationCache(cacheKey, 1)
        }
        return result
    }

    private fun parseListCard(card: Element): Content? {
        val link = card.selectFirst("a.thumb[href*=/videos/]")
            ?: card.selectFirst("a[href*=/videos/]")
            ?: return null
        val relativeUrl = normalizeVideoPath(link.attr("href")) ?: return null
        val id = generateUid(relativeUrl)
        val image = card.selectFirst("img")
        val coverRaw = sequenceOf(
            image?.attr("data-original"),
            image?.attr("data-src"),
            image?.attr("src"),
        ).map { it?.trim().orEmpty() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }
            .orEmpty()
        val cover = coverRaw.toAbsoluteUrlOrNull(domain)
        val title = sequenceOf(
            card.selectFirst("p.inf a")?.text(),
            link.attr("title"),
            link.text(),
            image?.attr("alt"),
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() } ?: "Untitled"
        val duration = DURATION_REGEX.find(card.selectFirst("div.durations")?.text().orEmpty())
            ?.value
            ?.trim()
        val ratingText = card.selectFirst("ul.list-unstyled li.pull-right")?.text()
            ?: card.selectFirst("div.rating")?.text()
        val rating = parsePercentRating(ratingText)
        return Content(
            id = id,
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = rating,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = duration?.let { "时长: $it" },
            chapters = null,
            source = source,
        )
    }

    private fun parsePagination(doc: Document, requestedPage: Int): PaginationInfo? {
        val pagination = doc.selectFirst("div.pagination") ?: return null
        val current = pagination.selectFirst("li.page-current")?.text()?.trim()?.toIntOrNull()
            ?: requestedPage
        var last = current
        for (link in pagination.select("a[data-parameters]")) {
            val candidate = pageFromDataParameters(link.attr("data-parameters"))
            if (candidate != null && candidate > last) {
                last = candidate
            }
        }
        for (link in pagination.select("a[href]")) {
            val candidate = pageFromHref(link.attr("href"))
            if (candidate != null && candidate > last) {
                last = candidate
            }
        }
        pagination.select("li.page-current").text().trim().toIntOrNull()?.let {
            if (it > last) {
                last = it
            }
        }
        return PaginationInfo(current = current, lastPage = last)
    }

    private fun pageFromDataParameters(params: String): Int? {
        for (segment in params.split(';')) {
            val colon = segment.indexOf(':')
            if (colon <= 0) {
                continue
            }
            val key = segment.substring(0, colon).trim()
            if (key == "from_videos+from_albums" || key == "from_videos" || key == "from") {
                return segment.substring(colon + 1).trim().toIntOrNull()
            }
        }
        return null
    }

    private fun pageFromHref(href: String): Int? {
        val clean = href.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        val last = clean.substringAfterLast('/')
        return last.toIntOrNull()
    }

    private fun updatePaginationCache(cacheKey: String, lastPage: Int) {
        val existing = paginationCache[cacheKey]
        val effective = if (existing != null && isPaginationFresh(existing)) {
            maxOf(existing.lastPage, lastPage)
        } else {
            lastPage
        }
        paginationCache[cacheKey] = CachedPagination(effective, System.currentTimeMillis())
    }

    private fun isPaginationFresh(cached: CachedPagination): Boolean =
        System.currentTimeMillis() - cached.loadedAt <= PAGINATION_CACHE_TTL_MS

    override suspend fun getDetails(manga: Content): Content {
        val relativeUrl = normalizeVideoPath(manga.url)
            ?: throw ParseException("CamwhoresBay: invalid video url", manga.url)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).use { it.body.string() }
        val doc = org.jsoup.Jsoup.parse(html, detailUrl)
        val flashvars = parseFlashvars(html)

        val title = sequenceOf(
            doc.selectFirst("h1")?.text(),
            flashvars["video_title"],
            doc.selectFirst("meta[property=og:title]")?.attr("content"),
            manga.title,
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() } ?: manga.title

        val cover = sequenceOf(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
            flashvars["preview_url"],
            manga.coverUrl,
        ).map { it?.trim().orEmpty() }
            .firstOrNull { it.isNotEmpty() }
            ?.toAbsoluteUrlOrNull(domain)

        val description = sequenceOf(
            doc.selectFirst("div.videodesc")?.text(),
            doc.selectFirst("meta[property=og:description]")?.attr("content"),
            infoBadge(doc, "Description"),
            manga.description,
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() }

        val tags = LinkedHashMap<String, ContentTag>()
        doc.select("div.info a[href*=/categories/]").forEach { link ->
            addPathTag(tags, link, "/categories/", "category:")
        }
        doc.select("div.info a[href*=/models/]").forEach { link ->
            addPathTag(tags, link, "/models/", "model:")
        }
        val tagsItem = doc.select("div.info div.item").firstOrNull { item ->
            item.text().trimStart().startsWith("Tags:", ignoreCase = true)
        }
        if (tagsItem != null) {
            tagsItem.select("a").forEach { link ->
                val titleText = link.text().trim()
                if (titleText.isEmpty()) {
                    return@forEach
                }
                val slug = extractPathSlug(link.attr("href"), "/tags/")
                    ?: slugify(titleText)
                if (slug.isNotEmpty() && SLUG_REGEX.matches(slug)) {
                    tags.putIfAbsent("tag:$slug", ContentTag(titleText, "tag:$slug", source))
                }
            }
        }
        if (tags.values.none { it.key.startsWith("tag:") }) {
            flashvars["video_tags"]?.split(',')?.forEach { raw ->
                val titleText = raw.trim()
                val slug = slugify(titleText)
                if (titleText.isNotEmpty() && slug.isNotEmpty() && SLUG_REGEX.matches(slug)) {
                    tags.putIfAbsent("tag:$slug", ContentTag(titleText, "tag:$slug", source))
                }
            }
        }
        if (tags.values.none { it.key.startsWith("category:") }) {
            flashvars["video_categories"]?.split(',')?.forEach { raw ->
                val titleText = raw.trim()
                val slug = slugify(titleText)
                if (titleText.isNotEmpty() && slug.isNotEmpty() && SLUG_REGEX.matches(slug)) {
                    tags.putIfAbsent("category:$slug", ContentTag(titleText, "category:$slug", source))
                }
            }
        }

        val authors = LinkedHashSet<String>()
        doc.select("div.info a[href*=/models/]").forEach { link ->
            link.text().trim().takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        if (authors.isEmpty()) {
            authors.addAll(manga.authors)
        }

        val duration = infoBadge(doc, "Duration")?.let(::normalizeDuration)
        val uploadDate = parseRelativeTime(infoBadge(doc, "Submitted"))
        val rating = parseDetailRating(doc)
        val chapter = ContentChapter(
            id = generateUid("$relativeUrl|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = uploadDate,
            branch = null,
            source = source,
        )

        return manga.copy(
            title = title,
            url = relativeUrl,
            publicUrl = detailUrl,
            rating = rating,
            contentRating = ContentRating.ADULT,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.coverUrl ?: manga.largeCoverUrl,
            tags = tags.values.toSet(),
            authors = authors,
            description = description ?: duration?.let { "时长: $it" } ?: manga.description,
            chapters = listOf(chapter),
        )
    }

    private fun addPathTag(
        target: MutableMap<String, ContentTag>,
        link: Element,
        marker: String,
        prefix: String,
    ) {
        val slug = extractPathSlug(link.attr("href"), marker) ?: return
        if (!SLUG_REGEX.matches(slug)) {
            return
        }
        val title = link.text().trim().ifEmpty { slug.replace('-', ' ') }
        target.putIfAbsent("$prefix$slug", ContentTag(title, "$prefix$slug", source))
    }

    private fun infoBadge(doc: Document, label: String): String? {
        val span = doc.select("div.info span").firstOrNull { span ->
            span.ownText().trim().trimEnd(':').equals(label, ignoreCase = true) ||
                span.text().trim().startsWith("$label:", ignoreCase = true)
        } ?: return null
        return span.selectFirst("em.badge")?.text()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun normalizeDuration(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return null
        }
        CLOCK_DURATION_REGEX.find(value)?.let { return it.value }
        val hour = HOUR_DURATION_REGEX.find(value)?.groupValues?.get(1)?.toIntOrNull()
        val minute = MINUTE_DURATION_REGEX.find(value)?.groupValues?.get(1)?.toIntOrNull()
        val second = SECOND_DURATION_REGEX.find(value)?.groupValues?.get(1)?.toIntOrNull()
        if (hour == null && minute == null && second == null) {
            return null
        }
        val h = hour ?: 0
        val m = minute ?: 0
        val s = second ?: 0
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, s)
        } else {
            "%d:%02d".format(m, s)
        }
    }

    private fun parseRelativeTime(raw: String?): Long {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return 0L
        }
        val match = RELATIVE_TIME_REGEX.matchEntire(value) ?: return 0L
        val amount = match.groupValues[1].toLongOrNull() ?: return 0L
        val unit = match.groupValues[2].lowercase()
        val seconds = when (unit) {
            "second" -> 1L
            "minute" -> 60L
            "hour" -> 60L * 60L
            "day" -> 24L * 60L * 60L
            "week" -> 7L * 24L * 60L * 60L
            "month" -> 30L * 24L * 60L * 60L
            "year" -> 365L * 24L * 60L * 60L
            else -> return 0L
        }
        return System.currentTimeMillis() - amount * seconds * 1000L
    }

    private fun parseDetailRating(doc: Document): Float {
        val voters = doc.selectFirst("span.voters")?.text().orEmpty()
        val percent = PERCENT_REGEX.find(voters)?.groupValues?.get(1)?.toFloatOrNull()
        if (percent != null && percent > 0f) {
            return (percent / 100f).coerceIn(0f, 1f)
        }
        val scale = doc.selectFirst("span.scale[data-rating]")
        val raw = scale?.attr("data-rating")?.trim()?.toFloatOrNull()
        val votes = scale?.attr("data-votes")?.trim()?.toIntOrNull() ?: 0
        if (raw != null && raw > 0f && votes > 0) {
            val normalized = if (raw > 1f) raw / 100f else raw
            return normalized.coerceIn(0f, 1f)
        }
        return RATING_UNKNOWN
    }

    private fun parsePercentRating(text: String?): Float {
        val percent = PERCENT_REGEX.find(text.orEmpty())?.groupValues?.get(1)?.toFloatOrNull()
        return percent?.takeIf { it > 0f }?.let { (it / 100f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val relativeUrl = normalizeVideoPath(chapter.url)
            ?: throw ParseException("CamwhoresBay: invalid chapter url", chapter.url)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).use { it.body.string() }
        val flashvars = parseFlashvars(html)
        if (flashvars.isEmpty()) {
            if (isPrivateVideoPage(html)) {
                throw AuthRequiredException(source)
            }
            throw ParseException("CamwhoresBay: flashvars not found on detail page", detailUrl)
        }
        val videoId = VIDEO_PATH_REGEX.find(relativeUrl)?.groupValues?.get(1)
            ?: chapter.id.toString()
        val streams = extractMp4Streams(flashvars)
        if (streams.isEmpty()) {
            if (isPrivateVideoPage(html)) {
                throw AuthRequiredException(source)
            }
            throw ParseException("CamwhoresBay: no MP4 streams found in flashvars", detailUrl)
        }
        val preview = sequenceOf(
            flashvars["preview_url"],
            V44_META_IMAGE_REGEX.find(html)?.groupValues?.get(1),
        ).map { it?.trim().orEmpty() }
            .firstOrNull { it.isNotEmpty() }
            ?.toAbsoluteUrlOrNull(domain)
        val mediaHeaders = mapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/",
        )
        val usedIds = HashSet<Long>()
        val pages = ArrayList<ContentPage>(streams.size)
        for ((index, stream) in streams.withIndex()) {
            var pageId = generateUid("$videoId|${stream.quality}")
            if (!usedIds.add(pageId)) {
                pageId = generateUid("$videoId|${stream.quality}|$index")
                usedIds.add(pageId)
            }
            pages += ContentPage(
                id = pageId,
                url = stream.url,
                preview = preview,
                headers = mediaHeaders,
                source = source,
            )
        }
        return pages
    }

    private fun extractMp4Streams(flashvars: Map<String, String>): List<VideoStream> {
        val streams = ArrayList<VideoStream>()
        var order = 0
        for ((key, rawUrl) in flashvars) {
            if (!VIDEO_SOURCE_KEY_REGEX.matches(key)) {
                continue
            }
            val raw = rawUrl.trim()
            if (raw.isEmpty()) {
                continue
            }
            val url = raw.toAbsoluteUrl(domain)
            val path = url.substringBefore('#').substringBefore('?').trimEnd('/')
            if (!path.lowercase().endsWith(".mp4")) {
                continue
            }
            val qualityText = flashvars["${key}_text"]
            val quality = parseQuality(qualityText)
                ?: parseQualityFromUrl(path)
                ?: if (key.endsWith("_hd")) 1080 else 0
            streams += VideoStream(url, quality, order)
            order++
        }
        return streams.sortedWith(
            compareByDescending<VideoStream> { it.quality }
                .thenBy { it.order },
        )
    }

    private fun parseQuality(text: String?): Int? {
        return QUALITY_REGEX.find(text.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseQualityFromUrl(path: String): Int? {
        return QUALITY_REGEX.find(path.substringAfterLast('/').orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun isPrivateVideoPage(html: String): Boolean {
        return html.contains("This video is a private video", ignoreCase = true) ||
            html.contains("Only active members can watch private videos", ignoreCase = true)
    }

    private fun normalizeVideoPath(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val pathOnly = absolute.substringBefore('#').substringBefore('?')
        val marker = pathOnly.indexOf("/videos/")
        if (marker < 0) {
            return null
        }
        val path = pathOnly.substring(marker)
        if (!VIDEO_PATH_REGEX.matches(path)) {
            return null
        }
        return if (path.endsWith('/')) path else "$path/"
    }

    private fun extractPathSlug(href: String, marker: String): String? {
        val index = href.indexOf(marker)
        if (index < 0) {
            return null
        }
        val slug = href.substring(index + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore('/')
            .trim()
        return slug.ifEmpty { null }
    }

    private fun encodeSearchQuery(query: String): String =
        query.trim().replace(WHITESPACE_REGEX, "-").urlEncoded()

    private fun feedTitle(slug: String): String = when (slug) {
        "korean" -> "Korean"
        "japanese" -> "Japanese"
        "chinese" -> "Chinese"
        else -> slug.replace('-', ' ')
    }

    private fun slugify(name: String): String =
        name.trim().lowercase().replace(NON_SLUG_CHAR_REGEX, "-").trim('-')

    private fun parseFlashvars(html: String): Map<String, String> {
        val objectStart = findFlashvarsObjectStart(html) ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val length = html.length
        var index = objectStart + 1
        while (index < length) {
            index = skipJsTrivia(html, index)
            if (index >= length) {
                break
            }
            val ch = html[index]
            if (ch == '}') {
                break
            }
            if (ch == ',') {
                index++
                continue
            }
            if (!isJsIdentifierStart(ch)) {
                index++
                continue
            }
            val keyStart = index
            index++
            while (index < length && isJsIdentifierPart(html[index])) {
                index++
            }
            val key = html.substring(keyStart, index)
            index = skipJsTrivia(html, index)
            if (index >= length) {
                break
            }
            if (html[index] != ':') {
                index = skipNonStringValue(html, index)
                continue
            }
            index = skipJsTrivia(html, index + 1)
            if (index >= length) {
                break
            }
            when (html[index]) {
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        break
                    }
                    result[key] = unescapeJsString(html.substring(index + 1, closing))
                    index = closing + 1
                }
                '{', '[' -> {
                    index = skipBalancedJs(html, index) ?: break
                }
                else -> {
                    index = skipNonStringValue(html, index)
                }
            }
        }
        return result
    }

    private fun findFlashvarsObjectStart(html: String): Int? {
        val length = html.length
        var index = 0
        while (index < length) {
            if (html[index] == 'v' &&
                index + 3 < length &&
                html.regionMatches(index, "var", 0, 3) &&
                (index == 0 || !isJsIdentifierPart(html[index - 1])) &&
                html[index + 3].isWhitespace()
            ) {
                var cursor = index + 4
                while (cursor < length && html[cursor].isWhitespace()) {
                    cursor++
                }
                if (cursor + FLASHVARS_NAME.length <= length &&
                    html.regionMatches(cursor, FLASHVARS_NAME, 0, FLASHVARS_NAME.length)
                ) {
                    cursor += FLASHVARS_NAME.length
                    if (cursor < length && isJsIdentifierPart(html[cursor])) {
                        index++
                        continue
                    }
                    while (cursor < length && html[cursor].isWhitespace()) {
                        cursor++
                    }
                    if (cursor < length && html[cursor] == '=') {
                        cursor++
                        while (cursor < length && html[cursor].isWhitespace()) {
                            cursor++
                        }
                        if (cursor < length && html[cursor] == '{') {
                            return cursor
                        }
                    }
                }
            }
            index++
        }
        return null
    }

    private fun skipJsTrivia(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length) {
            val ch = html[index]
            when {
                ch.isWhitespace() -> index++
                ch == '/' && index + 1 < length && html[index + 1] == '/' -> {
                    index = skipLineComment(html, index + 2)
                }
                ch == '/' && index + 1 < length && html[index + 1] == '*' -> {
                    index = skipBlockComment(html, index + 2)
                }
                else -> return index
            }
        }
        return index
    }

    private fun skipLineComment(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length && html[index] != '\n' && html[index] != '\r') {
            index++
        }
        return index
    }

    private fun skipBlockComment(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index + 1 < length) {
            if (html[index] == '*' && html[index + 1] == '/') {
                return index + 2
            }
            index++
        }
        return length
    }

    private fun skipBalancedJs(html: String, start: Int): Int? {
        val length = html.length
        val stack = StringBuilder()
        var index = start
        while (index < length) {
            when (val ch = html[index]) {
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        return null
                    }
                    index = closing + 1
                }
                '/' -> {
                    if (index + 1 < length) {
                        val next = html[index + 1]
                        if (next == '/') {
                            index = skipLineComment(html, index + 2)
                            continue
                        }
                        if (next == '*') {
                            index = skipBlockComment(html, index + 2)
                            continue
                        }
                    }
                    index++
                }
                '{', '[' -> {
                    stack.append(ch)
                    index++
                }
                '}', ']' -> {
                    if (stack.isEmpty()) {
                        return null
                    }
                    val expected = if (ch == '}') '{' else '['
                    if (stack[stack.length - 1] != expected) {
                        return null
                    }
                    stack.setLength(stack.length - 1)
                    index++
                    if (stack.isEmpty()) {
                        return index
                    }
                }
                else -> index++
            }
        }
        return null
    }

    private fun skipNonStringValue(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length) {
            when (val ch = html[index]) {
                ',', '}' -> return index
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        return length
                    }
                    index = closing + 1
                }
                '/' -> {
                    if (index + 1 < length && (html[index + 1] == '/' || html[index + 1] == '*')) {
                        index = skipJsTrivia(html, index)
                    } else {
                        index++
                    }
                }
                else -> index++
            }
        }
        return index
    }

    private fun findJsStringEnd(html: String, start: Int): Int {
        val quote = html[start]
        val length = html.length
        var index = start + 1
        while (index < length) {
            when (html[index]) {
                '\\' -> index += 2
                quote -> return index
                '\n', '\r' -> return index
                else -> index++
            }
        }
        return -1
    }

    private fun unescapeJsString(value: String): String {
        if (!value.contains('\\')) {
            return value
        }
        val result = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch != '\\' || index + 1 >= value.length) {
                result.append(ch)
                index++
                continue
            }
            val next = value[index + 1]
            when (next) {
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                't' -> result.append('\t')
                '\\', '\'', '"', '/' -> result.append(next)
                'u' -> {
                    if (index + 5 < value.length) {
                        val code = value.substring(index + 2, index + 6).toIntOrNull(16)
                        if (code != null) {
                            result.append(code.toChar())
                            index += 6
                            continue
                        }
                    }
                    result.append(next)
                }
                else -> result.append(next)
            }
            index += 2
        }
        return result.toString()
    }

    private fun isJsIdentifierStart(ch: Char): Boolean = ch == '_' || ch == '$' || ch.isLetter()

    private fun isJsIdentifierPart(ch: Char): Boolean = isJsIdentifierStart(ch) || ch.isDigit()

    private data class FilterTag(
        val kind: FilterKind,
        val slug: String,
        val id: String?,
        val title: String?,
    )

    private enum class FilterKind {
        FEED,
        CATEGORY,
        MODEL,
        TAG,
    }

    private data class VideoStream(
        val url: String,
        val quality: Int,
        val order: Int,
    )

    private data class ListRoute(
        val url: String,
        val cacheKey: String,
    )

    private data class PaginationInfo(
        val current: Int,
        val lastPage: Int,
    )

    private data class CachedPagination(
        val lastPage: Int,
        val loadedAt: Long,
    )

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private data class CategoryIdsCache(
        val domain: String,
        val ids: Map<String, String>,
        val loadedAt: Long,
    )

    private companion object {
        const val PAGE_SIZE = 35
        const val SEARCH_PAGE_SIZE = 75
        const val DEFAULT_FEED = "korean"
        const val SEARCH_BLOCK_ID = "list_videos_videos_list_search_result"
        const val COMMON_BLOCK_ID = "list_videos_common_videos_list"
        const val DEFAULT_COMMON_SORT = "post_date"
        const val FLASHVARS_NAME = "flashvars"
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val PAGINATION_CACHE_TTL_MS = 10 * 60 * 1000L
        val FEED_SLUGS = setOf("korean", "japanese", "chinese")
        val SLUG_REGEX = Regex("""[a-z0-9]+(?:-[a-z0-9]+)*""")
        val VIDEO_PATH_REGEX = Regex("""/videos/(\d+)(?:/[^/?#]+)?/?""")
        val VIDEO_SOURCE_KEY_REGEX = Regex("""^video_(?:url(?:_hd)?|alt_url\d*(?:_hd)?)$""")
        val DURATION_REGEX = Regex("""\d{1,2}(?::\d{2}){1,2}""")
        val QUALITY_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
        val PERCENT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*%""")
        val CLOCK_DURATION_REGEX = Regex("""\d{1,2}(?::\d{2}){1,2}""")
        val HOUR_DURATION_REGEX = Regex("""(\d+)\s*h(?:our)?s?""", RegexOption.IGNORE_CASE)
        val MINUTE_DURATION_REGEX = Regex("""(\d+)\s*m(?:in(?:ute)?)?s?""", RegexOption.IGNORE_CASE)
        val SECOND_DURATION_REGEX = Regex("""(\d+)\s*s(?:ec(?:ond)?)?s?""", RegexOption.IGNORE_CASE)
        val RELATIVE_TIME_REGEX = Regex(
            """(\d+)\s+(second|minute|hour|day|week|month|year)s?\s+ago""",
            RegexOption.IGNORE_CASE,
        )
        val WHITESPACE_REGEX = Regex("""\s+""")
        val NON_SLUG_CHAR_REGEX = Regex("""[^a-z0-9]+""")
        val V44_META_IMAGE_REGEX = Regex(
            """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
    }
}
