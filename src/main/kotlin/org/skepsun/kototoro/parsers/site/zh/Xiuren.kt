package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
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
 * 秀人网（xiuren.biz）—— 中文写真/内衣图集站，后端为 WordPress REST API。
 *
 * 站点能力（2026-12 实测）：
 * - 列表：`/wp-json/wp/v2/posts`，`per_page=20`、`page={page}`、`_embed=wp:term,wp:featuredmedia`。
 *   返回 JSON 数组，`x-wp-totalpages` 为总页数。越界页返回 HTTP 400
 *   `rest_post_invalid_page_number`，解析器将其视为空列表；其他 400 错误继续抛出。
 * - 排序：WordPress REST `orderby` + `order`。默认按发布时间倒序（`NEWEST`）。支持
 *   `date`（NEWEST/NEWEST_ASC）、`modified`（UPDATED/UPDATED_ASC）、`title`
 *   （ALPHABETICAL/ALPHABETICAL_DESC）和 `id`（ADDED/ADDED_ASC）。
 *   站点不支持 `comment_count`/`rand`/`menu_order`；`relevance` 只能在有关键词时使用。
 * - 筛选：`categories` 与 `tags` 多值均为 OR 关系，两者同时传入时为 AND；
 *   排除使用 `categories_exclude` 与 `tags_exclude`。分类与标签接口分别为
 *   `/wp-json/wp/v2/categories`、`/wp-json/wp/v2/tags`（`hide_empty=true`、按数量倒序，
 *   `per_page=100` 分页，标签约 12 页）。筛选 key 使用 `category:{id}` / `tag:{id}`，
 *   详情页 `_embedded['wp:term']` 生成的标签使用同一套 key，点击后可直接路由回列表筛选。
 *   站点支持通过 WP `after` / `before` 按年份与年份范围过滤。
 * - 搜索：服务端 `search={query}`，可与分类/标签/年份/排序组合；无命中时返回空数组，
 *   不使用推荐兜底。
 * - 登录：站点没有账号/登录体系，匿名即可访问全部列表、详情与图集，不实现登录。
 * - 详情与图集：`/wp-json/wp/v2/posts/{id}?_embed=wp%3Aterm%2Cwp%3Afeaturedmedia`。
 *   图集正文在 `content.rendered` 的 `<img>` 中，原始图链接通常同时位于父级 `<a href>` 与
 *   `src`；只保留 `/wp-content/uploads/` 下的图片，过滤 350x262 这类小缩略图并按 URL 去重。
 *   图片 CDN 实测不校验 Referer/User-Agent，但页面仍附带来源站 Referer 作为防御性请求头。
 * - 域名：`xiuren.biz` 与 `www.xiuren.biz` 数据一致；所有 API 与图片请求均使用配置的 `domain`，
 *   相对路径与本站域名的图片会规范到当前 `domain`，第三方 CDN host 保持原样；
 *   内容/章节/页面 ID 仅基于内部 id，与域名无关。
 */
@ContentSourceParser("XIUREN", "秀人网", "zh", type = ContentType.IMAGE_SET)
internal class Xiuren(context: ContentLoaderContext) : PagedContentParser(
    context,
    ContentParserSource.XIUREN,
    pageSize = LIST_PAGE_SIZE,
    searchPageSize = LIST_PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain("xiuren.biz", "www.xiuren.biz")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = true,
            isYearRangeSupported = true,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "https://$domain/")
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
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
            val now = System.currentTimeMillis()
            if (lockedCache != null && lockedCache.domain == currentDomain &&
                now - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(
                domain = currentDomain,
                options = options,
                loadedAt = System.currentTimeMillis(),
            )
            options
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (hasUnresolvableTagFilter(filter)) {
            return emptyList()
        }
        val requestedPage = page.coerceAtLeast(1)
        val url = listUrl(requestedPage, order, filter)
        val body = try {
            webClient.httpGet(url, getRequestHeaders()).parseRaw()
        } catch (e: HttpStatusException) {
            if (requestedPage > 1 &&
                e.statusCode == HTTP_BAD_REQUEST &&
                e.message.orEmpty().contains(OUT_OF_RANGE_ERROR_CODE)
            ) {
                return emptyList()
            }
            throw e
        }
        if (body.isBlank()) {
            return emptyList()
        }
        return parseListJson(body, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val postId = parsePostId(manga.url)
        val url = detailUrl(postId)
        val body = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        return parseDetailJson(body, url, manga, postId)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val postId = parsePostId(chapter.url)
        val url = detailUrl(postId)
        val body = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("秀人网：图集响应不是有效 JSON 对象", url, e)
        }
        val html = json.optJSONObject("content")?.getStringOrNull("rendered")
        if (html.isNullOrBlank()) {
            throw ParseException("秀人网：图集正文为空", url)
        }
        val imageUrls = extractGalleryImageUrls(html, url)
        if (imageUrls.isEmpty()) {
            throw ParseException("秀人网：图集没有可用图片", url)
        }
        val referer = "https://$domain/"
        val pageIdsPrefix = "${postApiPath(postId)}#page="
        return imageUrls.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("$pageIdsPrefix${index + 1}"),
                url = imageUrl,
                preview = imageUrl,
                headers = mapOf("Referer" to referer),
                source = source,
            )
        }
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val requestedPage = page.coerceAtLeast(1)
        val builder = HttpUrl.Builder()
            .scheme("https")
            .host(domain)
            .addPathSegments("wp-json/wp/v2/posts")
            .addQueryParameter("per_page", LIST_PAGE_SIZE.toString())
            .addQueryParameter("page", requestedPage.toString())
            .addQueryParameter("_embed", EMBED_PARAM)
        val (orderBy, direction) = resolveOrder(order)
        builder.addQueryParameter("orderby", orderBy)
            .addQueryParameter("order", direction)

        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            builder.addQueryParameter("search", query)
        }
        val selectedTags = parseTagSelection(filter.tags)
        if (selectedTags.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories", selectedTags.categoryIds.joinToString(","))
        }
        if (selectedTags.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags", selectedTags.tagIds.joinToString(","))
        }
        val excludedTags = parseTagSelection(filter.tagsExclude)
        if (excludedTags.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories_exclude", excludedTags.categoryIds.joinToString(","))
        }
        if (excludedTags.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags_exclude", excludedTags.tagIds.joinToString(","))
        }

        val year = filter.year.takeIf(::isValidYear)
        val yearFrom = year ?: filter.yearFrom.takeIf(::isValidYear)
        val yearTo = year ?: filter.yearTo.takeIf(::isValidYear)
        if (yearFrom != null) {
            builder.addQueryParameter("after", "$yearFrom-01-01T00:00:00")
        }
        if (yearTo != null) {
            builder.addQueryParameter("before", "$yearTo-12-31T23:59:59")
        }
        return builder.build().toString()
    }

    internal fun detailUrl(postId: Long): String = HttpUrl.Builder()
        .scheme("https")
        .host(domain)
        .addPathSegments("wp-json/wp/v2/posts/$postId")
        .addQueryParameter("_embed", EMBED_PARAM)
        .build()
        .toString()

    internal fun termsUrl(endpoint: String, page: Int): String = HttpUrl.Builder()
        .scheme("https")
        .host(domain)
        .addPathSegments("wp-json/wp/v2/$endpoint")
        .addQueryParameter("per_page", TERMS_PAGE_SIZE.toString())
        .addQueryParameter("page", page.coerceAtLeast(1).toString())
        .addQueryParameter("hide_empty", "true")
        .addQueryParameter("orderby", "count")
        .addQueryParameter("order", "desc")
        .build()
        .toString()

    internal fun parseListJson(body: String, url: String): List<Content> {
        val array = parseJsonArray(body, url, "列表响应")
        val result = ArrayList<Content>(array.length())
        try {
            for (i in 0 until array.length()) {
                result += parseListItem(array.getJSONObject(i), url)
            }
        } catch (e: JSONException) {
            throw ParseException("秀人网：列表条目解析失败", url, e)
        }
        return result
    }

    internal fun parseDetailJson(body: String, url: String, base: Content, postId: Long): Content {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("秀人网：详情响应不是有效 JSON 对象", url, e)
        }
        val title = parseTitle(json) ?: throw ParseException("秀人网：详情 $postId 缺少标题", url)
        val tags = parseEmbeddedTags(json).ifEmpty { base.tags }
        val contentHtml = json.optJSONObject("content")?.getStringOrNull("rendered").orEmpty()
        val coverUrl = extractFeaturedUrl(json)
            ?: extractGalleryImageUrls(contentHtml, url).firstOrNull()
            ?: base.coverUrl
        val uploadDate = parseUploadDate(json)
        val chapter = ContentChapter(
            id = generateUid("${base.url}#chapter"),
            title = title,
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
            publicUrl = postPublicUrl(json, postId).ifBlank { base.publicUrl },
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = coverUrl,
            tags = tags,
            state = ContentState.FINISHED,
            authors = emptySet(),
            largeCoverUrl = coverUrl,
            description = parseDescription(json) ?: base.description,
            chapters = listOf(chapter),
        )
    }

    internal fun extractGalleryImageUrls(html: String, pageUrl: String): List<String> {
        if (html.isBlank()) {
            return emptyList()
        }
        val baseHost = pageUrl.toHttpUrlOrNull()?.host ?: domain
        val document = Jsoup.parse(html, "https://$baseHost/")
        val result = linkedSetOf<String>()
        for (image in document.select("img")) {
            if (isSmallThumbnail(image)) {
                continue
            }
            val candidate = pickImageCandidate(image) ?: continue
            val normalized = normalizeUploadUrl(candidate) ?: continue
            result += normalized
        }
        return result.toList()
    }

    private fun parseListItem(item: JSONObject, url: String): Content {
        val postId = item.optLong("id", 0L)
        if (postId <= 0L) {
            throw ParseException("秀人网：列表条目缺少有效 id", url)
        }
        val title = parseTitle(item) ?: throw ParseException("秀人网：列表条目 $postId 缺少标题", url)
        val coverUrl = extractFeaturedUrl(item)
        val tags = parseEmbeddedTags(item)
        return Content(
            id = generateUid(postApiPath(postId)),
            title = title,
            altTitles = emptySet(),
            url = postApiPath(postId),
            publicUrl = postPublicUrl(item, postId),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = coverUrl,
            tags = tags,
            state = ContentState.FINISHED,
            authors = emptySet(),
            largeCoverUrl = coverUrl,
            source = source,
        )
    }

    private fun parseJsonArray(body: String, url: String, label: String): JSONArray = try {
        JSONArray(body)
    } catch (e: JSONException) {
        throw ParseException("秀人网：$label 不是有效 JSON 数组", url, e)
    }

    private fun parseTitle(item: JSONObject): String? {
        val rendered = item.optJSONObject("title")?.getStringOrNull("rendered") ?: return null
        return decodeHtml(rendered).takeIf { it.isNotEmpty() }
    }

    private fun parseDescription(item: JSONObject): String? {
        val rendered = item.optJSONObject("excerpt")?.getStringOrNull("rendered") ?: return null
        return decodeHtml(rendered).takeIf { it.isNotEmpty() }
    }

    private fun decodeHtml(raw: String): String = Jsoup.parse(raw).text().trim()

    private fun parseEmbeddedTags(item: JSONObject): Set<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        val embedded = item.optJSONObject("_embedded") ?: return result
        val terms = embedded.optJSONArray("wp:term") ?: return result
        for (i in 0 until terms.length()) {
            val group = terms.optJSONArray(i) ?: continue
            for (j in 0 until group.length()) {
                val term = group.optJSONObject(j) ?: continue
                val prefix = when (term.optString("taxonomy")) {
                    "category" -> CATEGORY_PREFIX
                    "post_tag" -> TAG_PREFIX
                    else -> continue
                }
                val termId = term.optLong("id", 0L)
                if (termId <= 0L) {
                    continue
                }
                val name = decodeHtml(term.optString("name"))
                if (name.isEmpty()) {
                    continue
                }
                result += ContentTag(name, "$prefix:$termId", source)
            }
        }
        return result
    }

    private fun extractFeaturedUrl(item: JSONObject): String? {
        val embedded = item.optJSONObject("_embedded") ?: return null
        val mediaList = embedded.optJSONArray("wp:featuredmedia") ?: return null
        val media = mediaList.optJSONObject(0) ?: return null
        val sourceUrl = media.getStringOrNull("source_url") ?: return null
        return normalizeUploadUrl(sourceUrl)
    }

    private fun normalizeUploadUrl(rawUrl: String): String? {
        if (rawUrl.isBlank()) {
            return null
        }
        val parsed = rawUrl.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: return null
        if (!parsed.encodedPath.startsWith(UPLOADS_PATH_PREFIX)) {
            return null
        }
        val host = parsed.host.lowercase(Locale.ROOT)
        if (host == domain.lowercase(Locale.ROOT) || host in SITE_HOSTS) {
            return parsed.newBuilder()
                .scheme("https")
                .host(domain)
                .build()
                .toString()
        }
        return parsed.toString()
    }

    private fun pickImageCandidate(image: Element): String? {
        val parent = image.parent() as? Element
        if (parent != null && parent.tagName() == "a") {
            val href = parent.attrOrNull("href")
            if (!href.isNullOrBlank() && isImageLikeUrl(href) && normalizeUploadUrl(href) != null) {
                return href
            }
        }
        for (attribute in IMAGE_ATTRIBUTES) {
            val candidate = image.attrOrNull(attribute) ?: continue
            if (normalizeUploadUrl(candidate) != null) {
                return candidate
            }
        }
        return null
    }

    private fun isImageLikeUrl(rawUrl: String): Boolean {
        val clean = rawUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return clean.contains(UPLOADS_PATH_PREFIX) || IMAGE_EXTENSIONS.any(clean::endsWith)
    }

    private fun isSmallThumbnail(image: Element): Boolean {
        if (image.hasClass("size-thumbnail") || image.hasClass("attachment-thumbnail")) {
            return true
        }
        val width = image.attrOrNull("width")?.toIntOrNull()
        val height = image.attrOrNull("height")?.toIntOrNull()
        if (width != null && width < MIN_IMAGE_SIDE) {
            return true
        }
        if (height != null && height < MIN_IMAGE_SIDE) {
            return true
        }
        return false
    }

    private fun parsePostId(rawUrl: String): Long {
        val postId = POST_ID_REGEX.find(rawUrl)?.groupValues?.get(1)?.toLongOrNull()
        if (postId == null || postId <= 0L) {
            throw ParseException("秀人网：无法从地址解析帖子 id", rawUrl)
        }
        return postId
    }

    private fun postApiPath(postId: Long): String = "/wp-json/wp/v2/posts/$postId"

    private fun postPublicUrl(item: JSONObject, postId: Long): String {
        val link = item.getStringOrNull("link")
        val parsed = link?.toHttpUrlOrNull()
        if (parsed != null && parsed.encodedPath.isNotBlank() && parsed.encodedPath != "/") {
            val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
            return "https://$domain${parsed.encodedPath}$query"
        }
        val slug = item.getStringOrNull("slug")
        if (!slug.isNullOrBlank()) {
            return "https://$domain/$slug/"
        }
        return "https://$domain/?p=$postId"
    }

    private fun parseUploadDate(item: JSONObject): Long {
        val raw = item.getStringOrNull("date_gmt") ?: item.getStringOrNull("date") ?: return 0L
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return try {
            format.parse(raw)?.time ?: 0L
        } catch (e: java.text.ParseException) {
            0L
        }
    }

    private fun hasUnresolvableTagFilter(filter: ContentListFilter): Boolean {
        return filter.tags.isNotEmpty() && parseTagSelection(filter.tags).isEmpty
    }

    private fun parseTagSelection(tags: Set<ContentTag>): TagSelection {
        val categoryIds = sortedSetOf<Long>()
        val tagIds = sortedSetOf<Long>()
        for (tag in tags) {
            val separator = tag.key.indexOf(':')
            if (separator <= 0) {
                continue
            }
            val prefix = tag.key.substring(0, separator)
            val id = tag.key.substring(separator + 1).toLongOrNull() ?: continue
            if (id <= 0L) {
                continue
            }
            when (prefix) {
                CATEGORY_PREFIX -> categoryIds += id
                TAG_PREFIX -> tagIds += id
            }
        }
        return TagSelection(categoryIds.toList(), tagIds.toList())
    }

    private fun resolveOrder(order: SortOrder): Pair<String, String> = when (order) {
        SortOrder.NEWEST -> "date" to "desc"
        SortOrder.NEWEST_ASC -> "date" to "asc"
        SortOrder.UPDATED -> "modified" to "desc"
        SortOrder.UPDATED_ASC -> "modified" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        SortOrder.ADDED -> "id" to "desc"
        SortOrder.ADDED_ASC -> "id" to "asc"
        else -> "date" to "desc"
    }

    private fun isValidYear(year: Int): Boolean = year > YEAR_UNKNOWN

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val categories = fetchTerms("categories", "分类")
        val tags = fetchTerms("tags", "标签")
        val categoryTags = linkedSetOf<ContentTag>().apply {
            for (term in categories) {
                add(ContentTag(term.name, "$CATEGORY_PREFIX:${term.id}", source))
            }
        }
        val tagTags = linkedSetOf<ContentTag>().apply {
            for (term in tags) {
                add(ContentTag(term.name, "$TAG_PREFIX:${term.id}", source))
            }
        }
        val availableTags = linkedSetOf<ContentTag>().apply {
            addAll(categoryTags)
            addAll(tagTags)
        }
        val groups = buildList {
            if (categoryTags.isNotEmpty()) {
                add(ContentTagGroup("分类", categoryTags))
            }
            if (tagTags.isNotEmpty()) {
                add(ContentTagGroup("标签", tagTags))
            }
        }
        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = groups,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    private suspend fun fetchTerms(endpoint: String, label: String): List<Term> {
        val result = ArrayList<Term>()
        var page = 1
        var totalPages = 1
        while (page <= totalPages) {
            val url = termsUrl(endpoint, page)
            val response = webClient.httpGet(url, getRequestHeaders())
            val reportedPages = response.header("X-WP-TotalPages")?.toIntOrNull()
            val body = response.parseRaw()
            val array = parseJsonArray(body, url, "${label}响应")
            try {
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val id = item.getLong("id")
                    val name = decodeHtml(item.getString("name"))
                    if (id <= 0L || name.isEmpty()) {
                        throw ParseException("秀人网：${label}条目缺少有效 id 或名称", url)
                    }
                    result += Term(id, name)
                }
            } catch (e: JSONException) {
                throw ParseException("秀人网：${label}条目解析失败", url, e)
            }
            if (reportedPages == null || reportedPages <= page || array.length() == 0) {
                break
            }
            totalPages = reportedPages
            page++
        }
        return result
    }

    private data class Term(val id: Long, val name: String)

    private data class TagSelection(
        val categoryIds: List<Long>,
        val tagIds: List<Long>,
    ) {
        val isEmpty: Boolean
            get() = categoryIds.isEmpty() && tagIds.isEmpty()
    }

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        private const val LIST_PAGE_SIZE = 20
        private const val TERMS_PAGE_SIZE = 100
        private const val EMBED_PARAM = "wp:term,wp:featuredmedia"
        private const val CATEGORY_PREFIX = "category"
        private const val TAG_PREFIX = "tag"
        private const val UPLOADS_PATH_PREFIX = "/wp-content/uploads/"
        private const val OUT_OF_RANGE_ERROR_CODE = "rest_post_invalid_page_number"
        private const val HTTP_BAD_REQUEST = 400
        private const val MIN_IMAGE_SIDE = 300
        private const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        private val POST_ID_REGEX = Regex("""/posts/(\d+)(?:[/?#]|$)""")
        private val IMAGE_EXTENSIONS = listOf(
            ".jpg",
            ".jpeg",
            ".png",
            ".webp",
            ".gif",
            ".avif",
            ".bmp",
        )
        private val IMAGE_ATTRIBUTES = listOf(
            "data-src",
            "data-original",
            "data-lazy-src",
            "src",
        )
        private val SITE_HOSTS = setOf("xiuren.biz", "www.xiuren.biz")
    }
}
