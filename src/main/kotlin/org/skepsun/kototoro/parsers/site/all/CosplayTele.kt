package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/**
 * CosplayTele（cosplaytele.com）—— 英文 cosplay 成人写真图集站。
 *
 * 站点基于 WordPress（LiteSpeed + Cloudflare），图集与分类、标签均可匿名读取。
 * 解析器统一走 WordPress REST API（`/wp-json/wp/v2/`），不抓取带广告/推荐卡片的整页 HTML。
 *
 * 协议与能力（2026-12-17 实测）：
 * - 列表：`GET /wp-json/wp/v2/posts`，`per_page=20`、`page`（从 1 开始），
 *   `_embed=wp:featuredmedia,wp:term` 提供封面与分类/标签。每篇图集为一个内容项。
 * - 排序：WordPress `orderby`/`order` 真实支持以下组合，映射为
 *   `NEWEST`（date desc，站点默认）、`NEWEST_ASC`（date asc）、`UPDATED`（modified desc）、
 *   `UPDATED_ASC`（modified asc）、`ALPHABETICAL`（title asc）、`ALPHABETICAL_DESC`（title desc）、
 *   `ADDED`（id desc）、`ADDED_ASC`（id asc）、`RELEVANCE`（relevance desc，仅在带搜索词时有效；
 *   无搜索词时回退为默认的 date desc）。站点没有评分或评论数排序（`comment_count` 返回 400）。
 * - 搜索：服务端 `search` 参数，可与筛选组合（`isSearchSupported`/`isSearchWithFiltersSupported` 为 true）。
 *   实测无命中时返回 HTTP 200 与空数组 `[]`，没有推荐兜底；结果必须保持为空列表。
 * - 筛选：WordPress 分类 `categories` 与标签 `tags` 均真实可用，同 taxonomy 内多个 ID 为 OR，
 *   分类与标签之间为 AND；`categories_exclude`/`tags_exclude` 支持排除。
 *   分类与标签的 ID 空间会冲突（例如分类 23 与标签 25），因此内容标签 key 使用
 *   `category:{id}` 与 `tag:{id}` 前缀，详情与筛选共用同一套 key。
 *   `getFilterOptions()` 动态拉取全部非空分类与标签（每页 100，按文章数降序），按 WordPress
 *   taxonomy 分为「分类」「标签」两组，并按实例缓存。
 * - 年份：列表接口原生支持 `after`/`before`（按发布时间过滤），因此实现单年与年份范围筛选；
 *   `after` 取起始年 1 月 1 日、`before` 取结束年的下一年 1 月 1 日，覆盖整个结束年。
 * - 作者：WordPress 的 `author` 是站点后台作者，不是 Cosplayer；站点没有按 Cosplayer 名称的
 *   作者搜索参数（Cosplayer 本身作为分类/标签提供），故 `isAuthorSearchSupported=false`。
 * - 分页越界：超出总页数时 WordPress 返回 HTTP 400，错误码为
 *   `rest_post_invalid_page_number`；仅该错误映射为空列表，其余 HTTP/IO 错误原样抛出。
 * - 登录：站点无账号体系，匿名即可浏览全部图集，不存在登录后增强的能力，因此不实现登录。
 * - 域名与 UA：站点唯一可用入口为 apex 域名 `cosplaytele.com`（`www.cosplaytele.com` 会 301 到
 *   apex），默认预设为 apex，所有请求由 `domain` 拼接；UA 使用桌面 Chrome
 *   （`UserAgents.CHROME_DESKTOP`），并在 `onCreateConfig` 注册为可配置项。
 * - 图片防盗链：实测上传目录直链在不同 UA、无 Referer 或外站 Referer 下均返回 200 与
 *   `image/webp`，无需 Referer/Interceptor；页面不设置额外图片请求头。
 * - 详情与图集：`GET /wp-json/wp/v2/posts?slug={slug}` 返回 `content.rendered`；图集为单页
 *   （无 `<!--nextpage-->`），高清图直链位于 `figure.gallery-item` 的 `a[href]`。解析时移除
 *   广告/相关推荐/iframe 等区块，支持懒加载 `data-src`/`data-original`/`data-lazy-src` 与
 *   `srcset`（取最大宽度）；按 URL 去重保序。没有可用图片时抛出带站点与 URL 的 `ParseException`。
 * - 详情元信息：`content` 顶部 `blockquote` 中的 `Cosplayer` 用于作者，`Character`/`Appear In`/
 *   `Photos` 等写入描述；详情标签来自 `wp:term`，并回退到列表已有标签。
 */
@ContentSourceParser("COSPLAYTELE", "CosplayTele", type = ContentType.IMAGE_SET)
internal class CosplayTele(
    context: ContentLoaderContext,
) : PagedContentParser(context, ContentParserSource.COSPLAYTELE, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain(DEFAULT_DOMAIN)

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.RELEVANCE,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isYearSupported = true,
            isYearRangeSupported = true,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    @Volatile
    private var cachedFilterOptions: ContentListFilterOptions? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9,zh-CN;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedFilterOptions?.let { return it }

        val categories = fetchAllTerms("categories").mapTo(linkedSetOf()) { term ->
            ContentTag(
                title = term.name,
                key = "$CATEGORY_PREFIX:${term.id}",
                source = source,
            )
        }
        val tags = fetchAllTerms("tags").mapTo(linkedSetOf()) { term ->
            ContentTag(
                title = term.name,
                key = "$TAG_PREFIX:${term.id}",
                source = source,
            )
        }
        val allTags = LinkedHashSet<ContentTag>(categories.size + tags.size)
        allTags.addAll(categories)
        allTags.addAll(tags)

        val options = ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup("分类", categories),
                ContentTagGroup("标签", tags),
            ),
            availableStates = emptySet(),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
            availableDemographics = emptySet(),
            availableLocales = emptySet(),
        )
        cachedFilterOptions = options
        return options
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1 || hasInvalidYearRange(filter)) {
            return emptyList()
        }
        val url = listUrl(page, order, filter)
        val posts = try {
            fetchPosts(url)
        } catch (e: HttpStatusException) {
            if (e.statusCode == HTTP_BAD_REQUEST && e.message.orEmpty().contains(INVALID_PAGE_ERROR)) {
                return emptyList()
            }
            throw e
        }
        val result = ArrayList<Content>(posts.length())
        for (i in 0 until posts.length()) {
            val item = posts.optJSONObject(i)
                ?: throw ParseException("CosplayTele：列表第 ${i + 1} 项不是 JSON 对象", url)
            result.add(parseListPost(item, url))
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val slug = slugFromUrl(manga.url)
        val url = detailUrl(slug)
        val array = fetchPosts(url)
        val item = findPost(array, slug)
            ?: throw NotFoundException("CosplayTele：未找到文章 $slug", url)
        return parseDetail(item, manga, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val slug = slugFromUrl(chapter.url)
        val url = detailUrl(slug)
        val array = fetchPosts(url)
        val item = findPost(array, slug)
            ?: throw NotFoundException("CosplayTele：未找到文章 $slug", url)
        val contentHtml = item.optJSONObject("content")?.optString("rendered").orEmpty()
        val imageUrls = extractGalleryImages(contentHtml)
        if (imageUrls.isEmpty()) {
            throw ParseException("CosplayTele：图集页面没有图片", url)
        }
        return imageUrls.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("${chapter.url}#p=${index + 1}"),
                url = imageUrl,
                preview = imageUrl,
                source = source,
            )
        }
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val include = parseTagKeys(filter.tags, listBaseUrl())
        val exclude = parseTagKeys(filter.tagsExclude, listBaseUrl())
        val builder = postsUrlBuilder()
        builder.addQueryParameter("per_page", pageSize.toString())
        builder.addQueryParameter("page", page.toString())
        val (orderBy, direction) = mapOrder(order, filter.query)
        builder.addQueryParameter("orderby", orderBy)
        builder.addQueryParameter("order", direction)
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            builder.addQueryParameter("search", query)
        }
        if (include.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories", include.categoryIds.joinToString(","))
        }
        if (include.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags", include.tagIds.joinToString(","))
        }
        if (exclude.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories_exclude", exclude.categoryIds.joinToString(","))
        }
        if (exclude.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags_exclude", exclude.tagIds.joinToString(","))
        }
        val range = resolveYearRange(filter)
        range?.first?.let {
            builder.addQueryParameter("after", "$it-01-01T00:00:00")
        }
        range?.second?.let {
            builder.addQueryParameter("before", "${it + 1}-01-01T00:00:00")
        }
        builder.addQueryParameter("_embed", EMBED_FIELDS)
        builder.addQueryParameter("_fields", LIST_FIELDS)
        return builder.build().toString()
    }

    internal fun detailUrl(slug: String): String = postsUrlBuilder()
        .addQueryParameter("slug", slug)
        .addQueryParameter("_embed", EMBED_FIELDS)
        .addQueryParameter("_fields", DETAIL_FIELDS)
        .build()
        .toString()

    internal fun termsUrl(taxonomy: String, page: Int): String = urlBuilder()
        .addPathSegment("wp-json")
        .addPathSegment("wp")
        .addPathSegment("v2")
        .addPathSegment(taxonomy)
        .addQueryParameter("per_page", TERM_PAGE_SIZE.toString())
        .addQueryParameter("page", page.toString())
        .addQueryParameter("orderby", "count")
        .addQueryParameter("order", "desc")
        .addQueryParameter("_fields", TERM_FIELDS)
        .build()
        .toString()

    internal fun extractGalleryImages(html: String): List<String> {
        if (html.isBlank()) {
            return emptyList()
        }
        val doc = Jsoup.parse(html, "https://$domain/")
        val root = doc.selectFirst(".entry-content")
            ?: doc.selectFirst("article .post-content")
            ?: doc.selectFirst("article")
            ?: doc.body()
            ?: return emptyList()
        root.select(REMOVE_SELECTOR).remove()

        val urls = LinkedHashSet<String>()
        val galleryItems = root.select(".gallery-item")
        if (galleryItems.isNotEmpty()) {
            for (item in galleryItems) {
                item.findGalleryImageUrl()?.let { urls.add(it) }
            }
        }
        if (urls.isEmpty()) {
            for (img in root.select("img")) {
                img.findImageUrl()?.let { urls.add(it) }
            }
        }
        return urls.toList()
    }

    internal fun mapOrder(order: SortOrder, query: String?): Pair<String, String> = when (order) {
        SortOrder.NEWEST -> "date" to "desc"
        SortOrder.NEWEST_ASC -> "date" to "asc"
        SortOrder.UPDATED -> "modified" to "desc"
        SortOrder.UPDATED_ASC -> "modified" to "asc"
        SortOrder.ADDED -> "id" to "desc"
        SortOrder.ADDED_ASC -> "id" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        SortOrder.RELEVANCE -> if (!query.isNullOrBlank()) {
            "relevance" to "desc"
        } else {
            "date" to "desc"
        }
        else -> "date" to "desc"
    }

    internal fun slugFromUrl(url: String): String {
        val trimmed = url.trim()
        val path = trimmed.toHttpUrlOrNull()?.encodedPath
            ?: trimmed.substringBefore('?').substringBefore('#')
        val segment = path.trimEnd('/').substringAfterLast('/')
        val slug = segment.urlDecode().trim()
        if (slug.isEmpty()) {
            throw ParseException("CosplayTele：详情 URL 缺少文章 slug", url.ifBlank { listBaseUrl() })
        }
        return slug
    }

    private fun parseListPost(item: JSONObject, requestUrl: String): Content {
        val postId = item.optInt("id", 0)
        if (postId <= 0) {
            throw ParseException("CosplayTele：列表条目缺少文章 id", requestUrl)
        }
        val relativeUrl = postPath(item, requestUrl)
        val title = parseTitle(item, relativeUrl.trim('/'), requestUrl)
        val date = parseWpDate(item.getStringOrNull("date"))
        val tags = parseEmbeddedTags(item)
        val coverUrl = parseCoverUrl(item)
        return Content(
            id = generateUid("post/$postId"),
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = coverUrl,
            tags = tags,
            state = null,
            authors = emptySet(),
            largeCoverUrl = coverUrl,
            description = null,
            chapters = null,
            source = source,
        )
    }

    private fun parseDetail(item: JSONObject, base: Content, requestUrl: String): Content {
        val title = parseTitle(item, base.title, requestUrl)
        val contentHtml = item.optJSONObject("content")?.optString("rendered").orEmpty()
        val contentDoc = if (contentHtml.isNotBlank()) Jsoup.parse(contentHtml, base.publicUrl) else null
        val metadata = contentDoc?.let(::parseMetadata).orEmpty()
        val authors = parseAuthors(metadata)
        val galleryImages = extractGalleryImages(contentHtml)
        val coverUrl = parseCoverUrl(item) ?: base.coverUrl ?: galleryImages.firstOrNull()
        val tags = parseEmbeddedTags(item).ifEmpty { base.tags }
        val uploadDate = parseWpDate(item.getStringOrNull("date")).takeIf { it > 0L }
            ?: base.chapters?.firstOrNull()?.uploadDate
            ?: 0L
        val chapter = ContentChapter(
            id = generateUid(base.url),
            title = "Gallery",
            number = 1f,
            volume = 0,
            url = base.url,
            scanlator = null,
            uploadDate = uploadDate,
            branch = null,
            source = source,
        )
        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = tags,
            state = null,
            authors = authors.ifEmpty { base.authors },
            description = metadata.toDescription() ?: base.description,
            chapters = listOf(chapter),
            contentRating = ContentRating.ADULT,
        )
    }

    private fun parseTitle(item: JSONObject, fallback: String, requestUrl: String): String {
        val rendered = item.optJSONObject("title")?.optString("rendered").orEmpty()
        val title = unescapeHtml(rendered).trim()
        if (title.isNotEmpty()) {
            return title
        }
        val slug = item.getStringOrNull("slug")?.trim().orEmpty()
        if (slug.isNotEmpty()) {
            return slug
        }
        if (fallback.isNotBlank()) {
            return fallback.trim()
        }
        throw ParseException("CosplayTele：文章缺少标题", requestUrl)
    }

    private fun postPath(item: JSONObject, requestUrl: String): String {
        val slug = item.getStringOrNull("slug")?.trim().orEmpty()
        if (slug.isNotEmpty()) {
            return "/$slug/"
        }
        val link = item.getStringOrNull("link")?.trim().orEmpty()
        val path = link.toHttpUrlOrNull()?.encodedPath
            ?: link.takeIf { it.startsWith('/') }?.substringBefore('?')?.substringBefore('#')
        if (path.isNullOrBlank() || path == "/") {
            throw ParseException("CosplayTele：列表条目缺少文章 slug 与链接", requestUrl)
        }
        return path.let { if (it.startsWith('/')) it else "/$it" }
    }

    private fun parseCoverUrl(item: JSONObject): String? {
        val media = item.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
            ?: return null
        val sourceUrl = media.getStringOrNull("source_url")?.trim().orEmpty()
        if (sourceUrl.isNotEmpty()) {
            return resolveImageUrl(sourceUrl)
        }
        val fullUrl = media.optJSONObject("media_details")
            ?.optJSONObject("sizes")
            ?.optJSONObject("full")
            ?.getStringOrNull("source_url")
            ?.trim()
            .orEmpty()
        return resolveImageUrl(fullUrl)
    }

    private fun parseEmbeddedTags(item: JSONObject): Set<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        val groups = item.optJSONObject("_embedded")?.optJSONArray("wp:term") ?: return result
        for (i in 0 until groups.length()) {
            val group = groups.optJSONArray(i) ?: continue
            for (j in 0 until group.length()) {
                val term = group.optJSONObject(j) ?: continue
                val id = term.optInt("id", 0)
                if (id <= 0) {
                    continue
                }
                val prefix = when (term.getStringOrNull("taxonomy")?.trim()) {
                    "category" -> CATEGORY_PREFIX
                    "post_tag" -> TAG_PREFIX
                    else -> continue
                }
                val name = unescapeHtml(term.getStringOrNull("name").orEmpty()).trim()
                if (name.isEmpty()) {
                    continue
                }
                result.add(ContentTag(title = name, key = "$prefix:$id", source = source))
            }
        }
        return result
    }

    private fun parseMetadata(doc: Document): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>()
        val blockquote = doc.selectFirst(".entry-content blockquote") ?: doc.selectFirst("blockquote")
            ?: return result
        for (strong in blockquote.select("strong")) {
            val text = strong.text().trim()
            val colon = text.indexOf(':')
            if (colon <= 0) {
                continue
            }
            val key = text.substring(0, colon).trim()
            val value = text.substring(colon + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty() && key !in result) {
                result[key] = value
            }
        }
        return result
    }

    private fun parseAuthors(metadata: Map<String, String>): Set<String> {
        val value = metadata.entries.firstOrNull { it.key.equals("Cosplayer", ignoreCase = true) }?.value
            ?.trim()
            .orEmpty()
        return if (value.isEmpty()) emptySet() else setOf(value)
    }

    private fun Map<String, String>.toDescription(): String? {
        if (isEmpty()) {
            return null
        }
        return entries.joinToString("\n") { "${it.key}: ${it.value}" }.takeIf { it.isNotBlank() }
    }

    private fun parseTagKeys(tags: Set<ContentTag>, requestUrl: String): TaxonomyFilter {
        val categoryIds = sortedSetOf<Int>()
        val tagIds = sortedSetOf<Int>()
        for (tag in tags) {
            val key = tag.key.trim()
            val separator = key.indexOf(':')
            val prefix = if (separator > 0) key.substring(0, separator) else ""
            val id = if (separator > 0) key.substring(separator + 1).toIntOrNull() else null
            if (id == null || id <= 0 || (prefix != CATEGORY_PREFIX && prefix != TAG_PREFIX)) {
                throw ParseException(
                    "CosplayTele：无效的标签 key '${tag.key}'，应为 $CATEGORY_PREFIX:{id} 或 $TAG_PREFIX:{id}",
                    requestUrl,
                )
            }
            if (prefix == CATEGORY_PREFIX) {
                categoryIds.add(id)
            } else {
                tagIds.add(id)
            }
        }
        return TaxonomyFilter(categoryIds.toList(), tagIds.toList())
    }

    private fun hasInvalidYearRange(filter: ContentListFilter): Boolean {
        if (filter.year != YEAR_UNKNOWN) {
            return filter.year !in MIN_FILTERABLE_YEAR..MAX_FILTERABLE_YEAR
        }
        val from = filter.yearFrom
        val to = filter.yearTo
        if (from != YEAR_UNKNOWN && from !in MIN_FILTERABLE_YEAR..MAX_FILTERABLE_YEAR) {
            return true
        }
        if (to != YEAR_UNKNOWN && to !in MIN_FILTERABLE_YEAR..MAX_FILTERABLE_YEAR) {
            return true
        }
        return from != YEAR_UNKNOWN && to != YEAR_UNKNOWN && from > to
    }

    private fun resolveYearRange(filter: ContentListFilter): Pair<Int?, Int?>? {
        if (filter.year != YEAR_UNKNOWN) {
            return filter.year to filter.year
        }
        val from = filter.yearFrom.takeIf { it != YEAR_UNKNOWN }
        val to = filter.yearTo.takeIf { it != YEAR_UNKNOWN }
        if (from == null && to == null) {
            return null
        }
        return from to to
    }

    private fun parseWpDate(raw: String?): Long {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return 0L
        }
        for (pattern in DATE_PATTERNS) {
            val parsed = parseDate(value, pattern)
            if (parsed > 0L) {
                return parsed
            }
        }
        return 0L
    }

    private fun parseDate(value: String, pattern: String): Long {
        return try {
            val format = SimpleDateFormat(pattern, Locale.ROOT)
            format.isLenient = false
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(value)?.time ?: 0L
        } catch (_: java.text.ParseException) {
            0L
        }
    }

    private suspend fun fetchPosts(url: String): JSONArray {
        val response = webClient.httpGet(url, getRequestHeaders())
        return try {
            response.parseJsonArray()
        } catch (e: JSONException) {
            throw ParseException("CosplayTele：文章响应不是有效 JSON", url, e)
        }
    }

    private suspend fun fetchAllTerms(taxonomy: String): List<TaxonomyTerm> {
        val result = ArrayList<TaxonomyTerm>()
        val seenIds = HashSet<Int>()
        var page = 1
        while (page <= MAX_TERM_PAGES) {
            val url = termsUrl(taxonomy, page)
            val response = webClient.httpGet(url, getRequestHeaders())
            val totalPages = response.header("X-WP-TotalPages")?.toIntOrNull()
            val array = try {
                response.parseJsonArray()
            } catch (e: JSONException) {
                throw ParseException("CosplayTele：$taxonomy 响应不是有效 JSON", url, e)
            }
            if (array.length() == 0) {
                break
            }
            var newIds = 0
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", 0)
                if (id <= 0 || !seenIds.add(id)) {
                    continue
                }
                val count = if (obj.has("count")) obj.optInt("count", 0) else Int.MAX_VALUE
                val name = unescapeHtml(obj.getStringOrNull("name").orEmpty()).trim()
                if (name.isEmpty() || count <= 0) {
                    continue
                }
                result.add(TaxonomyTerm(id = id, name = name))
                newIds++
            }
            if (totalPages != null) {
                if (page >= totalPages) {
                    break
                }
            } else if (array.length() < TERM_PAGE_SIZE) {
                break
            }
            if (newIds == 0) {
                break
            }
            page++
        }
        return result
    }

    private fun findPost(array: JSONArray, slug: String): JSONObject? {
        if (array.length() == 0) {
            return null
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.getStringOrNull("slug")?.trim() == slug) {
                return obj
            }
        }
        return array.optJSONObject(0)
    }

    private fun postsUrlBuilder() = urlBuilder()
        .addPathSegment("wp-json")
        .addPathSegment("wp")
        .addPathSegment("v2")
        .addPathSegment("posts")

    private fun listBaseUrl(): String = "https://$domain/wp-json/wp/v2/posts"

    private fun unescapeHtml(value: String): String = Jsoup.parse(value).text()

    private fun Element.findGalleryImageUrl(): String? {
        val href = selectFirst("a[href]")?.attrOrNull("href")
        href?.let(::resolveImageUrl)?.let { return it }
        val img = selectFirst("img") ?: return null
        return img.findImageUrl()
    }

    private fun Element.findImageUrl(): String? {
        closest("a[href]")?.attrOrNull("href")?.let(::resolveImageUrl)?.let { return it }
        for (attribute in LAZY_ATTRIBUTES) {
            attrOrNull(attribute)?.let(::resolveImageUrl)?.let { return it }
        }
        for (attribute in SRCSET_ATTRIBUTES) {
            attrOrNull(attribute)?.let(::largestSrcsetCandidate)?.let { return it }
        }
        return attrOrNull("src")?.let(::resolveImageUrl)
    }

    private fun largestSrcsetCandidate(srcset: String): String? {
        var bestUrl: String? = null
        var bestWeight = -1.0
        for (part in srcset.split(',')) {
            val tokens = part.trim().split(WHITESPACE_REGEX)
            val rawUrl = tokens.firstOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val candidate = resolveImageUrl(rawUrl) ?: continue
            val descriptor = tokens.getOrNull(1).orEmpty()
            val weight = when {
                descriptor.endsWith("w", ignoreCase = true) ->
                    descriptor.dropLast(1).toDoubleOrNull() ?: 0.0
                descriptor.endsWith("x", ignoreCase = true) ->
                    (descriptor.dropLast(1).toDoubleOrNull() ?: 1.0) * DENSITY_WEIGHT_SCALE
                else -> 1.0
            }
            if (weight > bestWeight) {
                bestWeight = weight
                bestUrl = candidate
            }
        }
        return bestUrl
    }

    private fun resolveImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true) ||
            value.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        val absolute = value.toAbsoluteUrl(domain)
        val httpUrl = absolute.toHttpUrlOrNull() ?: return null
        if (httpUrl.scheme != "https" && httpUrl.scheme != "http") {
            return null
        }
        val path = httpUrl.encodedPath.lowercase(Locale.ROOT)
        val fileName = path.substringAfterLast('/')
        val extension = fileName.substringAfterLast('.', "")
        if (extension !in IMAGE_EXTENSIONS) {
            return null
        }
        return absolute
    }

    private data class TaxonomyFilter(
        val categoryIds: List<Int>,
        val tagIds: List<Int>,
    )

    private data class TaxonomyTerm(
        val id: Int,
        val name: String,
    )

    private companion object {
        const val DEFAULT_DOMAIN = "cosplaytele.com"
        const val LIST_PAGE_SIZE = 20
        const val TERM_PAGE_SIZE = 100
        const val MAX_TERM_PAGES = 100
        const val HTTP_BAD_REQUEST = 400
        const val INVALID_PAGE_ERROR = "rest_post_invalid_page_number"
        const val CATEGORY_PREFIX = "category"
        const val TAG_PREFIX = "tag"
        const val EMBED_FIELDS = "wp:featuredmedia,wp:term"
        const val LIST_FIELDS = "id,slug,title,link,date,featured_media,categories,tags,_links,_embedded"
        const val DETAIL_FIELDS =
            "id,slug,title,link,date,content,featured_media,categories,tags,_links,_embedded"
        const val TERM_FIELDS = "id,name,slug,count"
        const val MIN_FILTERABLE_YEAR = 1900
        const val MAX_FILTERABLE_YEAR = 9998
        const val DENSITY_WEIGHT_SCALE = 10_000.0

        val DATE_PATTERNS = listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd")

        val LAZY_ATTRIBUTES = listOf(
            "data-src",
            "data-original",
            "data-lazy-src",
            "data-lazy",
            "data-url",
            "data-image",
        )

        val SRCSET_ATTRIBUTES = listOf("srcset", "data-srcset")

        val WHITESPACE_REGEX = Regex("\\s+")

        val IMAGE_EXTENSIONS = setOf(
            "jpg",
            "jpeg",
            "png",
            "webp",
            "gif",
            "avif",
            "bmp",
            "jfif",
            "heic",
            "tif",
            "tiff",
        )

        const val REMOVE_SELECTOR =
            ".related, .related-posts, .related-post, .jp-relatedposts, .yarpp-related, .crp_related, " +
                ".sharedaddy, .sidebar, .widget, .comments, #comments, .comment-list, " +
                ".advertisement, .advertising, .ads, .adsbygoogle, .ad-container, .promo, " +
                ".recommended, .recommendation, .recommend, .you-may-like, " +
                "[class*=related], [id*=related], [class*=recommend], [id*=recommend], iframe"
    }
}
