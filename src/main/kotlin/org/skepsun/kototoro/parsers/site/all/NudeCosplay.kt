package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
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
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getLongOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONArrayOrNull
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlDecode
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * NudeCosplay（nudecosplay.biz）图集站点。
 *
 * 站点能力：
 * - 域名与登录：主站 `https://nudecosplay.biz/` 可匿名公开访问，`www.nudecosplay.biz` 会 301 到主站；
 *   `nudecosplay.com` 是占位页、`nudecosplay.ws` 是停放页，不作为预设域名。站点没有必须登录才能访问的
 *   列表、搜索、详情或高清图，因此不实现登录接口。请求始终使用配置的 `domain`。
 * - 列表与搜索：使用 WordPress REST API `/wp-json/wp/v2/posts`，每页 30 条。列表只取
 *   `_embed=wp:featuredmedia,wp:term` 与精简 `_fields`；封面取特色图片的 `source_url`，标签取
 *   `_embedded['wp:term']` 中的 `category` 与 `post_tag`。搜索使用服务端 `search` 参数，空结果返回
 *   `[]`，站点不会附带推荐内容兜底。搜索可与 `category:<id>` / `tag:<id>` 筛选组合使用。
 * - 排序：`NEWEST` / `NEWEST_ASC`（`date`）、`UPDATED` / `UPDATED_ASC`（`modified`）、
 *   `ALPHABETICAL` / `ALPHABETICAL_DESC`（`title`）、`RELEVANCE`（仅搜索时使用 WordPress
 *   `relevance`；无搜索词时明确回退为发布日期倒序）均走核心 REST API。`POPULARITY` /
 *   `POPULARITY_ASC` / `POPULARITY_TODAY` / `POPULARITY_WEEK` / `POPULARITY_MONTH` /
 *   `POPULARITY_YEAR` 走站点排行接口 `/wp-json/web4t/v1/top-posts` 的 `views` 排序，分别映射到
 *   `period=all_time/today/week/month/year`。排行接口没有搜索参数（传入 `search` 会被静默忽略），
 *   因此“搜索 + 排行排序”组合改用核心搜索接口的日期倒序，避免伪造结果或把无关参数发送给排行接口。
 *   默认排序为 `NEWEST`（发布日期倒序）。
 * - 标签与筛选：站点没有 cosplayer/character 独立 taxonomy，人物和作品都在 `post_tag` 中。
 *   [getFilterOptions] 动态读取全部分类（排除空分类与 `uncategorized`）和按文章数倒序的前 100 个热门标签；
 *   站点标签总数为四位数，筛选面板只展示热门 100 个，但任意有效的 `tag:<id>` / `category:<id>` 都能被
 *   筛选参数解析。筛选键格式为 `category:<id>` 与 `tag:<id>`，同前缀多值按站点参数以逗号拼成 OR，
 *   排除集合映射到 `categories_exclude` / `tags_exclude`。站点无年份、状态、地区、作者或分级筛选项，
 *   对应能力均声明为 false；站点内容全部为成人向，`contentRating` 固定为 ADULT。
 * - 图集：每篇帖子单页，`content.rendered` 内是图片列表。新版页面用外层 `<a href="...">` 包住隐藏的
 *   `<img>`，两者通常指向同一原图；旧页面可能直接有 `<img>`。解析时只接受任意 `http`/`https` 主机下
 *   `/wp-content/uploads/` 中的图片扩展名（兼容自定义镜像域名与图片 CDN 子域），支持 `data-src` /
 *   `data-lazy-src` / `data-original` / `src` / `srcset` 等懒加载属性，跳过 `data:`、占位图、广告 iframe
 *   与非 uploads 资源，并按原顺序去重。
 * - 防盗链：图片带或不带 `Referer` 均可直接访问（实测 200/206 且 `Content-Type` 为图片类型），
 *   仍为页面和图片请求补充 `Referer: https://<domain>/` 等常规浏览器头。
 * - 分页与异常：核心 REST 越界页返回 HTTP 400
 *   `{"code":"rest_post_invalid_page_number"}`，仅该明确错误在列表请求中转为空列表，其他 400/401/403/404/5xx
 *   与网络异常继续抛出；不存在的 slug 在详情接口返回 HTTP 200 空数组，转为 [NotFoundException]。图片全部
 *   缺失或 JSON 结构异常时抛带站点和请求 URL 上下文的 [ParseException]。
 */
@ContentSourceParser("NUDECOSPLAY", "NudeCosplay", type = ContentType.IMAGE_SET)
internal class NudeCosplay(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.NUDECOSPLAY, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("nudecosplay.biz", "www.nudecosplay.biz")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.RELEVANCE,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.POPULARITY_YEAR,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    @Volatile
    private var cachedFilterOptions: ContentListFilterOptions? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .set("Referer", "https://$domain/")
        .set("Accept", "application/json, text/plain, */*")
        .set("Accept-Language", "en-US,en;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedFilterOptions?.let { return it }
        val categoriesUrl = categoriesUrl()
        val categories = parseTermList(
            fetchJsonArray(categoriesUrl),
            categoriesUrl,
            prefix = "category",
            excludeEmptyOrUncategorized = true,
        )
        val tagsUrl = popularTagsUrl()
        val tags = parseTermList(
            fetchJsonArray(tagsUrl),
            tagsUrl,
            prefix = "tag",
            excludeEmptyOrUncategorized = false,
        )
        val allTags = LinkedHashSet<ContentTag>(categories.size + tags.size)
        allTags.addAll(categories)
        allTags.addAll(tags)
        val options = ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = buildList {
                if (categories.isNotEmpty()) {
                    add(ContentTagGroup(title = "分类", tags = categories))
                }
                if (tags.isNotEmpty()) {
                    add(ContentTagGroup(title = "热门标签", tags = tags))
                }
            },
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
        cachedFilterOptions = options
        return options
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        val url = listUrl(page, order, filter)
        val array = fetchJsonArray(url, allowOutOfRangePage = true)
        val result = ArrayList<Content>(array.length())
        for (i in 0 until array.length()) {
            val json = array.optJSONObject(i) ?: continue
            result.add(parseContent(json, url))
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val slug = requireSlug(manga.url)
        val url = detailUrl(slug)
        val json = fetchPost(url, slug)
        val parsed = parseContent(json, url)
        val chapter = ContentChapter(
            id = manga.id,
            title = null,
            number = 1f,
            volume = 0,
            url = manga.url,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = parsed.title,
            publicUrl = parsed.publicUrl,
            coverUrl = parsed.coverUrl ?: manga.coverUrl,
            largeCoverUrl = parsed.coverUrl ?: manga.largeCoverUrl ?: manga.coverUrl,
            tags = parsed.tags.ifEmpty { manga.tags },
            contentRating = ContentRating.ADULT,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val slug = requireSlug(chapter.url)
        val url = detailUrl(slug)
        val json = fetchPost(url, slug)
        val html = extractRendered(json, "content")
            ?: throw ParseException("NudeCosplay: post content is missing: $slug", url)
        val images = parseGalleryImages(html)
        if (images.isEmpty()) {
            throw ParseException("NudeCosplay: gallery images not found: $slug", url)
        }
        val relativePath = "/$slug/"
        val pageHeaders = mapOf("Referer" to "https://$domain/")
        return images.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("$relativePath#page:${index + 1}"),
                url = imageUrl,
                preview = imageUrl,
                headers = pageHeaders,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url.toAbsoluteUrl(domain)

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        val tags = parseTagFilter(filter, "https://$domain$CORE_POSTS_PATH")
        val popularityPeriod = if (query == null) popularityPeriod(order) else null
        val isPopularity = popularityPeriod != null
        val params = LinkedHashMap<String, String>()
        params["per_page"] = PAGE_SIZE.toString()
        params["page"] = page.toString()
        if (isPopularity) {
            params["period"] = popularityPeriod
        } else if (query != null) {
            params["search"] = query.urlEncoded()
        }
        if (tags.categoryIds.isNotEmpty()) {
            params["categories"] = tags.categoryIds
        }
        if (tags.tagIds.isNotEmpty()) {
            params["tags"] = tags.tagIds
        }
        if (tags.excludedCategoryIds.isNotEmpty()) {
            params["categories_exclude"] = tags.excludedCategoryIds
        }
        if (tags.excludedTagIds.isNotEmpty()) {
            params["tags_exclude"] = tags.excludedTagIds
        }
        if (isPopularity) {
            params["orderby"] = "views"
            params["order"] = if (order == SortOrder.POPULARITY_ASC) "asc" else "desc"
        } else {
            val (orderBy, direction) = coreSort(order, hasSearch = query != null)
            params["orderby"] = orderBy
            params["order"] = direction
        }
        params["_embed"] = EMBED
        params["_fields"] = LIST_FIELDS
        val path = if (isPopularity) POPULAR_POSTS_PATH else CORE_POSTS_PATH
        return buildUrl(path, params)
    }

    internal fun detailUrl(slug: String): String = buildUrl(
        CORE_POSTS_PATH,
        linkedMapOf(
            "slug" to slugForQuery(slug).urlEncoded(),
            "_embed" to EMBED,
            "_fields" to DETAIL_FIELDS,
        ),
    )

    private fun categoriesUrl(): String = buildUrl(
        "/wp-json/wp/v2/categories",
        linkedMapOf(
            "per_page" to "100",
            "hide_empty" to "true",
            "_fields" to "id,name,slug,count",
        ),
    )

    private fun popularTagsUrl(): String = buildUrl(
        "/wp-json/wp/v2/tags",
        linkedMapOf(
            "orderby" to "count",
            "order" to "desc",
            "per_page" to "100",
            "hide_empty" to "true",
            "_fields" to "id,name,slug,count",
        ),
    )

    private fun buildUrl(path: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (name, value) -> "$name=$value" }
        return "https://$domain$path?$query"
    }

    private suspend fun fetchJsonArray(url: String, allowOutOfRangePage: Boolean = false): JSONArray {
        val raw = try {
            webClient.httpGet(url, getRequestHeaders()).parseRaw()
        } catch (e: HttpStatusException) {
            if (allowOutOfRangePage && e.statusCode == 400 &&
                e.message.orEmpty().contains("rest_post_invalid_page_number")
            ) {
                return JSONArray()
            }
            throw e
        }
        if (raw.isBlank()) {
            throw ParseException("NudeCosplay: empty JSON response", url)
        }
        return raw.toJSONArrayOrNull()
            ?: throw ParseException("NudeCosplay: invalid JSON response", url)
    }

    private suspend fun fetchPost(url: String, slug: String): JSONObject {
        val array = fetchJsonArray(url)
        if (array.length() == 0) {
            throw NotFoundException("NudeCosplay: content not found: $slug", url)
        }
        return array.optJSONObject(0)
            ?: throw ParseException("NudeCosplay: invalid post JSON for slug: $slug", url)
    }

    private fun parseContent(json: JSONObject, requestUrl: String): Content {
        val rawSlug = json.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() }
            ?: slugFromUrl(json.getStringOrNull("link").orEmpty())
            ?: throw ParseException("NudeCosplay: post is missing slug", requestUrl)
        val relativeUrl = "/$rawSlug/"
        val title = extractRendered(json, "title")
            ?.let(::cleanHtml)
            ?.takeIf { it.isNotEmpty() }
            ?: rawSlug
        val cover = parseCoverUrl(json)
        val tags = parseEmbeddedTerms(json)
        return Content(
            id = generateUid(relativeUrl),
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = tags,
            state = null,
            authors = emptySet(),
            largeCoverUrl = cover,
            description = null,
            chapters = null,
            source = source,
        )
    }

    private fun parseCoverUrl(json: JSONObject): String? {
        val embedded = json.optJSONObject("_embedded") ?: return null
        val mediaArray = embedded.optJSONArray("wp:featuredmedia") ?: return null
        for (i in 0 until mediaArray.length()) {
            val media = mediaArray.optJSONObject(i) ?: continue
            val sourceUrl = (media.opt("source_url") as? String)?.takeIf { it.isNotBlank() }
                ?: media.optJSONObject("media_details")
                    ?.optJSONObject("sizes")
                    ?.optJSONObject("full")
                    ?.getStringOrNull("source_url")
            val resolved = sourceUrl?.let(::resolveUrl) ?: continue
            if (isImageUrl(resolved)) {
                return resolved
            }
        }
        return null
    }

    private fun parseEmbeddedTerms(json: JSONObject): Set<ContentTag> {
        val embedded = json.optJSONObject("_embedded") ?: return emptySet()
        val termGroups = embedded.optJSONArray("wp:term") ?: return emptySet()
        val result = LinkedHashMap<String, ContentTag>()
        for (groupIndex in 0 until termGroups.length()) {
            val group = termGroups.optJSONArray(groupIndex) ?: continue
            for (termIndex in 0 until group.length()) {
                val term = group.optJSONObject(termIndex) ?: continue
                val taxonomy = term.getStringOrNull("taxonomy")?.trim()?.lowercase(Locale.ROOT) ?: continue
                val prefix = when (taxonomy) {
                    "category" -> "category"
                    "post_tag" -> "tag"
                    else -> continue
                }
                val id = term.getLongOrDefault("id", 0L)
                if (id <= 0L) {
                    continue
                }
                val name = term.getStringOrNull("name")
                    ?: term.getStringOrNull("slug")
                    ?: continue
                val title = cleanHtml(name)
                if (title.isEmpty()) {
                    continue
                }
                val key = "$prefix:$id"
                if (key !in result) {
                    result[key] = ContentTag(title, key, source)
                }
            }
        }
        return result.values.toSet()
    }

    private fun parseTermList(
        array: JSONArray,
        requestUrl: String,
        prefix: String,
        excludeEmptyOrUncategorized: Boolean,
    ): Set<ContentTag> {
        val result = LinkedHashMap<String, ContentTag>()
        for (i in 0 until array.length()) {
            val term = array.optJSONObject(i)
                ?: throw ParseException("NudeCosplay: invalid term entry in $prefix list", requestUrl)
            val id = term.getLongOrDefault("id", 0L)
            if (id <= 0L) {
                continue
            }
            val count = term.getIntOrDefault("count", 1)
            if (excludeEmptyOrUncategorized) {
                val slug = term.getStringOrNull("slug").orEmpty()
                if (count <= 0 || slug.equals("uncategorized", ignoreCase = true)) {
                    continue
                }
            } else if (count <= 0) {
                continue
            }
            val name = term.getStringOrNull("name")
                ?: term.getStringOrNull("slug")
                ?: continue
            val title = cleanHtml(name)
            if (title.isEmpty()) {
                continue
            }
            val key = "$prefix:$id"
            if (key !in result) {
                result[key] = ContentTag(title, key, source)
            }
        }
        return result.values.toSet()
    }

    private fun parseTagFilter(filter: ContentListFilter, contextUrl: String): FilterTags {
        val (categoryIds, tagIds) = parseTagKeys(filter.tags, contextUrl)
        val (excludedCategoryIds, excludedTagIds) = parseTagKeys(filter.tagsExclude, contextUrl)
        return FilterTags(
            categoryIds = categoryIds.joinToString(","),
            tagIds = tagIds.joinToString(","),
            excludedCategoryIds = excludedCategoryIds.joinToString(","),
            excludedTagIds = excludedTagIds.joinToString(","),
        )
    }

    private fun parseTagKeys(tags: Set<ContentTag>, contextUrl: String): Pair<List<String>, List<String>> {
        val categoryIds = LinkedHashSet<String>()
        val tagIds = LinkedHashSet<String>()
        for (tag in tags) {
            val key = tag.key.trim()
            val separator = key.indexOf(':')
            if (separator <= 0 || separator == key.lastIndex) {
                throw ParseException("NudeCosplay: invalid tag filter key: $key", contextUrl)
            }
            val prefix = key.substring(0, separator)
            val rawId = key.substring(separator + 1)
            if (rawId.isEmpty() || rawId.any { !it.isDigit() }) {
                throw ParseException("NudeCosplay: invalid tag filter key: $key", contextUrl)
            }
            val id = rawId.toLongOrNull()
            if (id == null || id <= 0L) {
                throw ParseException("NudeCosplay: invalid tag filter key: $key", contextUrl)
            }
            val normalizedId = id.toString()
            when (prefix) {
                "category" -> categoryIds.add(normalizedId)
                "tag" -> tagIds.add(normalizedId)
                else -> throw ParseException("NudeCosplay: unsupported tag filter key: $key", contextUrl)
            }
        }
        return categoryIds.toList() to tagIds.toList()
    }

    private fun coreSort(order: SortOrder, hasSearch: Boolean): Pair<String, String> = when (order) {
        SortOrder.NEWEST -> "date" to "desc"
        SortOrder.NEWEST_ASC -> "date" to "asc"
        SortOrder.UPDATED -> "modified" to "desc"
        SortOrder.UPDATED_ASC -> "modified" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        SortOrder.RELEVANCE -> if (hasSearch) "relevance" to "desc" else "date" to "desc"
        else -> "date" to "desc"
    }

    private fun popularityPeriod(order: SortOrder): String? = when (order) {
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        -> "all_time"

        SortOrder.POPULARITY_TODAY -> "today"
        SortOrder.POPULARITY_WEEK -> "week"
        SortOrder.POPULARITY_MONTH -> "month"
        SortOrder.POPULARITY_YEAR -> "year"
        else -> null
    }

    private fun parseGalleryImages(html: String): List<String> {
        val document = Jsoup.parseBodyFragment(html)
        val result = LinkedHashSet<String>()
        for (element in document.select("img, a[href]")) {
            if (element.tagName().equals("a", ignoreCase = true)) {
                if (element.selectFirst("img") != null) {
                    continue
                }
                val resolved = resolveGalleryCandidate(element.attrOrNull("href"))
                if (resolved != null) {
                    result.add(resolved)
                }
                continue
            }
            val img = element
            val anchor = img.closest("a[href]")
            val candidates = buildList {
                anchor?.attrOrNull("href")?.let { add(it) }
                img.attrOrNull("data-src")?.let { add(it) }
                img.attrOrNull("data-lazy-src")?.let { add(it) }
                img.attrOrNull("data-original")?.let { add(it) }
                img.attrOrNull("src")?.let { add(it) }
                pickFromSrcset(img.attrOrNull("data-srcset"))?.let { add(it) }
                pickFromSrcset(img.attrOrNull("srcset"))?.let { add(it) }
            }
            for (candidate in candidates) {
                val resolved = resolveGalleryCandidate(candidate)
                if (resolved != null) {
                    result.add(resolved)
                    break
                }
            }
        }
        return result.toList()
    }

    private fun resolveGalleryCandidate(raw: String?): String? {
        val resolved = raw?.let(::resolveUrl) ?: return null
        return resolved.takeIf(::isGalleryImageUrl)
    }

    private fun pickFromSrcset(srcset: String?): String? {
        if (srcset.isNullOrBlank()) {
            return null
        }
        var bestUrl: String? = null
        var bestWeight = -1.0
        for (part in srcset.split(',')) {
            val tokens = part.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val url = tokens.firstOrNull() ?: continue
            val descriptor = tokens.getOrNull(1).orEmpty().lowercase(Locale.ROOT)
            val weight = when {
                descriptor.endsWith("w") -> descriptor.dropLast(1).toDoubleOrNull() ?: 0.0
                descriptor.endsWith("x") -> (descriptor.dropLast(1).toDoubleOrNull() ?: 0.0) * 1000.0
                else -> 0.0
            }
            if (weight > bestWeight) {
                bestWeight = weight
                bestUrl = url
            }
        }
        return bestUrl
    }

    private fun resolveUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true) ||
            value.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        val base = "https://$domain/".toHttpUrlOrNull() ?: return null
        return base.resolve(value)?.toString()
    }

    private fun isGalleryImageUrl(url: String): Boolean {
        if (!isImageUrl(url)) {
            return false
        }
        if (url.toHttpUrlOrNull() == null) {
            return false
        }
        val path = pathOf(url).lowercase(Locale.ROOT)
        if (!path.contains("/wp-content/uploads/")) {
            return false
        }
        val fileName = path.substringAfterLast('/')
        if (fileName.isEmpty() || PLACEHOLDER_IMAGE_NAMES.any { fileName.contains(it) }) {
            return false
        }
        return true
    }

    private fun isImageUrl(url: String): Boolean {
        val path = pathOf(url).lowercase(Locale.ROOT)
        val extension = path.substringAfterLast('.', missingDelimiterValue = "")
        return extension in IMAGE_EXTENSIONS
    }

    private fun pathOf(url: String): String = url.substringBefore('?').substringBefore('#')

    private fun extractRendered(json: JSONObject, name: String): String? {
        return when (val value = json.opt(name)) {
            is JSONObject -> value.getStringOrNull("rendered")
            is String -> value.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun cleanHtml(raw: String): String = Jsoup.parse(raw)
        .text()
        .replace('\u00A0', ' ')
        .trim()

    private fun requireSlug(url: String): String {
        return slugFromUrl(url)
            ?: throw ParseException("NudeCosplay: cannot extract post slug from url: $url", "https://$domain/")
    }

    private fun slugFromUrl(url: String): String? {
        val cleaned = url.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        return cleaned.substringAfterLast('/').trim().takeIf { it.isNotEmpty() }
    }

    private fun slugForQuery(rawSlug: String): String {
        if ('%' !in rawSlug) {
            return rawSlug
        }
        return runCatching { rawSlug.urlDecode() }.getOrDefault(rawSlug)
    }

    private data class FilterTags(
        val categoryIds: String,
        val tagIds: String,
        val excludedCategoryIds: String,
        val excludedTagIds: String,
    )

    private companion object {
        private const val PAGE_SIZE = 30
        private const val CORE_POSTS_PATH = "/wp-json/wp/v2/posts"
        private const val POPULAR_POSTS_PATH = "/wp-json/web4t/v1/top-posts"
        private const val EMBED = "wp:featuredmedia,wp:term"
        private const val LIST_FIELDS = "id,slug,link,date,modified,title,featured_media,_links,_embedded"
        private const val DETAIL_FIELDS = "id,slug,link,date,modified,title,content,featured_media,_links,_embedded"

        private val IMAGE_EXTENSIONS = setOf(
            "jpg",
            "jpeg",
            "png",
            "webp",
            "gif",
            "avif",
            "bmp",
            "heic",
            "heif",
        )
        private val PLACEHOLDER_IMAGE_NAMES = listOf(
            "jeg-empty",
            "blank.gif",
            "spacer.gif",
            "loading.gif",
            "placeholder",
        )
    }
}
