package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getLongOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * PornPics（www.pornpics.com / www.pornpics.de）公开图集浏览。
 *
 * 站点能力：
 * - 列表/排序：站点提供六种排行页，均通过 `/popular/api/galleries/list/` JSON chunk 翻页
 *   （`category_id` + `period`，20 条/页，越界返回空数组）：
 *   `/popular/` 最热（POPULARITY，默认）、`/recent/` 最新（NEWEST）、`/rating/` 评分最高（RATING）、
 *   `/likes/` 本周最多赞（POPULARITY_WEEK）、`/views/month/` 本月最多浏览（POPULARITY_MONTH）、
 *   `/comments/all-time/` 历史最多评论（POPULARITY_YEAR）。站点没有与后三种完全等价的枚举，
 *   按热度周期语义取最接近的 `POPULARITY_*` 映射，并在 [availableSortOrders] 中如实暴露。
 * - 筛选/标签：`getFilterOptions()` 从首页 `#tiles` 的轻量导航/热门分类区解析核心分类（`/slug/`）
 *   与少量热门标签（`/tags/slug/`），分类和标签各自限量、合计不超过 120 项，避免抓取体积巨大且
 *   含数千标签的 `/tags/` 全站字母表页拖慢客户端。筛选项按域名缓存并用 Mutex 防并发重复请求；
 *   以 `category:{slug}`、`tag:{slug}`、`channel:{slug}`、`model:{slug}` 作为稳定 key。
 *   分类/标签页首屏为 HTML、第二页起为 `?offset=..&limit=20` JSON chunk；频道与模特详情链接
 *   使用站点服务端搜索 API（`/search/srch.php`）按名称查询。站点一次只支持一个分类/标签，
 *   不支持多标签、排除标签或搜索与筛选组合。
 * - 搜索：服务端搜索 `GET /search/srch.php?q=..&limit=20&offset=..&lang=en`，无结果返回 `[]`；
 *   解析时只接受带 `/galleries/` 链接的图集条目，过滤可能的推荐/非图集条目，不把推荐当搜索结果。
 * - 详情/阅读：图集页 `#tiles a.rel-link` 直接给出全部 `/1280/` 高清图，作为单章图集返回；
 *   若仅有 `/460/` 预览图则替换为 `/1280/`。章节及页面 ID 基于相对图集路径生成，与域名无关。
 * - 登录：站点无需账号即可匿名浏览、搜索、查看详情与高清图片，不存在需要登录才能访问的
 *   增强内容，因此本解析器不实现登录，也不绕过登录、付费或反爬验证。
 * - 域名与请求头：预设 `www.pornpics.com` 与 `www.pornpics.de`（内容/API 均可用），所有站点
 *   请求均由 `domain` 拼接；请求使用桌面 Chrome UA，并携带 Referer 与图片页所需的
 *   Referer/UA（通过 [ContentPage.headers] 下发）。图片 CDN 与站点主域分离，由响应给出完整地址。
 */
@ContentSourceParser("PORNPICS", "PornPics", type = ContentType.IMAGE_SET)
internal class PornPics(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.PORNPICS, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.pornpics.com", "www.pornpics.de")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.POPULARITY_YEAR,
    )

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var cachedFilterOptions: FilterOptionsCache? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "https://$domain/")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        cachedFilterOptions?.takeIf { it.domain == currentDomain }?.let { return it.options }
        return filterOptionsMutex.withLock {
            cachedFilterOptions?.takeIf { it.domain == currentDomain }?.let { return@withLock it.options }
            val options = loadFilterOptions(currentDomain)
            cachedFilterOptions = FilterOptionsCache(currentDomain, options)
            options
        }
    }

    private suspend fun loadFilterOptions(domain: String): ContentListFilterOptions {
        val url = "https://$domain/"
        val doc = fetchDocument(url)
        val categories = LinkedHashSet<ContentTag>()
        val tags = LinkedHashSet<ContentTag>()
        for (anchor in doc.select("#tiles a.rel-link[href]")) {
            val href = anchor.attr("href").trim()
            val title = anchor.text().trim().ifEmpty { anchor.attr("title").trim() }
            if (href.isEmpty() || title.isEmpty()) {
                continue
            }
            val path = localPath(href)
            val tagMatch = path?.let { TAG_PATH_REGEX.find(it) }
            if (tagMatch != null) {
                if (tags.size >= MAX_FILTER_TAGS) {
                    continue
                }
                val slug = tagMatch.groupValues[1]
                tags.add(ContentTag(title, "tag:$slug", source))
                continue
            }
            val categoryMatch = path?.let { CATEGORY_PATH_REGEX.find(it) }
            if (categoryMatch != null && categoryMatch.groupValues[1] != "tags") {
                if (categories.size >= MAX_FILTER_CATEGORIES) {
                    continue
                }
                val slug = categoryMatch.groupValues[1]
                categories.add(ContentTag(title, "category:$slug", source))
            }
        }
        if (categories.isEmpty() && tags.isEmpty()) {
            throw ParseException("PornPics: filter tags are missing", url)
        }
        val allTags = LinkedHashSet<ContentTag>()
        allTags.addAll(categories)
        allTags.addAll(tags)
        val groups = buildList {
            if (categories.isNotEmpty()) {
                add(ContentTagGroup("Categories", categories, isExclusive = true))
            }
            if (tags.isNotEmpty()) {
                add(ContentTagGroup("Tags", tags, isExclusive = true))
            }
        }
        val options = ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = groups,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
        return options
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        val request = listRequest(page, order, filter)
        return if (request.isHtml) {
            parseHtmlList(fetchDocument(request.url), request.url)
        } else {
            parseJsonList(parseJsonArray(fetchJson(request.url), request.url), request.url)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val galleryPath = galleryPathFromUrl(manga.url) ?: galleryPathFromUrl(manga.publicUrl)
        val contentUrl = galleryPath ?: manga.url
        val detailUrl = contentUrl.toAbsoluteUrl(domain)
        val doc = fetchDocument(detailUrl)
        val title = parseTitle(doc)
            .ifBlank { manga.title }
            .ifBlank { galleryPath?.let(::titleFromGalleryPath) ?: "Gallery" }
        val parsedTags = parseDetailTags(doc)
        val cover = parseDetailCover(doc) ?: manga.coverUrl
        val description = doc.selectFirst("meta[name=description]")
            ?.attr("content")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val chapter = ContentChapter(
            id = generateUid(contentUrl),
            title = "Gallery",
            number = 1f,
            volume = 0,
            url = contentUrl,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            url = contentUrl,
            publicUrl = contentUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            tags = parsedTags.tags.ifEmpty { manga.tags },
            state = null,
            authors = parsedTags.authors.ifEmpty { manga.authors },
            description = description ?: manga.description,
            chapters = listOf(chapter),
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val galleryPath = galleryPathFromUrl(chapter.url)
        val contentUrl = galleryPath ?: chapter.url
        val detailUrl = contentUrl.toAbsoluteUrl(domain)
        val doc = fetchDocument(detailUrl)
        val pages = parseDetailPages(doc, detailUrl, contentUrl)
        if (pages.isEmpty()) {
            throw ParseException("PornPics: gallery images are missing", detailUrl)
        }
        return pages
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        return listRequest(page, order, filter).url
    }

    private fun listRequest(page: Int, order: SortOrder, filter: ContentListFilter): ListRequest {
        val offset = ((page - 1).coerceAtLeast(0)) * PAGE_SIZE
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return ListRequest(searchUrl(query, offset), isHtml = false)
        }
        val route = resolveFilterTagRoute(filter, "https://$domain/")
        return when (route) {
            is TagRoute.Search -> ListRequest(searchUrl(route.term, offset), isHtml = false)
            is TagRoute.Path -> {
                val baseUrl = "https://$domain${route.path}"
                if (page <= 1) {
                    ListRequest(baseUrl, isHtml = true)
                } else {
                    ListRequest("$baseUrl?offset=$offset&limit=$PAGE_SIZE", isHtml = false)
                }
            }
            null -> {
                val sort = sortPage(order)
                ListRequest(
                    "https://$domain/popular/api/galleries/list/" +
                        "?category_id=${sort.categoryId}&lang=en&period=${sort.period}" +
                        "&orientation=straight&offset=$offset&limit=$PAGE_SIZE",
                    isHtml = false,
                )
            }
        }
    }

    private fun resolveFilterTagRoute(filter: ContentListFilter, contextUrl: String): TagRoute? {
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("PornPics: tag exclusion is not supported", contextUrl)
        }
        if (filter.tags.size > 1) {
            throw ParseException("PornPics: only one tag filter is supported", contextUrl)
        }
        val tag = filter.tags.firstOrNull() ?: return null
        return resolveTagRoute(tag, contextUrl)
    }

    private fun searchUrl(query: String, offset: Int): String {
        return "https://$domain/search/srch.php?q=${query.urlEncoded()}" +
            "&limit=$PAGE_SIZE&offset=$offset&lang=en"
    }

    private fun resolveTagRoute(tag: ContentTag, contextUrl: String): TagRoute {
        val key = tag.key.trim()
        if (key.isEmpty()) {
            throw ParseException("PornPics: empty filter tag key", contextUrl)
        }
        val colon = key.indexOf(':')
        if (colon <= 0) {
            val slug = requireSlug(key, contextUrl)
            return TagRoute.Path("/$slug/")
        }
        val kind = key.substring(0, colon).lowercase(Locale.ROOT)
        val rawValue = key.substring(colon + 1).trim()
        if (rawValue.isEmpty()) {
            throw ParseException("PornPics: empty filter tag key: $key", contextUrl)
        }
        return when (kind) {
            "category" -> TagRoute.Path("/${requireSlug(rawValue, contextUrl)}/")
            "tag" -> TagRoute.Path("/tags/${requireSlug(rawValue, contextUrl)}/")
            "channel" -> {
                val slug = normalizeSearchSlug(rawValue)
                    ?: throw ParseException("PornPics: invalid filter tag key: $key", contextUrl)
                TagRoute.Search(slug.replace('-', ' '))
            }
            "model", "pornstar" -> {
                val normalized = normalizeSearchSlug(rawValue)
                    ?: throw ParseException("PornPics: invalid filter tag key: $key", contextUrl)
                val slug = normalized.replace(TRAILING_NUMBER_REGEX, "")
                if (slug.isEmpty()) {
                    throw ParseException("PornPics: invalid filter tag key: $key", contextUrl)
                }
                TagRoute.Search(slug.replace('-', ' '))
            }
            else -> throw ParseException("PornPics: unsupported filter tag key: $key", contextUrl)
        }
    }

    private fun requireSlug(rawValue: String, contextUrl: String): String {
        val slug = rawValue.trim().lowercase(Locale.ROOT)
        if (slug.isEmpty() || !SLUG_REGEX.matches(slug)) {
            throw ParseException("PornPics: invalid filter tag key: $rawValue", contextUrl)
        }
        return slug
    }

    private suspend fun fetchDocument(url: String): Document {
        return webClient.httpGet(url, getRequestHeaders()).parseHtml()
    }

    private suspend fun fetchJson(url: String): String {
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .build()
        return webClient.httpGet(url, headers).parseRaw()
    }

    private fun parseJsonArray(body: String, url: String): JSONArray {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            throw ParseException("PornPics: empty response", url)
        }
        if (trimmed.startsWith("{")) {
            val error = try {
                JSONObject(trimmed)
            } catch (e: JSONException) {
                throw ParseException("PornPics: invalid JSON response", url, e)
            }
            val reason = error.getStringOrNull("message") ?: error.getStringOrNull("error")
            val message = if (reason != null) {
                "PornPics API error: $reason"
            } else {
                "PornPics: unexpected JSON object response"
            }
            throw ParseException(message, url)
        }
        if (!trimmed.startsWith("[")) {
            throw ParseException("PornPics: unexpected response format", url)
        }
        return try {
            JSONArray(trimmed)
        } catch (e: JSONException) {
            throw ParseException("PornPics: invalid JSON response", url, e)
        }
    }

    private fun parseJsonList(array: JSONArray, url: String): List<Content> {
        val result = ArrayList<Content>(array.length())
        try {
            for (i in 0 until array.length()) {
                val json = array.optJSONObject(i) ?: continue
                parseJsonGallery(json)?.let(result::add)
            }
        } catch (e: JSONException) {
            throw ParseException("PornPics: invalid gallery entry", url, e)
        }
        return result.distinctBy { it.id }
    }

    private fun parseJsonGallery(json: JSONObject): Content? {
        val galleryUrl = json.getStringOrNull("g_url")?.trim() ?: return null
        val path = galleryPathFromUrl(galleryUrl) ?: return null
        val galleryId = json.getLongOrDefault("gid", 0L).takeIf { it > 0L }
            ?: galleryIdFromPath(path)
            ?: return null
        val title = json.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: json.getStringOrNull("desc")?.trim()?.let { cleanGalleryDescription(it, galleryId) }
                ?.takeIf { it.isNotEmpty() }
            ?: titleFromGalleryPath(path)
        val cover = resolveMediaUrl(json.getStringOrNull("t_url_460"))
            ?: resolveMediaUrl(json.getStringOrNull("t_url"))
        return Content(
            id = generateUid("galleries/$galleryId"),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = cover,
            source = source,
        )
    }

    private fun parseHtmlList(doc: Document, url: String): List<Content> {
        val result = LinkedHashMap<Long, Content>()
        for (anchor in doc.select("#tiles a.rel-link[href]")) {
            val href = anchor.attr("href").trim()
            val path = galleryPathFromUrl(href) ?: continue
            val galleryId = anchor.attr("data-gid").trim().toLongOrNull() ?: galleryIdFromPath(path) ?: continue
            val img = anchor.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: titleFromGalleryPath(path)
            val coverRaw = img?.attr("data-src")?.trim()?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
                ?: img?.attr("src")?.trim()?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
            val content = Content(
                id = generateUid("galleries/$galleryId"),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = resolveMediaUrl(coverRaw),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = resolveMediaUrl(coverRaw),
                source = source,
            )
            result.putIfAbsent(content.id, content)
        }
        return result.values.toList()
    }

    private fun parseTitle(doc: Document): String {
        return doc.selectFirst(".gallery-title h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    private fun parseDetailCover(doc: Document): String? {
        val raw = doc.selectFirst("#tiles a.rel-link img[data-src]")
            ?.attr("data-src")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
            ?: doc.selectFirst("#tiles a.rel-link img[src]")
                ?.attr("src")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
            ?: doc.selectFirst("meta[property=og:image]")
                ?.attr("content")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return resolveMediaUrl(raw)
    }

    private fun parseDetailTags(doc: Document): DetailTags {
        val tags = LinkedHashSet<ContentTag>()
        val authors = LinkedHashSet<String>()
        for (anchor in doc.select(".gallery-info__item a[href]")) {
            val href = anchor.attr("href").trim()
            if (href.isEmpty()) {
                continue
            }
            val label = anchor.text().trim().ifEmpty { anchor.attr("title").trim() }
            val path = localPath(href)
            val channelMatch = path?.let { CHANNEL_PATH_REGEX.find(it) }
            if (channelMatch != null) {
                val slug = channelMatch.groupValues[1]
                tags.add(
                    ContentTag(
                        title = label.ifEmpty { slug.replace('-', ' ') },
                        key = "channel:$slug",
                        source = source,
                    ),
                )
                continue
            }
            val tagMatch = path?.let { TAG_PATH_REGEX.find(it) }
            if (tagMatch != null) {
                val slug = tagMatch.groupValues[1]
                tags.add(
                    ContentTag(
                        title = label.ifEmpty { slug.replace('-', ' ') },
                        key = "tag:$slug",
                        source = source,
                    ),
                )
                continue
            }
            val pornstarMatch = path?.let { PORNSTAR_PATH_REGEX.find(it) }
            if (pornstarMatch != null) {
                val slug = pornstarMatch.groupValues[1].replace(TRAILING_NUMBER_REGEX, "")
                if (slug.isNotEmpty()) {
                    tags.add(
                        ContentTag(
                            title = label.ifEmpty { slug.replace('-', ' ') },
                            key = "model:$slug",
                            source = source,
                        ),
                    )
                    if (label.isNotEmpty()) {
                        authors.add(label)
                    }
                }
                continue
            }
            val query = queryParam(href, "q")
            if (query != null) {
                val slug = normalizeSearchSlug(query) ?: continue
                tags.add(
                    ContentTag(
                        title = label.ifEmpty { query },
                        key = "model:$slug",
                        source = source,
                    ),
                )
                if (label.isNotEmpty()) {
                    authors.add(label)
                }
                continue
            }
            val categoryMatch = path?.let { CATEGORY_PATH_REGEX.find(it) }
            if (categoryMatch != null && categoryMatch.groupValues[1] != "tags") {
                val slug = categoryMatch.groupValues[1]
                tags.add(
                    ContentTag(
                        title = label.ifEmpty { slug.replace('-', ' ') },
                        key = "category:$slug",
                        source = source,
                    ),
                )
            }
        }
        return DetailTags(tags, authors)
    }

    private fun parseDetailPages(doc: Document, detailUrl: String, contentUrl: String): List<ContentPage> {
        val pageKey = galleryPathFromUrl(contentUrl) ?: contentUrl
        val imageHeaders = mapOf(
            "Referer" to detailUrl,
            "User-Agent" to (getRequestHeaders()["User-Agent"] ?: UserAgents.CHROME_DESKTOP),
        )
        val urls = LinkedHashSet<String>()
        val previews = HashMap<String, String?>()
        for (anchor in doc.select("#tiles a.rel-link")) {
            val img = anchor.selectFirst("img")
            val previewRaw = img?.attr("data-src")?.trim()?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
                ?: img?.attr("src")?.trim()?.takeIf { it.isNotEmpty() && !it.contains("1px.png") }
            val preview = resolveMediaUrl(previewRaw)
            val hdUrl = resolveHdImageUrl(anchor.attr("href")) ?: resolveHdImageUrl(previewRaw)
            if (hdUrl == null) {
                continue
            }
            if (urls.add(hdUrl)) {
                previews[hdUrl] = preview
            }
        }
        if (urls.isEmpty()) {
            for (img in doc.select("#tiles img")) {
                val previewRaw = img.attr("data-src").trim().takeIf { it.isNotEmpty() && !it.contains("1px.png") }
                    ?: img.attr("src").trim().takeIf { it.isNotEmpty() && !it.contains("1px.png") }
                val preview = resolveMediaUrl(previewRaw)
                val hdUrl = resolveHdImageUrl(previewRaw) ?: continue
                if (urls.add(hdUrl)) {
                    previews[hdUrl] = preview
                }
            }
        }
        return urls.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("${pageKey.removeSuffix("/")}#p=${index + 1}"),
                url = imageUrl,
                preview = previews[imageUrl],
                headers = imageHeaders,
                source = source,
            )
        }
    }

    private fun resolveHdImageUrl(raw: String?): String? {
        val value = resolveMediaUrl(raw) ?: return null
        val hd = when {
            value.contains("/1280/") -> value
            value.contains("/460/") -> value.replace("/460/", "/1280/")
            value.contains("/300/") -> value.replace("/300/", "/1280/")
            else -> return null
        }
        return hd.takeIf { it.contains("/1280/") }
    }

    private fun resolveMediaUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            value.startsWith("https://", ignoreCase = true) -> value
            value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") && value != "/" -> "https://$domain$value"
            else -> null
        }
    }

    private fun galleryPathFromUrl(rawUrl: String): String? {
        val path = localPath(rawUrl) ?: return null
        if (!GALLERY_PATH_REGEX.matches(path)) {
            return null
        }
        return if (path.endsWith("/")) path else "$path/"
    }

    private fun localPath(rawHref: String): String? {
        val trimmed = rawHref.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val path = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed.toHttpUrlOrNull()?.encodedPath
            trimmed.startsWith("//") -> "https:$trimmed".toHttpUrlOrNull()?.encodedPath
            else -> trimmed.substringBefore('?').substringBefore('#').let {
                if (it.isEmpty()) null else if (it.startsWith("/")) it else "/$it"
            }
        }
        return path?.takeIf { it.isNotEmpty() }
    }

    private fun queryParam(href: String, name: String): String? {
        val absolute = when {
            href.startsWith("http://", ignoreCase = true) ||
                href.startsWith("https://", ignoreCase = true) -> href
            href.startsWith("//") -> "https:$href"
            href.startsWith("/") -> "https://$domain$href"
            else -> "https://$domain/$href"
        }
        val url = absolute.toHttpUrlOrNull() ?: return null
        return url.queryParameter(name)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun galleryIdFromPath(path: String): Long? {
        return GALLERY_ID_REGEX.find(path)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun titleFromGalleryPath(path: String): String {
        val slug = path.trim('/').substringAfterLast('/')
        val base = slug.replace(TRAILING_NUMBER_REGEX, "")
        val words = base.split('-').filter { it.isNotBlank() }
        if (words.isEmpty()) {
            return base.ifBlank { "Gallery" }
        }
        return words.joinToString(" ") { word ->
            word.replaceFirstChar { char ->
                if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
            }
        }
    }

    private fun cleanGalleryDescription(description: String, galleryId: Long): String {
        val trimmed = description.trim()
        val suffix = GALLERY_ID_SUFFIX_REGEX.find(trimmed) ?: return trimmed
        val trailingId = suffix.groupValues[1].toLongOrNull()
        return if (trailingId == galleryId) {
            trimmed.substring(0, suffix.range.first).trim()
        } else {
            trimmed
        }
    }

    private fun normalizeSearchSlug(rawValue: String): String? {
        return rawValue.trim()
            .lowercase(Locale.ROOT)
            .replace(NON_SLUG_CHARS_REGEX, "-")
            .trim('-')
            .takeIf { it.isNotEmpty() }
    }

    private fun sortPage(order: SortOrder): SortPage = when (order) {
        SortOrder.POPULARITY -> SortPage.MOST_POPULAR
        SortOrder.NEWEST -> SortPage.MOST_RECENT
        SortOrder.RATING -> SortPage.TOP_RATED
        SortOrder.POPULARITY_WEEK -> SortPage.MOST_LIKED_WEEK
        SortOrder.POPULARITY_MONTH -> SortPage.MOST_VIEWED_MONTH
        SortOrder.POPULARITY_YEAR -> SortPage.MOST_COMMENTED_ALL_TIME
        else -> SortPage.MOST_POPULAR
    }

    private data class ListRequest(val url: String, val isHtml: Boolean)

    private data class DetailTags(val tags: Set<ContentTag>, val authors: Set<String>)

    private data class FilterOptionsCache(val domain: String, val options: ContentListFilterOptions)

    private sealed interface TagRoute {
        data class Path(val path: String) : TagRoute
        data class Search(val term: String) : TagRoute
    }

    /**
     * 站点排行页对应的 JSON chunk 参数；[path] 仅用于文档化真实页面入口。
     */
    private enum class SortPage(val path: String, val categoryId: Int, val period: Int) {
        MOST_POPULAR("/popular/", 2586, 3),
        MOST_RECENT("/recent/", 2587, 0),
        TOP_RATED("/rating/", 3296, 1),
        MOST_LIKED_WEEK("/likes/", 3297, 1),
        MOST_VIEWED_MONTH("/views/month/", 3295, 2),
        MOST_COMMENTED_ALL_TIME("/comments/all-time/", 3294, 3),
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_FILTER_CATEGORIES = 96
        const val MAX_FILTER_TAGS = 24

        val SLUG_REGEX = Regex("""[a-z0-9]+(?:-[a-z0-9]+)*""")
        val NON_SLUG_CHARS_REGEX = Regex("""[^a-z0-9]+""")
        val TRAILING_NUMBER_REGEX = Regex("""-\d+$""")
        val GALLERY_ID_SUFFIX_REGEX = Regex("""\s+(\d+)$""")
        val GALLERY_PATH_REGEX = Regex("""^/galleries/[^/]+/?$""")
        val GALLERY_ID_REGEX = Regex("""-(\d+)/?$""")
        val TAG_PATH_REGEX = Regex("""^/tags/([a-z0-9-]+)/?$""")
        val CATEGORY_PATH_REGEX = Regex("""^/([a-z0-9-]+)/?$""")
        val CHANNEL_PATH_REGEX = Regex("""^/channels/([a-z0-9-]+)/?$""")
        val PORNSTAR_PATH_REGEX = Regex("""^/pornstars/([a-z0-9-]+)/?$""")
    }
}
